package luna.gmail

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

private const val REQUEST_TIMEOUT_MS = 30_000L
private const val CONNECT_TIMEOUT_MS = 10_000L

/**
 * Upper bound for a raw attachment response. The 5 MB binary cap expands to ~6.7 MB of
 * base64url plus JSON envelope slack; anything larger is rejected before decoding.
 */
private const val MAX_ATTACHMENT_RESPONSE_BYTES = 7 * 1024 * 1024

/** Bound on per-label detail hydration so a large label set cannot fan out without limit. */
private const val MAX_LABEL_HYDRATIONS = 20

/** Bound on concurrent per-label detail hydration requests to keep latency low without bursting. */
private const val MAX_CONCURRENT_LABEL_HYDRATIONS = 5

private const val USER_LABEL_TYPE = "user"
private const val SYSTEM_LABEL_TYPE = "system"

private val METADATA_HYDRATION_HEADERS = listOf("From", "To", "Subject", "Date")

private val GMAIL_JSON = Json { ignoreUnknownKeys = true }

/**
 * Thin Gmail REST API v1 client over the authenticated user (`/users/me`).
 *
 * Scope is strictly read (R1–R4: search/getMessage/getThread/listLabels/getAttachment) plus
 * reversible organization (O1–O5: batchModifyMessages/createLabel/trashMessage/untrashMessage).
 * There are deliberately no send, draft, permanent-delete, settings, or filter endpoints here.
 * Every call takes a bearer access token; the caller owns token acquisition and 401 refresh.
 */
