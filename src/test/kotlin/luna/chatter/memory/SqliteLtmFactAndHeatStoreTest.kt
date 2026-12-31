package luna.chatter.memory

import kotlinx.coroutines.test.runTest
import luna.config.ConfigValidationException
import luna.config.EnvReader
import luna.core.LunaHost
import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqliteLtmFactAndHeatStoreTest {
    @TempDir
    lateinit var tempDir: Path

    private val openedRuntimes = mutableListOf<SqliteRuntime>()

    @AfterEach
    fun tearDown() {
        openedRuntimes.forEach { it.close() }
        openedRuntimes.clear()
    }

    private class MutableClock(
        private var current: Instant,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId) = this

        override fun instant(): Instant = current

        fun advanceMinutes(minutes: Long) {
            current = current.plusSeconds(minutes * 60)
        }

        fun advanceDays(days: Long) {
            current = current.plusSeconds(days * 86_400L)
        }
    }

    private fun createStore(
        clock: Clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
        heatPromotionConfig: HeatPromotionConfig = HeatPromotionConfig(),
    ): Pair<SqliteChatterMemoryStore, SqliteRuntime> {
        val dbPath = tempDir.resolve("heat-ltm-${System.nanoTime()}.db").toString()
        val db = LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = tempDir.resolve("missing-vec0.so").toString()).also { openedRuntimes += it }
        val store =
            SqliteChatterMemoryStore(
                sqlite = db,
                clock = clock,
                heatPromotionConfig = heatPromotionConfig,
            )
        return store to db
    }

    @Test
    fun `HeatPromotionConfig parses valid overrides and rejects invalid bounds`() =
        runTest {
            val defaults = ChatterMemoryConfig.from(EnvReader.of()).heatPromotion
            assertEquals(1.0, defaults.hitIncrement, 1e-9)
            assertEquals(7.0, defaults.decayHalfLifeDays, 1e-9)
            assertEquals(3.0, defaults.promoteThreshold, 1e-9)
            assertEquals(20, defaults.maxLtmFactsPerUser)
            assertEquals(30, defaults.maxLtmFactsPerGuild)

            val overridden =
                ChatterMemoryConfig
                    .from(
                        EnvReader.of(
                            "CHATTER_MEMORY_HEAT_HIT_INCREMENT" to "1.5",
                            "CHATTER_MEMORY_HEAT_DECAY_HALF_LIFE_DAYS" to "14.0",
                            "CHATTER_MEMORY_HEAT_PROMOTE_THRESHOLD" to "4.5",
                            "CHATTER_MEMORY_MAX_LTM_FACTS_PER_USER" to "25",
                            "CHATTER_MEMORY_MAX_LTM_FACTS_PER_GUILD" to "40",
                        ),
                    ).heatPromotion
            assertEquals(1.5, overridden.hitIncrement, 1e-9)
            assertEquals(14.0, overridden.decayHalfLifeDays, 1e-9)
            assertEquals(4.5, overridden.promoteThreshold, 1e-9)
            assertEquals(25, overridden.maxLtmFactsPerUser)
            assertEquals(40, overridden.maxLtmFactsPerGuild)

            assertThrows<ConfigValidationException> {
                ChatterMemoryConfig.from(EnvReader.of("CHATTER_MEMORY_HEAT_HIT_INCREMENT" to "0"))
            }
            assertThrows<ConfigValidationException> {
                ChatterMemoryConfig.from(EnvReader.of("CHATTER_MEMORY_HEAT_DECAY_HALF_LIFE_DAYS" to "-1"))
            }
            assertThrows<ConfigValidationException> {
                ChatterMemoryConfig.from(EnvReader.of("CHATTER_MEMORY_HEAT_PROMOTE_THRESHOLD" to "0"))
            }
            assertThrows<ConfigValidationException> {
                ChatterMemoryConfig.from(EnvReader.of("CHATTER_MEMORY_MAX_LTM_FACTS_PER_USER" to "0"))
            }
            assertThrows<ConfigValidationException> {
                ChatterMemoryConfig.from(EnvReader.of("CHATTER_MEMORY_MAX_LTM_FACTS_PER_GUILD" to "0"))
            }
        }

    @Test
    fun `MemoryHeatCalculator applies exact half-life decay and bounded ranking boost`() =
        runTest {
            val t0 = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
            val sevenDaysLater = t0 + 7L * 86_400_000L
            val fourteenDaysLater = t0 + 14L * 86_400_000L

            assertEquals(2.0, MemoryHeatCalculator.computeDecayedHeat(4.0, t0, sevenDaysLater, halfLifeDays = 7.0), 1e-9)
            assertEquals(1.0, MemoryHeatCalculator.computeDecayedHeat(4.0, t0, fourteenDaysLater, halfLifeDays = 7.0), 1e-9)
            assertEquals(3.0, MemoryHeatCalculator.computeNextHeat(4.0, t0, sevenDaysLater, halfLifeDays = 7.0, hitIncrement = 1.0), 1e-9)
            assertEquals(1.0, MemoryHeatCalculator.computeRankingMultiplier(0.0, promoteThreshold = 3.0), 1e-9)
            assertEquals(1.075, MemoryHeatCalculator.computeRankingMultiplier(1.5, promoteThreshold = 3.0), 1e-9)
            assertEquals(1.15, MemoryHeatCalculator.computeRankingMultiplier(10.0, promoteThreshold = 3.0), 1e-9)
        }

    @Test
    fun `migrates legacy chatter_memories adding heat_score and creates pure-relational ltm_facts`() =
        runTest {
            val dbPath = tempDir.resolve("legacy-heat-migrate-${System.nanoTime()}.db").toString()
            val db = LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = tempDir.resolve("missing-vec0.so").toString()).also { openedRuntimes += it }
            val t0 = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()

            db.writeBlocking {
                val conn = jdbcConnection()
                conn.createStatement().use { stmt ->
                    stmt.execute(
                        """
                        CREATE TABLE chatter_memories (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            guild_id TEXT NOT NULL,
                            scope TEXT NOT NULL CHECK(scope IN ('user', 'guild')),
                            target_user_id TEXT,
                            content TEXT NOT NULL,
                            created_at INTEGER NOT NULL,
                            updated_at INTEGER NOT NULL,
                            last_accessed_at INTEGER NOT NULL,
                            expires_at INTEGER,
                            importance INTEGER NOT NULL DEFAULT 3 CHECK(importance BETWEEN 1 AND 5),
                            keywords TEXT NOT NULL DEFAULT ''
                        );
                        """.trimIndent(),
                    )
                    stmt.execute(
                        "INSERT INTO chatter_memories(" +
                            "guild_id, scope, target_user_id, content, created_at, updated_at, last_accessed_at, expires_at, importance, keywords" +
                            ") VALUES ('g1', 'user', 'u1', 'Alice loves ramen', $t0, $t0, $t0, NULL, 3, 'ramen');",
                    )
                }
            }

            val store = SqliteChatterMemoryStore(sqlite = db, clock = MutableClock(Instant.parse("2026-01-02T00:00:00Z")))
            val migrated = store.listUserMemories("g1", "u1")
            assertEquals(1, migrated.size)
            assertEquals(0.0, migrated.single().heatScore, 1e-9)

            db.writeBlocking {
                val conn = jdbcConnection()
                val ltmCols =
                    conn.createStatement().use { stmt ->
                        stmt.executeQuery("PRAGMA table_info(ltm_facts)").use { rs ->
                            buildSet { while (rs.next()) add(rs.getString("name")) }
                        }
                    }
                assertEquals(
                    setOf("id", "guild_id", "scope", "target_user_id", "content", "created_at", "updated_at", "last_accessed_at"),
                    ltmCols,
                )
            }
        }

    @Test
    fun `search hit updates heat_score with exponential decay and skips increment when updateLastAccessed is false`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, _) = createStore(clock = clock)

            val inserted =
                store.insertMemory(
                    guildId = "g1",
                    scope = MemoryScope.USER,
                    targetUserId = "u1",
                    content = "Alice plays Monster Hunter Wilds every Friday.",
                    keywords = "Monster Hunter Wilds",
                )
            assertEquals(0.0, inserted.heatScore, 1e-9)

            clock.advanceMinutes(15)
            // Internal distillation search (updateLastAccessed = false) must NOT change heat_score
            val silentHits =
                store.search(
                    guildId = "g1",
                    queryText = "Monster Hunter",
                    scope = SearchScope.USER,
                    targetUserId = "u1",
                    updateLastAccessed = false,
                )
            assertEquals(1, silentHits.size)
            assertEquals(0.0, store.listUserMemories("g1", "u1").single().heatScore, 1e-9)

            // First retrieval hit -> heat = 1.0
            val hit1 =
                store.search(
                    guildId = "g1",
                    queryText = "Monster Hunter",
                    scope = SearchScope.USER,
                    targetUserId = "u1",
                    updateLastAccessed = true,
                )
            assertEquals(1, hit1.size)
            val afterHit1 = store.listUserMemories("g1", "u1").single()
            assertEquals(1.0, afterHit1.heatScore, 1e-9)
            assertEquals(clock.millis(), afterHit1.lastAccessedAt)

            // Second immediate retrieval hit -> heat = 2.0
            store.search(
                guildId = "g1",
                queryText = "Monster Hunter",
                scope = SearchScope.USER,
                targetUserId = "u1",
                updateLastAccessed = true,
            )
            assertEquals(2.0, store.listUserMemories("g1", "u1").single().heatScore, 1e-9)

            // Advance 7 days (1 half-life): prior 2.0 decays to 1.0, then +1.0 => 2.0
            clock.advanceDays(7)
            store.search(
                guildId = "g1",
                queryText = "Monster Hunter",
                scope = SearchScope.USER,
                targetUserId = "u1",
                updateLastAccessed = true,
            )
            assertEquals(2.0, store.listUserMemories("g1", "u1").single().heatScore, 1e-6)
        }

    @Test
    fun `decayed heat boosts RRF ranking and findHotMemories filters by live decayed heat and expiration`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, _) =
                createStore(
                    clock = clock,
                    heatPromotionConfig = HeatPromotionConfig(promoteThreshold = 2.5, decayHalfLifeDays = 7.0),
                )
            val nowMs = clock.millis()

            val hotRecord =
                ChatterMemoryRecord(1L, "g1", MemoryScope.USER, "u1", "Hot fact", nowMs, nowMs, nowMs, importance = 3, heatScore = 3.0)
            val coldRecord =
                ChatterMemoryRecord(2L, "g1", MemoryScope.USER, "u1", "Cold fact", nowMs, nowMs, nowMs, importance = 3, heatScore = 0.0)
            val ranked =
                ChatterMemoryRrfRanker.fuseCandidatesWithRrf(
                    lexicalCandidates = listOf(coldRecord),
                    vectorCandidates = listOf(SqliteChatterMemoryStore.VectorCandidate(hotRecord, cosineSimilarity = 0.85)),
                    scoreCutoff = 0.55,
                    limit = 5,
                    nowMs = nowMs,
                )
            assertEquals(listOf(1L, 2L), ranked.map { it.memory.id })
            assertTrue(ranked[0].score > ranked[1].score, "Hot memory should outrank cold memory at equal RRF")

            // Insert durable and expiring memories and heat both 3 times
            val durable =
                store.insertMemory(
                    guildId = "g1",
                    scope = MemoryScope.USER,
                    targetUserId = "u1",
                    content = "Alice works as an indie pixel artist.",
                )
            val expiring =
                store.insertMemory(
                    guildId = "g1",
                    scope = MemoryScope.USER,
                    targetUserId = "u1",
                    content = "Alice has a pixel art booth tomorrow.",
                    expiresAt = clock.millis() + 2L * 86_400_000L,
                )
            clock.advanceMinutes(15)
            repeat(3) {
                store.search(guildId = "g1", queryText = "pixel", scope = SearchScope.USER, targetUserId = "u1")
            }

            val hotNow = store.findHotMemories(nowMs = clock.millis(), limit = 10)
            assertEquals(setOf(durable.id, expiring.id), hotNow.map { it.id }.toSet())

            // Advance 3 days: expiring row is expired; durable row decayed 3 * 2^(-3/7) ~= 2.229 < 2.5
            clock.advanceDays(3)
            val hotAfterDecay = store.findHotMemories(nowMs = clock.millis(), limit = 10)
            assertTrue(hotAfterDecay.isEmpty(), "Decayed and expired rows should no longer qualify for promotion")
        }

    @Test
    fun `applyHeatPromotion atomically updates ltm_facts enforces LRU caps and deletes promoted source rows`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val (store, _) =
                createStore(
                    clock = clock,
                    heatPromotionConfig = HeatPromotionConfig(maxLtmFactsPerUser = 2, maxLtmFactsPerGuild = 2),
                )

            val src1 = store.insertMemory("g1", MemoryScope.USER, "u1", "Alice loves matcha lattes.")
            val src2 = store.insertMemory("g1", MemoryScope.USER, "u1", "Alice prefers oat milk in matcha.")
            val untouched = store.insertMemory("g1", MemoryScope.USER, "u1", "Alice visited Kyoto once.")

            val existing1 = store.insertLtmFact("g1", MemoryScope.USER, "u1", "Alice lives in Taipei.")
            clock.advanceMinutes(5)
            val existing2 = store.insertLtmFact("g1", MemoryScope.USER, "u1", "Alice speaks Japanese.")
            clock.advanceMinutes(5)
            // Touch existing1 so existing2 becomes the LRU victim when a 3rd user fact is added
            store.touchPreInjected("g1", understandingIds = emptyList(), ltmFactIds = listOf(existing1.id))
            clock.advanceMinutes(5)

            store.applyHeatPromotion(
                mutations =
                    listOf(
                        LtmFactMutation.Add(
                            guildId = "g1",
                            scope = MemoryScope.USER,
                            targetUserId = "u1",
                            content = "Alice loves oat-milk matcha lattes.",
                        ),
                    ),
                promotedMemoryIds = listOf(src1.id, src2.id),
                guildId = "g1",
            )

            val remainingMemories = store.listUserMemories("g1", "u1")
            assertEquals(listOf(untouched.id), remainingMemories.map { it.id })

            val ltmFacts = store.listUserLtmFacts("g1", "u1")
            assertEquals(2, ltmFacts.size)
            assertTrue(ltmFacts.any { it.content == "Alice loves oat-milk matcha lattes." }, "Expected promoted fact in ltm_facts")
            assertTrue(ltmFacts.any { it.id == existing1.id }, "Expected recently touched fact to survive LRU eviction")
            assertFalse(ltmFacts.any { it.id == existing2.id }, "Expected least-recently-used fact to be evicted")

            // Ownership & guild isolation checks on deleteOwnedUserLtmFact / deleteAllOwnedUserLtmFacts
            assertFalse(
                store.deleteOwnedUserLtmFact(ltmFacts.first().id, guildId = "g2", userId = "u1"),
                "Cross-guild delete must fail",
            )
            assertFalse(
                store.deleteOwnedUserLtmFact(ltmFacts.first().id, guildId = "g1", userId = "u2"),
                "Cross-user delete must fail",
            )
            assertTrue(
                store.deleteOwnedUserLtmFact(ltmFacts.first().id, guildId = "g1", userId = "u1"),
                "Owner delete in same guild must succeed",
            )
            assertEquals(1, store.deleteAllOwnedUserLtmFacts("g1", "u1"))
            assertTrue(store.listUserLtmFacts("g1", "u1").isEmpty(), "Expected all user ltm_facts to be cleared")
        }
}
