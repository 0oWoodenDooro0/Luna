package luna.assistant.schedule

import luna.assistant.domain.ChannelAdapter
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
import luna.assistant.engine.ScheduledPromptExecutor
import luna.assistant.engine.ScheduledPromptRunOutcome
import java.time.LocalTime
import java.time.ZoneId

internal const val DEFAULT_SCHEDULE_TEST_NOW_MS = 1_700_000_000_000L

internal fun sampleScheduledPrompt(
    id: String = "sched-1",
    title: String = "每日帳單檢查",
    prompt: String = "檢查新帳單",
    channel: String = "line",
    externalUserId: String = "U123",
    nowMs: Long = DEFAULT_SCHEDULE_TEST_NOW_MS,
) = ScheduledPrompt(
    id = id,
    owner = ScheduleOwner(assistantUserId = "user-1", channel = channel, externalUserId = externalUserId),
    content = ScheduleContent(title = title, prompt = prompt),
    rule = ScheduleRule(spec = ScheduleSpec.Daily(LocalTime.of(9, 0)), timezone = ZoneId.of("Asia/Taipei")),
    state = ScheduleState(status = ScheduledPromptStatus.ACTIVE, nextRunAtMs = nowMs),
    timestamps = ScheduleTimestamps(createdAtMs = nowMs - 60_000L, updatedAtMs = nowMs - 60_000L),
)

internal class FakeChannelAdapter(
    override val channelName: String = "line",
    private val pushBehavior: suspend (String, OutboundReply) -> Unit = { _, _ -> },
) : ChannelAdapter {
    val pushes = mutableListOf<Pair<String, OutboundReply>>()

    override suspend fun sendReply(
        turn: InboundTurn,
        reply: OutboundReply,
    ) = Unit

    override suspend fun sendPush(
        externalUserId: String,
        reply: OutboundReply,
    ) {
        pushes += externalUserId to reply
        pushBehavior(externalUserId, reply)
    }
}

internal class FakeScheduledPromptExecutor(
    private val behavior: suspend (ScheduledPrompt) -> ScheduledPromptRunOutcome = {
        ScheduledPromptRunOutcome.Delivered("OK")
    },
) : ScheduledPromptExecutor {
    val executedIds = mutableListOf<String>()

    override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome {
        executedIds += prompt.id
        return behavior(prompt)
    }
}

internal class FakeScheduledPromptRepository(
    claims: List<DueScheduledPromptClaim> = emptyList(),
    private val claimBehavior: (suspend (Long, Int) -> List<DueScheduledPromptClaim>)? = null,
    private val failureThreshold: Int = ScheduledPromptRepository.DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val recordSuccessBehavior: suspend (String, Long) -> Unit = { _, _ -> },
    private val failOnRecordFailure: Boolean = false,
) : ScheduledPromptRepository {
    private val pendingClaims = ArrayDeque(claims)
    val successes = mutableListOf<Pair<String, Long>>()
    val silentSkips = mutableListOf<Pair<String, Long>>()
    val failures = mutableListOf<Triple<String, Long, String>>()
    val manualFailures = mutableListOf<Triple<String, Long, String>>()
    val claimCalls = mutableListOf<Pair<Long, Int>>()
    private val failureCounts = mutableMapOf<String, Int>()
    private val promptsById = mutableMapOf<String, ScheduledPrompt>()

    val remainingClaimCount: Int
        get() = pendingClaims.size

    fun seed(vararg prompts: ScheduledPrompt) {
        prompts.forEach { promptsById[it.id] = it }
    }

    fun setFailureCount(
        id: String,
        count: Int,
    ) {
        failureCounts[id] = count
    }

    override suspend fun create(draft: ScheduledPromptDraft): ScheduledPrompt = error("unused")

    override suspend fun listByPrincipal(assistantUserId: String): List<ScheduledPrompt> = error("unused")

    override suspend fun findById(
        assistantUserId: String,
        id: String,
    ): ScheduledPrompt? = error("unused")

    override suspend fun update(
        assistantUserId: String,
        id: String,
        update: ScheduledPromptUpdate,
    ): ScheduledPrompt? = error("unused")

    override suspend fun delete(
        assistantUserId: String,
        id: String,
    ): Boolean = error("unused")

    override suspend fun claimDuePrompts(
        nowMs: Long,
        limit: Int,
    ): List<DueScheduledPromptClaim> {
        claimCalls += nowMs to limit
        claimBehavior?.let { return it(nowMs, limit) }
        if (pendingClaims.isEmpty()) return emptyList()
        val count = limit.coerceAtMost(pendingClaims.size)
        return List(count) { pendingClaims.removeFirst() }
    }

    override suspend fun recordSuccess(
        id: String,
        runAtMs: Long,
    ) {
        successes += id to runAtMs
        recordSuccessBehavior(id, runAtMs)
        failureCounts[id] = 0
    }

    override suspend fun recordSilentSkip(
        id: String,
        runAtMs: Long,
    ) {
        silentSkips += id to runAtMs
        failureCounts[id] = 0
    }

    override suspend fun recordFailure(
        id: String,
        runAtMs: Long,
        errorMessage: String,
    ): ScheduleFailureOutcome {
        failures += Triple(id, runAtMs, errorMessage)
        if (failOnRecordFailure) {
            error("Manual runs must never route through recordFailure")
        }
        val nextCount = (failureCounts[id] ?: 0) + 1
        failureCounts[id] = nextCount
        val autoPaused = nextCount >= failureThreshold
        val base =
            promptsById[id] ?: ScheduledPrompt(
                id = id,
                owner = ScheduleOwner("user-1", "line", "U123"),
                content = ScheduleContent("t", "p"),
                rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), ZoneId.of("Asia/Taipei")),
                state = ScheduleState(ScheduledPromptStatus.ACTIVE, DEFAULT_SCHEDULE_TEST_NOW_MS),
                timestamps = ScheduleTimestamps(DEFAULT_SCHEDULE_TEST_NOW_MS, DEFAULT_SCHEDULE_TEST_NOW_MS),
            )
        val updated =
            base.copy(
                state =
                    base.state.copy(
                        status = if (autoPaused) ScheduledPromptStatus.PAUSED else ScheduledPromptStatus.ACTIVE,
                        nextRunAtMs = if (autoPaused) null else base.state.nextRunAtMs,
                        lastRunAtMs = runAtMs,
                        lastStatus = ScheduledRunStatus.FAILED,
                        lastError = errorMessage,
                        consecutiveFailures = nextCount,
                    ),
            )
        return ScheduleFailureOutcome(updated, nextCount, autoPaused)
    }

    override suspend fun recordManualFailure(
        id: String,
        runAtMs: Long,
        errorMessage: String,
    ) {
        manualFailures += Triple(id, runAtMs, errorMessage)
    }
}
