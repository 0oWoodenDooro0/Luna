package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import luna.assistant.domain.ChannelAdapter
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
import luna.assistant.engine.ScheduledPromptExecutor
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledPromptRunnerTest {
    private val baseNowMs = 1_700_000_000_000L

    private fun samplePrompt(
        id: String = "sched-1",
        title: String = "每日帳單檢查",
        channel: String = "line",
        externalUserId: String = "U123",
    ) = ScheduledPrompt(
        id = id,
        owner = ScheduleOwner(assistantUserId = "user-1", channel = channel, externalUserId = externalUserId),
        content = ScheduleContent(title = title, prompt = "檢查新帳單"),
        rule = ScheduleRule(spec = ScheduleSpec.Daily(LocalTime.of(9, 0)), timezone = ZoneId.of("Asia/Taipei")),
        state = ScheduleState(status = ScheduledPromptStatus.ACTIVE, nextRunAtMs = baseNowMs),
        timestamps = ScheduleTimestamps(createdAtMs = baseNowMs - 60_000L, updatedAtMs = baseNowMs - 60_000L),
    )

    private class FakeChannelAdapter(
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

    private class FakeExecutor(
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

    private class FakeRepository(
        private val claimBehavior: suspend (Long, Int) -> List<DueScheduledPromptClaim> = { _, _ -> emptyList() },
        private val failureThreshold: Int = ScheduledPromptRepository.DEFAULT_MAX_CONSECUTIVE_FAILURES,
        private val recordSuccessBehavior: suspend (String, Long) -> Unit = { _, _ -> },
        private val recordSilentSkipBehavior: suspend (String, Long) -> Unit = { _, _ -> },
        private val recordFailureBehavior: suspend (String, Long, String) -> ScheduleFailureOutcome? = { _, _, _ -> null },
        private val defaultNowMs: Long = DEFAULT_NOW_MS,
    ) : ScheduledPromptRepository {
        val successes = mutableListOf<Pair<String, Long>>()
        val silentSkips = mutableListOf<Pair<String, Long>>()
        val failures = mutableListOf<Triple<String, Long, String>>()
        val claimCalls = mutableListOf<Pair<Long, Int>>()
        private val failureCounts = mutableMapOf<String, Int>()
        private val promptsById = mutableMapOf<String, ScheduledPrompt>()

        fun seed(vararg prompts: ScheduledPrompt) = prompts.forEach { promptsById[it.id] = it }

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
            return claimBehavior(nowMs, limit)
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
            recordSilentSkipBehavior(id, runAtMs)
            failureCounts[id] = 0
        }

        override suspend fun recordFailure(
            id: String,
            runAtMs: Long,
            errorMessage: String,
        ): ScheduleFailureOutcome {
            failures += Triple(id, runAtMs, errorMessage)
            recordFailureBehavior(id, runAtMs, errorMessage)?.let { return it }
            val nextCount = (failureCounts[id] ?: 0) + 1
            failureCounts[id] = nextCount
            val autoPaused = nextCount >= failureThreshold
            val base =
                promptsById[id] ?: ScheduledPrompt(
                    id = id,
                    owner = ScheduleOwner("user-1", "line", "U123"),
                    content = ScheduleContent("t", "p"),
                    rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), ZoneId.of("Asia/Taipei")),
                    state = ScheduleState(ScheduledPromptStatus.ACTIVE, defaultNowMs),
                    timestamps = ScheduleTimestamps(defaultNowMs, defaultNowMs),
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
        ) = Unit
    }

    @Test
    fun `delivered run pushes reply text and records success`() =
        runTest {
            val prompt = samplePrompt()
            val repo = FakeRepository(claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Runnable(prompt)) })
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("今日無新帳單") }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(1, processed, "runPollOnce must report the claimed prompt count")
            assertEquals(listOf("sched-1"), executor.executedIds, "Executor must run the claimed prompt")
            assertEquals(1, adapter.pushes.size, "Delivered outcome must push exactly once")
            assertEquals("U123", adapter.pushes[0].first, "Push must target the prompt owner's externalUserId")
            assertEquals("今日無新帳單", adapter.pushes[0].second.text, "Push text must match Delivered reply")
            assertFalse(adapter.pushes[0].second.isError, "Delivered reply must not be flagged as an error")
            assertEquals(listOf("sched-1" to baseNowMs), repo.successes, "Successful delivery must record success")
            assertTrue(repo.failures.isEmpty(), "Successful delivery must not record failures")
            assertTrue(repo.silentSkips.isEmpty(), "Successful delivery must not record silent skips")
        }

    @Test
    fun `silent skip records silent skip without pushing`() =
        runTest {
            val prompt = samplePrompt()
            val repo = FakeRepository(claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Runnable(prompt)) })
            val executor = FakeExecutor { ScheduledPromptRunOutcome.SilentSkip }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(1, processed, "runPollOnce must count the silent-skipped claim")
            assertTrue(adapter.pushes.isEmpty(), "SilentSkip must not send any push message")
            assertEquals(listOf("sched-1" to baseNowMs), repo.silentSkips, "SilentSkip must call recordSilentSkip")
            assertTrue(repo.successes.isEmpty(), "SilentSkip must not call recordSuccess")
            assertTrue(repo.failures.isEmpty(), "SilentSkip must not call recordFailure")
        }

    @Test
    fun `failed run records failure and pushes immediate Traditional Chinese error notice`() =
        runTest {
            val prompt = samplePrompt(title = "晨間摘要")
            val repo = FakeRepository(claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Runnable(prompt)) })
            repo.seed(prompt)
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Failed("Gemini API timeout") }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            runner.runPollOnce()

            assertEquals(1, repo.failures.size, "Failed run must record one failure")
            assertEquals("Gemini API timeout", repo.failures[0].third, "Recorded error must match failure reason")
            assertEquals(1, adapter.pushes.size, "Failed run must push an immediate error notice")
            val reply = adapter.pushes[0].second
            assertTrue(reply.isError, "Failure notice must be marked isError=true")
            assertTrue(reply.text.contains("晨間摘要"), "Failure notice must include the schedule title")
            assertTrue(reply.text.contains("Gemini API timeout"), "Failure notice must include the failure reason")
            assertFalse(reply.text.contains("自動暫停"), "Non-auto-paused failure notice must not claim auto-pause")
        }

    @Test
    fun `fifth consecutive failure pushes auto pause notice explaining how to resume`() =
        runTest {
            val prompt = samplePrompt(title = "每週報表")
            val repo = FakeRepository(claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Runnable(prompt)) })
            repo.seed(prompt)
            repo.setFailureCount(prompt.id, 4)
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Failed("OAuth expired") }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            runner.runPollOnce()

            assertEquals(1, adapter.pushes.size, "Auto-paused failure must still push a single notice")
            val text = adapter.pushes[0].second.text
            assertTrue(adapter.pushes[0].second.isError, "Auto-pause notice must be marked isError=true")
            assertTrue(text.contains("每週報表"), "Auto-pause notice must include the schedule title")
            assertTrue(text.contains("OAuth expired"), "Auto-pause notice must include the failure reason")
            assertTrue(text.contains("5"), "Auto-pause notice must mention 5 consecutive failures")
            assertTrue(text.contains("暫停"), "Auto-pause notice must explain that the schedule was paused")
            assertTrue(text.contains("恢復"), "Auto-pause notice must explain that it can be resumed via chat")
        }

    @Test
    fun `auto pause notice reports actual consecutive failure count when threshold is customized`() =
        runTest {
            val prompt = samplePrompt(title = "自訂門檻任務")
            val repo =
                FakeRepository(
                    claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Runnable(prompt)) },
                    failureThreshold = 3,
                )
            repo.seed(prompt)
            repo.setFailureCount(prompt.id, 2)
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Failed("upstream error") }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            runner.runPollOnce()

            assertEquals(1, adapter.pushes.size, "Auto-paused failure must push one notice")
            val text = adapter.pushes[0].second.text
            assertTrue(text.contains("連續失敗 3 次"), "Auto-pause notice must report the actual failure count (3), got: $text")
        }

    @Test
    fun `push failure on delivered outcome records failure without sending a second error push`() =
        runTest {
            val prompt = samplePrompt()
            val repo = FakeRepository(claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Runnable(prompt)) })
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("報告內容") }
            val adapter = FakeChannelAdapter(pushBehavior = { _, _ -> throw IllegalStateException("LINE 500") })
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(1, processed, "runPollOnce must finish without throwing on push failure")
            assertEquals(1, adapter.pushes.size, "Runner must not send a second error push to a failing transport")
            assertTrue(repo.successes.isEmpty(), "Failed push must not record success")
            assertEquals(1, repo.failures.size, "Failed push must record failure")
            assertTrue(
                repo.failures[0].third.contains("推播傳送失敗"),
                "Recorded failure must describe the push failure",
            )
            assertTrue(
                repo.failures[0].third.contains("LINE 500"),
                "Recorded failure must preserve the underlying push error message",
            )
        }

    @Test
    fun `push failure on error notice does not abort remaining claims`() =
        runTest {
            val first = samplePrompt(id = "sched-1", title = "第一個")
            val second = samplePrompt(id = "sched-2", title = "第二個")
            val repo =
                FakeRepository(
                    claimBehavior = { _, _ ->
                        listOf(
                            DueScheduledPromptClaim.Runnable(first),
                            DueScheduledPromptClaim.Runnable(second),
                        )
                    },
                )
            val executor =
                FakeExecutor { prompt ->
                    if (prompt.id == "sched-1") {
                        ScheduledPromptRunOutcome.Failed("boom")
                    } else {
                        ScheduledPromptRunOutcome.Delivered("second ok")
                    }
                }
            var pushCalls = 0
            val adapter =
                FakeChannelAdapter(
                    pushBehavior = { _, _ ->
                        pushCalls++
                        if (pushCalls == 1) throw IllegalStateException("push unavailable")
                    },
                )
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(2, processed, "Both claims must be processed despite error-notice push failure")
            assertEquals(listOf("sched-1", "sched-2"), executor.executedIds, "Second prompt must still execute")
            assertEquals(listOf("sched-2" to baseNowMs), repo.successes, "Second prompt must record success")
        }

    @Test
    fun `missing channel adapter records failure skips execution and continues`() =
        runTest {
            val missing = samplePrompt(id = "sched-missing", channel = "telegram")
            val valid = samplePrompt(id = "sched-ok", channel = "line")
            val repo =
                FakeRepository(
                    claimBehavior = { _, _ ->
                        listOf(
                            DueScheduledPromptClaim.Runnable(missing),
                            DueScheduledPromptClaim.Runnable(valid),
                        )
                    },
                )
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("done") }
            val adapter = FakeChannelAdapter(channelName = "line")
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(2, processed, "runPollOnce must process both claims")
            assertEquals(listOf("sched-ok"), executor.executedIds, "Missing adapter prompt must not execute")
            assertEquals(1, repo.failures.size, "Missing adapter must record failure")
            assertEquals("sched-missing", repo.failures[0].first, "Failure must be recorded for the missing-adapter prompt")
            assertTrue(
                repo.failures[0].third.contains("找不到通道 telegram"),
                "Failure message must identify the missing channel",
            )
            assertEquals(1, adapter.pushes.size, "Valid prompt must still push normally")
        }

    @Test
    fun `unexpected executor exception is converted to Failed outcome and notified`() =
        runTest {
            val prompt = samplePrompt(title = "異常排程")
            val repo = FakeRepository(claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Runnable(prompt)) })
            val executor = FakeExecutor { throw IllegalStateException("unexpected boom") }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(1, processed, "runPollOnce must recover from executor exception")
            assertEquals(1, repo.failures.size, "Executor exception must record failure")
            assertTrue(
                repo.failures[0].third.contains("unexpected boom"),
                "Recorded failure must include exception message",
            )
            assertEquals(1, adapter.pushes.size, "Executor exception must still notify the user")
            assertTrue(adapter.pushes[0].second.isError, "Exception notice must be marked isError=true")
        }

    @Test
    fun `missed one-shot claim does not execute push or mutate status`() =
        runTest {
            val missed = samplePrompt(id = "sched-missed")
            val repo = FakeRepository(claimBehavior = { _, _ -> listOf(DueScheduledPromptClaim.Missed(missed)) })
            val executor = FakeExecutor()
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(1, processed, "Missed claim still counts in processed claims")
            assertTrue(executor.executedIds.isEmpty(), "Missed prompt must never execute")
            assertTrue(adapter.pushes.isEmpty(), "Missed prompt must never push")
            assertTrue(repo.successes.isEmpty(), "Missed prompt must not record success")
            assertTrue(repo.silentSkips.isEmpty(), "Missed prompt must not record silent skip")
            assertTrue(repo.failures.isEmpty(), "Missed prompt must not record failure")
        }

    @Test
    fun `repository claim failure degrades gracefully and returns zero`() =
        runTest {
            val repo = FakeRepository(claimBehavior = { _, _ -> throw IllegalStateException("sqlite busy") })
            val executor = FakeExecutor()
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(0, processed, "Failed claim poll must return 0 without throwing")
            assertTrue(executor.executedIds.isEmpty(), "No prompt should execute when claiming fails")
            assertTrue(adapter.pushes.isEmpty(), "No push should occur when claiming fails")
        }

    @Test
    fun `repository record failure degrades gracefully without breaking subsequent claims`() =
        runTest {
            val first = samplePrompt(id = "sched-1")
            val second = samplePrompt(id = "sched-2")
            val repo =
                FakeRepository(
                    claimBehavior = { _, _ ->
                        listOf(
                            DueScheduledPromptClaim.Runnable(first),
                            DueScheduledPromptClaim.Runnable(second),
                        )
                    },
                    recordSuccessBehavior = { id, _ ->
                        if (id == "sched-1") throw IllegalStateException("transient write failure")
                    },
                )
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("ok") }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(2, processed, "Transient recordSuccess error must not abort remaining claims")
            assertEquals(listOf("sched-1", "sched-2"), executor.executedIds, "Second claim must still execute")
            assertEquals(2, adapter.pushes.size, "Both deliveries must occur")
        }

    @Test
    fun `start is idempotent polls on interval and stop cancels polling`() =
        runTest {
            val repo = FakeRepository()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeExecutor(),
                    channelAdapters = emptyMap(),
                    scope = this,
                    pollIntervalMs = 1_000L,
                    clockMs = { baseNowMs },
                )

            runner.start()
            runner.start()
            runCurrent()
            assertEquals(1, repo.claimCalls.size, "Idempotent start must run exactly one immediate poll")

            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(2, repo.claimCalls.size, "Polling must run again after pollIntervalMs")

            runner.stop()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(2, repo.claimCalls.size, "No more polls may fire after stop()")
        }

    @Test
    fun `cancellation exception from claimDuePrompts is rethrown`() =
        runTest {
            val repo = FakeRepository(claimBehavior = { _, _ -> throw CancellationException("cancelled") })
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeExecutor(),
                    channelAdapters = emptyMap(),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            assertThrows<CancellationException> { runner.runPollOnce() }
        }

    companion object {
        private const val DEFAULT_NOW_MS = 1_700_000_000_000L
    }
}
