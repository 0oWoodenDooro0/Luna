package luna.assistant.memory

import kotlinx.coroutines.test.runTest
import luna.assistant.db.AssistantDatabase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationRepositoryTest {
    @TempDir
    lateinit var tempDir: Path

    private fun newRepository(): Pair<AssistantDatabase, SqliteConversationRepository> {
        val db = AssistantDatabase.connect(dbPath = tempDir.resolve("conversation.db").toString(), vecExtensionPath = null)
        return db to SqliteConversationRepository(db.sqlite)
    }

    private fun userTurn(
        content: String,
        channel: String = "line",
        sessionId: String = "session-1",
        toolTrace: String? = null,
        hasImage: Boolean = false,
        createdAt: Long = System.currentTimeMillis(),
    ) = ConversationTurnDraft(
        channel = channel,
        role = MessageRole.USER,
        content = content,
        estimatedTokens = 0,
        sessionId = sessionId,
        toolTrace = toolTrace,
        hasImage = hasImage,
        createdAt = createdAt,
    )

    @Test
    fun `appendMessage persists user and assistant turns with resolved token estimates`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val userId = "11111111-1111-1111-1111-111111111111"
                val userMessageId = repo.appendMessage(userId, userTurn(content = "What is my portfolio value?"))
                assertTrue(userMessageId > 0, "appendMessage must return a positive generated message id")

                val assistantMessageId =
                    repo.appendMessage(
                        userId,
                        ConversationTurnDraft(
                            channel = "line",
                            role = MessageRole.ASSISTANT,
                            content = "Your portfolio is worth 1,234 USD.",
                            estimatedTokens = 42,
                            sessionId = "session-1",
                            toolTrace = "portfolio_get_summary -> 1234 USD",
                            hasImage = false,
                            createdAt = System.currentTimeMillis() + 1,
                        ),
                    )

                val history = repo.listHistory(userId, limit = 10)
                assertEquals(2, history.size, "Both appended turns must be persisted")
                val userRecord = history.first { it.id == userMessageId }
                assertEquals(MessageRole.USER, userRecord.role, "User turn role must round-trip")
                assertEquals("What is my portfolio value?", userRecord.content, "User content must round-trip")
                assertTrue(
                    userRecord.estimatedTokens > 0,
                    "estimatedTokens=0 draft must be resolved by the repository via TokenEstimator, got ${userRecord.estimatedTokens}",
                )
                assertFalse(userRecord.summarized, "Freshly appended messages must not be summarized")
                assertNull(userRecord.calibratedTokens, "calibratedTokens must start null until Gemini usage calibration")
                assertEquals("session-1", userRecord.sessionId, "sessionId must round-trip")

                val assistantRecord = history.first { it.id == assistantMessageId }
                assertEquals(MessageRole.ASSISTANT, assistantRecord.role, "Assistant turn role must round-trip")
                assertEquals(42, assistantRecord.estimatedTokens, "Explicit estimatedTokens must be preserved")
                assertEquals("portfolio_get_summary -> 1234 USD", assistantRecord.toolTrace, "toolTrace must round-trip")
            }
        }

    @Test
    fun `appendMessage truncates oversized toolTrace to at most 500 chars`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val userId = "22222222-2222-2222-2222-222222222222"
                val hugeTrace = "x".repeat(5_000)
                val messageId = repo.appendMessage(userId, userTurn(content = "run a tool", toolTrace = hugeTrace))
                val record = repo.listHistory(userId, limit = 10).first { it.id == messageId }
                assertNotNull(record.toolTrace, "toolTrace must be persisted")
                assertTrue(
                    record.toolTrace.length <= 500,
                    "Persisted toolTrace must be truncated to <= 500 chars, got ${record.toolTrace.length}",
                )
            }
        }

    @Test
    fun `appendMessage records image placeholder turns without raw bytes and enforces content rules`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val userId = "33333333-3333-3333-3333-333333333333"
                val imageMessageId =
                    repo.appendMessage(
                        userId,
                        userTurn(content = "", hasImage = true),
                    )
                val imageRecord = repo.listHistory(userId, limit = 10).first { it.id == imageMessageId }
                assertTrue(imageRecord.hasImage, "hasImage flag must round-trip for image placeholder turns")
                assertTrue(
                    imageRecord.estimatedTokens >= TokenEstimator.IMAGE_TOKEN_COST,
                    "Image turns must include the flat image token cost, got ${imageRecord.estimatedTokens}",
                )

                assertThrows<IllegalArgumentException> {
                    repo.appendMessage(userId, userTurn(content = "   "))
                }
                assertThrows<IllegalArgumentException> {
                    repo.appendMessage("   ", userTurn(content = "hello"))
                }
                assertThrows<IllegalArgumentException> {
                    repo.appendMessage(userId, userTurn(content = "hello", sessionId = ""))
                }
            }
        }

    @Test
    fun `history and search are strictly isolated per assistantUserId`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val aliceId = "44444444-4444-4444-4444-444444444444"
                val bobId = "55555555-5555-5555-5555-555555555555"
                repo.appendMessage(aliceId, userTurn(content = "Alice secret receipt at 7-Eleven", createdAt = 1_000L))
                repo.appendMessage(bobId, userTurn(content = "Bob secret receipt at FamilyMart", createdAt = 2_000L))

                val aliceHistory = repo.listHistory(aliceId, limit = 10)
                assertEquals(1, aliceHistory.size, "Alice must only see her own messages")
                assertEquals("Alice secret receipt at 7-Eleven", aliceHistory.first().content)

                val aliceSearch = repo.searchHistory(aliceId, query = "receipt", limit = 10)
                assertEquals(1, aliceSearch.size, "Alice's FTS search must only return her own matches")
                assertTrue(
                    aliceSearch.first().content.contains("Alice"),
                    "Search results must never leak other principals' content",
                )

                val bobSearch = repo.searchHistory(bobId, query = "secret", limit = 10)
                assertEquals(1, bobSearch.size, "Bob's FTS search must only return his own matches")

                assertEquals(1_000L, repo.getLastMessageTimestamp(aliceId), "Alice's timestamp must reflect only her messages")
                assertEquals(2_000L, repo.getLastMessageTimestamp(bobId), "Bob's timestamp must reflect only his messages")
            }
        }

    @Test
    fun `searchHistory falls back to LIKE when FTS finds no token match`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val userId = "66666666-6666-6666-6666-666666666666"
                repo.appendMessage(userId, userTurn(content = "I saved my receipt from 7-Eleven yesterday"))
                repo.appendMessage(userId, userTurn(content = "Unrelated grocery list"))

                // "receip" is not a whole FTS5 token, so MATCH misses and LIKE %receip% must catch it.
                val results = repo.searchHistory(userId, query = "receip", limit = 10)
                assertEquals(1, results.size, "LIKE fallback must find substring matches FTS5 cannot tokenize")
                assertTrue(results.first().content.contains("receipt"), "LIKE fallback must return the receipt message")

                val quoted = repo.searchHistory(userId, query = "\"receipt\"", limit = 10)
                assertEquals(1, quoted.size, "Quoted FTS tokens must be sanitized and still match the receipt message")

                val allowedContents = setOf("I saved my receipt from 7-Eleven yesterday", "Unrelated grocery list")
                val injection = repo.searchHistory(userId, query = "receipt\" OR \"1\"=\"1", limit = 10)
                assertTrue(
                    injection.all { it.content in allowedContents },
                    "Sanitized adversarial query must execute safely and only return this principal's messages",
                )
                assertEquals(emptyList(), repo.searchHistory(userId, query = "   ", limit = 10), "Blank queries must return no results")
            }
        }

    @Test
    fun `getRecentUncompressed returns chronological unsummarized turns only`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val userId = "77777777-7777-7777-7777-777777777777"
                val ids =
                    (1..5).map { index ->
                        repo.appendMessage(userId, userTurn(content = "message $index", createdAt = 1_000L + index))
                    }
                repo.markMessagesSummarized(userId, upToMessageId = ids[1])

                val recent = repo.getRecentUncompressed(userId, limit = 10)
                assertEquals(3, recent.size, "Summarized messages must be excluded from the uncompressed window")
                assertEquals(listOf(ids[2], ids[3], ids[4]), recent.map { it.id }, "Uncompressed turns must be chronological (oldest first)")

                val limited = repo.getRecentUncompressed(userId, limit = 2)
                assertEquals(listOf(ids[3], ids[4]), limited.map { it.id }, "limit must keep the most recent uncompressed turns")
            }
        }

    @Test
    fun `markMessagesSummarized is scoped and reports affected count`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val aliceId = "88888888-8888-8888-8888-888888888888"
                val bobId = "99999999-9999-9999-9999-999999999999"
                val aliceIds = (1..3).map { repo.appendMessage(aliceId, userTurn(content = "alice $it")) }
                val bobIds = (1..2).map { repo.appendMessage(bobId, userTurn(content = "bob $it")) }

                val marked = repo.markMessagesSummarized(aliceId, upToMessageId = aliceIds[1])
                assertEquals(2, marked, "markMessagesSummarized must report the number of rows it flipped")

                val aliceRecent = repo.getRecentUncompressed(aliceId, limit = 10)
                assertEquals(listOf(aliceIds[2]), aliceRecent.map { it.id }, "Only messages up to the cursor must be marked for Alice")

                val bobRecent = repo.getRecentUncompressed(bobId, limit = 10)
                assertEquals(2, bobRecent.size, "Bob's messages must never be marked by another principal's cursor")
            }
        }

    @Test
    fun `summaries persist and latest summary wins by coverage cursor`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val userId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
                repo.appendMessage(userId, userTurn(content = "first turn"))
                repo.appendMessage(userId, userTurn(content = "second turn"))
                val lastMessageId = repo.appendMessage(userId, userTurn(content = "cover me"))
                assertNull(repo.getLatestSummary(userId), "Fresh principal must have no rolling summary")

                repo.saveSummary(
                    assistantUserId = userId,
                    summaryText = "Older summary",
                    tokenCount = 10,
                    coveredUntilMessageId = lastMessageId - 2,
                )
                repo.saveSummary(
                    assistantUserId = userId,
                    summaryText = "Newer summary",
                    tokenCount = 12,
                    coveredUntilMessageId = lastMessageId,
                )

                val latest = repo.getLatestSummary(userId)
                assertNotNull(latest, "Saved summary must be retrievable")
                assertEquals("Newer summary", latest.summaryText, "Latest summary must win by coveredUntilMessageId")
                assertEquals(lastMessageId, latest.coveredUntilMessageId)
                assertEquals(12, latest.tokenCount)
            }
        }

    @Test
    fun `updateCalibratedTokens persists real usage counts within the principal scope`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val aliceId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
                val bobId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
                val aliceMessageId = repo.appendMessage(aliceId, userTurn(content = "alice message"))
                val bobMessageId = repo.appendMessage(bobId, userTurn(content = "bob message"))

                repo.updateCalibratedTokens(aliceId, aliceMessageId, actualTokens = 77)
                val aliceRecord = repo.listHistory(aliceId, limit = 10).first { it.id == aliceMessageId }
                assertEquals(77, aliceRecord.calibratedTokens, "Calibrated tokens must persist after update")

                // Cross-principal calibration attempt must not touch Bob's row.
                repo.updateCalibratedTokens(bobId, aliceMessageId, actualTokens = 999)
                val aliceRecordAgain = repo.listHistory(aliceId, limit = 10).first { it.id == aliceMessageId }
                assertEquals(77, aliceRecordAgain.calibratedTokens, "Another principal must not overwrite calibrated tokens")

                val bobRecord = repo.listHistory(bobId, limit = 10).first { it.id == bobMessageId }
                assertNull(bobRecord.calibratedTokens, "Bob's calibrated tokens must remain null")
            }
        }

    @Test
    fun `getLastMessageTimestamp returns null for empty history and newest timestamp otherwise`() =
        runTest {
            val (db, repo) = newRepository()
            db.use {
                val userId = "dddddddd-dddd-dddd-dddd-dddddddddddd"
                assertNull(repo.getLastMessageTimestamp(userId), "Empty history must yield null timestamp")
                repo.appendMessage(userId, userTurn(content = "older", createdAt = 5_000L))
                repo.appendMessage(userId, userTurn(content = "newest", createdAt = 9_000L))
                assertEquals(9_000L, repo.getLastMessageTimestamp(userId), "getLastMessageTimestamp must return the newest createdAt")
            }
        }
}
