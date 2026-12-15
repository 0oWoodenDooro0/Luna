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

class PersonalMemoryStoreTest {
    @TempDir
    lateinit var tempDir: Path

    private suspend fun newStore(): Pair<AssistantDatabase, SqlitePersonalMemoryStore> {
        val db = AssistantDatabase.connect(dbPath = tempDir.resolve("memories-${System.nanoTime()}.db").toString())
        return db to SqlitePersonalMemoryStore(db)
    }

    private fun draft(
        content: String,
        category: String = "preference",
        importance: Int = 5,
    ) = PersonalMemoryDraft(category = category, content = content, source = "user", importance = importance)

    @Test
    fun `saveMemory persists draft fields with defaults and validation`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val userId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
                val saved = store.saveMemory(userId, draft(content = "Prefers window seats on trains"))
                assertTrue(saved.id.isNotBlank(), "Saved memory must have a generated id")
                assertEquals(userId, saved.assistantUserId, "Saved memory must echo the assistantUserId")
                assertEquals("preference", saved.category, "Saved memory must keep the draft category")
                assertEquals("Prefers window seats on trains", saved.content, "Saved memory must keep the draft content")
                assertEquals(5, saved.importance, "Default importance must be 5 when unset")
                assertTrue(saved.createdAt > 0, "createdAt must be stamped")
                assertTrue(saved.updatedAt >= saved.createdAt, "updatedAt must not precede createdAt")

