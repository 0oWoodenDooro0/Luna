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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
import luna.assistant.engine.AssistantTurnHandler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LineChannelAdapterTest {
    private data class RecordedRequest(
        val method: String,
        val path: String,
        val body: String,
    )

    private class FakeTurnEngine(
        private val reply: OutboundReply = OutboundReply("assistant reply"),
    ) : AssistantTurnHandler {
        val turns = mutableListOf<InboundTurn>()

        override suspend fun handleTurn(turn: InboundTurn): OutboundReply {
            turns.add(turn)
            return reply
        }
    }

    private class FlakyTurnEngine : AssistantTurnHandler {
        val turns = mutableListOf<InboundTurn>()

        override suspend fun handleTurn(turn: InboundTurn): OutboundReply {
            turns.add(turn)
            if (turns.size == 1) throw IllegalStateException("simulated engine failure")
            return OutboundReply("second ok")
        }
    }

    private class ApiStub(
        scheduler: TestCoroutineScheduler,
        imageContentType: String = "image/png",
        imageBody: ByteArray = byteArrayOf(1, 2, 3),
    ) {
        val requests = mutableListOf<RecordedRequest>()

        // ktor runs every engine call inside the engine's own coroutine context, which defaults to
        // Dispatchers.IO. Real dispatchers are invisible to runTest's virtual time, so a
        // fire-and-forget dispatch coroutine would suspend past every advanceUntilIdle() and only
        // resume after the test body finished. Pinning the engine to an unconfined test dispatcher
        // keeps the whole request on the test scheduler, making webhook processing deterministic.
        val client: LineMessagingClient =
            LineMessagingClient(
                HttpClient(
                    MockEngine { request: HttpRequestData ->
                        val path = request.url.encodedPath
                        val content = request.body
                        requests.add(
                            RecordedRequest(
                                method = request.method.value,
                                path = path,
                                body = if (content is TextContent) content.text else "",
                            ),
                        )
                        when {
                            path.endsWith("/content") -> {
                                respond(
                                    ByteReadChannel(imageBody),
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType to listOf(imageContentType)),
                                )
                            }

                            path.endsWith("/loading/start") || path.endsWith("/reply") || path.endsWith("/push") -> {
                                respond(
                                    "{}",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                                )
                            }

                            else -> {
                                respond("{}", status = HttpStatusCode.NotFound)
                            }
                        }
                    }.also { it.config.dispatcher = UnconfinedTestDispatcher(scheduler) },
                ),
                "test-token",
                "https://api.line.test",
                "https://api-data.line.test",
            )
    }

    private fun textEvent(
        replyToken: String? = "rtok",
        userId: String? = "U123",
        sourceType: String? = "user",
        text: String = "hello",
    ) = LineWebhookEvent(
        type = "message",
        replyToken = replyToken,
        timestamp = 1_700_000_000_000L,
        source = LineEventSource(type = sourceType, userId = userId),
        message = LineEventMessage(id = "m-1", type = "text", text = text),
    )

    private fun imageEvent(
        replyToken: String? = "rtok",
        userId: String? = "U123",
        messageId: String = "m-img",
    ) = LineWebhookEvent(
        type = "message",
        replyToken = replyToken,
        timestamp = 1_700_000_000_000L,
        source = LineEventSource(type = "user", userId = userId),
        message = LineEventMessage(id = messageId, type = "image", text = null),
    )

    private fun videoEvent() =
        LineWebhookEvent(
            type = "message",
            replyToken = "rtok",
            timestamp = 1_700_000_000_000L,
            source = LineEventSource(type = "user", userId = "U123"),
            message = LineEventMessage(id = "m-vid", type = "video", text = null),
        )

    private fun followEvent() =
        LineWebhookEvent(
            type = "follow",
            replyToken = "rtok-follow",
            timestamp = 1_700_000_000_000L,
            source = LineEventSource(type = "user", userId = "U123"),
            message = null,
        )

    @Test
    fun `text event triggers loading animation engine turn and reply delivery`() =
        runTest {
            val engine = FakeTurnEngine(OutboundReply("assistant reply"))
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(replyToken = "rtok-1", text = "hello"))
            testScheduler.advanceUntilIdle()

            assertEquals(1, engine.turns.size, "Exactly one engine turn must run for a text event")
            val turn = engine.turns[0]
            assertEquals("line", turn.channel, "Turn channel must be the LINE wire name")
            assertEquals("U123", turn.externalUserId, "Turn must carry the LINE user id")
            assertEquals("hello", turn.text, "Turn text must match the event message")
            assertEquals("rtok-1", turn.replyContext["replyToken"], "Reply token must ride in the turn context")
            assertEquals(1_700_000_000_000L, turn.receivedAtEpochMs, "Event timestamp must become the turn receive time")
            assertTrue(turn.images.isEmpty(), "Text turns must not carry images")

            assertEquals(
                listOf("/v2/bot/chat/loading/start", "/v2/bot/message/reply"),
                api.requests.map { it.path },
                "Loading animation then reply must be issued in order",
            )
            val replyJson = Json.parseToJsonElement(api.requests[1].body).jsonObject
            assertEquals("rtok-1", replyJson["replyToken"]?.jsonPrimitive?.content, "Reply must use the event reply token")
            assertEquals(
                "assistant reply",
                replyJson["messages"]!!
                    .jsonArray[0]
                    .jsonObject["text"]
                    ?.jsonPrimitive
                    ?.content,
                "Engine reply text must be delivered unchanged",
            )
        }

    @Test
    fun `markdown replies are delivered as flex bubbles`() =
        runTest {
            val engine = FakeTurnEngine(OutboundReply("# 標題\n\n**重要** 內容"))
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(replyToken = "rtok-1", text = "hello"))
            testScheduler.advanceUntilIdle()

            val replyJson = Json.parseToJsonElement(api.requests[1].body).jsonObject
            val messages = replyJson["messages"]!!.jsonArray
            assertEquals(1, messages.size, "A single Markdown reply must produce one Flex bubble")
            val message = messages[0].jsonObject
            assertEquals("flex", message["type"]?.jsonPrimitive?.content, "Markdown replies must render as Flex messages")
            assertTrue(
                message["altText"]?.jsonPrimitive?.content?.isNotBlank() == true,
                "Flex bubbles must carry a non-blank altText",
            )
            assertTrue(
                message["contents"]?.jsonObject?.containsKey("type") == true,
                "Flex bubbles must carry contents",
            )
        }

    @Test
    fun `markdown-free replies stay native text`() =
        runTest {
            val engine = FakeTurnEngine(OutboundReply("純粹文字回覆"))
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(text = "hello"))
            testScheduler.advanceUntilIdle()

            val replyJson = Json.parseToJsonElement(api.requests[1].body).jsonObject
            val message = replyJson["messages"]!!.jsonArray[0].jsonObject
            assertEquals("text", message["type"]?.jsonPrimitive?.content, "Markdown-free replies must stay native text")
            assertEquals("純粹文字回覆", message["text"]?.jsonPrimitive?.content, "Native text must be delivered unchanged")
        }

    @Test
    fun `text event without reply token delivers via push`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(replyToken = null))
            testScheduler.advanceUntilIdle()

            assertEquals(
                listOf("/v2/bot/chat/loading/start", "/v2/bot/message/push"),
                api.requests.map { it.path },
                "Missing reply token must degrade delivery to push",
            )
            val pushJson = Json.parseToJsonElement(api.requests[1].body).jsonObject
            assertEquals("U123", pushJson["to"]?.jsonPrimitive?.content, "Push must target the LINE user id")
            assertTrue(engine.turns[0].replyContext.isEmpty(), "Missing reply token must leave the turn context empty")
        }

    @Test
    fun `blank reply token is treated as missing`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(replyToken = "   "))
            testScheduler.advanceUntilIdle()

            assertEquals("/v2/bot/message/push", api.requests.last().path, "Blank reply token must degrade delivery to push")
            assertTrue(engine.turns[0].replyContext.isEmpty(), "Blank reply token must leave the turn context empty")
        }

    @Test
    fun `group room and unknown sources are ignored without engine calls`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(sourceType = "group"))
            adapter.dispatch(textEvent(sourceType = "room"))
            adapter.dispatch(textEvent(sourceType = null))
            testScheduler.advanceUntilIdle()

            assertTrue(engine.turns.isEmpty(), "Non-user sources must never reach the engine")
            assertTrue(api.requests.isEmpty(), "Ignored sources must not trigger any LINE API calls")
        }

    @Test
    fun `message event with blank user id is ignored`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(userId = "  "))
            testScheduler.advanceUntilIdle()

            assertTrue(engine.turns.isEmpty(), "Events without a usable user id must not reach the engine")
            assertTrue(api.requests.isEmpty(), "Events without a usable user id must not trigger LINE API calls")
        }

    @Test
    fun `non message events are ignored`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(followEvent())
            adapter.dispatch(LineWebhookEvent(type = "unfollow", source = LineEventSource(type = "user", userId = "U123")))
            testScheduler.advanceUntilIdle()

            assertTrue(engine.turns.isEmpty(), "Non-message events must not reach the engine")
            assertTrue(api.requests.isEmpty(), "Non-message events must not trigger LINE API calls")
        }

    @Test
    fun `blank text message is ignored without engine call`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(text = "   "))
            testScheduler.advanceUntilIdle()

            assertTrue(engine.turns.isEmpty(), "Blank text must not reach the engine")
            assertTrue(api.requests.isEmpty(), "Blank text must not trigger LINE API calls")
        }

    @Test
    fun `image event downloads content and forwards the image to the engine`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler, imageContentType = "image/jpeg", imageBody = byteArrayOf(1, 2, 3))
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(imageEvent(messageId = "msg-9", replyToken = "rtok"))
            testScheduler.advanceUntilIdle()

            assertEquals("/v2/bot/message/msg-9/content", api.requests[0].path, "Image content must be downloaded from the message id")
            assertEquals(1, engine.turns.size, "A downloaded image must produce exactly one engine turn")
            val turn = engine.turns[0]
            assertEquals("", turn.text, "Image turns carry no text")
            assertEquals(1, turn.images.size, "The downloaded image must be attached to the turn")
            assertEquals("image/jpeg", turn.images[0].mimeType, "The downloaded MIME type must be preserved")
            assertTrue(byteArrayOf(1, 2, 3).contentEquals(turn.images[0].bytes), "The downloaded bytes must be forwarded unchanged")
            assertEquals("rtok", turn.replyContext["replyToken"], "Image turns must keep the reply context")
            assertEquals(
                listOf("/v2/bot/message/msg-9/content", "/v2/bot/chat/loading/start", "/v2/bot/message/reply"),
                api.requests.map { it.path },
                "Image download, loading animation, and engine reply must be issued in order",
            )
        }

    @Test
    fun `rejected image sends a polite notice without calling the engine`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler, imageContentType = "application/pdf")
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(imageEvent())
            testScheduler.advanceUntilIdle()

            assertTrue(engine.turns.isEmpty(), "Gemini must not be called when the image is rejected")
            val last = api.requests.last()
            assertTrue(
                last.path == "/v2/bot/message/reply" || last.path == "/v2/bot/message/push",
                "A user-facing rejection notice must be delivered",
            )
            val text =
                Json
                    .parseToJsonElement(last.body)
                    .jsonObject["messages"]!!
                    .jsonArray[0]
                    .jsonObject["text"]!!
                    .jsonPrimitive.content
            assertTrue(text.isNotBlank(), "The rejection notice must not be blank")
        }

    @Test
    fun `unsupported message type receives a polite notice without engine call`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(videoEvent())
            testScheduler.advanceUntilIdle()

            assertTrue(engine.turns.isEmpty(), "Unsupported message types must not reach the engine")
            val last = api.requests.last()
            val text =
                Json
                    .parseToJsonElement(last.body)
                    .jsonObject["messages"]!!
                    .jsonArray[0]
                    .jsonObject["text"]!!
                    .jsonPrimitive.content
            assertTrue(text.isNotBlank(), "Unsupported message types must receive a non-blank notice")
        }

    @Test
    fun `a failing event does not block subsequent events`() =
        runTest {
            val engine = FlakyTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.dispatch(textEvent(text = "first"))
            adapter.dispatch(textEvent(text = "second"))
            testScheduler.advanceUntilIdle()

            assertEquals(2, engine.turns.size, "Both events must reach the engine despite the first failure")
            assertEquals(
                1,
                api.requests.count { it.path == "/v2/bot/message/reply" },
                "Only the successful turn must deliver a reply",
            )
        }

    @Test
    fun `sendPush delivers plain text directly via LINE push endpoint`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.sendPush("U999", OutboundReply("排程通知內容"))
            testScheduler.advanceUntilIdle()

            assertEquals(1, api.requests.size, "sendPush must issue exactly one LINE API request")
            assertEquals("/v2/bot/message/push", api.requests[0].path, "sendPush must call the push endpoint directly")
            val pushJson = Json.parseToJsonElement(api.requests[0].body).jsonObject
            assertEquals("U999", pushJson["to"]?.jsonPrimitive?.content, "sendPush must target the specified externalUserId")
            val message = pushJson["messages"]!!.jsonArray[0].jsonObject
            assertEquals("text", message["type"]?.jsonPrimitive?.content, "Markdown-free push replies must stay native text")
            assertEquals("排程通知內容", message["text"]?.jsonPrimitive?.content, "Push text must match reply content")
        }

    @Test
    fun `sendPush renders Markdown replies as Flex bubbles`() =
        runTest {
            val engine = FakeTurnEngine()
            val api = ApiStub(testScheduler)
            val adapter = LineChannelAdapter(engine, api.client, CoroutineScope(coroutineContext))

            adapter.sendPush("U999", OutboundReply("# 每日帳單\n\n- **電費**：1200 元"))
            testScheduler.advanceUntilIdle()

            assertEquals(1, api.requests.size, "sendPush must issue exactly one LINE API request")
            assertEquals("/v2/bot/message/push", api.requests[0].path, "sendPush must call the push endpoint directly")
            val pushJson = Json.parseToJsonElement(api.requests[0].body).jsonObject
            assertEquals("U999", pushJson["to"]?.jsonPrimitive?.content, "sendPush must target the specified externalUserId")
            val message = pushJson["messages"]!!.jsonArray[0].jsonObject
            assertEquals("flex", message["type"]?.jsonPrimitive?.content, "Markdown push replies must render as Flex bubbles")
            assertTrue(
                message["altText"]?.jsonPrimitive?.content?.isNotBlank() == true,
                "Flex push bubbles must carry a non-blank altText",
            )
            assertTrue(
                message["contents"]?.jsonObject?.containsKey("type") == true,
                "Flex push bubbles must carry contents",
            )
        }
}
