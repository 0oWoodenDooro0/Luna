package luna.assistant.memory

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import luna.assistant.db.AssistantDatabase
import luna.sqlite.SqliteRuntime
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MemoryDistillerTest {
    private lateinit var tempDir: Path
    private lateinit var db: AssistantDatabase

    @BeforeTest
    fun setUp() {
        tempDir =
            java.nio.file.Files
                .createTempDirectory("luna-distiller-test")
                .createDirectories()
        db = AssistantDatabase.connect(dbPath = tempDir.resolve("assistant.db").toString())
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    private class FakeExtractor(
        private val facts: List<ExtractedFact> = emptyList(),
        private val shouldThrow: Boolean = false,
    ) : MemoryExtractor {
        var callCount: Int = 0
            private set

        override suspend fun extractFacts(turns: List<ConversationRecord>): List<ExtractedFact> {
            callCount++
            if (shouldThrow) throw IllegalStateException("extractor boom")
            return facts
        }
    }

    @Test
    fun `distillNow extracts facts from recent turns and persists them`() =
        runTest {
            val repository = SqliteConversationRepository(db.sqlite)
            val store = SqlitePersonalMemoryStore(db)
            repository.appendMessage(
                USER,
                ConversationTurnDraft(
                    sessionId = "session-1",
                    channel = "test",
                    role = MessageRole.USER,
                    content = "I love hiking in the Norwegian mountains",
                ),
            )
            val extractor =
                FakeExtractor(
                    facts =
                        listOf(
                            ExtractedFact(
                                category = "preference",
                                content = "Loves hiking in Norwegian mountains",
                                importance = 7,
                            ),
                        ),
                )
            val distiller = MemoryDistiller(repository, store, extractor)

            val saved = distiller.distillNow(USER)

            assertEquals(1, saved, "distillNow should persist the extracted fact")
            val memories = store.listMemories(USER)
            assertEquals(1, memories.size, "one memory should exist")
            assertEquals("preference", memories.first().category, "category should round-trip")
            assertEquals(7, memories.first().importance, "importance should round-trip")
        }

    @Test
    fun `distillNow with no turns skips the extractor`() =
        runTest {
            val repository = SqliteConversationRepository(db.sqlite)
            val store = SqlitePersonalMemoryStore(db)
            val extractor = FakeExtractor(facts = listOf(ExtractedFact("preference", "x")))
            val distiller = MemoryDistiller(repository, store, extractor)

            val saved = distiller.distillNow(USER)

            assertEquals(0, saved, "no turns should yield zero facts")
            assertEquals(0, extractor.callCount, "extractor should not run without turns")
        }

    @Test
    fun `distillNow fails open when the extractor throws`() =
        runTest {
            val repository = SqliteConversationRepository(db.sqlite)
            val store = SqlitePersonalMemoryStore(db)
            repository.appendMessage(
                USER,
                ConversationTurnDraft(
                    sessionId = "session-1",
                    channel = "test",
                    role = MessageRole.USER,
                    content = "hello",
                ),
            )
            val distiller = MemoryDistiller(repository, store, FakeExtractor(shouldThrow = true))

            val saved = distiller.distillNow(USER)

            assertEquals(0, saved, "extractor failure should degrade to zero saved facts")
            assertEquals(0, store.listMemories(USER).size, "no memories should be persisted on failure")
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `scheduleDistillation coalesces repeated schedules within the debounce window`() =
        runTest {
            val repository = SqliteConversationRepository(db.sqlite)
            val store = SqlitePersonalMemoryStore(db)
            repository.appendMessage(
                USER,
                ConversationTurnDraft(
                    sessionId = "session-1",
                    channel = "test",
                    role = MessageRole.USER,
                    content = "I prefer window seats",
                ),
            )
            val extractor = FakeExtractor(facts = listOf(ExtractedFact("preference", "Prefers window seats")))
            val scope = CoroutineScope(coroutineContext)
            val distiller = MemoryDistiller(repository, store, extractor, debounceMs = DEBOUNCE_MS, scope = scope)

            val first = distiller.scheduleDistillation(USER)
            val second = distiller.scheduleDistillation(USER)

            assertEquals(1, distiller.pendingPrincipalCount, "repeated schedules should stay one entry")
            testScheduler.advanceTimeBy(DEBOUNCE_MS + 1)
            second?.join()

            assertEquals(1, extractor.callCount, "debounced schedules should run extraction once")
            assertEquals(1, store.listMemories(USER).size, "the extracted fact should be persisted")
            assertEquals(0, distiller.pendingPrincipalCount, "completed entries should be removed")
            assertTrue(first == null || first.isCancelled, "the superseded schedule should be cancelled")
        }

    @Test
    fun `pending map stays bounded under many principals`() {
        val repository = SqliteConversationRepository(db.sqlite)
        val store = SqlitePersonalMemoryStore(db)
        val distiller =
            MemoryDistiller(repository, store, FakeExtractor(), debounceMs = 60_000)

        var scheduled = 0
        for (index in 0 until MemoryDistiller.MAX_PRINCIPALS + 25) {
            if (distiller.scheduleDistillation("principal-$index") != null) {
                scheduled++
            }
        }

        assertTrue(
            distiller.pendingPrincipalCount <= MemoryDistiller.MAX_PRINCIPALS,
            "pending map should stay bounded at $MemoryDistiller.MAX_PRINCIPALS",
        )
        assertEquals(MemoryDistiller.MAX_PRINCIPALS, scheduled, "extra schedules beyond the cap should be skipped")
    }

    private companion object {
        const val USER = "user-distiller"
        const val DEBOUNCE_MS = 60_000L
    }
}
