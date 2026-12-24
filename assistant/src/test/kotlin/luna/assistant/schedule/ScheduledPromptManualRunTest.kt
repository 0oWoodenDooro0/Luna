package luna.assistant.schedule

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import luna.assistant.domain.ChannelAdapter
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
import luna.assistant.engine.ScheduledPromptExecutor
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScheduledPromptManualRunTest {
    private val baseNowMs = 1_700_000_000_000L

    private fun samplePrompt(
        id: String = "sched-1",
        title: String = "每日帳單檢查",
        channel: String = "line",
    ) = ScheduledPrompt(
        id = id,
        owner = ScheduleOwner(assistantUserId = "user-1", channel = channel, externalUserId = "U123"),
        content = ScheduleContent(title = title, prompt = "檢查新帳單"),
        rule = ScheduleRule(ScheduleSpec.Daily(java.time.LocalTime.of(9, 0)), java.time.ZoneId.of("Asia/Taipei")),
        state = ScheduleState(status = ScheduledPromptStatus.ACTIVE, nextRunAtMs = baseNowMs),
        timestamps = ScheduleTimestamps(createdAtMs = baseNowMs - 60_000L, updatedAtMs = baseNowMs - 60_000L),
    )

    private class FakeChannelAdapter(
        private val pushBehavior: suspend (String, OutboundReply) -> Unit = { _, _ -> },
    ) : ChannelAdapter {
        override val channelName: String = "line"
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

    private class FakeRepository : ScheduledPromptRepository {
        val claimCalls = mutableListOf<Long>()
        val successes = mutableListOf<Pair<String, Long>>()
        val silentSkips = mutableListOf<Pair<String, Long>>()
        val failures = mutableListOf<Triple<String, Long, String>>()
        val manualFailures = mutableListOf<Triple<String, Long, String>>()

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
            claimCalls += nowMs
            return emptyList()
        }

        override suspend fun recordSuccess(
            id: String,
            runAtMs: Long,
        ) {
            successes += id to runAtMs
        }

        override suspend fun recordSilentSkip(
            id: String,
            runAtMs: Long,
        ) {
            silentSkips += id to runAtMs
        }

        override suspend fun recordFailure(
            id: String,
            runAtMs: Long,
            errorMessage: String,
        ): ScheduleFailureOutcome {
            failures += Triple(id, runAtMs, errorMessage)
            error("Manual runs must never route through recordFailure")
        }

        override suspend fun recordManualFailure(
            id: String,
            runAtMs: Long,
            errorMessage: String,
        ) {
            manualFailures += Triple(id, runAtMs, errorMessage)
        }
    }

    private fun runner(
        repo: FakeRepository,
        executor: ScheduledPromptExecutor,
        adapter: ChannelAdapter?,
        scope: CoroutineScope,
    ) = ScheduledPromptRunner(
        repository = repo,
        executor = executor,
        channelAdapters = adapter?.let { mapOf(it.channelName to it) } ?: emptyMap(),
        scope = scope,
        clockMs = { baseNowMs },
    )

    @Test
    fun `triggerNow executes prompt pushes delivery and records success without claiming`() =
        runTest {
            val prompt = samplePrompt()
            val repo = FakeRepository()
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("今日無新帳單") }
            val adapter = FakeChannelAdapter()
            val subject = runner(repo, executor, adapter, backgroundScope)

            val triggered = subject.triggerNow(prompt)

            assertTrue(triggered, "triggerNow must report acceptance while the scope is active")
            runCurrent()
            assertEquals(listOf("sched-1"), executor.executedIds, "Manual run must execute the given prompt")
            assertEquals(1, adapter.pushes.size, "Manual delivery must push exactly once")
            assertEquals("U123", adapter.pushes[0].first, "Push must target the prompt owner's externalUserId")
            assertEquals("今日無新帳單", adapter.pushes[0].second.text, "Push text must match the delivered reply")
            assertFalse(adapter.pushes[0].second.isError, "Manual delivery push must not be marked as an error")
            assertEquals(listOf("sched-1" to baseNowMs), repo.successes, "Manual delivery must record success")
            assertTrue(repo.claimCalls.isEmpty(), "triggerNow must not claim due prompts")
            assertTrue(repo.manualFailures.isEmpty(), "Manual delivery must not record a manual failure")
        }

    @Test
    fun `triggerNow on silent skip pushes concise completion notice and records silent skip`() =
        runTest {
            val prompt = samplePrompt(title = "晨間摘要")
            val repo = FakeRepository()
            val executor = FakeExecutor { ScheduledPromptRunOutcome.SilentSkip }
            val adapter = FakeChannelAdapter()
            val subject = runner(repo, executor, adapter, backgroundScope)

            assertTrue(subject.triggerNow(prompt), "triggerNow must accept the manual run")
            runCurrent()
            assertEquals(1, adapter.pushes.size, "Manual silent skip must push one concise notice")
            val text = adapter.pushes[0].second.text
            assertTrue(text.contains("已手動執行完成"), "Silent skip notice must report manual completion")
            assertTrue(text.contains("沒有需要通知或處理的事項"), "Silent skip notice must explain there is nothing to act on")
            assertTrue(text.contains("晨間摘要"), "Silent skip notice must include the schedule title")
            assertFalse(adapter.pushes[0].second.isError, "Silent skip notice must not be marked as an error")
            assertEquals(listOf("sched-1" to baseNowMs), repo.silentSkips, "Manual silent skip must record silent skip")
            assertTrue(repo.successes.isEmpty(), "Manual silent skip must not record success")
            assertTrue(repo.manualFailures.isEmpty(), "Manual silent skip must not record a failure")
        }

    @Test
    fun `triggerNow on silent skip push failure records manual failure instead of silent skip`() =
        runTest {
            val repo = FakeRepository()
            val executor = FakeExecutor { ScheduledPromptRunOutcome.SilentSkip }
            val adapter = FakeChannelAdapter(pushBehavior = { _, _ -> throw IllegalStateException("LINE 500") })
            val subject = runner(repo, executor, adapter, backgroundScope)

            assertTrue(subject.triggerNow(samplePrompt()), "triggerNow must accept the manual run")
            runCurrent()
            assertEquals(1, repo.manualFailures.size, "Silent skip push failure must record a manual failure")
            assertTrue(
                repo.manualFailures[0].third.contains("推播傳送失敗"),
                "Manual failure must describe the push failure",
            )
            assertTrue(
                repo.manualFailures[0].third.contains("LINE 500"),
                "Manual failure must preserve the underlying push error",
            )
            assertTrue(repo.failures.isEmpty(), "Manual runs must never route through recordFailure")
            assertTrue(repo.silentSkips.isEmpty(), "Failed silent skip push must not record silent skip")
            assertTrue(repo.successes.isEmpty(), "Failed silent skip push must not record success")
        }

    @Test
    fun `triggerNow on failed outcome records manual failure and pushes error notice without auto pause`() =
        runTest {
            val prompt = samplePrompt(title = "每週報表")
            val repo = FakeRepository()
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Failed("OAuth expired") }
            val adapter = FakeChannelAdapter()
            val subject = runner(repo, executor, adapter, backgroundScope)

            assertTrue(subject.triggerNow(prompt), "triggerNow must accept the manual run")
            runCurrent()
            assertEquals(1, repo.manualFailures.size, "Manual failed run must record a manual failure")
            assertEquals("OAuth expired", repo.manualFailures[0].third, "Manual failure must carry the failure reason")
            assertEquals(1, adapter.pushes.size, "Manual failed run must push one error notice")
            val reply = adapter.pushes[0].second
            assertTrue(reply.isError, "Manual failure notice must be marked isError=true")
            assertTrue(reply.text.contains("每週報表"), "Manual failure notice must include the schedule title")
            assertTrue(reply.text.contains("OAuth expired"), "Manual failure notice must include the failure reason")
            assertFalse(reply.text.contains("自動暫停"), "Manual failure notice must never claim auto-pause")
            assertFalse(reply.text.contains("連續失敗"), "Manual failure notice must not mention consecutive failures")
            assertTrue(repo.failures.isEmpty(), "Manual runs must never route through recordFailure")
        }

    @Test
    fun `triggerNow on unexpected executor exception records manual failure and notifies`() =
        runTest {
            val repo = FakeRepository()
            val executor = FakeExecutor { throw IllegalStateException("unexpected boom") }
            val adapter = FakeChannelAdapter()
            val subject = runner(repo, executor, adapter, backgroundScope)

            assertTrue(subject.triggerNow(samplePrompt(title = "異常排程")), "triggerNow must accept the manual run")
            runCurrent()
            assertEquals(1, repo.manualFailures.size, "Executor exception must record a manual failure")
            assertTrue(
                repo.manualFailures[0].third.contains("unexpected boom"),
                "Manual failure must include the exception message",
            )
            assertEquals(1, adapter.pushes.size, "Executor exception must still push a manual failure notice")
            assertTrue(adapter.pushes[0].second.isError, "Exception notice must be marked isError=true")
            assertTrue(repo.failures.isEmpty(), "Manual runs must never route through recordFailure")
        }

    @Test
    fun `triggerNow on delivered push failure records manual failure`() =
        runTest {
            val repo = FakeRepository()
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("報告內容") }
            val adapter = FakeChannelAdapter(pushBehavior = { _, _ -> throw IllegalStateException("push unavailable") })
            val subject = runner(repo, executor, adapter, backgroundScope)

            assertTrue(subject.triggerNow(samplePrompt()), "triggerNow must accept the manual run")
            runCurrent()
            assertEquals(1, adapter.pushes.size, "Runner must not send a second error push to a failing transport")
            assertEquals(1, repo.manualFailures.size, "Delivery push failure must record a manual failure")
            assertTrue(
                repo.manualFailures[0].third.contains("推播傳送失敗"),
                "Manual failure must describe the push failure",
            )
            assertTrue(repo.successes.isEmpty(), "Failed delivery push must not record success")
            assertTrue(repo.failures.isEmpty(), "Manual runs must never route through recordFailure")
        }

    @Test
    fun `triggerNow with missing channel adapter records manual failure and skips execution`() =
        runTest {
            val prompt = samplePrompt(channel = "telegram")
            val repo = FakeRepository()
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("done") }
            val adapter = FakeChannelAdapter()
            val subject = runner(repo, executor, adapter, backgroundScope)

            assertTrue(subject.triggerNow(prompt), "triggerNow must accept the manual run")
            runCurrent()
            assertTrue(executor.executedIds.isEmpty(), "Missing adapter prompt must not execute")
            assertTrue(adapter.pushes.isEmpty(), "Missing adapter prompt must not push")
            assertEquals(1, repo.manualFailures.size, "Missing adapter must record a manual failure")
            assertEquals("sched-1", repo.manualFailures[0].first, "Manual failure must name the missing-adapter prompt")
            assertTrue(
                repo.manualFailures[0].third.contains("找不到通道 telegram"),
                "Manual failure must identify the missing channel",
            )
            assertTrue(repo.successes.isEmpty(), "Missing adapter must not record success")
            assertTrue(repo.failures.isEmpty(), "Manual runs must never route through recordFailure")
        }

    @Test
    fun `triggerNow returns false when scope is inactive`() =
        runTest {
            val repo = FakeRepository()
            val executor = FakeExecutor { ScheduledPromptRunOutcome.Delivered("late") }
            val adapter = FakeChannelAdapter()
            val job = Job()
            val inactiveScope = CoroutineScope(job)
            job.cancel()
            val subject = runner(repo, executor, adapter, inactiveScope)

            val triggered = subject.triggerNow(samplePrompt())

            assertFalse(triggered, "triggerNow must reject manual runs when the scope is no longer active")
            runCurrent()
            assertTrue(executor.executedIds.isEmpty(), "Cancelled scope must not execute any prompt")
            assertTrue(adapter.pushes.isEmpty(), "Cancelled scope must not push any notice")
            assertTrue(repo.manualFailures.isEmpty(), "Cancelled scope must not record failures")
        }
}
