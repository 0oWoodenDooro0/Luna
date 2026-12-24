package luna.assistant.schedule

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledPromptRunnerFailureTest {
    private val baseNowMs = DEFAULT_SCHEDULE_TEST_NOW_MS

    @Test
    fun `failed run records failure and pushes immediate Traditional Chinese error notice`() =
        runTest {
            val prompt = sampleScheduledPrompt(title = "晨間摘要")
            val repo = FakeScheduledPromptRepository(claims = listOf(DueScheduledPromptClaim.Runnable(prompt)))
            repo.seed(prompt)
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Failed("Gemini API timeout") }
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
            val prompt = sampleScheduledPrompt(title = "每週報表")
            val repo = FakeScheduledPromptRepository(claims = listOf(DueScheduledPromptClaim.Runnable(prompt)))
            repo.seed(prompt)
            repo.setFailureCount(prompt.id, 4)
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Failed("OAuth expired") }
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
            val prompt = sampleScheduledPrompt(title = "自訂門檻任務")
            val repo =
                FakeScheduledPromptRepository(
                    claims = listOf(DueScheduledPromptClaim.Runnable(prompt)),
                    failureThreshold = 3,
                )
            repo.seed(prompt)
            repo.setFailureCount(prompt.id, 2)
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Failed("upstream error") }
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
            val prompt = sampleScheduledPrompt()
            val repo = FakeScheduledPromptRepository(claims = listOf(DueScheduledPromptClaim.Runnable(prompt)))
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered("報告內容") }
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
            val first = sampleScheduledPrompt(id = "sched-1", title = "第一個")
            val second = sampleScheduledPrompt(id = "sched-2", title = "第二個")
            val repo =
                FakeScheduledPromptRepository(
                    claims =
                        listOf(
                            DueScheduledPromptClaim.Runnable(first),
                            DueScheduledPromptClaim.Runnable(second),
                        ),
                )
            val executor =
                FakeScheduledPromptExecutor { prompt ->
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
            val missing = sampleScheduledPrompt(id = "sched-missing", channel = "telegram")
            val valid = sampleScheduledPrompt(id = "sched-ok", channel = "line")
            val repo =
                FakeScheduledPromptRepository(
                    claims =
                        listOf(
                            DueScheduledPromptClaim.Runnable(missing),
                            DueScheduledPromptClaim.Runnable(valid),
                        ),
                )
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered("done") }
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
            val prompt = sampleScheduledPrompt(title = "異常排程")
            val repo = FakeScheduledPromptRepository(claims = listOf(DueScheduledPromptClaim.Runnable(prompt)))
            val executor = FakeScheduledPromptExecutor { throw IllegalStateException("unexpected boom") }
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
    fun `repository claim failure degrades gracefully and returns zero`() =
        runTest {
            val repo = FakeScheduledPromptRepository(claimBehavior = { _, _ -> throw IllegalStateException("sqlite busy") })
            val executor = FakeScheduledPromptExecutor()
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
            val first = sampleScheduledPrompt(id = "sched-1")
            val second = sampleScheduledPrompt(id = "sched-2")
            val repo =
                FakeScheduledPromptRepository(
                    claims =
                        listOf(
                            DueScheduledPromptClaim.Runnable(first),
                            DueScheduledPromptClaim.Runnable(second),
                        ),
                    recordSuccessBehavior = { id, _ ->
                        if (id == "sched-1") throw IllegalStateException("transient write failure")
                    },
                )
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered("ok") }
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
}
