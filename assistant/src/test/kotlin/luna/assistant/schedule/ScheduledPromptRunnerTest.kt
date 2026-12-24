package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledPromptRunnerTest {
    private val baseNowMs = DEFAULT_SCHEDULE_TEST_NOW_MS

    @Test
    fun `delivered run pushes reply text and records success`() =
        runTest {
            val prompt = sampleScheduledPrompt()
            val repo = FakeScheduledPromptRepository(claims = listOf(DueScheduledPromptClaim.Runnable(prompt)))
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered("今日無新帳單") }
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
            val prompt = sampleScheduledPrompt()
            val repo = FakeScheduledPromptRepository(claims = listOf(DueScheduledPromptClaim.Runnable(prompt)))
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.SilentSkip }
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
    fun `missed one-shot claim does not execute push or mutate status`() =
        runTest {
            val missed = sampleScheduledPrompt(id = "sched-missed")
            val repo = FakeScheduledPromptRepository(claims = listOf(DueScheduledPromptClaim.Missed(missed)))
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

            assertEquals(1, processed, "Missed claim still counts in processed claims")
            assertTrue(executor.executedIds.isEmpty(), "Missed prompt must never execute")
            assertTrue(adapter.pushes.isEmpty(), "Missed prompt must never push")
            assertTrue(repo.successes.isEmpty(), "Missed prompt must not record success")
            assertTrue(repo.silentSkips.isEmpty(), "Missed prompt must not record silent skip")
            assertTrue(repo.failures.isEmpty(), "Missed prompt must not record failure")
        }

    @Test
    fun `start is idempotent polls on interval and stop cancels polling`() =
        runTest {
            val repo = FakeScheduledPromptRepository()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor(),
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
            val repo = FakeScheduledPromptRepository(claimBehavior = { _, _ -> throw CancellationException("cancelled") })
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor(),
                    channelAdapters = emptyMap(),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            assertThrows<CancellationException> { runner.runPollOnce() }
        }
}
