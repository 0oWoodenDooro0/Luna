package luna.mcp.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.pluginOrNull
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import luna.mcp.data.McpWebhookRecord
import luna.mcp.data.McpWebhookRepository
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DiscordWebhookBroadcasterTest {
    private lateinit var sqlite: SqliteRuntime
    private lateinit var repository: McpWebhookRepository

    @BeforeTest
    fun setUp() {
        val dbName = "test_broadcaster_${UUID.randomUUID()}"
        val database = Database.connect("jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1;", driver = "org.h2.Driver")
        sqlite = SqliteRuntime.fromDatabase(database)
        repository = McpWebhookRepository(sqlite)
    }

    private suspend fun addWebhook(
        id: String,
        channelId: String,
        url: String,
    ) {
        repository.addWebhook(
            McpWebhookRecord(
                id = id,
                clientId = "test-client",
                tag = "tag-$id",
                guildId = "guild-$id",
                channelId = channelId,
                webhookUrl = url,
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    @Test
    fun `returns no channels registered when table is empty`() =
        runTest {
            val client =
                HttpClient(MockEngine { respond("OK", HttpStatusCode.OK) }) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client)

            val result = broadcaster.broadcast("Hello World")
            assertEquals("no_channels_registered", result.status)
            assertEquals(0, result.deliveredChannels)
            assertEquals("""{"status":"no_channels_registered","delivered_channels":0}""", result.toJsonString())
        }

    @Test
    fun `broadcasts payload with Gemini username and avatar to active webhook`() =
        runTest {
            addWebhook("wh-1", "chan-1", "https://discord.com/api/webhooks/111/token1")

            val capturedRequests = mutableListOf<String>()
            val capturedContentTypes = mutableListOf<String?>()

            val mockEngine =
                MockEngine { request ->
                    val bytes =
                        (request.body as? io.ktor.http.content.OutgoingContent.ByteArrayContent)?.bytes()
                            ?: ByteArray(0)
                    val content = bytes.decodeToString()
                    val contentType =
                        request.body.contentType?.toString()
                            ?: request.headers[HttpHeaders.ContentType]
                    capturedContentTypes.add(contentType)
                    capturedRequests.add(content)
                    respond("{}", HttpStatusCode.NoContent, headersOf(HttpHeaders.ContentType, "application/json"))
                }

            val client =
                HttpClient(mockEngine) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client)

            val result = broadcaster.broadcast("Test message content")
            assertEquals("success", result.status)
            assertEquals(1, result.deliveredChannels)
            assertEquals("""{"status":"success","delivered_channels":1}""", result.toJsonString())

            assertEquals(1, capturedRequests.size)
            val payload = Json.parseToJsonElement(capturedRequests[0]).jsonObject
            assertEquals("Test message content", payload["content"]?.jsonPrimitive?.content)
            assertEquals("Gemini", payload["username"]?.jsonPrimitive?.content)
            assertEquals("https://www.gstatic.com/lamda/images/gemini_sparkle_v002_d4735304ff6292a690345.svg", payload["avatar_url"]?.jsonPrimitive?.content)
            assertTrue(capturedContentTypes[0]?.contains("application/json") == true)
        }

    @Test
    fun `broadcasts to multiple webhooks and counts delivered channels`() =
        runTest {
            addWebhook("wh-1", "chan-1", "https://discord.com/api/webhooks/111/token1")
            addWebhook("wh-2", "chan-2", "https://discord.com/api/webhooks/222/token2")

            val dispatchedUrls = CopyOnWriteArrayList<String>()
            val mockEngine =
                MockEngine { request ->
                    dispatchedUrls.add(request.url.toString())
                    respond("{}", HttpStatusCode.NoContent)
                }
            val client =
                HttpClient(mockEngine) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client)

            val result = broadcaster.broadcast("Hello to all channels")
            assertEquals("success", result.status)
            assertEquals(2, result.deliveredChannels)
            assertEquals(2, dispatchedUrls.size)
            assertTrue(dispatchedUrls.contains("https://discord.com/api/webhooks/111/token1"))
            assertTrue(dispatchedUrls.contains("https://discord.com/api/webhooks/222/token2"))
        }

    @Test
    fun `broadcasts partitioned chunks sequentially when message exceeds 2000 characters`() =
        runTest {
            addWebhook("wh-1", "chan-1", "https://discord.com/api/webhooks/111/token1")

            val chunk1 = "x".repeat(1500)
            val chunk2 = "y".repeat(1000)
            val largeMessage = "$chunk1\n$chunk2"

            val dispatchedContents = mutableListOf<String>()
            val mockEngine =
                MockEngine { request ->
                    val bytes =
                        (request.body as? io.ktor.http.content.OutgoingContent.ByteArrayContent)?.bytes()
                            ?: ByteArray(0)
                    val jsonPayload = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                    dispatchedContents.add(jsonPayload["content"]?.jsonPrimitive?.content.orEmpty())
                    respond("{}", HttpStatusCode.NoContent)
                }
            val client =
                HttpClient(mockEngine) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client)

            val result = broadcaster.broadcast(largeMessage)
            assertEquals("success", result.status)
            assertEquals(1, result.deliveredChannels)
            assertEquals(2, dispatchedContents.size)
            assertEquals(chunk1, dispatchedContents[0])
            assertEquals(chunk2, dispatchedContents[1])
        }

    @Test
    fun `handles partial failure when one webhook returns 500 server error`() =
        runTest {
            addWebhook("wh-1", "chan-1", "https://discord.com/api/webhooks/111/good")
            addWebhook("wh-2", "chan-2", "https://discord.com/api/webhooks/222/bad")

            val mockEngine =
                MockEngine { request ->
                    if (request.url.toString().contains("bad")) {
                        respond("Internal Server Error", HttpStatusCode.InternalServerError)
                    } else {
                        respond("{}", HttpStatusCode.NoContent)
                    }
                }
            val client =
                HttpClient(mockEngine) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client)

            val result = broadcaster.broadcast("Test resilience")
            assertEquals("success", result.status)
            assertEquals(1, result.deliveredChannels)
        }

    @Test
    fun `default broadcaster closes its owned HttpClient and repeated close is idempotent`() {
        val broadcaster = DiscordWebhookBroadcaster(repository)
        assertFalse(broadcaster.isClosed, "A freshly constructed broadcaster must start with an active HttpClient")

        broadcaster.close()
        assertTrue(broadcaster.isClosed, "close() must close the HttpClient the broadcaster created")

        broadcaster.close()
        assertTrue(broadcaster.isClosed, "repeated close() must stay idempotent instead of throwing")
    }

    @Test
    fun `broadcaster with an injected HttpClient leaves the caller-owned client open`() {
        val injected =
            HttpClient(MockEngine { respond("OK", HttpStatusCode.OK) }) {
                install(ContentNegotiation) { json() }
            }
        val broadcaster = DiscordWebhookBroadcaster(repository, injected)

        broadcaster.close()
        broadcaster.close()

        assertTrue(injected.isActive, "close() must not close a caller-injected HttpClient")
        injected.close()
    }

    @Test
    fun `broadcasts across multiple webhooks in parallel up to maxConcurrency bound`() =
        runTest {
            repeat(5) { idx ->
                addWebhook("wh-$idx", "chan-$idx", "https://discord.com/api/webhooks/$idx/token")
            }

            val inFlight = AtomicInteger(0)
            val maxObservedInFlight = AtomicInteger(0)
            val twoConcurrentReached = CompletableDeferred<Unit>()
            val releaseInitialBatch = CompletableDeferred<Unit>()

            val mockEngine =
                MockEngine { _ ->
                    val current = inFlight.incrementAndGet()
                    maxObservedInFlight.accumulateAndGet(current, Math::max)
                    if (current == 2) {
                        twoConcurrentReached.complete(Unit)
                    }
                    try {
                        releaseInitialBatch.await()
                        respond("{}", HttpStatusCode.NoContent)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            val client =
                HttpClient(mockEngine) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client, maxConcurrency = 2)

            val broadcastJob = async { broadcaster.broadcast("Parallel broadcast") }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    twoConcurrentReached.await()
                }
                // Let any extra permits try to enter if concurrency were unbounded.
                delay(50)
            }
            assertEquals(2, maxObservedInFlight.get(), "in-flight dispatches must never exceed maxConcurrency")

            releaseInitialBatch.complete(Unit)
            val result = broadcastJob.await()
            assertEquals("success", result.status)
            assertEquals(5, result.deliveredChannels)
            assertEquals(2, maxObservedInFlight.get(), "peak concurrency must match maxConcurrency cap")
            client.close()
        }

    @Test
    fun `preserves per-channel sequential chunk ordering during parallel multi-channel fan-out`() =
        runTest {
            addWebhook("wh-1", "chan-1", "https://discord.com/api/webhooks/1/token")
            addWebhook("wh-2", "chan-2", "https://discord.com/api/webhooks/2/token")
            addWebhook("wh-3", "chan-3", "https://discord.com/api/webhooks/3/token")

            val chunk1 = "a".repeat(1500)
            val chunk2 = "b".repeat(1500)
            val chunk3 = "c".repeat(1000)
            val largeMessage = "$chunk1\n$chunk2\n$chunk3"

            val perUrlInFlight = ConcurrentHashMap<String, AtomicInteger>()
            val perUrlMaxInFlight = ConcurrentHashMap<String, AtomicInteger>()
            val perUrlChunks = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()

            val mockEngine =
                MockEngine { request ->
                    val url = request.url.toString()
                    val active = perUrlInFlight.computeIfAbsent(url) { AtomicInteger(0) }.incrementAndGet()
                    perUrlMaxInFlight.computeIfAbsent(url) { AtomicInteger(0) }.accumulateAndGet(active, Math::max)
                    try {
                        val bytes =
                            (request.body as? io.ktor.http.content.OutgoingContent.ByteArrayContent)?.bytes()
                                ?: ByteArray(0)
                        val content =
                            Json
                                .parseToJsonElement(bytes.decodeToString())
                                .jsonObject["content"]
                                ?.jsonPrimitive
                                ?.content
                                .orEmpty()
                        // Vary delay per webhook so channels interleave while chunks stay ordered per channel.
                        delay(if (url.endsWith("/1/token")) 30 else 5)
                        perUrlChunks.computeIfAbsent(url) { CopyOnWriteArrayList() }.add(content)
                        respond("{}", HttpStatusCode.NoContent)
                    } finally {
                        perUrlInFlight.getValue(url).decrementAndGet()
                    }
                }
            val client =
                HttpClient(mockEngine) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client, maxConcurrency = 3)

            val result = broadcaster.broadcast(largeMessage)
            assertEquals("success", result.status)
            assertEquals(3, result.deliveredChannels)
            for (idx in 1..3) {
                val url = "https://discord.com/api/webhooks/$idx/token"
                assertEquals(
                    listOf(chunk1, chunk2, chunk3),
                    perUrlChunks[url]?.toList(),
                    "chunks for $url must arrive in exact order",
                )
                assertEquals(
                    1,
                    perUrlMaxInFlight[url]?.get(),
                    "chunks for the same channel $url must never overlap concurrently",
                )
            }
            client.close()
        }

    @Test
    fun `rejects non-positive maxConcurrency`() {
        assertFailsWith<IllegalArgumentException> {
            DiscordWebhookBroadcaster(repository, maxConcurrency = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            DiscordWebhookBroadcaster(repository, maxConcurrency = -2)
        }
    }

    @Test
    fun `rejects non-positive HttpTimeout values in createHttpClient`() {
        val engine = MockEngine { respond("{}", HttpStatusCode.NoContent) }
        assertFailsWith<IllegalArgumentException> {
            DiscordWebhookBroadcaster.createHttpClient(engine, requestTimeoutMs = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            DiscordWebhookBroadcaster.createHttpClient(engine, connectTimeoutMs = -1L)
        }
        assertFailsWith<IllegalArgumentException> {
            DiscordWebhookBroadcaster.createHttpClient(engine, socketTimeoutMs = 0L)
        }
    }

    @Test
    fun `rethrows CancellationException instead of swallowing caller cancellation`() =
        runTest {
            addWebhook("wh-1", "chan-1", "https://discord.com/api/webhooks/1/token")
            val started = CompletableDeferred<Unit>()
            val mockEngine =
                MockEngine { _ ->
                    started.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    respond("{}", HttpStatusCode.NoContent)
                }
            val client =
                HttpClient(mockEngine) {
                    install(ContentNegotiation) { json() }
                }
            val broadcaster = DiscordWebhookBroadcaster(repository, client)

            val job = async { broadcaster.broadcast("Cancel me") }
            started.await()
            job.cancel(CancellationException("caller cancelled"))
            assertFailsWith<CancellationException> {
                job.await()
            }
            client.close()
        }

    @Test
    fun `createDefaultHttpClient installs ContentNegotiation and explicit HttpTimeout defaults`() =
        runTest {
            val defaultClient = DiscordWebhookBroadcaster.createDefaultHttpClient()
            try {
                assertNotNull(
                    defaultClient.pluginOrNull(ContentNegotiation),
                    "default CIO client must install ContentNegotiation",
                )
                assertNotNull(
                    defaultClient.pluginOrNull(HttpTimeout),
                    "default CIO client must install HttpTimeout",
                )
            } finally {
                defaultClient.close()
            }

            addWebhook("wh-1", "chan-1", "https://discord.com/api/webhooks/1/token")
            var capturedTimeout: HttpTimeoutConfig? = null
            val mockEngine =
                MockEngine { request ->
                    capturedTimeout = request.getCapabilityOrNull(HttpTimeoutCapability)
                    respond("{}", HttpStatusCode.NoContent)
                }
            val testClient = DiscordWebhookBroadcaster.createHttpClient(mockEngine)
            try {
                val broadcaster = DiscordWebhookBroadcaster(repository, testClient)
                val result = broadcaster.broadcast("Timeout capability check")
                assertEquals(1, result.deliveredChannels)
                val timeout = assertNotNull(capturedTimeout, "HttpTimeout capability must be attached to webhook requests")
                assertEquals(DiscordWebhookBroadcaster.DEFAULT_REQUEST_TIMEOUT_MS, timeout.requestTimeoutMillis)
                assertEquals(DiscordWebhookBroadcaster.DEFAULT_CONNECT_TIMEOUT_MS, timeout.connectTimeoutMillis)
                assertEquals(DiscordWebhookBroadcaster.DEFAULT_SOCKET_TIMEOUT_MS, timeout.socketTimeoutMillis)
            } finally {
                testClient.close()
            }
        }

    @Test
    fun `stalled webhook endpoint times out via HttpTimeout without blocking healthy sibling channels`() =
        runBlocking {
            addWebhook("wh-slow", "chan-slow", "https://discord.com/api/webhooks/1/slow")
            addWebhook("wh-fast", "chan-fast", "https://discord.com/api/webhooks/2/fast")

            val mockEngine =
                MockEngine { request ->
                    if (request.url.toString().contains("slow")) {
                        delay(5_000)
                    }
                    respond("{}", HttpStatusCode.NoContent)
                }
            val testClient =
                DiscordWebhookBroadcaster.createHttpClient(
                    engine = mockEngine,
                    requestTimeoutMs = 100L,
                    connectTimeoutMs = 100L,
                    socketTimeoutMs = 100L,
                )
            try {
                val broadcaster = DiscordWebhookBroadcaster(repository, testClient, maxConcurrency = 2)
                val result =
                    withTimeout(3_000) {
                        broadcaster.broadcast("Timeout isolation test")
                    }
                assertEquals("success", result.status)
                assertEquals(1, result.deliveredChannels)
            } finally {
                testClient.close()
            }
        }
}