class GmailApiClient(
    apiBaseUrl: String = DEFAULT_GMAIL_API_BASE_URL,
    httpClient: HttpClient? = null,
) : Closeable {
    private val logger = LoggerFactory.getLogger(GmailApiClient::class.java)
    private val ownsHttpClient: Boolean = httpClient == null
    private val httpClient: HttpClient = httpClient ?: createGmailApiClient()
    private val closed = AtomicBoolean(false)
    private val baseUrl: String = apiBaseUrl.trimEnd('/')

    /** True once the HttpClient this client created has been released. */
    val isClosed: Boolean
        get() = !httpClient.isActive

    /** Releases the owned HttpClient only; an injected client stays the caller's responsibility. */
    override fun close() {
        if (ownsHttpClient && closed.compareAndSet(false, true)) {
            httpClient.close()
        }
    }

    // ---- R1: search + metadata hydration ----

    /** Lists message refs for [query], then hydrates each with metadata-format headers for display. */
    internal suspend fun listMessages(
        accessToken: String,
        query: String?,
        maxResults: Int,
        pageToken: String?,
        labelIds: List<String>,
    ): GmailMessageListPage {
        val listResponse =
            executeRequest("searchMessages") {
                httpClient.get("$baseUrl/messages") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    url {
                        parameters.append("maxResults", maxResults.toString())
                        if (!query.isNullOrBlank()) parameters.append("q", query)
                        if (!pageToken.isNullOrBlank()) parameters.append("pageToken", pageToken)
                        labelIds.forEach { parameters.append("labelIds", it) }
                    }
                }
            }
        ensureSuccess("searchMessages", listResponse)
        val listDto = decodeJson("searchMessages", listResponse.bodyAsText(), GmailMessageListResponseDto.serializer())
        val hydratedMessages =
            listDto.messages.map { ref ->
                val hydrationResponse =
                    executeRequest("searchMessages metadata hydration") {
                        httpClient.get("$baseUrl/messages/${ref.id}") {
                            header(HttpHeaders.Authorization, "Bearer $accessToken")
                            url {
                                parameters.append("format", "metadata")
                                METADATA_HYDRATION_HEADERS.forEach { parameters.append("metadataHeaders", it) }
                            }
                        }
                    }
                ensureSuccess("searchMessages metadata hydration", hydrationResponse)
                decodeJson("searchMessages metadata hydration", hydrationResponse.bodyAsText(), GmailMessageDto.serializer())
            }
        return GmailMessageListPage(hydratedMessages, listDto.nextPageToken)
    }

    // ---- R2/R3: single message and thread ----

    /** Fetches one message in full format for parsing. */
    internal suspend fun getMessage(
        accessToken: String,
        messageId: String,
    ): GmailMessageDto = fetchMessageLike("getMessage", "$baseUrl/messages/$messageId", accessToken, GmailMessageDto.serializer())

    /** Fetches one thread in full format for parsing. */
    internal suspend fun getThread(
        accessToken: String,
        threadId: String,
    ): GmailThreadDto = fetchMessageLike("getThread", "$baseUrl/threads/$threadId", accessToken, GmailThreadDto.serializer())

    private suspend fun <T> fetchMessageLike(
        operation: String,
        urlString: String,
        accessToken: String,
        deserializer: DeserializationStrategy<T>,
    ): T {
        val response =
            executeRequest(operation) {
                httpClient.get(urlString) {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    url { parameters.append("format", "full") }
                }
            }
        ensureSuccess(operation, response)
        return decodeJson(operation, response.bodyAsText(), deserializer)
    }

    // ---- R4: labels ----

    /**
     * Lists labels with custom user labels ordered before system labels, hydrating per-label
     * counts (user labels first) while degrading gracefully if individual label lookups fail.
     */
    internal suspend fun listLabels(accessToken: String): List<GmailLabelDto> {
        val response =
            executeRequest("listLabels") {
                httpClient.get("$baseUrl/labels") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                }
            }
        ensureSuccess("listLabels", response)
        val listDto = decodeJson("listLabels", response.bodyAsText(), GmailLabelListResponseDto.serializer())
        val ordered = listDto.labels.sortedBy { labelSortPriority(it.type) }
        return hydrateLabelCounts(accessToken, ordered)
    }

    private fun labelSortPriority(type: String?): Int =
        when {
            type.equals(USER_LABEL_TYPE, ignoreCase = true) -> 0
            type.equals(SYSTEM_LABEL_TYPE, ignoreCase = true) -> 2
            else -> 1
        }

    private suspend fun hydrateLabelCounts(
        accessToken: String,
        labels: List<GmailLabelDto>,
    ): List<GmailLabelDto> {
        val needsHydration = labels.filter { it.messagesTotal == null || it.messagesUnread == null }.take(MAX_LABEL_HYDRATIONS)
        if (needsHydration.isEmpty()) return labels
        val semaphore = Semaphore(MAX_CONCURRENT_LABEL_HYDRATIONS)
        val hydratedById =
            coroutineScope {
                needsHydration
                    .map { label ->
                        async {
                            semaphore.withPermit {
                                hydrateSingleLabel(accessToken, label)
                            }
                        }
                    }.awaitAll()
            }.filterNotNull()
                .toMap()
        return labels.map { label ->
            hydratedById[label.id]?.let { detail ->
                label.copy(messagesTotal = detail.messagesTotal, messagesUnread = detail.messagesUnread)
            } ?: label
        }
    }

    private suspend fun hydrateSingleLabel(
        accessToken: String,
        label: GmailLabelDto,
    ): Pair<String, GmailLabelDto>? =
        try {
            val detailResponse =
                executeRequest("listLabels hydration") {
                    httpClient.get("$baseUrl/labels") {
                        header(HttpHeaders.Authorization, "Bearer $accessToken")
                        url { appendPathSegments(label.id) }
                    }
                }
            ensureSuccess("listLabels hydration", detailResponse)
            label.id to decodeJson("listLabels hydration", detailResponse.bodyAsText(), GmailLabelDto.serializer())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (unauthorized: GmailUnauthorizedException) {
            throw unauthorized
        } catch (exception: Exception) {
            logger.warn(
                "Gmail label detail hydration failed status=DEGRADED labelId={}: {}",
                label.id,
                exception.message,
            )
            null
        }

    // ---- attachments (metadata-first; the 5 MB size gate lives in the service) ----

    /** Downloads one attachment resource, capping the raw response before any JSON/base64 decoding. */
    internal suspend fun getAttachment(
        accessToken: String,
        messageId: String,
        attachmentId: String,
    ): GmailAttachmentResourceDto {
        val response =
            executeRequest("getAttachment") {
                httpClient.get("$baseUrl/messages/$messageId/attachments/$attachmentId") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                }
            }
        ensureSuccess("getAttachment", response)
        val rawBytes = readCapped(response.bodyAsChannel(), MAX_ATTACHMENT_RESPONSE_BYTES)
        return decodeJson("getAttachment", rawBytes.decodeToString(), GmailAttachmentResourceDto.serializer())
    }

    // ---- O1–O5: reversible organization ----

    /** Posts one batchModify call over an already-validated batch of message IDs. */
    internal suspend fun batchModifyMessages(
        accessToken: String,
        messageIds: List<String>,
        addLabelIds: List<String>,
        removeLabelIds: List<String>,
    ) {
        val requestBody =
            GMAIL_JSON.encodeToString(
                GmailBatchModifyRequestDto.serializer(),
                GmailBatchModifyRequestDto(ids = messageIds, addLabelIds = addLabelIds, removeLabelIds = removeLabelIds),
            )
        postForNoContent("batchModifyMessages", "$baseUrl/messages/batchModify", accessToken, requestBody)
    }

    /** Creates a user label and returns the created label resource. */
    internal suspend fun createLabel(
        accessToken: String,
        name: String,
    ): GmailLabelDto {
        val requestBody =
            GMAIL_JSON.encodeToString(
                GmailLabelCreateRequestDto.serializer(),
                GmailLabelCreateRequestDto(name = name),
            )
        val response =
            executeRequest("createLabel") {
                httpClient.post("$baseUrl/labels") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    contentType(ContentType.Application.Json)
                    setBody(requestBody)
                }
            }
        ensureSuccess("createLabel", response)
        return decodeJson("createLabel", response.bodyAsText(), GmailLabelDto.serializer())
    }

    /** Moves one message to trash (reversible organization, never permanent deletion). */
    internal suspend fun trashMessage(
        accessToken: String,
        messageId: String,
    ) {
        postForNoContent("trashMessage", "$baseUrl/messages/$messageId/trash", accessToken, null)
    }

    /** Removes one message from trash back to the mailbox (reversible organization). */
    internal suspend fun untrashMessage(
        accessToken: String,
        messageId: String,
    ) {
        postForNoContent("untrashMessage", "$baseUrl/messages/$messageId/untrash", accessToken, null)
    }

    private suspend fun postForNoContent(
        operation: String,
        urlString: String,
        accessToken: String,
        jsonBody: String?,
    ) {
        val response =
            executeRequest(operation) {
                httpClient.post(urlString) {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    if (jsonBody != null) {
                        contentType(ContentType.Application.Json)
                        setBody(jsonBody)
                    }
                }
            }
        ensureSuccess(operation, response)
    }

    private suspend fun executeRequest(
        operation: String,
        block: suspend () -> HttpResponse,
    ): HttpResponse =
        try {
            block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            throw GmailTransientException("Gmail API call '$operation' could not reach Google: ${exception.message}", exception)
        }

    private suspend fun ensureSuccess(
        operation: String,
        response: HttpResponse,
    ) {
        if (response.status.isSuccess()) return
        throw apiErrorFor(operation, response)
    }

    private suspend fun apiErrorFor(
        operation: String,
        response: HttpResponse,
    ): RuntimeException {
        val status = response.status
        val detail =
            try {
                val errorBody = response.bodyAsText()
                val parsed =
                    runCatching {
                        GMAIL_JSON.decodeFromString(GmailErrorResponseDto.serializer(), errorBody)
                    }.getOrNull()
                parsed?.error?.message?.take(300) ?: errorBody.take(300).ifBlank { null }
            } catch (exception: Exception) {
                null
            }
        val suffix = detail?.let { ": $it" }.orEmpty()
        return when (status.value) {
            401 -> GmailUnauthorizedException("Gmail API rejected the access token during $operation (HTTP 401)$suffix")
            404 -> GmailNotFoundException("Gmail resource not found during $operation (HTTP 404)$suffix")
            429 -> GmailTransientException("Gmail API rate limit reached during $operation (HTTP 429)$suffix")
            in 500..599 -> GmailTransientException("Gmail API transient failure during $operation (HTTP ${status.value})$suffix")
            else -> GmailApiException("Gmail API request failed during $operation (HTTP ${status.value})$suffix")
        }
    }

    private fun <T> decodeJson(
        operation: String,
        body: String,
        deserializer: DeserializationStrategy<T>,
    ): T {
        if (body.isBlank()) {
            throw GmailApiException("Gmail API '$operation' returned an empty response body")
        }
        return try {
            GMAIL_JSON.decodeFromString(deserializer, body)
        } catch (exception: Exception) {
            throw GmailApiException("Gmail API '$operation' returned an unparseable response: ${exception.message}", exception)
        }
    }

    /** Reads at most [maxBytes] + 1 bytes from the channel so oversized bodies are rejected before decoding. */
    private suspend fun readCapped(
        channel: ByteReadChannel,
        maxBytes: Int,
    ): ByteArray {
        val collected = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val remaining = maxBytes + 1 - collected.size()
            if (remaining <= 0) break
            val read = channel.readAvailable(chunk, 0, minOf(chunk.size, remaining))
            if (read == -1) break
            collected.write(chunk, 0, read)
        }
        if (collected.size() > maxBytes) {
            throw GmailAttachmentTooLargeException(
                "Attachment response is larger than the $maxBytes byte cap; refusing to decode it",
            )
        }
        return collected.toByteArray()
    }
}

private fun createGmailApiClient(): HttpClient =
    HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            socketTimeoutMillis = REQUEST_TIMEOUT_MS
        }
    }