                assertThrows<IllegalArgumentException>("Blank content must be rejected") {
                    store.saveMemory(userId, draft(content = "   "))
                }
                assertThrows<IllegalArgumentException>("Blank category must be rejected") {
                    store.saveMemory(userId, draft(content = "ok", category = " "))
                }
            }
        }

    @Test
    fun `saveMemory clamps importance into the 1 to 10 range`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val userId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
                val high = store.saveMemory(userId, draft(content = "very important fact", importance = 99))
                val low = store.saveMemory(userId, draft(content = "mild fact", importance = -3))
                assertEquals(10, high.importance, "Importance above 10 must clamp to 10")
                assertEquals(1, low.importance, "Importance below 1 must clamp to 1")
            }
        }

    @Test
    fun `saveMemory upserts duplicate category and content instead of inserting twice`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
                store.saveMemory(userId, draft(content = "Vegetarian, no beef", importance = 4))
                val updated = store.saveMemory(userId, draft(content = "Vegetarian, no beef", importance = 9))
                val all = store.listMemories(userId)
                assertEquals(1, all.size, "Duplicate category+content must upsert into one row")
                assertEquals(9, updated.importance, "Upsert must refresh importance")
                assertEquals(9, all.single().importance, "Persisted row must carry the refreshed importance")
            }
        }

    @Test
    fun `listMemories is strictly scoped per assistantUserId and importance ordered`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val alice = "dddddddd-dddd-dddd-dddd-dddddddddddd"
                val bob = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"
                store.saveMemory(alice, draft(content = "alice likes jazz", importance = 3))
                store.saveMemory(alice, draft(content = "alice hates cilantro", importance = 8))
                store.saveMemory(bob, draft(content = "bob likes hiking"))

                val aliceMemories = store.listMemories(alice)
                assertEquals(2, aliceMemories.size, "Alice must see exactly her two memories")
                assertTrue(
                    aliceMemories.all { it.assistantUserId == alice },
                    "Alice's list must not contain Bob's memories",
                )
                assertEquals(
                    "alice hates cilantro",
                    aliceMemories.first().content,
                    "List must order by importance descending",
                )
                assertEquals(1, store.listMemories(bob).size, "Bob must see only his own memory")
            }
        }

    @Test
    fun `forgetMemory soft-deletes, removes from search, and never crosses principals`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val alice = "ffffffff-ffff-ffff-ffff-ffffffffffff"
                val bob = "aaaaaaa1-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
                val aliceMemory = store.saveMemory(alice, draft(content = "alice prefers aisle seats"))
                val bobMemory = store.saveMemory(bob, draft(content = "bob prefers aisle seats"))

                assertTrue(
                    store.forgetMemory(alice, aliceMemory.id),
                    "Owner forgetting their own memory must succeed",
                )
                assertFalse(
                    store.forgetMemory(alice, aliceMemory.id),
                    "Forgetting an already soft-deleted memory must return false",
                )
                assertFalse(
                    store.forgetMemory(alice, bobMemory.id),
                    "Forgetting another principal's memory must fail without deleting it",
                )
                assertTrue(
                    store.listMemories(alice).none { it.id == aliceMemory.id },
                    "Soft-deleted memory must drop out of listMemories",
                )
                assertEquals(
                    1,
                    store.listMemories(bob).size,
                    "Another principal's memory must survive the failed forget attempt",
                )
                assertTrue(
                    store.searchMemories(alice, "aisle seats").none { it.memory.id == aliceMemory.id },
                    "Soft-deleted memory must drop out of FTS search",
                )
                assertNull(
                    store.searchMemories(alice, "aisle seats").firstOrNull { it.memory.id == aliceMemory.id },
                    "Search must not resurrect soft-deleted memories",
                )
            }
        }

    @Test
    fun `searchMemories finds keyword matches via FTS scoped to the principal`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val alice = "11111111-1111-1111-1111-111111111111"
                val bob = "22222222-2222-2222-2222-222222222222"
                store.saveMemory(alice, draft(content = "Prefers window seats on trains"))
                store.saveMemory(bob, draft(content = "Prefers aisle seats on flights"))

                val hits = store.searchMemories(alice, "window seats")
                assertEquals(1, hits.size, "FTS search must find exactly the principal's matching memory")
                assertEquals(
                    "Prefers window seats on trains",
                    hits.single().memory.content,
                    "FTS hit must carry the matching memory content",
                )
                assertTrue(
                    hits.single().score > 0.0,
                    "Hybrid/FTS hits must carry a positive relevance score",
                )
                assertTrue(
                    store.searchMemories(bob, "window seats").isEmpty(),
                    "Bob must not retrieve Alice's memory",
                )
            }
        }

    @Test
    fun `searchMemories falls back to LIKE for non-tokenizable partial queries`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val userId = "33333333-3333-3333-3333-333333333333"
                store.saveMemory(userId, draft(content = "Loves hiking in the Norwegian mountains"))

                val hits = store.searchMemories(userId, "hik")
                assertTrue(
                    hits.any { it.memory.content.contains("hiking") },
                    "LIKE fallback must recover partial-word matches FTS5 cannot tokenize",
                )
            }
        }

    @Test
    fun `searchMemories returns empty for blank queries and respects the limit`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                val userId = "44444444-4444-4444-4444-444444444444"
                repeat(5) { index -> store.saveMemory(userId, draft(content = "fact number $index about trains")) }
                assertTrue(
                    store.searchMemories(userId, "   ").isEmpty(),
                    "Blank queries must return no hits",
                )
                assertEquals(
                    2,
                    store.searchMemories(userId, "trains", limit = 2).size,
                    "Search must respect the requested limit",
                )
            }
        }

    @Test
    fun `searchMemories fails open with embeddings when vector search is unavailable`() =
        runTest {
            val (db, store) = newStore()
            db.use {
                assertFalse(
                    db.isVectorSearchAvailable,
                    "Test database must run without the vec0 extension",
                )
                val userId = "55555555-5555-5555-5555-555555555555"
                store.saveMemory(userId, draft(content = "Prefers window seats on trains"))

                val embedding = FloatArray(AssistantDatabase.DEFAULT_EMBEDDING_DIMENSIONS) { 0.01f * it }
                val hits = store.searchMemories(userId, "window seats", queryEmbedding = embedding)
                assertEquals(
                    1,
                    hits.size,
                    "Vector-unavailable databases must fail open to FTS5-only results",
                )

                val savedWithEmbedding =
                    store.saveMemory(
                        userId,
                        draft(content = "Prefers aisle seats on flights"),
                        embedding = embedding,
                    )
                assertNotNull(savedWithEmbedding, "Saving with an embedding must still succeed without vec0")
            }
        }

    @Test
    fun `MemoryRrfMerger fuses lexical and vector ranks with reciprocal rank fusion`() {
        val m1 = memoryRecord("m1", "first")
        val m2 = memoryRecord("m2", "second")
        val m3 = memoryRecord("m3", "third")
        val ftsHits = listOf(m1, m2, m3).map { PersonalMemoryHit(it, score = 1.0) }
        val vecHits = listOf(m3, m1).map { PersonalMemoryHit(it, score = 0.9) }

        val merged = MemoryRrfMerger.merge(ftsHits, vecHits, limit = 3)

        assertEquals(3, merged.size, "RRF merge must keep every distinct candidate")
        assertEquals("m1", merged[0].memory.id, "m1 (ranked in both lists) must win")
        assertEquals("m3", merged[1].memory.id, "m3 must outrank FTS-only m2")
        assertEquals("m2", merged[2].memory.id, "FTS-only m2 must rank last")

        val expectedM1 = 1.0 / (MemoryRrfMerger.RRF_K + 1) + 1.0 / (MemoryRrfMerger.RRF_K + 2)
        assertEquals(expectedM1, merged[0].score, 1e-9, "Merged score must equal the RRF sum for m1")
    }

    @Test
    fun `MemoryRrfMerger respects the limit and empty inputs`() {
        val m1 = memoryRecord("m1", "first")
        val m2 = memoryRecord("m2", "second")
        val merged =
            MemoryRrfMerger.merge(
                ftsHits = listOf(PersonalMemoryHit(m1, 1.0), PersonalMemoryHit(m2, 1.0)),
                vecHits = emptyList(),
                limit = 1,
            )
        assertEquals(1, merged.size, "Merge must truncate to the requested limit")
        assertTrue(
            MemoryRrfMerger.merge(emptyList(), emptyList(), limit = 5).isEmpty(),
            "Empty candidate lists must merge to an empty result",
        )
    }

    private fun memoryRecord(
        id: String,
        content: String,
    ) = PersonalMemoryRecord(
        id = id,
        assistantUserId = "test-principal",
        category = "preference",
        content = content,
        source = "user",
        importance = 5,
        createdAt = 1L,
        updatedAt = 1L,
    )
}
