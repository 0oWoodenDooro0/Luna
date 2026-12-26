package luna.chatter

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.channel.threads.ThreadParentChannelBehavior
import dev.kord.core.entity.Guild
import dev.kord.core.entity.Message
import dev.kord.core.entity.channel.TextChannel
import dev.kord.core.entity.channel.thread.ThreadChannel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import luna.chatter.schedule.AvailabilityState
import luna.chatter.schedule.CatchUpAction
import luna.chatter.schedule.CatchUpChannelPort
import luna.chatter.schedule.CatchUpTimingPort
import luna.chatter.schedule.CatchUpTriageSelection
import luna.chatter.schedule.CatchUpWatermark
import luna.chatter.schedule.ChatterScheduleConfig
import luna.chatter.schedule.DailySchedule
import luna.chatter.schedule.DailyScheduleProvider
import luna.chatter.schedule.DailyScheduleStore
import luna.chatter.schedule.DeferredCatchUpService
import luna.chatter.schedule.DeferredCatchUpTriageClient
import luna.chatter.schedule.ScheduleBlock
import luna.core.LunaWebhookRegistry
import luna.core.SummaryMessageRegistry
import luna.core.ai.BoundedGuildMetadataCache
import luna.core.ai.DiscordDialogueContextEngine
import luna.core.ai.DiscordMentionEntityPort
import luna.core.ai.DiscordMentionResolver
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies that [ChatterTurnContext] performs each expensive assembly step at most once per turn
 * across the decision and reply passes: single external Reply Reference Chaining resolution,
 * short-TTL cached channel-context blocks (never caching degraded fallbacks), and seeded mention
 * resolution that skips duplicate REST lookups.
 */
class ChatterTurnContextTest {
    private val selfId = Snowflake(9999L)
    private lateinit var filter: ChatterNoiseFilter

    @BeforeEach
    fun setUp() {
        LunaWebhookRegistry.clear()
        SummaryMessageRegistry.clear()
        filter = ChatterNoiseFilter()
    }

    @Test
    fun `decision and reply passes share one reply-reference resolution per turn without duplicate fetches`() =
        runTest {
            val external = createMockMessage(id = 9001L, username = "ExtBob", content = "Original post")
            // Oldest message carries the external reference but falls OUTSIDE the 15-message
            // decision window, so only the wider reply window probes it.
            val messages =
                List(16) { index ->
                    createMockMessage(
                        id = 8000L + index,
                        username = "User$index",
                        content = "Message $index",
                        referencedMessage = if (index == 0) external else null,
                        timestamp = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000L + index * 1000L),
                    )
                }
            val fetchesByMessage = mutableMapOf<Snowflake, Int>()
            val collector =
                ChatterContextCollector(
                    noiseFilter = filter,
                    peekResolver = { null },
                    referenceFetcher = { msg ->
                        fetchesByMessage[msg.id] = (fetchesByMessage[msg.id] ?: 0) + 1
                        msg.referencedMessage
                    },
                )

            val turn = collector.openTurnContext(messages, kordSelfId = selfId)
            val decision = turn.collectDecisionContext()
            val reply = turn.collectReplyContext()

