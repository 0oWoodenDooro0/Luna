package luna.summarizer

import dev.kord.core.entity.ReactionEmoji
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SummaryServiceTest {
    @BeforeEach
    fun setUp() {
        luna.core.LunaWebhookRegistry.clear()
        luna.core.SummaryMessageRegistry.clear()
    }

    @Test
    fun `isSummaryEmoji matches default memo emojis and custom configured emoji`() {
        val service = SummaryService(configuredEmoji = "⭐")

        assertTrue(service.isSummaryEmoji(ReactionEmoji.Unicode("📝")))
        assertTrue(service.isSummaryEmoji(ReactionEmoji.Unicode("\uD83D\uDCDD")))
        assertTrue(service.isSummaryEmoji(ReactionEmoji.Unicode(":memo:")))
        assertTrue(service.isSummaryEmoji(ReactionEmoji.Unicode("memo")))
        assertTrue(service.isSummaryEmoji(ReactionEmoji.Unicode("⭐")))

        assertFalse(service.isSummaryEmoji(ReactionEmoji.Unicode("👍")))
        assertFalse(service.isSummaryEmoji(ReactionEmoji.Unicode("🎉")))
    }

    @Test
    fun `truncateForDiscord truncates text exceeding 2000 characters`() {
        val service = SummaryService()
        val shortText = "Short summary"
        assertEquals(shortText, service.truncateForDiscord(shortText))

        val exact2000 = "a".repeat(2000)
        assertEquals(exact2000, service.truncateForDiscord(exact2000))

        val over2000 = "a".repeat(2500)
        val truncated = service.truncateForDiscord(over2000)
        assertEquals(2000, truncated.length)
        assertTrue(truncated.endsWith("..."))
        assertEquals("a".repeat(1997) + "...", truncated)
    }

    @Test
    fun `handleReaction ignores bot-authored blank slash-command and emoji-only noise messages`() =
        runTest {
            var httpRequests = 0
            var repliesSent = 0
            val mockEngine =
                MockEngine {
                    httpRequests++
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
            val service =
                SummaryService(
                    summarizer = summarizer,
                    collector =
                        ConversationSliceCollector(
                            historyFetcher = { _, _ -> emptyList() },
                            forwardFetcher = { _, _ -> emptyList() },
                            peekResolver = { null },
                        ),
                    replySender = { _, _ -> repliesSent++ },
                )

            val guardedMessages =
                listOf(
                    "bot author" to SummaryTestFixtures.createMockMessage(222L, "BotAuthor", "Hello from bot", isBot = true),
                    "blank content" to SummaryTestFixtures.createMockMessage(223L, "alice", "   "),
                    "slash command" to SummaryTestFixtures.createMockMessage(1601L, "alice", "/shorten https://example.com"),
                    "emoji noise" to SummaryTestFixtures.createMockMessage(1602L, "bob", "<:custom_pepe:123456789>"),
                )

            for ((label, message) in guardedMessages) {
                service.handleReaction(SummaryTestFixtures.createMockReactionEvent(message))
                assertEquals(0, httpRequests, "Guarded message ($label) must not invoke Gemini HTTP API")
                assertEquals(0, repliesSent, "Guarded message ($label) must not send a Discord reply")
            }
        }

    @Test
    fun `deduplicates multiple reactions on same message so Gemini is called only once`() =
        runTest {
            val httpRequestCount = AtomicInteger(0)
            val repliesSent = AtomicInteger(0)
            val mockEngine =
                MockEngine {
                    httpRequestCount.incrementAndGet()
                    respond(
                        content =
                            """{"id": "int-dedup", "status": "completed", """ +
                                """"steps": [{"type": "model_output", "content": [{"type": "text", "text": "TL;DR: Summary"}]}]}""",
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
                            peekResolver = { null },
                        ),
                    replySender = { _, _ -> repliesSent.incrementAndGet() },
                )

            val message = SummaryTestFixtures.createMockMessage(999L, "alice", "Important discussion text")
            val event1 = SummaryTestFixtures.createMockReactionEvent(message, userId = 1L)
            val event2 = SummaryTestFixtures.createMockReactionEvent(message, userId = 2L)

            // Run reactions concurrently
            val job1 = async { service.handleReaction(event1) }
            val job2 = async { service.handleReaction(event2) }
            awaitAll(job1, job2)

            // Later third reaction
            val event3 = SummaryTestFixtures.createMockReactionEvent(message, userId = 3L)
            service.handleReaction(event3)

            assertEquals(1, httpRequestCount.get(), "Duplicate reactions must trigger only 1 Gemini HTTP request")
            assertEquals(1, repliesSent.get())
            assertEquals(SummaryStatus.DONE, service.getStatus(message.id))
        }

    @Test
    fun `handles Gemini error gracefully without throwing exceptions`() =
        runTest {
            var httpRequestCount = 0
            var repliesSent = 0
            val mockEngine =
                MockEngine {
                    httpRequestCount++
                    if (httpRequestCount == 1) {
                        respond(
                            content = """{"error": {"code": 500, "message": "Gemini internal error"}}""",
                            status = HttpStatusCode.InternalServerError,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    } else {
                        respond(
                            content =
                                """{"id": "int-retry-ok", "status": "completed", """ +
                                    """"steps": [{"type": "model_output", "content": [{"type": "text", "text": "TL;DR: Retry succeeded"}]}]}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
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
                            peekResolver = { null },
                        ),
                    replySender = { _, _ -> repliesSent++ },
                )

            val message = SummaryTestFixtures.createMockMessage(8888L, "alice", "Some text")
            val event = SummaryTestFixtures.createMockReactionEvent(message)

            // Should not throw
            service.handleReaction(event)

            assertEquals(1, httpRequestCount)
            assertEquals(0, repliesSent)
            // Error is evicted from cache to allow subsequent retry
            assertEquals(null, service.getStatus(message.id))

            // Confirm subsequent reaction retries and succeeds
            service.handleReaction(event)
            assertEquals(2, httpRequestCount)
            assertEquals(1, repliesSent)
            assertEquals(SummaryStatus.DONE, service.getStatus(message.id))
        }
}
