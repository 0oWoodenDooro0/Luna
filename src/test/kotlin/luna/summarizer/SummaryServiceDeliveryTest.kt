package luna.summarizer

import dev.kord.common.entity.Snowflake
import dev.kord.core.entity.Attachment
import dev.kord.core.entity.Message
import dev.kord.core.entity.ReactionEmoji
import dev.kord.core.entity.User
import dev.kord.core.event.message.ReactionAddEvent
import dev.socialpeek.model.Author
import dev.socialpeek.model.Comment
import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SummaryServiceDeliveryTest {
    @BeforeEach
    fun setUp() {
        luna.core.LunaWebhookRegistry.clear()
        luna.core.SummaryMessageRegistry.clear()
    }

    private fun createMockMessage(
        id: Long,
        username: String,
        content: String,
        attachments: Set<Attachment> = emptySet(),
    ): Message =
        SummaryTestFixtures.createMockMessage(
            id = id,
            username = username,
            content = content,
            attachments = attachments,
        )

    private fun createMockAttachment(
        url: String,
        contentType: String?,
        filename: String = "file",
        size: Int = 1024,
    ): Attachment {
        val attachment = mockk<Attachment>()
        every { attachment.url } returns url
        every { attachment.contentType } returns contentType
        every { attachment.filename } returns filename
        every { attachment.size } returns size
        return attachment
    }

    @Test
    fun `SummaryService properly extracts and propagates YouTube video metadata without regressing text input`() =
        runTest {
            val recordedBodies = mutableListOf<String>()
            val responseJson =
                """{"id": "int-del-1", "status": "completed", "steps": [{"type": "model_output", "content": [{"type": "text", "text": "TL;DR: Summary text\n\n核心重點:\n• Point"}]}]}"""
            val mockEngine =
                MockEngine { request ->
                    recordedBodies.add(request.body.toByteArray().decodeToString())
                    respond(
                        content = responseJson,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val summarizer =
                GeminiSummarizer(
                    config = GeminiConfig(apiKey = "test-key"),
                    httpClient = SummaryAiTraceTestSupport.createTestClient(mockEngine),
                )

            val service =
                SummaryService(
                    summarizer = summarizer,
                    collector =
                        ConversationSliceCollector(
                            historyFetcher = { _, _ -> emptyList() },
                            forwardFetcher = { _, _ -> emptyList() },
                            peekResolver = { url ->
                                if (url.contains("youtube.com")) {
                                    PeekPost(
                                        platform = Platform.YOUTUBE,
                                        id = "ytTest1",
                                        originalUrl = url,
                                        cleanUrl = url,
                                        author = Author(username = "DevChannel"),
                                        title = "Video Tech Spec",
                                        content = "00:00 Spec Overview\n03:00 Code Implementation",
                                        comments = listOf(Comment(author = "dev", content = "LGTM")),
                                        rawData = mapOf("durationSeconds" to "240"),
                                    )
                                } else {
                                    null
                                }
                            },
                        ),
                    replySender = { _, _ -> },
                )

            // 1. YouTube summary interaction
            val ytMsg = createMockMessage(3005L, "alice", "https://www.youtube.com/watch?v=ytTest1")
            service.handleReaction(SummaryTestFixtures.createMockReactionEvent(ytMsg))

            assertEquals(1, recordedBodies.size)
            val ytPayload = Json.parseToJsonElement(recordedBodies[0]) as JsonObject
            val ytInputBlocks = (ytPayload["input"] as JsonArray).map { it as JsonObject }
            val videoBlock = ytInputBlocks.firstOrNull { (it["type"] as? JsonPrimitive)?.content == "video" }
            assertNotNull(videoBlock)
            assertEquals("https://www.youtube.com/watch?v=ytTest1", (videoBlock["uri"] as JsonPrimitive).content)
            val ytText = (ytInputBlocks.first { (it["type"] as? JsonPrimitive)?.content == "text" }["text"] as JsonPrimitive).content
            assertTrue(ytText.contains("Video Tech Spec"), "YouTube outbound payload should include video title")
            assertTrue(ytText.contains("LGTM"), "YouTube outbound payload should include video comments")

            // 2. Text conversation summary interaction (regression prevention)
            val textMsg1 = createMockMessage(3006L, "bob", "We should decide on the schema")
            val textMsg2 = createMockMessage(3007L, "charlie", "I prefer using PostgreSQL JSONB")
            val textService =
                SummaryService(
                    summarizer = summarizer,
                    collector =
                        ConversationSliceCollector(
                            historyFetcher = { _, _ -> listOf(textMsg1) },
                            forwardFetcher = { _, _ -> emptyList() },
                            peekResolver = { null },
                        ),
                    replySender = { _, _ -> },
                )

            textService.handleReaction(SummaryTestFixtures.createMockReactionEvent(textMsg2, userId = 56L))

            assertEquals(2, recordedBodies.size)
            val textPayload = Json.parseToJsonElement(recordedBodies[1]) as JsonObject
            val textInputBlocks = (textPayload["input"] as JsonArray).map { it as JsonObject }
            assertFalse(
                textInputBlocks.any { (it["type"] as? JsonPrimitive)?.content == "video" },
                "Text conversation outbound payload must omit video block",
            )
            val textBody = (textInputBlocks.first { (it["type"] as? JsonPrimitive)?.content == "text" }["text"] as JsonPrimitive).content
            assertTrue(textBody.contains("We should decide on the schema"), "Text outbound payload should include earlier message")
            assertTrue(textBody.contains("I prefer using PostgreSQL JSONB"), "Text outbound payload should include target message")
        }

    @Test
    fun `Summary Reaction on YouTube URL exceeding 120 minutes replies with warning and does not call summarizer`() =
        runTest {
            var httpRequestCount = 0
            val mockEngine =
                MockEngine {
                    httpRequestCount++
                    respond(
                        content = """{"id": "unused", "status": "completed", "steps": []}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val summarizer =
                GeminiSummarizer(
                    config = GeminiConfig(apiKey = "test-key"),
                    httpClient = SummaryAiTraceTestSupport.createTestClient(mockEngine),
                )
            var sentReply: String? = null

            val targetMsg =
                createMockMessage(
                    3002L,
                    "alice",
                    "https://www.youtube.com/watch?v=ultraLongStream",
                )

            val longVideoPost =
                PeekPost(
                    platform = Platform.YOUTUBE,
                    id = "ultraLongStream",
                    originalUrl = "https://www.youtube.com/watch?v=ultraLongStream",
                    cleanUrl = "https://www.youtube.com/watch?v=ultraLongStream",
                    author = Author(username = "Streamer", displayName = "Streamer"),
                    title = "5-Hour Marathon Stream",
                    content = "5-Hour Marathon Stream",
                    rawData = mapOf("durationSeconds" to "18000"), // 5 hours = 18000s > 7200s
                )

            val service =
                SummaryService(
                    summarizer = summarizer,
                    collector =
                        ConversationSliceCollector(
                            historyFetcher = { _, _ -> emptyList() },
                            forwardFetcher = { _, _ -> emptyList() },
                            peekResolver = { longVideoPost },
                        ),
                    replySender = { _, content -> sentReply = content },
                )

            service.handleReaction(SummaryTestFixtures.createMockReactionEvent(targetMsg))

            assertEquals(0, httpRequestCount, "Videos exceeding 2-hour limit must not send Gemini HTTP requests")
            assertNotNull(sentReply)
            assertTrue(sentReply.contains("超過 2 小時上限"), "Expected 2-hour limit warning in Discord reply")
        }

    @Test
    fun `Summary Reaction sends friendly fallback message when Gemini returns blank or whitespace text`() =
        runTest {
            val summarizer = mockk<GeminiSummarizer>()
            var sentReply: String? = null

            val targetMsg =
                createMockMessage(
                    3003L,
                    "alice",
                    "Some short video or text",
                )

            val service =
                SummaryService(
                    summarizer = summarizer,
                    replySender = { _, content -> sentReply = content },
                )

            coEvery { summarizer.summarize(any<SummaryInput>(), any()) } returns SummaryResult.Success("")

            val user = mockk<User>()
            every { user.isBot } returns false

            val event = mockk<ReactionAddEvent>()
            every { event.emoji } returns ReactionEmoji.Unicode("📝")
            every { event.userId } returns Snowflake(55L)
            every { event.messageId } returns targetMsg.id
            coEvery { event.getUserOrNull() } returns user
            coEvery { event.getMessageOrNull() } returns targetMsg

            service.handleReaction(event)

            kotlin.test.assertNotNull(sentReply)
            assertTrue(sentReply.isNotBlank(), "Sent reply must not be empty or blank")
            assertTrue(sentReply.contains("無法為此內容生成有效摘要"))
        }

    @Test
    fun `Summary Reaction on target message with image attachment and empty text still passes image to SummaryInput`() =
        runTest {
            var recordedBody: String? = null
            val responseJson =
                """{"id": "int-img-del", "status": "completed", "steps": [{"type": "model_output", "content": [{"type": "text", "text": "TL;DR: Visual summary"}]}]}"""
            val mockEngine =
                MockEngine { request ->
                    recordedBody = request.body.toByteArray().decodeToString()
                    respond(
                        content = responseJson,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val summarizer =
                GeminiSummarizer(
                    config = GeminiConfig(apiKey = "test-key"),
                    httpClient = SummaryAiTraceTestSupport.createTestClient(mockEngine),
                )

            val imgAttachment =
                createMockAttachment(
                    url = "https://cdn.discordapp.com/attachments/123/999/isolated.png",
                    contentType = "image/png",
                    filename = "isolated.png",
                )

            val targetMsg =
                createMockMessage(
                    id = 4003L,
                    username = "charlie",
                    content = "",
                    attachments = setOf(imgAttachment),
                )

            val service =
                SummaryService(
                    summarizer = summarizer,
                    collector =
                        ConversationSliceCollector(
                            historyFetcher = { _, _ -> emptyList() },
                            forwardFetcher = { _, _ -> emptyList() },
                            peekResolver = { null },
                        ),
                    replySender = { _, _ -> },
                )

            service.handleReaction(SummaryTestFixtures.createMockReactionEvent(targetMsg))

            val payload = Json.parseToJsonElement(assertNotNull(recordedBody)) as JsonObject
            val inputBlocks = (payload["input"] as JsonArray).map { it as JsonObject }
            val imageBlock = inputBlocks.firstOrNull { (it["type"] as? JsonPrimitive)?.content == "image" }
            assertNotNull(imageBlock)
            assertEquals("https://cdn.discordapp.com/attachments/123/999/isolated.png", (imageBlock["uri"] as JsonPrimitive).content)
            assertEquals("image/png", (imageBlock["mime_type"] as JsonPrimitive).content)
        }

    @Test
    fun `buildReply configures suppressEmbeds true and repliedUser false`() {
        val service = SummaryService()
        val message = createMockMessage(id = 8001L, username = "alice", content = "Message needing summary")
        val builder = service.buildReply(message, "Formatted summary text")

        assertEquals(message.id, builder.messageReference)
        assertEquals("Formatted summary text", builder.content)
        assertEquals(true, builder.suppressEmbeds)
        assertEquals(false, builder.allowedMentions?.repliedUser)
    }

    @Test
    fun `summary delivery with citations exceeding 2000 characters is cleanly truncated with ellipsis`() =
        runTest {
            val longSummary = "Q".repeat(1950)
            val responseJson =
                """
                {
                  "id": "int-trunc-1",
                  "status": "completed",
                  "steps": [
                    {
                      "type": "model_output",
                      "content": [
                        {
                          "type": "text",
                          "text": "$longSummary",
                          "annotations": [
                            { "type": "url_citation", "url": "https://ibm.com/quantum", "title": "Quantum Computing IBM" },
                            { "type": "url_citation", "url": "https://quantumai.google", "title": "Google Quantum AI" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """.trimIndent()
            val mockEngine =
                MockEngine {
                    respond(
                        content = responseJson,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val summarizer =
                GeminiSummarizer(
                    config = GeminiConfig(apiKey = "test-key"),
                    httpClient = SummaryAiTraceTestSupport.createTestClient(mockEngine),
                )
            var replyCaptured: String? = null

            val service =
                SummaryService(
                    summarizer = summarizer,
                    collector =
                        ConversationSliceCollector(
                            historyFetcher = { _, _ -> emptyList() },
                            forwardFetcher = { _, _ -> emptyList() },
                            peekResolver = { null },
                        ),
                    replySender = { _, content -> replyCaptured = content },
                )

            val targetMsg = createMockMessage(id = 8003L, username = "charlie", content = "Explain quantum computing")
            service.handleReaction(SummaryTestFixtures.createMockReactionEvent(targetMsg))

            val reply = replyCaptured
            assertNotNull(reply)
            assertEquals(2000, reply.length)
            assertTrue(reply.endsWith("..."), "Truncated reply must end with ellipsis")
        }

    @Test
    fun `default replySender registers created reply message ID into SummaryMessageRegistry`() =
        runTest {
            val registry = luna.core.BoundedSummaryRegistry()
            val replyMessage = mockk<Message>()
            val replyId = Snowflake(998877L)
            every { replyMessage.id } returns replyId

            val originalMessage = mockk<Message>()
            every { originalMessage.id } returns Snowflake(112233L)

            SummaryService.defaultReplySender(
                message = originalMessage,
                content = "Summary content",
                summaryRegistry = registry,
                replyAction = { _, _ -> replyMessage },
            )

            assertTrue(registry.contains(replyId))
            assertEquals(1, registry.size)
        }
}
