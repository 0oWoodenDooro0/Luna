package luna.assistant.line

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LineMessagingClientFlexTest {
    private val accessToken = "line-access-token"
    private val baseUrl = "https://api.line.test"
    private val dataBaseUrl = "https://api-data.line.test"

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val body: String,
    )

    private class Harness(
        val client: LineMessagingClient,
        val requests: MutableList<CapturedRequest>,
    )

    private fun harness(
        replyStatus: HttpStatusCode = HttpStatusCode.OK,
        pushStatus: HttpStatusCode = HttpStatusCode.OK,
        failReplyTransport: Boolean = false,
    ): Harness {
        val requests = mutableListOf<CapturedRequest>()
        val engine =
            MockEngine { request: HttpRequestData ->
                requests.add(
                    CapturedRequest(
                        method = request.method.value,
                        path = request.url.encodedPath,
                        body = capturedBody(request),
                    ),
                )
                if (request.url.encodedPath.endsWith("/reply")) {
                    if (failReplyTransport) throw IOException("simulated reply failure")
                    respond("{}", status = replyStatus, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond("{}", status = pushStatus, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        return Harness(LineMessagingClient(HttpClient(engine), accessToken, baseUrl, dataBaseUrl), requests)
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

    private fun flexMessage(
        altText: String = "Luna 助理回覆",
        fallback: String = "plain fallback",
    ): LineOutboundMessage.Flex = LineOutboundMessage.Flex(altText, bubble(), fallback)

    private fun bubble(): JsonObject =
        Json
            .parseToJsonElement(
                """{"type":"bubble","size":"mega","body":{"type":"box","layout":"vertical","contents":[{"type":"text","text":"bubble"}]}}""",
            ).jsonObject

    @Test
    fun `flex messages batch five per request with the first batch replying`() =
        runTest {
            val harness = harness()

            harness.client.sendMessagesWithPushFallback("rtok", "U123", (1..7).map { flexMessage("alt $it", "fallback $it") })

            assertEquals(2, harness.requests.size, "Seven Flex messages must produce one reply plus one push batch")
            assertEquals("/v2/bot/message/reply", harness.requests[0].path, "First batch must use the reply endpoint")
            assertEquals(5, messagesOf(harness.requests[0].body), "Reply batch must carry five messages")
            assertEquals("/v2/bot/message/push", harness.requests[1].path, "Second batch must use push")
            assertEquals(2, messagesOf(harness.requests[1].body), "Final batch must carry the remaining two messages")
            val json = Json.parseToJsonElement(harness.requests[0].body).jsonObject
            assertEquals("rtok", json["replyToken"]?.jsonPrimitive?.content, "replyToken must be forwarded")
            val first = json["messages"]!!.jsonArray[0].jsonObject
            assertEquals("flex", first["type"]?.jsonPrimitive?.content, "Message type must be flex")
            assertEquals("alt 1", first["altText"]?.jsonPrimitive?.content, "altText must be forwarded")
            assertEquals(
                "bubble",
                first["contents"]
                    ?.jsonObject
                    ?.get("type")
                    ?.jsonPrimitive
                    ?.content,
                "contents must be forwarded",
            )
        }

    @Test
    fun `flex reply rejection degrades the batch to plain text push`() =
        runTest {
            val harness = harness(replyStatus = HttpStatusCode.BadRequest)

            harness.client.sendMessagesWithPushFallback("rtok", "U123", listOf(flexMessage("alt", "甲"), flexMessage("alt", "乙")))

            assertEquals(2, harness.requests.size, "Rejected Flex reply plus plain fallback must both be issued")
            assertEquals("/v2/bot/message/reply", harness.requests[0].path, "Reply endpoint must be tried first")
            assertEquals("/v2/bot/message/push", harness.requests[1].path, "Plain fallback must go through push")
            val pushJson = Json.parseToJsonElement(harness.requests[1].body).jsonObject
            assertEquals("U123", pushJson["to"]?.jsonPrimitive?.content, "Push must target the user id")
            val messages = pushJson["messages"]!!.jsonArray
            assertEquals(2, messages.size, "Plain fallback must carry one text message per degraded Flex message")
            assertEquals("text", messages[0].jsonObject["type"]?.jsonPrimitive?.content, "Fallback messages must be plain text")
            assertEquals("甲", messages[0].jsonObject["text"]?.jsonPrimitive?.content, "First fallback text must match")
            assertEquals("乙", messages[1].jsonObject["text"]?.jsonPrimitive?.content, "Second fallback text must match")
        }

    @Test
    fun `flex reply server error propagates without plain push`() =
        runTest {
            val harness = harness(replyStatus = HttpStatusCode.ServiceUnavailable)

            val failure =
                assertFailsWith<LineMessagingException>(
                    "Ambiguous Flex reply failure must surface as a typed send failure",
                ) {
                    harness.client.sendMessagesWithPushFallback("rtok", "U123", listOf(flexMessage()))
                }

            assertEquals(LineMessagingException.Reason.HttpError, failure.reason, "Server rejection must map to HttpError")
            assertEquals(1, harness.requests.size, "Ambiguous failures must not risk a duplicate plain push")
        }

    @Test
    fun `flex reply transport failure propagates without plain push`() =
        runTest {
            val harness = harness(failReplyTransport = true)

            val failure =
                assertFailsWith<LineMessagingException>(
                    "Transport failure on a Flex reply must surface as a typed send failure",
                ) {
                    harness.client.sendMessagesWithPushFallback("rtok", "U123", listOf(flexMessage()))
                }

            assertEquals(LineMessagingException.Reason.TransportError, failure.reason, "Transport failure must map to TransportError")
            assertEquals(1, harness.requests.size, "Transport failures must not risk a duplicate plain push")
        }

    @Test
    fun `mixed text and flex messages travel in one reply batch`() =
        runTest {
            val harness = harness()

            harness.client.sendMessagesWithPushFallback("rtok", "U123", listOf(LineOutboundMessage.Text("plain"), flexMessage("alt", "fb")))

            assertEquals(1, harness.requests.size, "A two-message batch must issue exactly one request")
            val messages = Json.parseToJsonElement(harness.requests[0].body).jsonObject["messages"]!!.jsonArray
            assertEquals(2, messages.size, "Both messages must travel together")
            assertEquals("text", messages[0].jsonObject["type"]?.jsonPrimitive?.content, "Text message must keep its type")
            assertEquals("flex", messages[1].jsonObject["type"]?.jsonPrimitive?.content, "Flex message must keep its type")
        }

    @Test
    fun `empty message list sends nothing`() =
        runTest {
            val harness = harness()

            harness.client.sendMessagesWithPushFallback("rtok", "U123", emptyList())

            assertEquals(0, harness.requests.size, "Empty message lists must not issue any request")
        }

    @Test
    fun `oversized flex fallback text is chunked in the plain push`() =
        runTest {
            val harness = harness(replyStatus = HttpStatusCode.BadRequest)
            val huge = LineOutboundMessage.Flex("alt", bubble(), "字".repeat(6_000))

            harness.client.sendMessagesWithPushFallback("rtok", "U123", listOf(huge))

            assertEquals(2, harness.requests.size, "Rejected Flex reply plus chunked fallback must both be issued")
            val messages = Json.parseToJsonElement(harness.requests[1].body).jsonObject["messages"]!!.jsonArray
            assertEquals(2, messages.size, "Oversized fallback text must split into LINE-length chunks")
            assertEquals(
                5_000,
                messages[0]
                    .jsonObject["text"]
                    ?.jsonPrimitive
                    ?.content
                    ?.length,
                "First chunk must hit the chunk limit",
            )
            assertEquals(
                1_000,
                messages[1]
                    .jsonObject["text"]
                    ?.jsonPrimitive
                    ?.content
                    ?.length,
                "Second chunk must carry the remainder",
            )
        }

    @Test
    fun `text only batches keep the existing push degradation behavior`() =
        runTest {
            val harness = harness(replyStatus = HttpStatusCode.BadRequest)

            harness.client.sendMessagesWithPushFallback("rtok", "U123", listOf(LineOutboundMessage.Text("hello"), LineOutboundMessage.Text("world")))

            assertEquals(2, harness.requests.size, "Rejected text reply plus push fallback must both be issued")
            assertEquals("/v2/bot/message/push", harness.requests[1].path, "Text fallback must go through push")
            val messages = Json.parseToJsonElement(harness.requests[1].body).jsonObject["messages"]!!.jsonArray
            assertEquals(2, messages.size, "Push must resend the same text batch")
            assertEquals("hello", messages[0].jsonObject["text"]?.jsonPrimitive?.content, "First text must match")
        }

    @Test
    fun `null reply token pushes flex batches directly`() =
        runTest {
            val harness = harness()

            harness.client.sendMessagesWithPushFallback(null, "U123", (1..6).map { flexMessage() })

            assertEquals(2, harness.requests.size, "Six Flex messages without a token must produce two push batches")
            assertTrue(harness.requests.all { it.path == "/v2/bot/message/push" }, "Without a reply token every batch must go through push")
            assertEquals(5, messagesOf(harness.requests[0].body), "First push batch must carry five messages")
            assertEquals(1, messagesOf(harness.requests[1].body), "Second push batch must carry the remaining message")
        }
}
