package luna.chatter

import dev.kord.common.entity.Snowflake
import dev.kord.core.cache.data.MessageData
import dev.kord.core.entity.ReactionEmoji
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import luna.chatter.memory.AffinityTier
import luna.chatter.memory.ChatterMemoryStore
import luna.chatter.memory.UserRelationship
import luna.chatter.schedule.AvailabilityState
import luna.chatter.schedule.CatchUpAction
import luna.chatter.schedule.CatchUpTriageSelection
import luna.chatter.schedule.ScheduleBlock
import luna.core.ai.AiTraceOutcome
import luna.core.ai.AiTracePipeline
import luna.core.ai.AiTraceRecord
import luna.core.ai.AiTraceRecorder
import luna.core.ai.AiTraceSession
import luna.core.ai.AiTraceTrigger
import luna.gemini.AiTraceFailureCategory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatterTurnExecutorTest {
    private lateinit var fixture: ChatterServiceTestSupport
    private lateinit var traceRecorder: CapturingTraceRecorder

    private class CapturingTraceRecorder : AiTraceRecorder {
        val records = mutableListOf<AiTraceRecord>()

        override fun isEnabled(): Boolean = true

        override fun startSession(
            pipeline: AiTracePipeline,
            trigger: AiTraceTrigger,
            discord: luna.core.ai.AiTraceDiscordContext,
        ): AiTraceSession =
            AiTraceSession(
                recorder = this,
                pipeline = pipeline,
                trigger = trigger,
                discord = discord,
            )

        override fun record(trace: AiTraceRecord) {
            records.add(trace)
        }

        override suspend fun flushAndClose(timeoutMs: Long) = Unit
    }

    @BeforeEach
    fun setUp() {
        fixture = ChatterServiceTestSupport()
        fixture.setUp()
        traceRecorder = CapturingTraceRecorder()
    }

    @AfterEach
    fun tearDown() {
        fixture.tearDown()
    }

    private fun createExecutor(config: ChatterConfig = ChatterConfig()): ChatterTurnExecutor =
        ChatterTurnExecutor(
            decisionClient = fixture.decisionClient,
            chatterGenerator = fixture.chatterGenerator,
            filter = fixture.filter,
            contextCollector = fixture.contextCollector,
            channelPort = fixture.channelPort,
            personaStateProvider = CircadianPersonaDrift(enabled = false),
            traceRecorder = traceRecorder,
            config = config,
            randomProvider = { _, _ -> 0L },
        )

    @Test
    fun `live direct mention delivers reply, resets fatigue, and activates momentum`() =
        runTest {
            val channelId = Snowflake(100L)
            fixture.filter.recordAmbientFatigue(channelId)
            assertEquals(1, fixture.filter.currentFatigueState(channelId).count, "Precondition: fatigue count should be 1")

            val executor = createExecutor()
            val message =
                fixture.createMockMessage(
                    id = 10L,
                    channelId = 100L,
                    authorId = 200L,
                    content = "<@9999> hi",
                    mentionedUserIds = setOf(Snowflake(9999L)),
                )
            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "安安！"

            val result =
                executor.executeLiveTurn(
                    LiveTurnRequest(
                        message = message,
                        selfId = Snowflake(9999L),
                        guildId = null,
                        authorId = Snowflake(200L),
                        isBotAuthor = false,
                        isDirectMention = true,
                        trigger = AiTraceTrigger.MENTION,
                        markDispatching = { true },
                    ),
                )

            assertTrue(result, "Live direct mention turn should succeed")
            assertEquals(listOf("安安！"), fixture.channelPort.sentMessages.map { it.content }, "Should send reply")
            assertTrue(fixture.channelPort.sentReplies.isEmpty(), "Live mode should not force reply threading")
            assertEquals(0, fixture.filter.currentFatigueState(channelId).count, "Direct mention should reset ambient fatigue")
            assertTrue(fixture.filter.currentMomentumState(channelId).active, "Direct mention should activate momentum")
            assertEquals(AiTraceOutcome.SUCCESS, traceRecorder.records.single().outcome, "Trace should be SUCCESS")
            coVerify(exactly = 0) { fixture.decisionClient.decide(any(), any(), any()) }
        }

    @Test
    fun `live ambient blank reply fails AiTraceSession with EMPTY_OUTPUT`() =
        runTest {
            val executor = createExecutor()
            val message = fixture.createMockMessage(id = 11L, channelId = 100L, authorId = 200L, content = "今天好熱")
            coEvery { fixture.decisionClient.decide(any(), any(), any()) } returns
                ParticipationDecision(shouldParticipate = true, noul = 0.9, confidence = 0.9)
            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "   "

            val result =
                executor.executeLiveTurn(
                    LiveTurnRequest(
                        message = message,
                        selfId = Snowflake(9999L),
                        guildId = null,
                        authorId = Snowflake(200L),
                        isBotAuthor = false,
                        isDirectMention = false,
                        trigger = AiTraceTrigger.AMBIENT,
                        markDispatching = { true },
                    ),
                )

            assertFalse(result, "Blank reply should return false")
            val trace = traceRecorder.records.single()
            assertEquals(AiTraceOutcome.FAILED, trace.outcome, "Blank reply should fail trace session")
            assertEquals(AiTraceFailureCategory.EMPTY_OUTPUT, trace.failureCategory, "Failure category should be EMPTY_OUTPUT")
        }

    @Test
    fun `live ambient blank context fails AiTraceSession with CONTEXT_ERROR`() =
        runTest {
            val executor = createExecutor()
            val message = fixture.createMockMessage(id = 12L, channelId = 100L, authorId = 200L, content = "   ")
            every { message.attachments } returns emptySet()

            val result =
                executor.executeLiveTurn(
                    LiveTurnRequest(
                        message = message,
                        selfId = Snowflake(9999L),
                        guildId = null,
                        authorId = Snowflake(200L),
                        isBotAuthor = false,
                        isDirectMention = false,
                        trigger = AiTraceTrigger.AMBIENT,
                        markDispatching = { true },
                    ),
                )

            assertFalse(result, "Blank context should return false")
            val trace = traceRecorder.records.single()
            assertEquals(AiTraceOutcome.FAILED, trace.outcome, "Blank context should fail trace session")
            assertEquals(AiTraceFailureCategory.CONTEXT_ERROR, trace.failureCategory, "Failure category should be CONTEXT_ERROR")
        }

    private fun sampleScheduleBlock(): ScheduleBlock =
        ScheduleBlock(
            startMinute = 720,
            endMinute = 900,
            activityTitle = "午休",
            activityDetail = "滑手機",
            statusText = "午休中",
            availability = AvailabilityState.AVAILABLE,
        )

    private fun attachGuildId(
        message: dev.kord.core.entity.Message,
        guildId: Snowflake,
    ) {
        val data: MessageData = message.data
        every { data.guildId } returns
            dev.kord.common.entity.optional.OptionalSnowflake
                .Value(guildId)
    }

    @Test
    fun `deferred direct mention reply forces threading, resets fatigue, activates momentum, and records relationship trace`() =
        runTest {
            val channelId = Snowflake(100L)
            val guildId = Snowflake(500L)
            val authorId = Snowflake(200L)
            fixture.filter.recordAmbientFatigue(channelId)

            val memoryStore = mockk<ChatterMemoryStore>(relaxed = true)
            coEvery {
                memoryStore.getUserRelationship(guildId = guildId.toString(), userId = authorId.toString())
            } returns UserRelationship(guildId = guildId.toString(), userId = authorId.toString(), affinityScore = 45)
            every { fixture.chatterGenerator.memoryStore } returns memoryStore

            val executor = createExecutor()
            val message =
                fixture.createMockMessage(
                    id = 20L,
                    channelId = 100L,
                    authorId = 200L,
                    content = "<@9999> 在嗎",
                    mentionedUserIds = setOf(Snowflake(9999L)),
                )
            attachGuildId(message, guildId)
            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "剛忙完，在喔！"

            val result =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = message,
                        selection = CatchUpTriageSelection(messageId = "20", action = CatchUpAction.REPLY),
                        directInteraction = DirectInteractionType.MENTION,
                        eligibleMessages = listOf(message),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { false },
                        isUnavailableBeforeReactDispatch = { false },
                    ),
                )

            assertTrue(result, "Deferred direct mention turn should succeed")
            assertEquals(listOf("剛忙完，在喔！"), fixture.channelPort.sentReplies.map { it.content }, "Deferred mode must force reply threading")
            assertTrue(
                fixture.channelPort.sentReplies
                    .single()
                    .pingRepliedUser,
                "Direct mention deferred reply should ping user",
            )
            assertEquals(0, fixture.filter.currentFatigueState(channelId).count, "Direct deferred reply should reset fatigue")
            assertTrue(fixture.filter.currentMomentumState(channelId).active, "Direct deferred reply should activate momentum")

            val trace = traceRecorder.records.single()
            assertEquals(AiTraceOutcome.SUCCESS, trace.outcome, "Trace should succeed")
            assertEquals("WARM", trace.relationshipTier, "Trace should record relationshipTier")
            assertEquals(45, trace.affinityScore, "Trace should record affinityScore")
        }

    @Test
    fun `deferred non-direct reply does not increment ambient fatigue or activate momentum`() =
        runTest {
            val channelId = Snowflake(100L)
            val executor = createExecutor()
            val message = fixture.createMockMessage(id = 21L, channelId = 100L, authorId = 200L, content = "今天午餐吃拉麵")
            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "拉麵讚耶"

            val result =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = message,
                        selection = CatchUpTriageSelection(messageId = "21", action = CatchUpAction.REPLY),
                        directInteraction = DirectInteractionType.NONE,
                        eligibleMessages = listOf(message),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { false },
                        isUnavailableBeforeReactDispatch = { false },
                    ),
                )

            assertTrue(result, "Non-direct deferred reply should succeed")
            assertEquals(0, fixture.filter.currentFatigueState(channelId).count, "Deferred catch-up must never increment ambient fatigue")
            assertFalse(fixture.filter.currentMomentumState(channelId).active, "Non-direct deferred catch-up must not activate momentum")
            assertFalse(
                fixture.channelPort.sentReplies
                    .single()
                    .pingRepliedUser,
                "Non-direct deferred reply should not ping user",
            )
        }

    @Test
    fun `deferred direct mention supports NO_REPLY and COLD_REACT disengagement for DISLIKED users`() =
        runTest {
            val guildId = Snowflake(500L)
            val authorId = Snowflake(201L)
            val memoryStore = mockk<ChatterMemoryStore>(relaxed = true)
            coEvery {
                memoryStore.getUserRelationship(guildId = guildId.toString(), userId = authorId.toString())
            } returns UserRelationship(guildId = guildId.toString(), userId = authorId.toString(), affinityScore = -70)
            every { fixture.chatterGenerator.memoryStore } returns memoryStore

            val executor = createExecutor()
            val message =
                fixture.createMockMessage(
                    id = 22L,
                    channelId = 100L,
                    authorId = 201L,
                    content = "<@9999> 理我一下",
                    mentionedUserIds = setOf(Snowflake(9999L)),
                )
            attachGuildId(message, guildId)

            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "[NO_REPLY]"
            val noReplyResult =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = message,
                        selection = CatchUpTriageSelection(messageId = "22", action = CatchUpAction.REPLY),
                        directInteraction = DirectInteractionType.MENTION,
                        eligibleMessages = listOf(message),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { false },
                        isUnavailableBeforeReactDispatch = { false },
                    ),
                )
            assertFalse(noReplyResult, "[NO_REPLY] should return false")
            assertEquals(AiTraceOutcome.SKIPPED, traceRecorder.records.last().outcome, "[NO_REPLY] should skip trace")
            assertTrue(fixture.channelPort.sentReplies.isEmpty(), "[NO_REPLY] should send no reply")

            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "[COLD_REACT]"
            coEvery { fixture.chatterGenerator.selectReactionEmoji(any()) } returns "👍"
            val coldReactResult =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = message,
                        selection = CatchUpTriageSelection(messageId = "22", action = CatchUpAction.REPLY),
                        directInteraction = DirectInteractionType.MENTION,
                        eligibleMessages = listOf(message),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { false },
                        isUnavailableBeforeReactDispatch = { false },
                    ),
                )
            assertTrue(coldReactResult, "[COLD_REACT] should return true when reaction succeeds")
            assertEquals(AiTraceOutcome.SUCCESS, traceRecorder.records.last().outcome, "[COLD_REACT] should complete trace")
            assertEquals(
                listOf(ReactionEmoji.Unicode("👍")),
                fixture.channelPort.addedReactions.map { it.emoji },
                "[COLD_REACT] should add reaction",
            )
        }

    @Test
    fun `deferred blank context and blank reply fail AiTraceSession with CONTEXT_ERROR and EMPTY_OUTPUT`() =
        runTest {
            val executor = createExecutor()
            val blankMsg = fixture.createMockMessage(id = 23L, channelId = 100L, authorId = 200L, content = "   ")
            every { blankMsg.attachments } returns emptySet()

            val blankContextResult =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = blankMsg,
                        selection = CatchUpTriageSelection(messageId = "23", action = CatchUpAction.REPLY),
                        directInteraction = DirectInteractionType.NONE,
                        eligibleMessages = listOf(blankMsg),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { false },
                        isUnavailableBeforeReactDispatch = { false },
                    ),
                )
            assertFalse(blankContextResult, "Deferred blank context should return false")
            assertEquals(AiTraceOutcome.FAILED, traceRecorder.records.last().outcome, "Deferred blank context should fail trace")
            assertEquals(AiTraceFailureCategory.CONTEXT_ERROR, traceRecorder.records.last().failureCategory)

            val validMsg = fixture.createMockMessage(id = 24L, channelId = 100L, authorId = 200L, content = "嗨嗨")
            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "  "
            val blankReplyResult =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = validMsg,
                        selection = CatchUpTriageSelection(messageId = "24", action = CatchUpAction.REPLY),
                        directInteraction = DirectInteractionType.NONE,
                        eligibleMessages = listOf(validMsg),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { false },
                        isUnavailableBeforeReactDispatch = { false },
                    ),
                )
            assertFalse(blankReplyResult, "Deferred blank reply should return false")
            assertEquals(AiTraceOutcome.FAILED, traceRecorder.records.last().outcome, "Deferred blank reply should fail trace")
            assertEquals(AiTraceFailureCategory.EMPTY_OUTPUT, traceRecorder.records.last().failureCategory)
        }

    @Test
    fun `deferred REACT skips when schedule becomes unavailable before dispatch`() =
        runTest {
            val executor = createExecutor()
            val message = fixture.createMockMessage(id = 25L, channelId = 100L, authorId = 200L, content = "哈哈")

            val result =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = message,
                        selection = CatchUpTriageSelection(messageId = "25", action = CatchUpAction.REACT),
                        directInteraction = DirectInteractionType.NONE,
                        eligibleMessages = listOf(message),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { false },
                        isUnavailableBeforeReactDispatch = { true },
                    ),
                )

            assertFalse(result, "Unavailable schedule before REACT dispatch should skip")
            assertEquals(AiTraceOutcome.SKIPPED, traceRecorder.records.last().outcome, "Should skip trace")
            assertTrue(fixture.channelPort.addedReactions.isEmpty(), "Should not add reaction")
        }

    @Test
    fun `deferred COLD_REACT skips when schedule becomes unavailable before dispatch`() =
        runTest {
            val guildId = Snowflake(500L)
            val authorId = Snowflake(201L)
            val memoryStore = mockk<ChatterMemoryStore>(relaxed = true)
            coEvery {
                memoryStore.getUserRelationship(guildId = guildId.toString(), userId = authorId.toString())
            } returns UserRelationship(guildId = guildId.toString(), userId = authorId.toString(), affinityScore = -70)
            every { fixture.chatterGenerator.memoryStore } returns memoryStore

            val executor = createExecutor()
            val message =
                fixture.createMockMessage(
                    id = 26L,
                    channelId = 100L,
                    authorId = 201L,
                    content = "<@9999> 喂",
                    mentionedUserIds = setOf(Snowflake(9999L)),
                )
            attachGuildId(message, guildId)
            coEvery { fixture.chatterGenerator.generateReply(any<ChatterInput>()) } returns "[COLD_REACT]"
            coEvery { fixture.chatterGenerator.selectReactionEmoji(any()) } returns "👍"

            val result =
                executor.executeDeferredTurn(
                    DeferredTurnRequest(
                        targetMessage = message,
                        selection = CatchUpTriageSelection(messageId = "26", action = CatchUpAction.REPLY),
                        directInteraction = DirectInteractionType.MENTION,
                        eligibleMessages = listOf(message),
                        selfId = Snowflake(9999L),
                        currentBlock = sampleScheduleBlock(),
                        markDispatching = { true },
                        isUnavailableBeforeReplyDispatch = { true },
                        isUnavailableBeforeReactDispatch = { false },
                    ),
                )

            assertFalse(result, "Unavailable schedule before COLD_REACT dispatch should skip")
            assertEquals(AiTraceOutcome.SKIPPED, traceRecorder.records.last().outcome, "Should skip trace")
            assertTrue(fixture.channelPort.addedReactions.isEmpty(), "Should not add cold reaction")
        }

    @Test
    fun `live direct mention forwards resolved authorRelationship into ChatterInput only when memoryStore and ids are present`() =
        runTest {
            val guildId = Snowflake(500L)
            val authorId = Snowflake(200L)
            val expectedRelationship = UserRelationship(guildId = "500", userId = "200", affinityScore = 60, toneStyle = "好友")
            val memoryStore = mockk<ChatterMemoryStore>(relaxed = true)
            coEvery {
                memoryStore.getUserRelationship(guildId = "500", userId = "200")
            } returns expectedRelationship
            every { fixture.chatterGenerator.memoryStore } returns memoryStore

            val inputSlot = slot<ChatterInput>()
            coEvery { fixture.chatterGenerator.generateReply(capture(inputSlot)) } returns "嗨！"

            val executor = createExecutor()
            val message =
                fixture.createMockMessage(
                    id = 27L,
                    channelId = 100L,
                    authorId = 200L,
                    content = "<@9999> hi",
                    mentionedUserIds = setOf(Snowflake(9999L)),
                )
            attachGuildId(message, guildId)

            val withStoreResult =
                executor.executeLiveTurn(
                    LiveTurnRequest(
                        message = message,
                        selfId = Snowflake(9999L),
                        guildId = guildId,
                        authorId = authorId,
                        isBotAuthor = false,
                        isDirectMention = true,
                        trigger = AiTraceTrigger.MENTION,
                        markDispatching = { true },
                    ),
                )
            assertTrue(withStoreResult, "Live turn with memoryStore should succeed")
            assertEquals(expectedRelationship, inputSlot.captured.authorRelationship, "Expected resolved authorRelationship in ChatterInput")

            val withoutGuildResult =
                executor.executeLiveTurn(
                    LiveTurnRequest(
                        message = message,
                        selfId = Snowflake(9999L),
                        guildId = null,
                        authorId = authorId,
                        isBotAuthor = false,
                        isDirectMention = true,
                        trigger = AiTraceTrigger.MENTION,
                        markDispatching = { true },
                    ),
                )
            assertTrue(withoutGuildResult, "Live turn without guildId should succeed")
            assertNull(inputSlot.captured.authorRelationship, "Expected null authorRelationship when guildId is null")
        }
}