            assertEquals(
                1,
                fetchesByMessage[messages.first().id],
                "The single external reference must be fetched exactly once across both passes",
            )
            assertEquals(
                16,
                fetchesByMessage.values.sum(),
                "Each window message must be probed at most once per turn (decision window then reply-only remainder)",
            )
            assertFalse(
                decision.transcript.contains("回覆 ExtBob"),
                "Decision window excludes the oldest message, so its reference stays out of the decision transcript",
            )
            assertTrue(
                reply.transcript.contains("回覆 ExtBob"),
                "Reply window covers the oldest message and must render its resolved external reference",
            )
        }

    @Test
    fun `channel context resolves once per turn and is cached across turns until the TTL expires`() =
        runTest {
            var clockMillis = 1_000_000L
            val metadataCache = BoundedGuildMetadataCache(maxEntries = 16, ttlMs = 5_000L) { clockMillis }
            val engine =
                DiscordDialogueContextEngine(
                    mentionResolver = DiscordMentionResolver(metadataCache = metadataCache),
                )
            val textChannel = mockk<TextChannel>(relaxed = true)
            every { textChannel.name } returns "general"
            every { textChannel.topic } returns null
            var channelResolutions = 0
            val message =
                createMockMessage(
                    id = 7001L,
                    username = "Alice",
                    content = "Hello channel",
                    channelId = 7700L,
                    timestamp = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000L),
                )
            coEvery { message.channel.asChannelOrNull() } answers {
                channelResolutions++
                textChannel
            }
            val collector =
                ChatterContextCollector(
                    noiseFilter = filter,
                    peekResolver = { null },
                    contextEngine = engine,
                )

            val firstTurn = collector.openTurnContext(listOf(message), kordSelfId = selfId)
            val decision = firstTurn.collectDecisionContext()
            val reply = firstTurn.collectReplyContext()
            assertEquals(1, channelResolutions, "Both passes of one turn must share a single channel resolution")
            assertEquals(1, metadataCache.size, "Clean channel block must be stored in the metadata cache")
            assertTrue(
                decision.transcript.contains("位置：#general"),
                "Decision transcript should carry the sanitized channel block",
            )
            assertTrue(
                reply.channelContext?.contains("位置：#general") == true,
                "Reply pass must reuse the turn's cached channel block",
            )

            val secondTurnDecision = collector.openTurnContext(listOf(message), kordSelfId = selfId).collectDecisionContext()
            assertEquals(1, channelResolutions, "A later turn within the TTL must hit the cache instead of re-resolving")
            assertTrue(
                secondTurnDecision.transcript.contains("位置：#general"),
                "Cached channel block must still be injected on a later turn within the TTL",
            )

            clockMillis += 5_001L
            val expiredTurnDecision = collector.openTurnContext(listOf(message), kordSelfId = selfId).collectDecisionContext()
            assertEquals(2, channelResolutions, "Channel resolution must re-run once the short TTL expires")
            assertTrue(
                expiredTurnDecision.transcript.contains("位置：#general"),
                "Re-resolved channel block must be injected after TTL expiry",
            )
        }

    @Test
    fun `degraded thread fallback is never cached so the next turn retries parent resolution`() =
        runTest {
            val threadChannel = mockk<ThreadChannel>(relaxed = true)
            every { threadChannel.name } returns "Issue 278\nThread"
            val parentBehavior = mockk<ThreadParentChannelBehavior>(relaxed = true)
            every { threadChannel.parent } returns parentBehavior
            var parentAttempts = 0
            coEvery { parentBehavior.asChannelOrNull() } answers {
                parentAttempts++
                throw IllegalStateException("transient parent lookup failure")
            }
            val threadMessage =
                createMockMessage(
                    id = 7101L,
                    username = "Bob",
                    content = "In thread",
                    channelId = 7800L,
                    timestamp = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000L),
                )
            coEvery { threadMessage.channel.asChannelOrNull() } returns threadChannel
            val metadataCache = BoundedGuildMetadataCache(maxEntries = 16)
            val collector =
                ChatterContextCollector(
                    noiseFilter = filter,
                    peekResolver = { null },
                    contextEngine =
                        DiscordDialogueContextEngine(
                            mentionResolver = DiscordMentionResolver(metadataCache = metadataCache),
                        ),
                )

            val firstDecision = collector.openTurnContext(listOf(threadMessage), kordSelfId = selfId).collectDecisionContext()
            assertEquals(1, parentAttempts, "First turn attempts parent resolution once")
            assertTrue(
                firstDecision.transcript.contains("討論串「Issue 278 Thread」"),
                "Degraded fallback block must still be injected into the transcript",
            )
            assertEquals(0, metadataCache.size, "Degraded fallback blocks must never enter the metadata cache")

            val secondDecision = collector.openTurnContext(listOf(threadMessage), kordSelfId = selfId).collectDecisionContext()
            assertEquals(2, parentAttempts, "Degraded fallback must not be cached; the next turn retries resolution")
            assertTrue(
                secondDecision.transcript.contains("討論串「Issue 278 Thread」"),
                "Retried degraded fallback must still be injected into the transcript",
            )
        }

    @Test
    fun `mention REST resolution runs once per turn because the reply pass seeds from the decision pass`() =
        runTest {
            val entityPort = CountingMentionEntityPort()
            val collector =
                ChatterContextCollector(
                    noiseFilter = filter,
                    peekResolver = { null },
                    contextEngine =
                        DiscordDialogueContextEngine(
                            mentionResolver = DiscordMentionResolver(entityPort = entityPort),
                        ),
                )
            val mentionMessage =
                createMockMessage(
                    id = 7201L,
                    username = "Alice",
                    content = "Hey <@200002> welcome",
                    timestamp = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000L),
                )

            val turn = collector.openTurnContext(listOf(mentionMessage), kordSelfId = selfId)
            val decision = turn.collectDecisionContext()
            val reply = turn.collectReplyContext()

            assertEquals(
                1,
                entityPort.restMemberLookups.get(),
                "Seeded mention resolution must skip the duplicate REST lookup in the reply pass",
            )
            assertTrue(
                decision.transcript.contains("@BobGlobal (uid:200002)"),
                "Decision transcript should render the REST-resolved mention name",
            )
            assertTrue(
                reply.transcript.contains("@BobGlobal (uid:200002)"),
                "Reply transcript should render the same seeded mention name",
            )
        }

    @Test
    fun `reply pass drops external reference from decision pass once wider reply window includes target`() =
        runTest {
            val baseTime = 1_700_000_000_000L
            val oldestTarget =
                createMockMessage(
                    id = 8500L,
                    username = "OldAlice",
                    content = "Earlier baseline message",
                    timestamp = kotlin.time.Instant.fromEpochMilliseconds(baseTime),
                )
            val middleMessages =
                List(14) { index ->
                    createMockMessage(
                        id = 8501L + index,
                        username = "User$index",
                        content = "Middle $index",
                        timestamp = kotlin.time.Instant.fromEpochMilliseconds(baseTime + (index + 1) * 1000L),
                    )
                }
            val latestReplyToOldest =
                createMockMessage(
                    id = 8515L,
                    username = "Bob",
                    content = "Replying to oldest",
                    referencedMessage = oldestTarget,
                    timestamp = kotlin.time.Instant.fromEpochMilliseconds(baseTime + 15_000L),
                )
            val messages = listOf(oldestTarget) + middleMessages + listOf(latestReplyToOldest)
            val fetchCounts = mutableMapOf<Snowflake, Int>()
            val collector =
                ChatterContextCollector(
                    noiseFilter = filter,
                    decisionMessageCount = 15,
                    historyMessageCount = 30,
                    peekResolver = { null },
                    referenceFetcher = { msg ->
                        fetchCounts[msg.id] = (fetchCounts[msg.id] ?: 0) + 1
                        msg.referencedMessage
                    },
                )

            val turn = collector.openTurnContext(messages, kordSelfId = selfId)
            val decision = turn.collectDecisionContext()
            val reply = turn.collectReplyContext()

            assertTrue(
                decision.transcript.contains("回覆 OldAlice"),
                "Decision pass (15 msgs) excludes oldestTarget, so it must render external reply attribution",
            )
            assertFalse(
                reply.transcript.contains("回覆 OldAlice"),
                "Reply pass (30 msgs) includes oldestTarget in-window, so stale external reply attribution must be dropped",
            )
            assertEquals(
                1,
                fetchCounts[latestReplyToOldest.id],
                "Decision-window reply message must not be re-fetched during the reply pass",
            )
        }

    @Test
    fun `deferred catch-up seeds triage mention resolution into deferred reply turn without repeat REST lookup`() =
        runTest {
            val entityPort = CountingMentionEntityPort()
            val engine = DiscordDialogueContextEngine(mentionResolver = DiscordMentionResolver(entityPort = entityPort))
            val config =
                ChatterConfig(
                    apiKey = "test-api-key",
                    filter = ChatterFilterConfig(enabled = true),
                    schedule = ChatterScheduleConfig(enabled = true),
                )
            val sharedFilter = ChatterNoiseFilter(config = config.filter, contextEngine = engine)
            val collector = ChatterContextCollector(noiseFilter = sharedFilter, peekResolver = { null }, contextEngine = engine)
            val now = Instant.parse("2026-11-24T12:00:00Z")
            val channelId = Snowflake(100001UL)
            val msg =
                createMockMessage(
                    id = 7301L,
                    username = "Alice",
                    content = "Hey <@200002> did you see that?",
                    channelId = channelId.value.toLong(),
                    timestamp = kotlin.time.Instant.fromEpochMilliseconds(now.toEpochMilli() - 30_000L),
                )

            val store = mockk<DailyScheduleStore>(relaxed = true)
            coEvery { store.listPendingCatchUps() } returns
                listOf(
                    CatchUpWatermark(
                        channelId = channelId.toString(),
                        guildId = "",
                        firstPendingMessageId = "7301",
                        firstPendingAtMillis = now.toEpochMilli() - 60_000L,
                        lastPendingMessageId = "7301",
                        lastPendingAtMillis = now.toEpochMilli() - 30_000L,
                        updatedAtMillis = now.toEpochMilli() - 30_000L,
                    ),
                )
            val catchUpPort = mockk<CatchUpChannelPort>()
            coEvery { catchUpPort.fetchMissedMessages(channelId, Snowflake(7301UL), any()) } returns listOf(msg)

            val triageClient = mockk<DeferredCatchUpTriageClient>()
            coEvery { triageClient.triage(any(), any(), any(), any(), any()) } returns
                Result.success(listOf(CatchUpTriageSelection("7301", CatchUpAction.REPLY)))

            val capturedInput = mutableListOf<ChatterInput>()
            val generator = mockk<ChatterGenerator>(relaxed = true)
            coEvery { generator.generateReply(capture(capturedInput)) } returns "看到了！"
            val channelPort = mockk<ChatterChannelPort>(relaxed = true)
            coEvery { channelPort.fetchMessagesBefore(any(), any()) } returns emptyList()
            coEvery { channelPort.sendReply(any(), any(), any()) } returns Unit

            val availableBlock =
                ScheduleBlock(
                    startMinute = 720,
                    endMinute = 900,
                    activityTitle = "午休",
                    activityDetail = "看訊息",
                    statusText = "午休",
                    availability = AvailabilityState.AVAILABLE,
                )
            val scheduleProvider =
                object : DailyScheduleProvider {
                    override fun isEnabled(): Boolean = true

                    override fun currentSchedule(): DailySchedule? = null

                    override fun currentBlock(): ScheduleBlock? = availableBlock
                }

            val service =
                DeferredCatchUpService(
                    turnExecutor =
                        ChatterTurnExecutor(
                            chatterGenerator = generator,
                            filter = sharedFilter,
                            contextCollector = collector,
                            channelPort = channelPort,
                            personaStateProvider = CircadianPersonaDrift(enabled = false, scheduleProvider = scheduleProvider),
                            config = config,
                            randomProvider = { _, _ -> 0L },
                        ),
                    scheduleStore = store,
                    scheduleProvider = scheduleProvider,
                    triageClient = triageClient,
                    catchUpChannelPort = catchUpPort,
                    burstCoordinator = BoundedChannelBurstCoordinator(debounceMs = 1L, mentionDebounceMs = 1L, maxDebounceMs = 6_000L),
                    timing = CatchUpTimingPort(clock = Clock.fixed(now, ZoneOffset.UTC), randomProvider = { _, _ -> 0L }, staggerDelayFn = {}),
                )

            service.onBecomeAvailable(AvailabilityState.BUSY, availableBlock)

            assertEquals(1, capturedInput.size, "Deferred catch-up should generate one reply")
            assertTrue(
                capturedInput.single().transcript.contains("@BobGlobal (uid:200002)"),
                "Deferred reply transcript must contain the resolved mention from triage",
            )
            assertEquals(
                1,
                entityPort.restMemberLookups.get(),
                "Deferred reply must reuse triage ResolvedSliceMentions instead of repeating REST lookup",
            )
        }

    private class CountingMentionEntityPort : DiscordMentionEntityPort {
        val restMemberLookups = AtomicInteger()

        override suspend fun resolveCachedGuild(messages: List<Message>): Guild? = null

        override suspend fun getCachedMemberName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            userId: Snowflake,
        ): String? = null

        override suspend fun getCachedUserName(
            kord: Kord?,
            userId: Snowflake,
        ): String? = null

        override suspend fun getCachedRoleName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            roleId: Snowflake,
        ): String? = null

        override suspend fun getCachedChannelName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            channelId: Snowflake,
        ): String? = null

        override suspend fun resolveRestGuild(messages: List<Message>): Guild? = null

        override suspend fun getRestMemberOrUserName(
            guild: Guild?,
            kord: Kord?,
            userId: Snowflake,
        ): String? {
            restMemberLookups.incrementAndGet()
            return "BobGlobal"
        }

        override suspend fun getRestRoleName(
            guild: Guild?,
            roleId: Snowflake,
        ): String? = null

        override suspend fun getRestChannelName(
            guild: Guild?,
            kord: Kord?,
            channelId: Snowflake,
        ): String? = null
    }
}
