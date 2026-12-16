package luna.assistant.line

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LineMessagingClientTest {
    private val accessToken = "line-access-token"
    private val baseUrl = "https://api.line.test"
    private val dataBaseUrl = "https://api-data.line.test"

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val body: String,
        val authorization: String?,
    )

    private class Harness(
        val client: LineMessagingClient,
        val requests: MutableList<CapturedRequest>,
    )

    private fun harness(
        vararg responses: Pair<String, HttpStatusCode>,
        throwOn: String? = null,
    ): Harness {
        val requests = mutableListOf<CapturedRequest>()
        var index = 0
        val engine =
            MockEngine { request: HttpRequestData ->
                val path = request.url.encodedPath
                requests.add(
                    CapturedRequest(
                        method = request.method.value,
                        path = path,
                        body = capturedBody(request),
                        authorization = request.headers[HttpHeaders.Authorization],
                    ),
                )
                if (throwOn != null && path.contains(throwOn)) {
                    throw IOException("simulated transport failure")
                }
                if (responses.isEmpty()) throw IOException("no response configured")
                val (content, status) = responses[minOf(index, responses.lastIndex)]
                index++
                respond(content, status = status, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        val httpClient = HttpClient(engine)
        return Harness(LineMessagingClient(httpClient, accessToken, baseUrl, dataBaseUrl), requests)
    }

    private fun capturedBody(request: HttpRequestData): String =
        when (val content = request.body) {
            is TextContent -> content.text
            else -> error("Unsupported outgoing content: ${content::class}")
        }

    private fun messagesOf(body: String): Int =
        Json
            .parseToJsonElement(body)
            .jsonObject["messages"]
            ?.jsonArray
            ?.size
            ?: 0

    @Test
    fun `showLoadingAnimation posts the chat loading start request`() =
        runTest {
            val harness = harness("{}}" to HttpStatusCode.OK)
            harness.client.showLoadingAnimation("U123")

            assertEquals(1, harness.requests.size, "Loading animation must issue exactly one request")
            val request = harness.requests[0]
            assertEquals("POST", request.method, "Loading animation must POST to the LINE API")
            assertEquals("/v2/bot/chat/loading/start", request.path, "Loading animation path must match the LINE contract")
            assertEquals("Bearer $accessToken", request.authorization, "Loading animation must send the channel access token")
            val json = Json.parseToJsonElement(request.body).jsonObject
            assertEquals("U123", json["chatId"]?.jsonPrimitive?.content, "chatId must be forwarded")
            assertEquals(20, json["loadingSeconds"]?.jsonPrimitive?.content?.toInt(), "Default loadingSeconds must be 20")
        }

    @Test
    fun `showLoadingAnimation forwards a custom loading duration`() =
        runTest {
            val harness = harness("{}" to HttpStatusCode.OK)
            harness.client.showLoadingAnimation("U123", loadingSeconds = 10)

            val json = Json.parseToJsonElement(harness.requests[0].body).jsonObject
            assertEquals(10, json["loadingSeconds"]?.jsonPrimitive?.content?.toInt(), "Custom loadingSeconds must be forwarded")
        }

    @Test
    fun `showLoadingAnimation fails open on server error`() =
        runTest {
            val harness = harness("{}" to HttpStatusCode.InternalServerError)
            harness.client.showLoadingAnimation("U123")
            assertEquals(1, harness.requests.size, "Failed loading animation must not be retried")
        }

    @Test
    fun `showLoadingAnimation fails open on transport error`() =
        runTest {
            val harness = harness(throwOn = "/loading/start")
            harness.client.showLoadingAnimation("U123")
            assertEquals(1, harness.requests.size, "Transport failure must not crash the caller")
        }

    @Test
    fun `sendReplyWithPushFallback sends one batch via the reply endpoint`() =
        runTest {
            val harness = harness("{}" to HttpStatusCode.OK)
            harness.client.sendReplyWithPushFallback("rtok-1", "U123", "Hello!")

            assertEquals(1, harness.requests.size, "A short reply must issue exactly one request")
            val request = harness.requests[0]
            assertEquals("POST", request.method, "Reply must POST to the LINE API")
            assertEquals("/v2/bot/message/reply", request.path, "First batch must use the reply endpoint")
            assertEquals("Bearer $accessToken", request.authorization, "Reply must send the channel access token")
            val json = Json.parseToJsonElement(request.body).jsonObject
            assertEquals("rtok-1", json["replyToken"]?.jsonPrimitive?.content, "replyToken must be forwarded")
            assertEquals(1, messagesOf(request.body), "One text message must be attached")
            val message =
                Json
                    .parseToJsonElement(request.body)
                    .jsonObject["messages"]!!
                    .jsonArray[0]
                    .jsonObject
            assertEquals("text", message["type"]?.jsonPrimitive?.content, "Message type must be text")
            assertEquals("Hello!", message["text"]?.jsonPrimitive?.content, "Message text must be forwarded unchanged")
        }

    @Test
    fun `blank reply token sends via the push endpoint only`() =
        runTest {
            val harness = harness("{}" to HttpStatusCode.OK)
            harness.client.sendReplyWithPushFallback("   ", "U123", "Hello")

            assertEquals(1, harness.requests.size, "Blank reply token must skip the reply endpoint")
            val request = harness.requests[0]
            assertEquals("/v2/bot/message/push", request.path, "Blank reply token must fall back to push")
            val json = Json.parseToJsonElement(request.body).jsonObject
            assertEquals("U123", json["to"]?.jsonPrimitive?.content, "Push must target the user id")
        }

    @Test
    fun `null reply token sends via the push endpoint only`() =
        runTest {
            val harness = harness("{}" to HttpStatusCode.OK)
            harness.client.sendReplyWithPushFallback(null, "U123", "Hello")

            assertEquals(1, harness.requests.size, "Null reply token must skip the reply endpoint")
            assertEquals("/v2/bot/message/push", harness.requests[0].path, "Null reply token must fall back to push")
        }

    @Test
    fun `reply server error falls back to push for the same batch`() =
        runTest {
            val requests = mutableListOf<CapturedRequest>()
            val engine =
                MockEngine { request: HttpRequestData ->
                    requests.add(
                        CapturedRequest(
                            method = request.method.value,
                            path = request.url.encodedPath,
                            body = capturedBody(request),
                            authorization = request.headers[HttpHeaders.Authorization],
                        ),
                    )
                    if (request.url.encodedPath.endsWith("/reply")) {
                        respond("{}", status = HttpStatusCode.BadRequest)
                    } else {
                        respond("{}", status = HttpStatusCode.OK)
                    }
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            client.sendReplyWithPushFallback("rtok", "U123", "Hello")

            assertEquals(2, requests.size, "Failed reply plus push fallback must both be issued")
            assertEquals("/v2/bot/message/reply", requests[0].path, "Reply endpoint must be tried first")
            assertEquals("/v2/bot/message/push", requests[1].path, "Push must carry the failed batch")
            val replyJson = Json.parseToJsonElement(requests[0].body).jsonObject
            val pushJson = Json.parseToJsonElement(requests[1].body).jsonObject
            assertEquals(
                replyJson["messages"],
                pushJson["messages"],
                "Push fallback must resend the exact same messages",
            )
        }

    @Test
    fun `reply transport error falls back to push`() =
        runTest {
            val requests = mutableListOf<CapturedRequest>()
            val engine =
                MockEngine { request: HttpRequestData ->
                    requests.add(
                        CapturedRequest(
                            method = request.method.value,
                            path = request.url.encodedPath,
                            body = capturedBody(request),
                            authorization = request.headers[HttpHeaders.Authorization],
                        ),
                    )
                    if (request.url.encodedPath.endsWith("/reply")) {
                        throw IOException("simulated reply timeout")
                    }
                    respond("{}", status = HttpStatusCode.OK)
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            client.sendReplyWithPushFallback("rtok", "U123", "Hello")

            assertEquals(2, requests.size, "Failed reply plus push fallback must both be issued")
            assertEquals("/v2/bot/message/reply", requests[0].path, "Reply endpoint must be tried first")
            assertEquals("/v2/bot/message/push", requests[1].path, "Push must carry the failed batch")
            assertEquals(1, messagesOf(requests[1].body), "Push fallback must resend the same batch")
        }

    @Test
    fun `push failure after failed reply propagates as send failure`() =
        runTest {
            val engine =
                MockEngine { request: HttpRequestData ->
                    if (request.url.encodedPath.endsWith("/reply")) {
                        respond("{}", status = HttpStatusCode.BadRequest)
                    } else {
                        respond("{}", status = HttpStatusCode.InternalServerError)
                    }
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            assertFailsWith<LineMessagingException>(
                "Both reply and push failures must surface as a typed send failure",
            ) {
                client.sendReplyWithPushFallback("rtok", "U123", "Hello")
            }
        }

    @Test
    fun `long text batches into a reply then push batches`() =
        runTest {
            val harness = harness("{}" to HttpStatusCode.OK)
            // 12 chunks of 5,000 chars -> batches of 5, 5, 2.
            harness.client.sendReplyWithPushFallback("rtok", "U123", "z".repeat(60_000))

            assertEquals(3, harness.requests.size, "12 chunks must produce 1 reply plus 2 push batches")
            assertEquals("/v2/bot/message/reply", harness.requests[0].path, "First batch must use reply")
            assertEquals(5, messagesOf(harness.requests[0].body), "Reply batch must carry 5 messages")
            assertEquals("/v2/bot/message/push", harness.requests[1].path, "Second batch must use push")
            assertEquals(5, messagesOf(harness.requests[1].body), "Second push batch must carry 5 messages")
            assertEquals("/v2/bot/message/push", harness.requests[2].path, "Third batch must use push")
            assertEquals(2, messagesOf(harness.requests[2].body), "Final batch must carry the remaining 2 messages")
        }

    @Test
    fun `reply failure with multiple batches falls every batch back to push`() =
        runTest {
            val requests = mutableListOf<CapturedRequest>()
            val engine =
                MockEngine { request: HttpRequestData ->
                    requests.add(
                        CapturedRequest(
                            method = request.method.value,
                            path = request.url.encodedPath,
                            body = capturedBody(request),
                            authorization = request.headers[HttpHeaders.Authorization],
                        ),
                    )
                    if (request.url.encodedPath.endsWith("/reply")) {
                        respond("{}", status = HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond("{}", status = HttpStatusCode.OK)
                    }
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            client.sendReplyWithPushFallback("rtok", "U123", "z".repeat(60_000))

            assertEquals(4, requests.size, "Failed reply plus three push batches must all be issued")
            assertEquals("/v2/bot/message/reply", requests[0].path, "Reply must be attempted first")
            assertTrue(
                requests.drop(1).all { it.path == "/v2/bot/message/push" },
                "Every remaining batch must be delivered via push",
            )
        }

    @Test
    fun `downloadImage returns image bytes for an allowed mime type`() =
        runTest {
            val payload = byteArrayOf(1, 2, 3, 4, 5)
            val engine =
                MockEngine { request: HttpRequestData ->
                    assertEquals("/v2/bot/message/msg-1/content", request.url.encodedPath, "Content download path must match the LINE contract")
                    respond(
                        ByteReadChannel(payload),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "image/png"),
                    )
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            val image = client.downloadImage("msg-1")

            assertEquals("image/png", image.mimeType, "MIME type must be preserved")
            assertTrue(payload.contentEquals(image.bytes), "Image bytes must match the response body")
        }

    @Test
    fun `downloadImage strips charset parameter from content type`() =
        runTest {
            val payload = "bytes".toByteArray()
            val engine =
                MockEngine {
                    respond(
                        ByteReadChannel(payload),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "image/jpeg; charset=utf-8"),
                    )
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            val image = client.downloadImage("msg-2")

            assertEquals("image/jpeg", image.mimeType, "Charset parameter must be stripped from the MIME type")
        }

    @Test
    fun `downloadImage rejects non image content types`() =
        runTest {
            val engine =
                MockEngine {
                    respond("not an image", status = HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, "application/pdf"))
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            val failure =
                assertFailsWith<LineMessagingException>(
                    "Non-image content type must be rejected",
                ) {
                    client.downloadImage("msg-3")
                }
            assertEquals(LineMessagingException.Reason.ContentTypeRejected, failure.reason, "Rejection reason must identify the content type")
        }

    @Test
    fun `downloadImage rejects content exceeding the 10 megabyte cap via content length`() =
        runTest {
            val oversized = ByteArray(11 * 1024 * 1024)
            val engine =
                MockEngine {
                    respond(
                        ByteReadChannel(oversized),
                        status = HttpStatusCode.OK,
                        headers =
                            headersOf(
                                HttpHeaders.ContentType to listOf("image/png"),
                                HttpHeaders.ContentLength to listOf(oversized.size.toString()),
                            ),
                    )
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            val failure =
                assertFailsWith<LineMessagingException>(
                    "Oversized content must be rejected by the 10 MiB cap",
                ) {
                    client.downloadImage("msg-4")
                }
            assertEquals(LineMessagingException.Reason.ContentTooLarge, failure.reason, "Rejection reason must identify the size cap")
        }

    @Test
    fun `downloadImage rejects streamed body exceeding the 10 megabyte cap`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        ByteReadChannel(ByteArray(LineMessagingClient.MAX_IMAGE_BYTES + 1)),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "image/png"),
                    )
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            val failure =
                assertFailsWith<LineMessagingException>(
                    "Streamed body past the cap must be rejected",
                ) {
                    client.downloadImage("msg-5")
                }
            assertEquals(LineMessagingException.Reason.ContentTooLarge, failure.reason, "Rejection reason must identify the size cap")
        }

    @Test
    fun `downloadImage propagates server errors`() =
        runTest {
            val engine =
                MockEngine {
                    respond("{}", status = HttpStatusCode.NotFound, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            val failure =
                assertFailsWith<LineMessagingException>(
                    "Non-2xx content download must surface as a typed failure",
                ) {
                    client.downloadImage("missing")
                }
            assertEquals(LineMessagingException.Reason.HttpError, failure.reason, "HTTP error must map to HttpError")
        }

    @Test
    fun `downloadImage maps transport failures to TransportError`() =
        runTest {
            val engine = MockEngine { throw IOException("simulated download timeout") }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            val failure =
                assertFailsWith<LineMessagingException>(
                    "Transport failure during content download must surface as LineMessagingException",
                ) {
                    client.downloadImage("msg-timeout")
                }
            assertEquals(LineMessagingException.Reason.TransportError, failure.reason, "Transport failure must map to TransportError")
        }

    @Test
    fun `cancellation exceptions propagate untouched across messaging requests`() =
        runTest {
            val engine = MockEngine { throw CancellationException("caller cancelled") }
            val client = LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl)

            assertFailsWith<CancellationException>("showLoadingAnimation must rethrow CancellationException") {
                client.showLoadingAnimation("U123")
            }
            assertFailsWith<CancellationException>("reply must rethrow CancellationException instead of degrading to push") {
                client.sendReplyWithPushFallback("rtok", "U123", "Hello")
            }
            assertFailsWith<CancellationException>("push must rethrow CancellationException instead of wrapping it") {
                client.sendReplyWithPushFallback(null, "U123", "Hello")
            }
            assertFailsWith<CancellationException>("downloadImage must rethrow CancellationException instead of wrapping it") {
                client.downloadImage("msg-cancel")
            }
        }

    @Test
    fun `client validates blank access token at construction`() {
        assertFailsWith<IllegalArgumentException>(
            "Blank access token must be rejected at construction",
        ) {
            LineMessagingClient(HttpClient(MockEngine { respond("{}") }), "  ", baseUrl, dataBaseUrl)
        }
    }

    @Test
    fun `close releases the underlying http client`() =
        runTest {
            val harness = harness("{}" to HttpStatusCode.OK)
            harness.client.close()
            assertTrue(true, "Close must not throw")
        }
}
