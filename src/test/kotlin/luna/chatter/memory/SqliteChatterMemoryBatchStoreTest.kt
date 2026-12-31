package luna.chatter.memory

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import luna.core.LunaHost
import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteChatterMemoryBatchStoreTest {
    @TempDir
    lateinit var tempDir: Path

    private class MutableClock(
        private var current: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = current

        fun advanceMinutes(minutes: Long) {
            current = current.plusSeconds(minutes * 60)
        }
    }

    private fun createStore(
        clock: Clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
        heatPromotionConfig: HeatPromotionConfig = HeatPromotionConfig(promoteThreshold = 2.0, hitIncrement = 1.0),
    ): Pair<SqliteChatterMemoryStore, SqliteRuntime> {
        val dbPath = tempDir.resolve("batch-memory-${System.nanoTime()}.db").toString()
        val db = LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = tempDir.resolve("missing-vec0.so").toString())
        return SqliteChatterMemoryStore(
            sqlite = db,
            clock = clock,
            heatPromotionConfig = heatPromotionConfig,
        ) to db
    }

    @Test
    fun `creates partial hot index and uses it for findHotMemories query plan without full scan`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, db) = createStore(clock)
            try {
                store.insertMemory("g1", MemoryScope.USER, "u1", "Alice enjoys espresso.")
                clock.advanceMinutes(15)
                store.search("g1", queryText = "espresso", scope = SearchScope.USER, targetUserId = "u1")

                val indexNames =
                    db.read {
                        jdbcConnection()
                            .prepareStatement(
                                "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'chatter_memories'",
                            ).use { ps ->
                                ps.executeQuery().use { rs ->
                                    buildSet { while (rs.next()) add(rs.getString("name")) }
                                }
                            }
                    }
                assertTrue(indexNames.contains("idx_chatter_memories_hot"), "Expected partial hot index, got: $indexNames")

                val planDetails =
                    db.read {
                        jdbcConnection()
                            .prepareStatement(
                                """
                                EXPLAIN QUERY PLAN
                                SELECT id, guild_id, scope, target_user_id, content, created_at, updated_at, last_accessed_at, expires_at, importance, keywords, heat_score
                                FROM chatter_memories
                                WHERE heat_score > 0.0
                                  AND (expires_at IS NULL OR expires_at > ?)
                                ORDER BY heat_score DESC, updated_at DESC, id DESC
                                """.trimIndent(),
                            ).use { ps ->
                                ps.setLong(1, clock.millis())
                                ps.executeQuery().use { rs ->
                                    buildList { while (rs.next()) add(rs.getString("detail")) }
                                }
                            }
                    }
                val joinedPlan = planDetails.joinToString(" | ")
                assertTrue(
                    joinedPlan.contains("idx_chatter_memories_hot"),
                    "Expected findHotMemories query to use idx_chatter_memories_hot, got: $joinedPlan",
                )
                assertFalse(
                    joinedPlan.contains("USE TEMP B-TREE", ignoreCase = true),
                    "Expected partial index ordering to avoid temp B-tree sort, got: $joinedPlan",
                )
            } finally {
                db.close()
            }
        }

    @Test
    fun `findHotMemories skips SQLite on idle ticks once empty and wakes after retrieval heat increment`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, db) = createStore(clock)

            // Cold start scans once and discovers no hot rows.
            assertTrue(store.findHotMemories(clock.millis()).isEmpty(), "Expected no hot memories on cold empty DB")

            // Close underlying SQLite runtime: idle tick MUST NOT touch SQLite at all.
            db.close()
            assertTrue(
                store.findHotMemories(clock.millis()).isEmpty(),
                "Expected idle findHotMemories to short-circuit with 0 SQLite transactions",
            )

            // Fresh store: verify retrieval hit wakes heat scan after an empty scan.
            val (store2, db2) = createStore(clock)
            try {
                store2.insertMemory("g1", MemoryScope.USER, "u1", "Bob plays guitar every weekend.")
                clock.advanceMinutes(15)
                assertTrue(store2.findHotMemories(clock.millis()).isEmpty(), "Expected no hot memories before retrieval hits")

                repeat(2) {
                    store2.retrieveForTool(
                        AgenticMemoryRetrievalRequest(
                            guildId = "g1",
                            queryText = "guitar",
                            scope = SearchScope.USER,
                            targetUserId = "u1",
                            recencyExcludeMinutes = 0,
                        ),
                    )
                }

                val hot = store2.findHotMemories(clock.millis())
                assertEquals(1, hot.size, "Expected retrieval heat increment to wake findHotMemories scan")
            } finally {
                db2.close()
            }
        }

    @Test
    fun `loadPreInjectionState and touchPreInjected assemble guild-isolated state and update timestamps`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, db) = createStore(clock)
            try {
                val u1 = store.insertUnderstanding("g1", MemoryScope.USER, "101", "tone", "Direct and playful")
                val u2 = store.insertUnderstanding("g1", MemoryScope.USER, "202", "humor", "Dry wit")
                val gU = store.insertUnderstanding("g1", MemoryScope.GUILD, null, "culture", "Late-night coding chats")
                store.insertUnderstanding("g2", MemoryScope.USER, "101", "other_guild", "Should not leak")

                val f1 = store.insertLtmFact("g1", MemoryScope.USER, "101", "Lives in Taipei")
                val gF = store.insertLtmFact("g1", MemoryScope.GUILD, null, "Weekly game night on Friday")
                store.applyRelationshipUpdate("g1", "101", affinityDelta = 15, toneStyle = "warm")
                store.applyRelationshipUpdate("g1", "202", affinityDelta = -10, toneStyle = "reserved")

                val state =
                    store.loadPreInjectionState(
                        PreInjectionLoadRequest(
                            guildId = "g1",
                            speakers =
                                listOf(
                                    PreInjectionSpeakerSpec("101", understandingLimit = 10, coreFactLimit = 8),
                                    PreInjectionSpeakerSpec("202", understandingLimit = 5, coreFactLimit = 4),
                                ),
                            relationshipUserIds = listOf("202"),
                            guildUnderstandingLimit = 8,
                            guildCoreFactLimit = 6,
                        ),
                    )

                assertEquals(setOf("202"), state.relationships.keys, "Should only query requested relationshipUserIds")
                assertEquals(listOf(u1.id), state.userUnderstandings["101"]?.map { it.id })
                assertEquals(listOf(u2.id), state.userUnderstandings["202"]?.map { it.id })
                assertEquals(listOf(gU.id), state.guildUnderstandings.map { it.id })
                assertEquals(listOf(f1.id), state.userCoreFacts["101"]?.map { it.id })
                assertEquals(listOf(gF.id), state.guildCoreFacts.map { it.id })

                clock.advanceMinutes(30)
                val touchedAt = clock.millis()
                store.touchPreInjected(guildId = "g1", understandingIds = listOf(u1.id, gU.id), ltmFactIds = listOf(f1.id))

                val reloadedU = store.listUserUnderstandings("g1", "101").single()
                val reloadedF = store.listUserLtmFacts("g1", "101").single()
                assertEquals(touchedAt, reloadedU.lastAccessedAt)
                assertEquals(touchedAt, reloadedF.lastAccessedAt)

                // Empty touch is a safe no-op even on a closed DB.
                db.close()
                store.touchPreInjected(guildId = "g1", understandingIds = emptyList(), ltmFactIds = emptyList())
            } finally {
                if (!db.isClosed) db.close()
            }
        }

    @Test
    fun `retrieveForTool collapses search, heat recording, and off-screen user context into one transaction`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, db) = createStore(clock)
            try {
                store.insertMemory("g1", MemoryScope.USER, "202", "Bob collects vintage fountain pens")
                val understanding = store.insertUnderstanding("g1", MemoryScope.USER, "202", "hobby", "Passionate stationery nerd")
                val coreFact = store.insertLtmFact("g1", MemoryScope.USER, "202", "Uses Pilot Custom 823 daily")
                clock.advanceMinutes(20)
                val retrievalAt = clock.millis()

                val result =
                    store.retrieveForTool(
                        AgenticMemoryRetrievalRequest(
                            guildId = "g1",
                            queryText = "fountain pens",
                            scope = SearchScope.USER,
                            targetUserId = "202",
                            limit = 5,
                            recencyExcludeMinutes = 0,
                            includeTargetUserContext = true,
                        ),
                    )

                assertEquals(1, result.hits.size)
                assertEquals(listOf(understanding.id), result.userUnderstandings.map { it.id })
                assertEquals(listOf(coreFact.id), result.userLtmFacts.map { it.id })

                val refreshedMem = store.listUserMemories("g1", "202").single()
                assertEquals(retrievalAt, refreshedMem.lastAccessedAt)
                assertTrue(refreshedMem.heatScore > 0.0, "Expected heat_score increment on tool retrieval hit")
                assertEquals(retrievalAt, store.listUserUnderstandings("g1", "202").single().lastAccessedAt)
                assertEquals(retrievalAt, store.listUserLtmFacts("g1", "202").single().lastAccessedAt)

                // Negative boundary: dimension mismatch throws IllegalArgumentException
                assertFailsWith<IllegalArgumentException> {
                    store.retrieveForTool(
                        AgenticMemoryRetrievalRequest(
                            guildId = "g1",
                            queryText = "fountain pens",
                            queryEmbedding = FloatArray(3),
                            scope = SearchScope.USER,
                            targetUserId = "202",
                        ),
                    )
                }

                // Negative boundary: non-positive limit returns empty hits cleanly
                val zeroLimit =
                    store.retrieveForTool(
                        AgenticMemoryRetrievalRequest(
                            guildId = "g1",
                            queryText = "fountain pens",
                            scope = SearchScope.USER,
                            targetUserId = "202",
                            limit = 0,
                            includeTargetUserContext = false,
                        ),
                    )
                assertTrue(zeroLimit.hits.isEmpty(), "Expected empty hits when limit <= 0")
                assertTrue(zeroLimit.userUnderstandings.isEmpty(), "Expected empty understandings when includeTargetUserContext is false")
                assertTrue(zeroLimit.userLtmFacts.isEmpty(), "Expected empty core facts when includeTargetUserContext is false")
            } finally {
                db.close()
            }
        }

    @Test
    fun `loadUnderstandingPatchState and applyUnderstandingAndRelationshipPatch batch multi-speaker reads and writes`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, db) = createStore(clock)
            try {
                store.insertUnderstanding("g1", MemoryScope.USER, "101", "style", "Polite")
                store.insertUnderstanding("g1", MemoryScope.USER, "202", "style", "Joking")
                store.insertUnderstanding("g1", MemoryScope.GUILD, null, "vibe", "Chill")
                store.applyRelationshipUpdate("g1", "101", affinityDelta = 10, toneStyle = "friendly")

                val loaded = store.loadUnderstandingPatchState("g1", listOf("101", "202"))
                assertNull(loaded.relationshipLoadError)
                assertEquals(1, loaded.userUnderstandings["101"]?.size)
                assertEquals(1, loaded.userUnderstandings["202"]?.size)
                assertEquals(1, loaded.guildUnderstandings.size)
                assertEquals(10, loaded.userRelationships["101"]?.affinityScore)

                val applyResult =
                    store.applyUnderstandingAndRelationshipPatch(
                        guildId = "g1",
                        understandingMutations =
                            listOf(
                                UnderstandingMutation.Add("g1", MemoryScope.USER, "202", "topic", "Loves sci-fi"),
                            ),
                        relationshipUpdates =
                            listOf(
                                RelationshipUpdatePatch("101", affinityDelta = 5, toneStyle = "very friendly"),
                                RelationshipUpdatePatch("202", affinityDelta = -5, toneStyle = "teasing"),
                            ),
                    )

                assertNull(applyResult.understandingError)
                assertTrue(applyResult.relationshipErrors.isEmpty(), "Expected no relationship errors on valid batch patch")
                assertEquals(2, store.listUserUnderstandings("g1", "202").size)
                assertEquals(15, store.getUserRelationship("g1", "101").affinityScore)
                assertEquals("very friendly", store.getUserRelationship("g1", "101").toneStyle)
                assertEquals(-5, store.getUserRelationship("g1", "202").affinityScore)
                assertNotNull(store.getUserRelationship("g1", "202"))

                // Empty patch is a safe no-op even on a closed DB.
                db.close()
                val noop =
                    store.applyUnderstandingAndRelationshipPatch(
                        guildId = "g1",
                        understandingMutations = emptyList(),
                        relationshipUpdates = emptyList(),
                    )
                assertNull(noop.understandingError)
                assertTrue(noop.relationshipErrors.isEmpty(), "Expected no relationship errors on empty no-op patch")
            } finally {
                if (!db.isClosed) db.close()
            }
        }

    @Test
    fun `coarse store operations fail open with WARN logs when auxiliary tables fail while preserving primary data`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, db) = createStore(clock)
            val logger = LoggerFactory.getLogger(SqliteChatterMemoryStore::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                store.insertMemory("g1", MemoryScope.USER, "101", "Alice loves matcha tea")
                store.insertUnderstanding("g1", MemoryScope.USER, "101", "style", "Warm and witty")
                clock.advanceMinutes(15)

                // Drop auxiliary tables to trigger real SQLite read/write failures on relationships and ltm_facts.
                db.write {
                    jdbcConnection().createStatement().use { stmt ->
                        stmt.execute("DROP TABLE chatter_relationships;")
                        stmt.execute("DROP TABLE ltm_facts;")
                    }
                }

                val preInject =
                    store.loadPreInjectionState(
                        PreInjectionLoadRequest(
                            guildId = "g1",
                            speakers = listOf(PreInjectionSpeakerSpec("101", understandingLimit = 10, coreFactLimit = 8)),
                            relationshipUserIds = listOf("101"),
                            guildUnderstandingLimit = 8,
                            guildCoreFactLimit = 6,
                        ),
                    )
                assertEquals(1, preInject.userUnderstandings["101"]?.size)
                assertTrue(preInject.relationships.isEmpty(), "Expected empty relationships when chatter_relationships table fails")
                assertTrue(preInject.userCoreFacts["101"].orEmpty().isEmpty(), "Expected empty core facts when ltm_facts table fails")

                val toolResult =
                    store.retrieveForTool(
                        AgenticMemoryRetrievalRequest(
                            guildId = "g1",
                            queryText = "matcha",
                            scope = SearchScope.USER,
                            targetUserId = "101",
                            recencyExcludeMinutes = 0,
                            includeTargetUserContext = true,
                        ),
                    )
                assertEquals(1, toolResult.hits.size)
                assertEquals(1, toolResult.userUnderstandings.size)
                assertTrue(toolResult.userLtmFacts.isEmpty(), "Expected empty tool core facts when ltm_facts table fails")

                val patchState = store.loadUnderstandingPatchState("g1", listOf("101"))
                assertEquals(1, patchState.userUnderstandings["101"]?.size)
                assertNotNull(patchState.relationshipLoadError)

                val patchApply =
                    store.applyUnderstandingAndRelationshipPatch(
                        guildId = "g1",
                        understandingMutations = listOf(UnderstandingMutation.Add("g1", MemoryScope.USER, "101", "tea", "Prefers ceremonial grade")),
                        relationshipUpdates = listOf(RelationshipUpdatePatch("101", affinityDelta = 5, toneStyle = "warm")),
                    )
                assertNull(patchApply.understandingError)
                assertEquals(1, patchApply.relationshipErrors.size)
                assertEquals(2, store.listUserUnderstandings("g1", "101").size, "Relationship write error must not roll back understandings")

                val warns = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                assertTrue(warns.any { it.contains("UserRelationship") }, "Expected WARN for relationship failure, got: $warns")
                assertTrue(warns.any { it.contains("ltm_facts") || it.contains("Core Fact") }, "Expected WARN for ltm_facts failure, got: $warns")
            } finally {
                logger.detachAppender(appender)
                db.close()
            }
        }

    @Test
    fun `applyUnderstandingAndRelationshipPatch rolls back partial understanding batch via SAVEPOINT while preserving relationship updates`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, db) = createStore(clock)
            try {
                val applyResult =
                    store.applyUnderstandingAndRelationshipPatch(
                        guildId = "g1",
                        understandingMutations =
                            listOf(
                                UnderstandingMutation.Add("g1", MemoryScope.USER, "101", "valid", "First valid understanding"),
                                UnderstandingMutation.Add("g1", MemoryScope.USER, "101", "invalid", "   "),
                            ),
                        relationshipUpdates =
                            listOf(
                                RelationshipUpdatePatch("101", affinityDelta = 5, toneStyle = "warm"),
                            ),
                    )

                assertNotNull(applyResult.understandingError)
                assertTrue(applyResult.relationshipErrors.isEmpty(), "Expected relationship updates to succeed independently")
                assertTrue(
                    store.listUserUnderstandings("g1", "101").isEmpty(),
                    "Expected SAVEPOINT rollback so earlier understanding mutation is not partially committed",
                )
                assertEquals(5, store.getUserRelationship("g1", "101").affinityScore)
                assertEquals("warm", store.getUserRelationship("g1", "101").toneStyle)

                val reqA = AgenticMemoryRetrievalRequest(guildId = "g1", queryText = "tea", queryEmbedding = floatArrayOf(1f, 2f))
                val reqB = AgenticMemoryRetrievalRequest(guildId = "g1", queryText = "tea", queryEmbedding = floatArrayOf(1f, 2f))
                assertEquals(reqA, reqB)
                assertEquals(reqA.hashCode(), reqB.hashCode())
            } finally {
                db.close()
            }
        }
}
