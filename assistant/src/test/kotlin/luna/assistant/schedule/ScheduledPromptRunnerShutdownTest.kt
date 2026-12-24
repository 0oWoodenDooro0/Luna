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
import luna.assistant.domain.ChannelAdapter
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
import luna.assistant.engine.ScheduledPromptExecutor
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledPromptRunnerShutdownTest {
    private val baseNowMs = 1_700_000_000_000L

    private fun samplePrompt(
        id: String,
        title: String = "排程 $id",
    ) = ScheduledPrompt(
        id = id,
        owner = ScheduleOwner(assistantUserId = "user-1", channel = "line", externalUserId = "U123"),
        content = ScheduleContent(title = title, prompt = "檢查內容"),
        rule = ScheduleRule(spec = ScheduleSpec.Daily(LocalTime.of(9, 0)), timezone = ZoneId.of("Asia/Taipei")),
        state = ScheduleState(status = ScheduledPromptStatus.ACTIVE, nextRunAtMs = baseNowMs),
        timestamps = ScheduleTimestamps(createdAtMs = baseNowMs - 60_000L, updatedAtMs = baseNowMs - 60_000L),
    )

    private class RecordingAdapter : ChannelAdapter {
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
        }
    }

    private class QueuedFakeRepository(
        initialClaims: List<DueScheduledPromptClaim>,
    ) : ScheduledPromptRepository {
        private val queue = ArrayDeque(initialClaims)
        val claimLimits = mutableListOf<Int>()
        val successes = mutableListOf<String>()

        val remainingCount: Int
            get() = queue.size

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
            claimLimits += limit
            if (queue.isEmpty()) return emptyList()
            val take = limit.coerceAtMost(queue.size)
            return List(take) { queue.removeFirst() }
        }

        override suspend fun recordSuccess(
            id: String,
            runAtMs: Long,
        ) {
            successes += id
        }

        override suspend fun recordSilentSkip(
            id: String,
            runAtMs: Long,
        ) = Unit

        override suspend fun recordFailure(
            id: String,
            runAtMs: Long,
            errorMessage: String,
        ): ScheduleFailureOutcome = error("unused")

        override suspend fun recordManualFailure(
            id: String,
            runAtMs: Long,
            errorMessage: String,
        ) = Unit
    }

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
            val executed = mutableListOf<String>()
            val executor =
                object : ScheduledPromptExecutor {
                    override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome {
                        executed += prompt.id
                        if (executed.size == 1) {
                            firstStarted.complete(Unit)
                            allowFirstToFinish.await()
                        }
                        return ScheduledPromptRunOutcome.Delivered("done ${prompt.id}")
                    }
                }
            val adapter = RecordingAdapter()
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

            assertEquals(listOf(created[0].id), executed, "Only the first due prompt should have started before cancellation")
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
                executed,
                "Remaining two due prompts must execute on the next tick",
            )
        }
    }

    @Test
    fun `runPollOnce claims with limit 1 per iteration and respects MAX_CLAIMS_PER_TICK cap`() =
        runTest {
            val totalDue = ScheduledPromptRunner.MAX_CLAIMS_PER_TICK + 5
            val claims = (1..totalDue).map { DueScheduledPromptClaim.Runnable(samplePrompt("sched-$it")) }
            val repo = QueuedFakeRepository(claims)
            val executed = mutableListOf<String>()
            val adapter = RecordingAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor =
                        object : ScheduledPromptExecutor {
                            override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome {
                                executed += prompt.id
                                return ScheduledPromptRunOutcome.Delivered("ok")
                            }
                        },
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
                executed.size,
                "Exactly MAX_CLAIMS_PER_TICK prompts must execute in a single tick",
            )
            assertTrue(
                repo.claimLimits.all { it == 1 },
                "Every claimDuePrompts call must request limit=1, got ${repo.claimLimits}",
            )
            assertEquals(5, repo.remainingCount, "Excess due prompts must remain unclaimed for the next tick")
        }

    @Test
    fun `stopAndDrain completes immediately when runner is idle between poll ticks`() =
        runTest {
            val repo = QueuedFakeRepository(emptyList())
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor =
                        object : ScheduledPromptExecutor {
                            override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome =
                                ScheduledPromptRunOutcome.Delivered("ok")
                        },
                    channelAdapters = mapOf("line" to RecordingAdapter()),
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
            val first = samplePrompt("sched-1")
            val second = samplePrompt("sched-2")
            val repo =
                QueuedFakeRepository(
                    listOf(
                        DueScheduledPromptClaim.Runnable(first),
                        DueScheduledPromptClaim.Runnable(second),
                    ),
                )
            val firstStarted = CompletableDeferred<Unit>()
            val executed = mutableListOf<String>()
            val adapter = RecordingAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor =
                        object : ScheduledPromptExecutor {
                            override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome {
                                executed += prompt.id
                                firstStarted.complete(Unit)
                                delay(200L)
                                return ScheduledPromptRunOutcome.Delivered("completed ${prompt.id}")
                            }
                        },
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
            assertEquals(listOf("sched-1"), executed, "Only the already-claimed in-flight prompt may execute")
            assertEquals(1, adapter.pushes.size, "Drained prompt must still deliver its push notification")
            assertEquals("completed sched-1", adapter.pushes[0].second.text, "Delivered push text must match prompt 1")
            assertEquals(listOf("sched-1"), repo.successes, "Drained prompt must record success")
            assertEquals(1, repo.remainingCount, "Second due prompt must remain unclaimed when shutting down mid-tick")
        }

    @Test
    fun `stopAndDrain drains in-flight manual triggerNow runs and rejects new triggers once stopping`() =
        runTest {
            val manual1 = samplePrompt("manual-1")
            val manual2 = samplePrompt("manual-2")
            val repo = QueuedFakeRepository(emptyList())
            val started = CompletableDeferred<Unit>()
            val adapter = RecordingAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor =
                        object : ScheduledPromptExecutor {
                            override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome {
                                started.complete(Unit)
                                delay(200L)
                                return ScheduledPromptRunOutcome.Delivered("manual ok ${prompt.id}")
                            }
                        },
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
            assertEquals(listOf("manual-1"), repo.successes, "Drained manual run must record success")
        }

    @Test
    fun `stopAndDrain force-cancels hung in-flight prompt when gracePeriodMs expires and returns false`() =
        runTest {
            val first = samplePrompt("sched-hung")
            val second = samplePrompt("sched-waiting")
            val repo =
                QueuedFakeRepository(
                    listOf(
                        DueScheduledPromptClaim.Runnable(first),
                        DueScheduledPromptClaim.Runnable(second),
                    ),
                )
            val firstStarted = CompletableDeferred<Unit>()
            var firstCancelled = false
            val adapter = RecordingAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor =
                        object : ScheduledPromptExecutor {
                            override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome {
                                firstStarted.complete(Unit)
                                try {
                                    CompletableDeferred<Unit>().await()
                                } catch (e: CancellationException) {
                                    firstCancelled = true
                                    throw e
                                }
                                error("unreachable")
                            }
                        },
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
            assertEquals(1, repo.remainingCount, "Second due prompt must remain unclaimed")
            assertTrue(adapter.pushes.isEmpty(), "Cancelled hung prompt must not push")
        }

    @Test
    fun `stopAndDrain rejects non-positive gracePeriodMs and runner can restart cleanly after drain`() =
        runTest {
            val repo = QueuedFakeRepository(listOf(DueScheduledPromptClaim.Runnable(samplePrompt("sched-after"))))
            val adapter = RecordingAdapter()
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor =
                        object : ScheduledPromptExecutor {
                            override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome =
                                ScheduledPromptRunOutcome.Delivered("ok ${prompt.id}")
                        },
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    pollIntervalMs = 1_000L,
                    clockMs = { baseNowMs },
                )

            assertThrows<IllegalArgumentException> { runner.stopAndDrain(gracePeriodMs = 0L) }
            assertThrows<IllegalArgumentException> { runner.stopAndDrain(gracePeriodMs = -10L) }

            assertTrue(runner.stopAndDrain(gracePeriodMs = 500L), "Draining an unstarted runner must succeed immediately")
            assertFalse(runner.triggerNow(samplePrompt("blocked")), "triggerNow must remain rejected while stopped")

            runner.start()
            runCurrent()
            assertTrue(runner.isRunning, "Runner must accept restart after stopAndDrain")
            assertEquals(listOf("sched-after"), repo.successes, "Restarted runner must claim and process due prompts")
            assertTrue(runner.triggerNow(samplePrompt("manual-ok")), "Restarted runner must accept manual triggers again")
            runCurrent()
            assertTrue(runner.stopAndDrain(gracePeriodMs = 500L), "Second drain must succeed cleanly")
        }
}
