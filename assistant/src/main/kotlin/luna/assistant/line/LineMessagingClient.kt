package luna.assistant.line

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.assistant.domain.InboundImage
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Thin client for the LINE Messaging API endpoints the Personal Assistant needs:
 * loading animation, reply with push fallback, and content download.
 *
 * Reply sending is fault-tolerant by design: the first batch is attempted via the reply endpoint
 * and any non-2xx response or transport failure degrades that batch to a push message instead of
 * losing the user's answer. Content download enforces a strict 10 MiB cap and an image-only MIME
 * whitelist before any bytes are handed to the engine.
 */
class LineMessagingClient(
    private val httpClient: HttpClient,
    private val channelAccessToken: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val dataBaseUrl: String = DEFAULT_DATA_BASE_URL,
) : AutoCloseable {
    init {
        require(channelAccessToken.isNotBlank()) { "channelAccessToken must not be blank" }
    }

    /**
     * Starts the LINE "user is typing" animation for [chatId]. Fail-open: any error is logged as
     * `status=DEGRADED` and swallowed so the conversation never blocks on a cosmetic hint.
     */
    suspend fun showLoadingAnimation(
        chatId: String,
        loadingSeconds: Int = DEFAULT_LOADING_SECONDS,
    ) {
        val body =
            buildJsonObject {
                put("chatId", chatId)
                put("loadingSeconds", loadingSeconds)
            }.toString()
        val response =
            postJson("/v2/bot/chat/loading/start", body).getOrElse { cause ->
                log.warn("LINE loading animation failed status=DEGRADED err={}", cause.message, cause)
                return
            }
        if (!response.status.isSuccess()) {
            log.warn("LINE loading animation rejected status=DEGRADED status={} err={}", response.status.value, chatId)
        }
    }

    /**
     * Delivers [text] to [userId] through [sendMessagesWithPushFallback], chunked to the LINE
     * 5,000-character limit.
     */
    suspend fun sendReplyWithPushFallback(
        replyToken: String?,
        userId: String,
        text: String,
    ) {
        sendMessagesWithPushFallback(
            replyToken,
            userId,
            LineMessageChunker.chunk(text).map { LineOutboundMessage.Text(it) },
        )
    }

    /**
     * Delivers [messages] to [userId] in batches of at most [LineMessageChunker.MAX_MESSAGES_PER_REQUEST].
     * Only the first batch tries [replyToken]; every batch that is not already delivered through
     * reply goes through [pushBatchWithFlexFallback], which retries the same Flex payload and only
     * then degrades a 4xx-rejected Flex batch to chunked plain text. Ambiguous push failures (5xx
     * or transport errors) propagate as [LineMessagingException] instead of risking duplicates.
     */
    suspend fun sendMessagesWithPushFallback(
        replyToken: String?,
        userId: String,
        messages: List<LineOutboundMessage>,
    ) {
        if (messages.isEmpty()) return
        val batches = messages.chunked(LineMessageChunker.MAX_MESSAGES_PER_REQUEST)
        batches.forEachIndexed { index, batch ->
            val token = replyToken?.takeIf { index == 0 && it.isNotBlank() }
            if (token != null && tryReply(token, batch)) return@forEachIndexed
            pushBatchWithFlexFallback(userId, batch)
        }
    }

    /**
     * Downloads the binary content of a LINE message. Enforces the image-only MIME whitelist and a
     * strict [MAX_IMAGE_BYTES] cap via both the declared Content-Length and the streamed byte count.
     */
    suspend fun downloadImage(messageId: String): InboundImage {
        val response =
            executeRequest {
                httpClient
                    .prepareGet("$dataBaseUrl/v2/bot/message/$messageId/content") {
                        authorization()
                    }.execute()
            }.getOrElse { cause ->
                throw LineMessagingException(LineMessagingException.Reason.TransportError, "content download failed for $messageId", cause)
            }
        if (!response.status.isSuccess()) {
            throw LineMessagingException(
                LineMessagingException.Reason.HttpError,
                "content download rejected status=${response.status.value} for $messageId",
            )
        }

        val mimeType = resolveMimeType(response.headers[HttpHeaders.ContentType], messageId)
        val declaredLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declaredLength != null && declaredLength > MAX_IMAGE_BYTES) {
            throw LineMessagingException(
                LineMessagingException.Reason.ContentTooLarge,
                "content exceeds $MAX_IMAGE_BYTES bytes for $messageId",
            )
        }

        val bytes = readCapped(response.bodyAsChannel(), messageId)
        return InboundImage(mimeType = mimeType, bytes = bytes, filename = "$messageId.${extensionFor(mimeType)}")
    }

    override fun close() {
        httpClient.close()
    }

    /** Attempts the reply endpoint for [batch]; returns `true` when LINE accepted it. */
    private suspend fun tryReply(
        replyToken: String,
        batch: List<LineOutboundMessage>,
    ): Boolean {
        val body =
            buildJsonObject {
                put("replyToken", replyToken)
                put("messages", messagePayloads(batch))
            }.toString()
        val response =
            postJson("/v2/bot/message/reply", body).getOrElse { cause ->
                log.warn("LINE reply transport failure status=DEGRADED err={}", cause.message, cause)
                return false
            }
        if (response.status.isSuccess()) return true
        log.warn("LINE reply rejected status=DEGRADED status={} err={}", response.status.value, response.bodyAsTextOrNull())
        return false
    }

    /**
     * Pushes [batch] as-is; a 4xx rejection of a Flex batch degrades to chunked plain text so the
     * user still receives the reply, while any other failure propagates to the caller.
     */
    private suspend fun pushBatchWithFlexFallback(
        userId: String,
        batch: List<LineOutboundMessage>,
    ) {
        val failure = attemptPush(userId, batch) ?: return
        val rejected = !failure.transport && failure.status != null && failure.status in 400..499
        if (rejected && batch.any { it is LineOutboundMessage.Flex }) {
            degradeFlexBatchToPlain(userId, batch, failure)
            return
        }
        throw failure.toException(userId)
    }

    /** PushFailure outcome of one push attempt; [status] is `null` for transport failures. */
    private data class PushFailure(
        val status: Int?,
        val transport: Boolean,
        val body: String?,
        val cause: Throwable?,
    ) {
        fun toException(userId: String): LineMessagingException =
            LineMessagingException(
                if (transport) LineMessagingException.Reason.TransportError else LineMessagingException.Reason.HttpError,
                "push delivery failed status=$status for $userId err=$body",
                cause,
            )
    }

    private suspend fun degradeFlexBatchToPlain(
        userId: String,
        batch: List<LineOutboundMessage>,
        failure: PushFailure,
    ) {
        log.warn(
            "LINE flex batch degraded to plain text status=DEGRADED status={} user={} err={}",
            failure.status,
            userId,
            failure.body,
        )
        val fallback =
            batch.joinToString("\n\n") { message ->
                when (message) {
                    is LineOutboundMessage.Text -> message.text
                    is LineOutboundMessage.Flex -> message.fallbackText
                }
            }
        val chunks = LineMessageChunker.chunk(fallback)
        if (chunks.isEmpty()) {
            log.warn("LINE flex batch had no deliverable fallback text status=DEGRADED user={}", userId)
            return
        }
        LineMessageChunker.batchChunks(chunks).forEach { chunkBatch ->
            val pushFailure = attemptPush(userId, chunkBatch.map(LineOutboundMessage::Text))
            if (pushFailure != null) throw pushFailure.toException(userId)
        }
    }

    private suspend fun attemptPush(
        userId: String,
        messages: List<LineOutboundMessage>,
    ): PushFailure? {
        val body =
            buildJsonObject {
                put("to", userId)
                put("messages", messagePayloads(messages))
            }.toString()
        val response =
            postJson("/v2/bot/message/push", body).getOrElse { cause ->
                return PushFailure(status = null, transport = true, body = null, cause = cause)
            }
        if (response.status.isSuccess()) return null
        return PushFailure(response.status.value, transport = false, body = response.bodyAsTextOrNull(), cause = null)
    }

    private suspend fun postJson(
        path: String,
        body: String,
    ): Result<HttpResponse> =
        executeRequest {
            httpClient.post("$baseUrl$path") {
                authorization()
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    /** Executes an outbound LINE HTTP call, isolating transport errors while preserving coroutine cancellation. */
    private suspend inline fun <T> executeRequest(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            Result.failure(cause)
        }

    private fun messagePayloads(messages: List<LineOutboundMessage>): JsonArray = JsonArray(messages.map { it.toLinePayload() })

    private fun HttpRequestBuilder.authorization() {
        header(HttpHeaders.Authorization, "Bearer $channelAccessToken")
    }

    private fun resolveMimeType(
        rawContentType: String?,
        messageId: String,
    ): String {
        val mimeType =
            rawContentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                .orEmpty()
        if (mimeType !in ALLOWED_IMAGE_MIME_TYPES) {
            log.warn("LINE content MIME rejected status=DEGRADED err='{}' message={}", mimeType, messageId)
            throw LineMessagingException(
                LineMessagingException.Reason.ContentTypeRejected,
                "unsupported content type '$mimeType' for $messageId",
            )
        }
        return mimeType
    }

    private suspend fun readCapped(
        channel: ByteReadChannel,
        messageId: String,
    ): ByteArray {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        val output = java.io.ByteArrayOutputStream()
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read < 0) break
            output.write(buffer, 0, read)
            if (output.size() > MAX_IMAGE_BYTES) {
                throw LineMessagingException(
                    LineMessagingException.Reason.ContentTooLarge,
                    "streamed content exceeds $MAX_IMAGE_BYTES bytes for $messageId",
                )
            }
        }
        return output.toByteArray()
    }

    private fun extensionFor(mimeType: String): String =
        when (mimeType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "bin"
        }

    private suspend fun HttpResponse.bodyAsTextOrNull(): String? = executeRequest { bodyAsText() }.getOrNull()

    companion object {
        const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
        const val DEFAULT_LOADING_SECONDS = 20

        private const val DEFAULT_BASE_URL = "https://api.line.me"
        private const val DEFAULT_DATA_BASE_URL = "https://api-data.line.me"
        private const val STREAM_BUFFER_BYTES = 8 * 1024

        private val ALLOWED_IMAGE_MIME_TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")

        private val log: Logger = LoggerFactory.getLogger(LineMessagingClient::class.java)
    }
}
