package luna.mcp.server

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import luna.mcp.data.McpWebhookRecord
import luna.mcp.data.McpWebhookRepository
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
data class BroadcastResult(
    val status: String,
    @SerialName("delivered_channels")
    val deliveredChannels: Int,
) {
    fun toJsonString(): String = Json.encodeToString(serializer(), this)
}

@Serializable
data class DiscordWebhookPayload(
    val content: String,
    val username: String,
    @SerialName("avatar_url")
    val avatarUrl: String,
)

class DiscordWebhookBroadcaster(
    val repository: McpWebhookRepository,
    httpClient: HttpClient? = null,
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
) : Closeable {
    private val logger = LoggerFactory.getLogger(DiscordWebhookBroadcaster::class.java)

    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be at least 1, got $maxConcurrency" }
    }

    private val ownsHttpClient: Boolean = httpClient == null
    private val httpClient: HttpClient = httpClient ?: createDefaultHttpClient()
    private val closed = AtomicBoolean(false)

    /** True once the HttpClient this broadcaster created has been released. */
    val isClosed: Boolean
        get() = !httpClient.isActive

    /** Releases the owned HttpClient only; an injected client stays the caller's responsibility. */
    override fun close() {
        if (ownsHttpClient && closed.compareAndSet(false, true)) {
            httpClient.close()
        }
    }

    suspend fun broadcast(message: String): BroadcastResult {
        val webhooks = repository.getAllWebhooks()
        return broadcastToWebhooks(webhooks, message)
    }

    suspend fun broadcastToWebhooks(
        webhooks: List<McpWebhookRecord>,
        message: String,
    ): BroadcastResult {
        if (webhooks.isEmpty()) {
            logger.warn("Discord webhook broadcast requested, but no active webhooks were registered in database")
            return BroadcastResult(status = "no_channels_registered", deliveredChannels = 0)
        }

        val chunks = DiscordMessageChunker.chunk(message)
        val semaphore = Semaphore(maxConcurrency)
        val delivered =
            coroutineScope {
                webhooks
                    .map { webhook ->
                        async {
                            semaphore.withPermit {
                                dispatchToWebhook(webhook, chunks)
                            }
                        }
                    }.awaitAll()
                    .count { it }
            }

        logger.info("Discord webhook broadcast delivered to {}/{} channels", delivered, webhooks.size)
        return BroadcastResult(status = "success", deliveredChannels = delivered)
    }

    private suspend fun dispatchToWebhook(
        webhook: McpWebhookRecord,
        chunks: List<String>,
    ): Boolean =
        try {
            for (chunk in chunks) {
                val response =
                    httpClient.post(webhook.webhookUrl) {
                        contentType(ContentType.Application.Json)
                        setBody(
                            DiscordWebhookPayload(
                                content = chunk,
                                username = GEMINI_USERNAME,
                                avatarUrl = GEMINI_AVATAR_URL,
                            ),
                        )
                    }
                if (!response.status.isSuccess()) {
                    error("Webhook dispatch returned HTTP ${response.status}")
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Failed to dispatch message to webhook URL for channel {}: {}",
                webhook.channelId,
                e.message,
                e,
            )
            false
        }

    companion object {
        const val DEFAULT_MAX_CONCURRENCY = 5
        const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        const val DEFAULT_SOCKET_TIMEOUT_MS = 15_000L
        const val GEMINI_USERNAME = "Gemini"
        const val GEMINI_AVATAR_URL =
            "https://www.gstatic.com/lamda/images/gemini_sparkle_v002_d4735304ff6292a690345.svg"

        fun createDefaultHttpClient(
            requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
            connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
            socketTimeoutMs: Long = DEFAULT_SOCKET_TIMEOUT_MS,
        ): HttpClient =
            HttpClient(CIO) {
                configureWebhookHttpClient(
                    requestTimeoutMs = requestTimeoutMs,
                    connectTimeoutMs = connectTimeoutMs,
                    socketTimeoutMs = socketTimeoutMs,
                )
            }

        internal fun createHttpClient(
            engine: HttpClientEngine,
            requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
            connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
            socketTimeoutMs: Long = DEFAULT_SOCKET_TIMEOUT_MS,
        ): HttpClient =
            HttpClient(engine) {
                configureWebhookHttpClient(
                    requestTimeoutMs = requestTimeoutMs,
                    connectTimeoutMs = connectTimeoutMs,
                    socketTimeoutMs = socketTimeoutMs,
                )
            }

        private fun HttpClientConfig<*>.configureWebhookHttpClient(
            requestTimeoutMs: Long,
            connectTimeoutMs: Long,
            socketTimeoutMs: Long,
        ) {
            require(requestTimeoutMs > 0) { "requestTimeoutMs must be positive, got $requestTimeoutMs" }
            require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive, got $connectTimeoutMs" }
            require(socketTimeoutMs > 0) { "socketTimeoutMs must be positive, got $socketTimeoutMs" }

            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        encodeDefaults = true
                    },
                )
            }
            install(HttpTimeout) {
                requestTimeoutMillis = requestTimeoutMs
                connectTimeoutMillis = connectTimeoutMs
                socketTimeoutMillis = socketTimeoutMs
            }
        }
    }
}
