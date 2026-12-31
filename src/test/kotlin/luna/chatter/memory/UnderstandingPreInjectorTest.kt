package luna.chatter.memory

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import luna.core.LunaHost
import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnderstandingPreInjectorTest {
    @TempDir
    lateinit var tempDir: Path

    private val openedRuntimes = mutableListOf<SqliteRuntime>()

    @AfterEach
    fun tearDown() {
        openedRuntimes.forEach { it.close() }
        openedRuntimes.clear()
    }

    private fun createStoreWithDb(
        clock: Clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
    ): Pair<SqliteChatterMemoryStore, SqliteRuntime> {
        val dbPath = tempDir.resolve("pre-injector-${System.nanoTime()}.db").toString()
        val db =
            LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = tempDir.resolve("missing-vec0.so").toString()).also {
                openedRuntimes += it
            }
        return SqliteChatterMemoryStore(sqlite = db, clock = clock) to db
    }

    private fun createStore(clock: Clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)): SqliteChatterMemoryStore =
        createStoreWithDb(clock).first

    @Test
    fun `pre-injects author up to 10, up to 2 other recent human speakers up to 5 each, and guild up to 8 while touching accessed ids`() =
        runTest {
            val mutableClock =
                object : Clock() {
                    var now: Instant = Instant.parse("2026-01-01T00:00:00Z")

                    override fun getZone() = ZoneOffset.UTC

                    override fun withZone(zone: java.time.ZoneId) = this

                    override fun instant(): Instant = now
                }
            val store = createStore(mutableClock)

            // Author 101: 12 entries -> expect max 10
            repeat(12) { idx ->
                store.insertUnderstanding("1001", MemoryScope.USER, "101", "author_s$idx", "a$idx")
            }
            // Other speaker 202 (recent): 6 entries -> expect max 5
            repeat(6) { idx ->
                store.insertUnderstanding("1001", MemoryScope.USER, "202", "b_s$idx", "b$idx")
            }
            // Other speaker 303 (recent): 6 entries -> expect max 5
            repeat(6) { idx ->
                store.insertUnderstanding("1001", MemoryScope.USER, "303", "c_s$idx", "c$idx")
            }
            // Older speaker 404 (3rd other speaker): should NOT be included (cap 2 other speakers)
            store.insertUnderstanding("1001", MemoryScope.USER, "404", "old_speaker", "should not inject")
            // Bot speaker 505 and Luna 606: should NOT be included
            store.insertUnderstanding("1001", MemoryScope.USER, "505", "bot_speaker", "bot should not inject")
            store.insertUnderstanding("1001", MemoryScope.USER, "606", "luna_speaker", "luna should not inject")
            // Guild: 10 entries -> expect max 8
            repeat(10) { idx ->
                store.insertUnderstanding("1001", MemoryScope.GUILD, null, "guild_s$idx", "g$idx")
            }

            mutableClock.now = Instant.parse("2026-01-02T00:00:00Z")

            val transcript =
                """
                Dave (uid:404): 很久以前的話
                Helper [BOT] (uid:505): 機器人訊息
                Luna (uid:606): 我剛才說過了
                Bob (uid:202): 哈囉
                Charlie (uid:303): 安安
                Alice (uid:101): 大家今天好嗎
                """.trimIndent()

            val injector = UnderstandingPreInjector(memoryStore = store, maxChars = 4000)
            val section = injector.buildPreInjectionSection(guildId = "1001", authorId = "101", transcript = transcript)

            assertNotNull(section)
            assertTrue(section.contains("uid:101"), "Expected triggering author uid:101 in section")
            assertTrue(section.contains("uid:202"), "Expected recent speaker uid:202 in section")
            assertTrue(section.contains("uid:303"), "Expected recent speaker uid:303 in section")
            assertFalse(section.contains("should not inject"), "Expected 3rd older speaker to be excluded")
            assertFalse(section.contains("bot should not inject"), "Expected [BOT] speaker to be excluded")
            assertFalse(section.contains("luna should not inject"), "Expected Luna speaker to be excluded")

            val authorLines = section.lines().count { it.startsWith("- author_s") }
            val bobLines = section.lines().count { it.startsWith("- b_s") }
            val charlieLines = section.lines().count { it.startsWith("- c_s") }
            val guildLines = section.lines().count { it.startsWith("- guild_s") }
            assertEquals(10, authorLines)
            assertEquals(5, bobLines)
            assertEquals(5, charlieLines)
            assertEquals(8, guildLines)

            val touchedAtMs = mutableClock.instant().toEpochMilli()
            val authorTouchedCount = store.listUserUnderstandings("1001", "101").count { it.lastAccessedAt == touchedAtMs }
            val guildTouchedCount = store.listGuildUnderstandings("1001").count { it.lastAccessedAt == touchedAtMs }
            assertEquals(10, authorTouchedCount)
            assertEquals(8, guildTouchedCount)
        }

    @Test
    fun `truncates entries cleanly at soft character budget without exceeding maxChars`() =
        runTest {
            val store = createStore()
            repeat(8) { idx ->
                store.insertUnderstanding(
                    guildId = "1001",
                    scope = MemoryScope.USER,
                    targetUserId = "101",
                    subject = "習慣$idx",
                    content = "這是一段比較長的社群印象描述文字用來測試字元上限截斷行為_$idx".repeat(2),
                )
            }
            store.insertUnderstanding(
                guildId = "1001",
                scope = MemoryScope.GUILD,
                targetUserId = null,
                subject = "群組梗",
                content = "週五固定開咖啡團",
            )

            val injector = UnderstandingPreInjector(memoryStore = store, maxChars = 250)
            val section =
                injector.buildPreInjectionSection(
                    guildId = "1001",
                    authorId = "101",
                    transcript = "Alice (uid:101): hi",
                )

            assertNotNull(section)
            assertTrue(section.length <= 250, "Expected section length <= 250, got ${section.length}: $section")
            assertFalse(section.contains("週五固定開咖啡團"), "Guild section beyond budget should be truncated")
        }

    @Test
    fun `fails open with warning log when SQLite understanding lookup throws`() =
        runTest {
            val logger = LoggerFactory.getLogger(UnderstandingPreInjector::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val baseStore = createStore()
                val failingStore =
                    object : ChatterMemoryStore by baseStore {
                        override suspend fun loadPreInjectionState(request: PreInjectionLoadRequest): PreInjectionState =
                            throw IllegalStateException("sqlite disk io error")
                    }

                val injector = UnderstandingPreInjector(memoryStore = failingStore)
                val section =
                    injector.buildPreInjectionSection(
                        guildId = "1001",
                        authorId = "101",
                        transcript = "Alice (uid:101): hi",
                    )

                assertNull(section)
                val warnMessages = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                assertTrue(
                    warnMessages.any { it.contains("UnderstandingPreInjector") || it.contains("Social Understanding") },
                    "Expected WARN log on SQLite failure, got: $warnMessages",
                )
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `prioritizes human users mentioned in latest message ahead of older bystander speakers within count and budget limits`() =
        runTest {
            val store = createStore()
            // Author 101
            store.insertUnderstanding("1001", MemoryScope.USER, "101", "author_note", "愛喝拿鐵")
            // Older bystanders 202, 303 in Working Memory Window
            store.insertUnderstanding("1001", MemoryScope.USER, "202", "bystander_bob", "舊群友 Bob 印象")
            store.insertUnderstanding("1001", MemoryScope.USER, "303", "bystander_charlie", "舊群友 Charlie 印象")
            // Mentioned users 404, 505 in latest message (never spoke in transcript)
            repeat(6) { idx ->
                store.insertUnderstanding("1001", MemoryScope.USER, "404", "dave_s$idx", "被提及 Dave 印象 $idx")
            }
            store.insertUnderstanding("1001", MemoryScope.USER, "505", "eve_note", "被提及 Eve 印象")

            val transcript =
                """
                Bob (uid:202): 早安
                Charlie (uid:303): 午安
                Alice (uid:101): 找一下 @Dave (uid:404) 跟 @Eve (uid:505) 討論這件事
                """.trimIndent()

            val injector = UnderstandingPreInjector(memoryStore = store, maxChars = 4000)
            val section = injector.buildPreInjectionSection(guildId = "1001", authorId = "101", transcript = transcript)

            assertNotNull(section)
            assertTrue(section.contains("uid:404"), "Expected mentioned user uid:404 in section")
            assertTrue(section.contains("uid:505"), "Expected mentioned user uid:505 in section")
            assertFalse(section.contains("bystander_bob"), "Expected older bystander Bob to be displaced by 2 mentioned users")
            assertFalse(section.contains("bystander_charlie"), "Expected older bystander Charlie to be displaced by 2 mentioned users")
            assertEquals(5, section.lines().count { it.startsWith("- dave_s") }, "Expected per-speaker entry cap of 5")
        }

    @Test
    fun `fills remaining speaker slots with recent bystanders when latest message mentions only one human user`() =
        runTest {
            val store = createStore()
            store.insertUnderstanding("1001", MemoryScope.USER, "202", "bystander_bob", "較早 Bob")
            store.insertUnderstanding("1001", MemoryScope.USER, "303", "bystander_charlie", "較近 Charlie")
            store.insertUnderstanding("1001", MemoryScope.USER, "404", "mentioned_dave", "被提及 Dave")

            val transcript =
                """
                Bob (uid:202): 較早發言
                Charlie (uid:303): 較近發言
                Alice (uid:101): @Dave (uid:404) 來看看
                """.trimIndent()

            val injector = UnderstandingPreInjector(memoryStore = store, maxChars = 4000)
            val section = injector.buildPreInjectionSection(guildId = "1001", authorId = "101", transcript = transcript)

            assertNotNull(section)
            assertTrue(section.contains("mentioned_dave"), "Expected mentioned user Dave to be included")
            assertTrue(section.contains("bystander_charlie"), "Expected recent bystander Charlie to fill remaining slot")
            assertFalse(section.contains("bystander_bob"), "Expected older bystander Bob to be excluded")
        }

    @Test
    fun `excludes triggering author, Luna, bots, roles, and channels when extracting mentions from latest message`() =
        runTest {
            val store = createStore()
            store.insertUnderstanding("1001", MemoryScope.USER, "101", "author_self", "作者自己")
            store.insertUnderstanding("1001", MemoryScope.USER, "505", "bot_helper", "機器人印象")
            store.insertUnderstanding("1001", MemoryScope.USER, "606", "luna_self", "Luna 自己")
            store.insertUnderstanding("1001", MemoryScope.USER, "404", "human_dave", "人類 Dave")

            val transcript =
                """
                Helper [BOT] (uid:505): 系統通知
                Luna (uid:606): 我在這裡
                Alice (uid:101): @Alice (uid:101) @Luna [YOU] (uid:606) @Helper (uid:505) @Admin (role) #general
                這行接續上一則訊息提到了 @Dave (uid:404) 跟重複的 @Dave (uid:404)
                """.trimIndent()

            val injector = UnderstandingPreInjector(memoryStore = store, maxChars = 4000)
            val section = injector.buildPreInjectionSection(guildId = "1001", authorId = "101", transcript = transcript)

            assertNotNull(section)
            assertTrue(section.contains("human_dave"), "Expected multi-line latest message mention Dave to be included")
            assertFalse(section.contains("bot_helper"), "Expected bot mentioned in latest message to be excluded")
            assertFalse(section.contains("luna_self"), "Expected Luna mentioned in latest message to be excluded")
            assertEquals(1, section.lines().count { it.contains("uid:101") }, "Expected author 101 only once as triggering author")
            assertEquals(1, section.lines().count { it.contains("uid:404") }, "Expected deduplicated Dave 404")
        }

    @Test
    fun `injects non-NEUTRAL AffinityTier and non-blank toneStyle for author and recent speakers even without understanding entries`() =
        runTest {
            val store = createStore()
            // Author 101: FAVORITE + toneStyle, no understanding entries
            store.applyRelationshipUpdate(guildId = "1001", userId = "101", affinityDelta = 15, toneStyle = "愛互嘴的好朋友")
            store.applyRelationshipUpdate(guildId = "1001", userId = "101", affinityDelta = 15)
            store.applyRelationshipUpdate(guildId = "1001", userId = "101", affinityDelta = 15)
            store.applyRelationshipUpdate(guildId = "1001", userId = "101", affinityDelta = 10) // score 55 -> FAVORITE
            // Other speaker 202: COOL, no toneStyle, with understanding entry
            store.applyRelationshipUpdate(guildId = "1001", userId = "202", affinityDelta = -15)
            store.applyRelationshipUpdate(guildId = "1001", userId = "202", affinityDelta = -5) // score -20 -> COOL
            store.insertUnderstanding("1001", MemoryScope.USER, "202", "說話方式", "常問重複問題")
            // Other speaker 303: NEUTRAL + blank toneStyle -> should NOT emit relationship line
            store.applyRelationshipUpdate(guildId = "1001", userId = "303", affinityDelta = 0, toneStyle = "")
            store.insertUnderstanding("1001", MemoryScope.USER, "303", "興趣", "喜歡玩 RPG")

            val transcript =
                """
                Bob (uid:202): 這個怎麼用
                Charlie (uid:303): 安安
                Alice (uid:101): 早安呀
                """.trimIndent()

            val injector = UnderstandingPreInjector(memoryStore = store, maxChars = 4000)
            val section = injector.buildPreInjectionSection(guildId = "1001", authorId = "101", transcript = transcript)

            assertNotNull(section)
            assertTrue(section.contains("uid:101"), "Expected author 101 header even without understanding entries")
            assertTrue(section.contains("FAVORITE"), "Expected FAVORITE tier for author 101, got: $section")
            assertTrue(section.contains("愛互嘴的好朋友"), "Expected toneStyle for author 101, got: $section")
            assertTrue(section.contains("COOL"), "Expected COOL tier for speaker 202, got: $section")
            assertTrue(section.contains("常問重複問題"), "Expected understanding entry for speaker 202")
            assertFalse(section.contains("NEUTRAL"), "Expected NEUTRAL tier with blank toneStyle to be omitted")
        }

    @Test
    fun `fails open with warning log when chatter_relationships table fails while preserving Social Understanding`() =
        runTest {
            val logger = LoggerFactory.getLogger(SqliteChatterMemoryStore::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val (store, db) = createStoreWithDb()
                store.insertUnderstanding("1001", MemoryScope.USER, "101", "習慣", "晚上常寫扣")
                db.write {
                    jdbcConnection().createStatement().use { stmt ->
                        stmt.execute("DROP TABLE chatter_relationships;")
                    }
                }

                val injector = UnderstandingPreInjector(memoryStore = store)
                val section =
                    injector.buildPreInjectionSection(
                        guildId = "1001",
                        authorId = "101",
                        transcript = "Alice (uid:101): hi",
                    )

                assertNotNull(section)
                assertTrue(section.contains("晚上常寫扣"), "Expected Social Understanding to survive relationship lookup failure")
                val warnMessages = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                assertTrue(
                    warnMessages.any { it.contains("UserRelationship") || it.contains("relationship") },
                    "Expected WARN log on relationship lookup failure, got: $warnMessages",
                )
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `uses one loadPreInjectionState and one touchPreInjected call and skips author lookup only when preloadedAuthorRelationship matches`() =
        runTest {
            val baseStore = createStore()
            baseStore.insertUnderstanding("1001", MemoryScope.USER, "101", "習慣", "愛喝拿鐵")
            baseStore.insertUnderstanding("1001", MemoryScope.USER, "202", "風格", "吐槽精準")
            baseStore.applyRelationshipUpdate("1001", "202", affinityDelta = -25, toneStyle = "略冷淡")

            val capturedRequests = mutableListOf<PreInjectionLoadRequest>()
            var touchCallCount = 0
            val fineGrainedCalls = mutableListOf<String>()
            val countingStore =
                object : ChatterMemoryStore by baseStore {
                    override suspend fun loadPreInjectionState(request: PreInjectionLoadRequest): PreInjectionState {
                        capturedRequests += request
                        return baseStore.loadPreInjectionState(request)
                    }

                    override suspend fun touchPreInjected(
                        guildId: String,
                        understandingIds: List<Long>,
                        ltmFactIds: List<Long>,
                    ) {
                        touchCallCount++
                        baseStore.touchPreInjected(guildId, understandingIds, ltmFactIds)
                    }

                    override suspend fun listUserRelationships(
                        guildId: String,
                        userIds: Collection<String>,
                        now: Long?,
                    ): Map<String, UserRelationship> {
                        fineGrainedCalls += "listUserRelationships"
                        return baseStore.listUserRelationships(guildId, userIds, now)
                    }

                    override suspend fun listUserUnderstandings(
                        guildId: String,
                        userId: String,
                        limit: Int,
                    ): List<SocialUnderstandingRecord> {
                        fineGrainedCalls += "listUserUnderstandings"
                        return baseStore.listUserUnderstandings(guildId, userId, limit)
                    }

                    override suspend fun listGuildUnderstandings(
                        guildId: String,
                        limit: Int,
                    ): List<SocialUnderstandingRecord> {
                        fineGrainedCalls += "listGuildUnderstandings"
                        return baseStore.listGuildUnderstandings(guildId, limit)
                    }

                    override suspend fun listUserLtmFacts(
                        guildId: String,
                        userId: String,
                        limit: Int,
                    ): List<LtmFactRecord> {
                        fineGrainedCalls += "listUserLtmFacts"
                        return baseStore.listUserLtmFacts(guildId, userId, limit)
                    }

                    override suspend fun listGuildLtmFacts(
                        guildId: String,
                        limit: Int,
                    ): List<LtmFactRecord> {
                        fineGrainedCalls += "listGuildLtmFacts"
                        return baseStore.listGuildLtmFacts(guildId, limit)
                    }

                    override suspend fun getUserRelationship(
                        guildId: String,
                        userId: String,
                        now: Long?,
                    ): UserRelationship {
                        fineGrainedCalls += "getUserRelationship"
                        return baseStore.getUserRelationship(guildId, userId, now)
                    }

                    override suspend fun touchUnderstandings(
                        guildId: String,
                        ids: List<Long>,
                    ) {
                        fineGrainedCalls += "touchUnderstandings"
                        baseStore.touchUnderstandings(guildId, ids)
                    }

                    override suspend fun touchLtmFacts(
                        guildId: String,
                        ids: List<Long>,
                    ) {
                        fineGrainedCalls += "touchLtmFacts"
                        baseStore.touchLtmFacts(guildId, ids)
                    }
                }

            val injector = UnderstandingPreInjector(memoryStore = countingStore, maxChars = 4000)
            val transcript = "Bob (uid:202): 早安\nAlice (uid:101): 哈囉"
            val matchingRel = UserRelationship(guildId = "1001", userId = "101", affinityScore = 55, toneStyle = "超熟好友")

            val matchedSection =
                injector.buildPreInjectionSection(
                    guildId = "1001",
                    authorId = "101",
                    transcript = transcript,
                    preloadedAuthorRelationship = matchingRel,
                )
            assertNotNull(matchedSection)
            assertEquals(1, capturedRequests.size, "Expected exactly 1 loadPreInjectionState call")
            assertEquals(1, touchCallCount, "Expected exactly 1 touchPreInjected call")
            assertTrue(fineGrainedCalls.isEmpty(), "Expected 0 fine-grained store calls, got: $fineGrainedCalls")
            assertEquals(listOf("202"), capturedRequests.last().relationshipUserIds.toList(), "Matched author should be omitted from relationshipUserIds")
            assertTrue(matchedSection.contains("FAVORITE"), "Expected preloaded FAVORITE tier in section: $matchedSection")
            assertTrue(matchedSection.contains("超熟好友"), "Expected preloaded toneStyle in section: $matchedSection")
            assertTrue(matchedSection.contains("COOL"), "Expected other speaker COOL tier loaded from store: $matchedSection")

            val mismatchedGuildRel = UserRelationship(guildId = "9999", userId = "101", affinityScore = 55, toneStyle = "錯群")
            injector.buildPreInjectionSection(
                guildId = "1001",
                authorId = "101",
                transcript = transcript,
                preloadedAuthorRelationship = mismatchedGuildRel,
            )
            assertEquals(
                listOf("101", "202"),
                capturedRequests.last().relationshipUserIds.toList(),
                "Mismatched guildId must still query authorId",
            )

            val mismatchedUserRel = UserRelationship(guildId = "1001", userId = "999", affinityScore = 55, toneStyle = "錯人")
            injector.buildPreInjectionSection(
                guildId = "1001",
                authorId = "101",
                transcript = transcript,
                preloadedAuthorRelationship = mismatchedUserRel,
            )
            assertEquals(
                listOf("101", "202"),
                capturedRequests.last().relationshipUserIds.toList(),
                "Mismatched userId must still query authorId",
            )

            injector.buildPreInjectionSection(
                guildId = "1001",
                authorId = "101",
                transcript = transcript,
                preloadedAuthorRelationship = null,
            )
            assertEquals(
                listOf("101", "202"),
                capturedRequests.last().relationshipUserIds.toList(),
                "Null preloadedAuthorRelationship must query authorId",
            )

            touchCallCount = 0
            val emptySection =
                injector.buildPreInjectionSection(
                    guildId = "empty-guild",
                    authorId = "101",
                    transcript = "Alice (uid:101): hi",
                    preloadedAuthorRelationship = null,
                )
            assertNull(emptySection)
            assertEquals(0, touchCallCount, "Expected 0 touchPreInjected calls when nothing is injected")
        }
}
