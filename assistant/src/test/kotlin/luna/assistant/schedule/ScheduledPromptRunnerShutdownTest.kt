package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import luna.assistant.db.AssistantDatabase
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledPromptRunnerShutdownTest {
    private val baseNowMs = DEFAULT_SCHEDULE_TEST_NOW_MS

    @Test
    fun `runPollOnce claims one due prompt at a time so mid-tick cancellation leaves remaining SQLite prompts unclaimed`(
        @TempDir tempDir: Path,
    ) = runTest {
        var nowMs = baseNowMs
        val dbPath = tempDir.resolve("assistant-drain.db").toString()
        AssistantDatabase.connect(dbPath = dbPath).use { db ->
            val repo = SqliteScheduledPromptRepository(sqlite = db.sqlite, clock = { nowMs })
            val created =
                (1..3).map { idx ->
                    val dueAtMs = baseNowMs + idx * 1_000L
                    repo.create(
                        ScheduledPromptDraft(
                            owner = ScheduleOwner("user-1", "line", "U123"),
                            content = ScheduleContent(title = "單次任務 $idx", prompt = "執行 $idx"),
                            rule = ScheduleRule(ScheduleSpec.Once(dueAtMs), ZoneId.of("Asia/Taipei")),
                        ),
                    )
                }

            nowMs = baseNowMs + 10_000L
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstToFinish = CompletableDeferred<Unit>()
            val executor =
                FakeScheduledPromptExecutor { prompt ->
                    if (prompt.id == created[0].id) {
                        firstStarted.complete(Unit)
                        allowFirstToFinish.await()
                    }
                    ScheduledPromptRunOutcome.Delivered("done ${prompt.id}")
                }
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { nowMs },
                )

            val tickJob =
                launch {
                    try {
                        runner.runPollOnce()
                    } catch (_: CancellationException) {
                        // Expected mid-tick cancellation
                    }
                }
            firstStarted.await()
            tickJob.cancel()
            tickJob.join()

            assertEquals(
                listOf(created[0].id),
                executor.executedIds,
                "Only the first due prompt should have started before cancellation",
            )
            val firstState = repo.findById("user-1", created[0].id)
            val secondState = repo.findById("user-1", created[1].id)
            val thirdState = repo.findById("user-1", created[2].id)
            assertNotNull(firstState, "First schedule must exist")
            assertNotNull(secondState, "Second schedule must exist")
            assertNotNull(thirdState, "Third schedule must exist")
            assertEquals(ScheduledPromptStatus.COMPLETED, firstState.state.status, "Claimed one-shot prompt was marked COMPLETED")
            assertEquals(
                ScheduledPromptStatus.ACTIVE,
                secondState.state.status,
                "Second one-shot prompt must remain ACTIVE and unclaimed after mid-tick cancellation",
            )
            assertEquals(
                ScheduledPromptStatus.ACTIVE,
                thirdState.state.status,
                "Third one-shot prompt must remain ACTIVE and unclaimed after mid-tick cancellation",
            )

            // Subsequent tick after restart must pick up the two unclaimed prompts cleanly.
            val recoveredCount = runner.runPollOnce()
            assertEquals(2, recoveredCount, "Subsequent poll must claim and run the remaining two due prompts")
            assertEquals(
                listOf(created[0].id, created[1].id, created[2].id),
                executor.executedIds,
                "Remaining two due prompts must execute on the next tick",
            )
        }
    }

    @Test
    fun `runPollOnce claims with limit 1 per iteration and respects MAX_CLAIMS_PER_TICK cap`() =
        runTest {
            val totalDue = ScheduledPromptRunner.MAX_CLAIMS_PER_TICK + 5
            val claims = (1..totalDue).map { DueScheduledPromptClaim.Runnable(sampleScheduledPrompt(id = "sched-$it")) }
            val repo = FakeScheduledPromptRepository(claims)
            val adapter = FakeChannelAdapter()
            val executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered("ok") }
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = backgroundScope,
                    clockMs = { baseNowMs },
                )

            val processed = runner.runPollOnce()

            assertEquals(
                ScheduledPromptRunner.MAX_CLAIMS_PER_TICK,
                processed,
                "runPollOnce must stop after MAX_CLAIMS_PER_TICK prompts",
            )
            assertEquals(
                ScheduledPromptRunner.MAX_CLAIMS_PER_TICK,
                executor.executedIds.size,
                "Exactly MAX_CLAIMS_PER_TICK prompts must execute in a single tick",
            )
            assertTrue(
                repo.claimCalls.all { it.second == 1 },
                "Every claimDuePrompts call must request limit=1, got ${repo.claimCalls}",
            )
            assertEquals(5, repo.remainingClaimCount, "Excess due prompts must remain unclaimed for the next tick")
        }

    @Test
    fun `stopAndDrain completes immediately when runner is idle between poll ticks`() =
        runTest {
            val repo = FakeScheduledPromptRepository()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor(),
                    channelAdapters = mapOf("line" to FakeChannelAdapter()),
                    scope = this,
                    pollIntervalMs = 60_000L,
                    clockMs = { baseNowMs },
                )

            runner.start()
            runCurrent()
            assertTrue(runner.isRunning, "Runner must report active after start()")

            val drained = runner.stopAndDrain(gracePeriodMs = 5_000L)

            assertTrue(drained, "Idle runner must drain cleanly without hitting timeout")
            assertFalse(runner.isRunning, "Runner must report not running after stopAndDrain")
            assertEquals(0L, currentTime, "Stopping an idle runner must wake the poll sleep immediately without waiting pollIntervalMs")
        }

    @Test
    fun `stopAndDrain waits for in-flight prompt to finish and leaves subsequent due prompts unclaimed`() =
        runTest {
            val first = sampleScheduledPrompt(id = "sched-1")
            val second = sampleScheduledPrompt(id = "sched-2")
            val repo =
                FakeScheduledPromptRepository(
                    listOf(
                        DueScheduledPromptClaim.Runnable(first),
                        DueScheduledPromptClaim.Runnable(second),
                    ),
                )
            val firstStarted = CompletableDeferred<Unit>()
            val adapter = FakeChannelAdapter()
            val executor =
                FakeScheduledPromptExecutor { prompt ->
                    firstStarted.complete(Unit)
                    delay(200L)
                    ScheduledPromptRunOutcome.Delivered("completed ${prompt.id}")
                }
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    pollIntervalMs = 30_000L,
                    clockMs = { baseNowMs },
                )

            runner.start()
            firstStarted.await()

            val drainDeferred = async { runner.stopAndDrain(gracePeriodMs = 1_000L) }
            runCurrent()
            assertFalse(runner.isRunning, "Runner must stop reporting isRunning once drain starts")

            advanceTimeBy(200L)
            runCurrent()
            val drained = drainDeferred.await()

            assertTrue(drained, "In-flight prompt finishing within grace period must drain cleanly")
            assertEquals(
                listOf("sched-1"),
                executor.executedIds,
                "Only the already-claimed in-flight prompt may execute",
            )
            assertEquals(1, adapter.pushes.size, "Drained prompt must still deliver its push notification")
            assertEquals("completed sched-1", adapter.pushes[0].second.text, "Delivered push text must match prompt 1")
            assertEquals(
                listOf("sched-1" to baseNowMs),
                repo.successes,
                "Drained prompt must record success",
            )
            assertEquals(
                1,
                repo.remainingClaimCount,
                "Second due prompt must remain unclaimed when shutting down mid-tick",
            )
        }

    @Test
    fun `stopAndDrain drains in-flight manual triggerNow runs and rejects new triggers once stopping`() =
        runTest {
            val manual1 = sampleScheduledPrompt(id = "manual-1")
            val manual2 = sampleScheduledPrompt(id = "manual-2")
            val repo = FakeScheduledPromptRepository()
            val started = CompletableDeferred<Unit>()
            val adapter = FakeChannelAdapter()
            val executor =
                FakeScheduledPromptExecutor { prompt ->
                    started.complete(Unit)
                    delay(200L)
                    ScheduledPromptRunOutcome.Delivered("manual ok ${prompt.id}")
                }
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    clockMs = { baseNowMs },
                )

            assertTrue(runner.triggerNow(manual1), "Manual trigger before shutdown must be accepted")
            started.await()

            val drainDeferred = async { runner.stopAndDrain(gracePeriodMs = 1_000L) }
            runCurrent()
            assertFalse(runner.triggerNow(manual2), "New manual trigger during shutdown drain must be rejected")

            advanceTimeBy(200L)
            runCurrent()
            val drained = drainDeferred.await()

            assertTrue(drained, "In-flight manual run finishing within grace period must drain cleanly")
            assertEquals(1, adapter.pushes.size, "Drained manual run must still deliver push notification")
            assertEquals(
                listOf("manual-1" to baseNowMs),
                repo.successes,
                "Drained manual run must record success",
            )
        }

    @Test
    fun `stopAndDrain force-cancels hung in-flight prompt when gracePeriodMs expires and returns false`() =
        runTest {
            val first = sampleScheduledPrompt(id = "sched-hung")
            val second = sampleScheduledPrompt(id = "sched-waiting")
            val repo =
                FakeScheduledPromptRepository(
                    listOf(
                        DueScheduledPromptClaim.Runnable(first),
                        DueScheduledPromptClaim.Runnable(second),
                    ),
                )
            val firstStarted = CompletableDeferred<Unit>()
            var firstCancelled = false
            val adapter = FakeChannelAdapter()
            val executor =
                FakeScheduledPromptExecutor {
                    firstStarted.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        firstCancelled = true
                        throw e
                    }
                    error("unreachable")
                }
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = executor,
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    pollIntervalMs = 30_000L,
                    clockMs = { baseNowMs },
                )

            runner.start()
            firstStarted.await()

            val drainDeferred = async { runner.stopAndDrain(gracePeriodMs = 300L) }
            advanceTimeBy(300L)
            runCurrent()
            val drained = drainDeferred.await()

            assertFalse(drained, "Expired grace period must report drained=false")
            assertTrue(firstCancelled, "Hung in-flight prompt must be cancelled once grace period expires")
            assertFalse(runner.isRunning, "Runner must not be running after timed-out drain")
            assertEquals(1, repo.remainingClaimCount, "Second due prompt must remain unclaimed")
            assertTrue(adapter.pushes.isEmpty(), "Cancelled hung prompt must not push")
        }

    @Test
    fun `stopAndDrain rejects non-positive gracePeriodMs and runner can restart cleanly after drain`() =
        runTest {
            val repo = FakeScheduledPromptRepository(listOf(DueScheduledPromptClaim.Runnable(sampleScheduledPrompt(id = "sched-after"))))
            val adapter = FakeChannelAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor { prompt -> ScheduledPromptRunOutcome.Delivered("ok ${prompt.id}") },
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    pollIntervalMs = 1_000L,
                    clockMs = { baseNowMs },
                )

            assertThrows<IllegalArgumentException> { runner.stopAndDrain(gracePeriodMs = 0L) }
            assertThrows<IllegalArgumentException> { runner.stopAndDrain(gracePeriodMs = -10L) }

            assertTrue(runner.stopAndDrain(gracePeriodMs = 500L), "Draining an unstarted runner must succeed immediately")
            assertFalse(
                runner.triggerNow(sampleScheduledPrompt(id = "blocked")),
                "triggerNow must remain rejected while stopped",
            )

            runner.start()
            runCurrent()
            assertTrue(runner.isRunning, "Runner must accept restart after stopAndDrain")
            assertEquals(
                listOf("sched-after" to baseNowMs),
                repo.successes,
                "Restarted runner must claim and process due prompts",
            )
            assertTrue(
                runner.triggerNow(sampleScheduledPrompt(id = "manual-ok")),
                "Restarted runner must accept manual triggers again",
            )
            runCurrent()
            assertTrue(runner.stopAndDrain(gracePeriodMs = 500L), "Second drain must succeed cleanly")
        }
}
