package luna.assistant.memory

import kotlinx.coroutines.test.runTest
import luna.assistant.db.AssistantDatabase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RollingSummarizerTest {
    @TempDir
    lateinit var tempDir: Path

    private val twoHoursMs = 2 * 60 * 60 * 1000L

    private class FakeSummaryGenerator(
        private val response: String?,
    ) : SummaryGenerator {
        var callCount = 0
            private set

        var lastRequest: SummaryGenerationRequest? = null
            private set

        override suspend fun generateSummary(request: SummaryGenerationRequest): String? {
            callCount++
            lastRequest = request
            return response
        }
    }

    private class ThrowingSummaryGenerator : SummaryGenerator {
        override suspend fun generateSummary(request: SummaryGenerationRequest): String? = throw IllegalStateException("gemini unreachable")
    }

    private class Harness(
        val db: AssistantDatabase,
        val repository: SqliteConversationRepository,
        val summarizer: RollingSummarizer,
        val generator: FakeSummaryGenerator,
    )

    private suspend fun newHarness(response: String? = "condensed summary"): Harness {
        val db = AssistantDatabase.connect(dbPath = tempDir.resolve("summarizer-${System.nanoTime()}.db").toString())
        val repository = SqliteConversationRepository(db.sqlite)
        val generator = FakeSummaryGenerator(response)
        return Harness(db, repository, RollingSummarizer(repository, generator), generator)
    }

    private fun userTurn(
        content: String,
        createdAt: Long,
    ) = ConversationTurnDraft(
        channel = "line",
        role = MessageRole.USER,
        content = content,
        sessionId = "session-1",
        createdAt = createdAt,
    )

    @Test
    fun `shouldSummarize triggers on force token ratio turn count and idle thresholds`() =
        runTest {
            val harness = newHarness()
            harness.db.use {
                val summarizer = harness.summarizer
                val now = 1_000_000L

                assertTrue(summarizer.shouldSummarize(0, 10_000, 0, now, now, force = true), "force must always trigger summarization")
                assertFalse(summarizer.shouldSummarize(0, 10_000, 0, now, now), "A quiet fresh window must not trigger summarization")

                assertTrue(
                    summarizer.shouldSummarize(7_001, 10_000, 3, now, now),
                    "Working tokens above 70% of the working budget must trigger summarization",
                )
                assertFalse(
                    summarizer.shouldSummarize(7_000, 10_000, 3, now, now),
                    "Exactly 70% of the working budget must not trigger summarization",
                )

                assertTrue(summarizer.shouldSummarize(0, 10_000, 21, now, now), "More than 20 uncompressed turns must trigger summarization")
                assertFalse(summarizer.shouldSummarize(0, 10_000, 20, now, now), "Exactly 20 uncompressed turns must not trigger summarization")

                assertTrue(
                    summarizer.shouldSummarize(0, 10_000, 5, now - twoHoursMs - 1, now),
                    "Idle beyond 2 hours with uncompressed turns must trigger summarization",
                )
                assertFalse(
                    summarizer.shouldSummarize(0, 10_000, 5, now - twoHoursMs, now),
                    "Exactly 2 hours idle must not trigger summarization",
                )
                assertFalse(
                    summarizer.shouldSummarize(0, 10_000, 0, now - twoHoursMs - 1, now),
                    "Idle time must not trigger summarization when there are no uncompressed turns",
                )
                assertFalse(
                    summarizer.shouldSummarize(0, 10_000, 5, null, now),
                    "A null last-message timestamp must not trigger the idle rule",
                )
            }
        }

    @Test
    fun `summarize folds older turns keeps recent turns and marks the coverage cursor`() =
        runTest {
            val harness = newHarness(response = "condensed train discussion")
            harness.db.use {
                val repository = harness.repository
                val userId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
                repeat(10) { index ->
                    repository.appendMessage(userId, userTurn(content = "turn number $index", createdAt = 1_000L + index))
                }

                val result = harness.summarizer.summarize(userId)

                assertTrue(result.performed, "Summarization with a sufficient backlog must succeed")
                assertEquals(5, result.foldedTurnCount, "The five oldest turns must be folded (10 minus 5 kept recent)")
                assertEquals(5L, result.coveredUntilMessageId, "The coverage cursor must be the last folded message id")
                assertEquals("condensed train discussion", result.summaryText, "The generated summary text must be reported")
                assertEquals(
                    TokenEstimator.estimateContent("condensed train discussion"),
                    result.summaryTokens,
                    "Summary tokens must use the local estimator",
                )

                val request = harness.generator.lastRequest
                assertNotNull(request, "The generator must have been invoked")
                assertNull(request.previousSummary, "The first summary must not fold a previous summary")
                assertEquals(
                    (0..4).map { "turn number $it" },
                    request.turns.map { it.content },
                    "The generator must receive exactly the five oldest turns",
                )

                val uncompressed = repository.getRecentUncompressed(userId, limit = 50)
                assertEquals(5, uncompressed.size, "Only the five most recent turns must stay uncompressed")
                assertEquals(
                    (6..10).map { it.toLong() },
                    uncompressed.map { it.id },
                    "The kept turns must be the newest ones, chronologically",
                )

                val latest = repository.getLatestSummary(userId)
                assertNotNull(latest, "The rolling summary must be persisted")
                assertEquals("condensed train discussion", latest.summaryText, "Persisted summary must match the generated text")
                assertEquals(5L, latest.coveredUntilMessageId, "Persisted summary must carry the coverage cursor")
            }
        }

    @Test
    fun `summarize folds the previous summary into the next generation request`() =
        runTest {
            val harness = newHarness(response = "first summary")
            harness.db.use {
                val repository = harness.repository
                val userId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
                repeat(10) { index ->
                    repository.appendMessage(userId, userTurn(content = "early turn $index", createdAt = 1_000L + index))
                }
                harness.summarizer.summarize(userId)

                repeat(5) { index ->
                    repository.appendMessage(userId, userTurn(content = "later turn $index", createdAt = 2_000L + index))
                }
                val second = harness.summarizer.summarize(userId)

                assertTrue(second.performed, "Second summarization pass must succeed")
                val request = harness.generator.lastRequest
                assertNotNull(request, "The generator must have been invoked for the second pass")
                assertEquals(2, harness.generator.callCount, "The generator must be invoked once per summarization pass")
                assertEquals("first summary", request.previousSummary, "The previous rolling summary must be folded into the next request")
                assertEquals(
                    (5..9).map { "early turn $it" },
                    request.turns.map { it.content },
                    "The folded window must continue from where the previous summary stopped",
                )
                assertEquals(10L, second.coveredUntilMessageId, "The second pass must advance the coverage cursor")
            }
        }

    @Test
    fun `summarize with a small backlog is a no-op`() =
        runTest {
            val harness = newHarness()
            harness.db.use {
                val repository = harness.repository
                val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
                repository.appendMessage(userId, userTurn(content = "just one turn", createdAt = 1_000L))

                val result = harness.summarizer.summarize(userId)

                assertFalse(result.performed, "A backlog at or below the keep-recent threshold must be a no-op")
                assertEquals(0, result.foldedTurnCount, "No turns may be folded for a small backlog")
                assertEquals(0, harness.generator.callCount, "The generator must not be invoked for a small backlog")
                assertNull(repository.getLatestSummary(userId), "No summary may be persisted for a small backlog")
                assertEquals(1, repository.getRecentUncompressed(userId, limit = 50).size, "The single turn must stay uncompressed")
            }
        }

    @Test
    fun `summarize fails open when the generator returns null or throws`() =
        runTest {
            val nullHarness = newHarness(response = null)
            nullHarness.db.use {
                val repository = nullHarness.repository
                val userId = "dddddddd-dddd-dddd-dddd-dddddddddddd"
                repeat(10) { index ->
                    repository.appendMessage(userId, userTurn(content = "turn $index", createdAt = 1_000L + index))
                }

                val result = nullHarness.summarizer.summarize(userId)

                assertFalse(result.performed, "A null generator response must not report success")
                assertTrue(result.degraded, "A null generator response must be flagged degraded")
                assertNull(repository.getLatestSummary(userId), "No summary may be persisted on degradation")
                assertEquals(10, repository.getRecentUncompressed(userId, limit = 50).size, "No messages may be marked summarized on degradation")
            }

            val throwDb = AssistantDatabase.connect(dbPath = tempDir.resolve("summarizer-throw-${System.nanoTime()}.db").toString())
            throwDb.use {
                val repository = SqliteConversationRepository(throwDb.sqlite)
                val summarizer = RollingSummarizer(repository, ThrowingSummaryGenerator())
                val userId = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"
                repeat(10) { index ->
                    repository.appendMessage(userId, userTurn(content = "turn $index", createdAt = 1_000L + index))
                }

                val result = summarizer.summarize(userId)

                assertFalse(result.performed, "A throwing generator must fail open without success")
                assertTrue(result.degraded, "A throwing generator must be flagged degraded")
                assertEquals(10, repository.getRecentUncompressed(userId, limit = 50).size, "No messages may be marked summarized when generation throws")
            }
        }
}
