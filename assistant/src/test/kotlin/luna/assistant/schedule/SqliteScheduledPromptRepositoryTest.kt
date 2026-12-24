package luna.assistant.schedule

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import luna.assistant.db.AssistantDatabase
import java.nio.file.Path
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteScheduledPromptRepositoryTest {
    private val taipei: ZoneId = ZoneId.of("Asia/Taipei")
    private lateinit var tempDir: Path
    private lateinit var db: AssistantDatabase
    private lateinit var clockMs: AtomicLong

    @BeforeTest
    fun setUp() {
        tempDir =
            java.nio.file.Files
                .createTempDirectory("luna-schedule-repo-test")
                .createDirectories()
        db = AssistantDatabase.connect(dbPath = tempDir.resolve("assistant.db").toString())
        clockMs = AtomicLong(epoch(2026, 12, 23, 8, 0))
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    private fun epoch(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
    ): Long = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, taipei).toInstant().toEpochMilli()

    private fun repo(maxActive: Int = 10): SqliteScheduledPromptRepository =
        SqliteScheduledPromptRepository(
            sqlite = db.sqlite,
            maxActivePerPrincipal = maxActive,
            clock = { clockMs.get() },
        )

    private fun draft(
        userId: String = "alice",
        title: String = "Daily brief",
        spec: ScheduleSpec = ScheduleSpec.Daily(LocalTime.of(9, 0)),
        notifyMode: NotifyMode = NotifyMode.ALWAYS,
    ): ScheduledPromptDraft =
        ScheduledPromptDraft(
            owner = ScheduleOwner(assistantUserId = userId, channel = "line", externalUserId = "U-$userId"),
            content = ScheduleContent(title = title, prompt = "Summarize bills", notifyMode = notifyMode),
            rule = ScheduleRule(spec = spec, timezone = taipei),
        )

    @Test
    fun `CRUD operations strictly isolate principals`() =
        runTest {
            val repository = repo()
            val aliceSchedule = repository.create(draft(userId = "alice", title = "Alice job"))
            val bobSchedule = repository.create(draft(userId = "bob", title = "Bob job"))

            assertEquals(listOf(aliceSchedule.id), repository.listByPrincipal("alice").map { it.id })
            assertEquals(listOf(bobSchedule.id), repository.listByPrincipal("bob").map { it.id })
            assertNotNull(repository.findById("alice", aliceSchedule.id))
            assertNull(repository.findById("bob", aliceSchedule.id))
            assertNull(repository.update("bob", aliceSchedule.id, ScheduledPromptUpdate(title = "Hijack")))
            assertFalse(repository.delete("bob", aliceSchedule.id), "bob must not delete alice's schedule")
            assertNotNull(repository.findById("alice", aliceSchedule.id))

            assertTrue(repository.delete("alice", aliceSchedule.id), "alice should delete her own schedule")
            assertNull(repository.findById("alice", aliceSchedule.id))
        }

    @Test
    fun `enforces per-principal active cap on create and resume`() =
        runTest {
            val repository = repo(maxActive = 2)
            val s1 = repository.create(draft(userId = "alice", title = "S1"))
            repository.create(draft(userId = "alice", title = "S2"))

            assertFailsWith<ActiveScheduleCapExceededException> {
                repository.create(draft(userId = "alice", title = "S3"))
            }
            // Different principal is unaffected
            repository.create(draft(userId = "bob", title = "B1"))

            // Pausing S1 frees a slot
            val paused = repository.update("alice", s1.id, ScheduledPromptUpdate(status = ScheduledPromptStatus.PAUSED))
            assertEquals(ScheduledPromptStatus.PAUSED, paused?.state?.status)
            assertNull(paused?.state?.nextRunAtMs)

            repository.create(draft(userId = "alice", title = "S3"))

            // Resuming S1 while 2 others are ACTIVE fails
            assertFailsWith<ActiveScheduleCapExceededException> {
                repository.update("alice", s1.id, ScheduledPromptUpdate(status = ScheduledPromptStatus.ACTIVE))
            }
        }

    @Test
    fun `claimDuePrompts is atomic and never double-fires across concurrent claims`() =
        runTest {
            val repository = repo()
            val created = repository.create(draft(spec = ScheduleSpec.Interval(30)))
            val dueTime = created.state.nextRunAtMs!!
            clockMs.set(dueTime)

            val claims =
                listOf(
                    async { repository.claimDuePrompts(nowMs = dueTime) },
                    async { repository.claimDuePrompts(nowMs = dueTime) },
                ).awaitAll().flatten()

            assertEquals(1, claims.size, "concurrent claims must return the due schedule only once")
            val claimed = assertNotNull(claims.single() as? DueScheduledPromptClaim.Runnable)
            assertEquals(created.id, claimed.prompt.id)
            assertEquals(dueTime + 30 * 60_000L, claimed.prompt.state.nextRunAtMs)

            // Re-claiming immediately returns empty
            assertTrue(repository.claimDuePrompts(nowMs = dueTime).isEmpty(), "claimed schedule must not fire twice")
        }

    @Test
    fun `once schedule transitions to COMPLETED within grace window and MISSED beyond grace`() =
        runTest {
            val repository = repo()
            val withinGraceRunAt = epoch(2026, 12, 23, 9, 0)
            val onTime = repository.create(draft(title = "On time", spec = ScheduleSpec.Once(withinGraceRunAt)))

            val onTimeClaims = repository.claimDuePrompts(nowMs = withinGraceRunAt + 15 * 60_000L)
            assertEquals(1, onTimeClaims.size)
            assertTrue(onTimeClaims.single() is DueScheduledPromptClaim.Runnable, "ONCE within grace window must be Runnable")
            val persistedOnTime = repository.findById("alice", onTime.id)!!
            assertEquals(ScheduledPromptStatus.COMPLETED, persistedOnTime.state.status)
            assertNull(persistedOnTime.state.nextRunAtMs)

            // Create a fresh ONCE schedule and claim it past the 15-minute grace window
            val late = repository.create(draft(title = "Late", spec = ScheduleSpec.Once(epoch(2026, 12, 23, 9, 30))))
            val lateClaim = repository.claimDuePrompts(nowMs = epoch(2026, 12, 23, 9, 46)).single()
            assertTrue(lateClaim is DueScheduledPromptClaim.Missed, "ONCE beyond grace window must be Missed")
            assertEquals(late.id, lateClaim.prompt.id)
            val persistedLate = repository.findById("alice", late.id)!!
            assertEquals(ScheduledPromptStatus.MISSED, persistedLate.state.status)
            assertEquals(ScheduledRunStatus.MISSED, persistedLate.state.lastStatus)
            assertNull(persistedLate.state.nextRunAtMs)
        }

    @Test
    fun `recordFailure auto-pauses at 5 and success, silent skip, or resume resets counter`() =
        runTest {
            val repository = repo()
            val created = repository.create(draft(spec = ScheduleSpec.Daily(LocalTime.of(9, 0))))
            val runAt = epoch(2026, 12, 23, 9, 0)

            repeat(4) { idx ->
                val outcome = repository.recordFailure(created.id, runAt + idx, "err-$idx")
                assertEquals(idx + 1, outcome.consecutiveFailures)
                assertFalse(outcome.autoPaused, "failure ${idx + 1} must not auto-pause before threshold")
                assertEquals(ScheduledPromptStatus.ACTIVE, outcome.prompt.state.status)
            }

            // Silent skip resets consecutiveFailures and clears lastError
            repository.recordSilentSkip(created.id, runAt + 10)
            val afterSkip = repository.findById("alice", created.id)!!
            assertEquals(0, afterSkip.state.consecutiveFailures)
            assertEquals(ScheduledRunStatus.SILENT_SKIP, afterSkip.state.lastStatus)
            assertNull(afterSkip.state.lastError)

            // 5 consecutive failures auto-pause
            repeat(4) { idx ->
                assertFalse(
                    repository.recordFailure(created.id, runAt + 20 + idx, "boom-$idx").autoPaused,
                    "failure ${idx + 1} must not auto-pause before 5",
                )
            }
            val pausedOutcome = repository.recordFailure(created.id, runAt + 25, "final-boom")
            assertEquals(5, pausedOutcome.consecutiveFailures)
            assertTrue(pausedOutcome.autoPaused, "5th consecutive failure must auto-pause the schedule")
            assertEquals(ScheduledPromptStatus.PAUSED, pausedOutcome.prompt.state.status)
            assertNull(pausedOutcome.prompt.state.nextRunAtMs)
            assertEquals("final-boom", pausedOutcome.prompt.state.lastError)

            // Resuming clears error, resets consecutiveFailures, and recomputes nextRunAtMs
            clockMs.set(epoch(2026, 12, 24, 8, 0))
            val resumed = repository.update("alice", created.id, ScheduledPromptUpdate(status = ScheduledPromptStatus.ACTIVE))!!
            assertEquals(ScheduledPromptStatus.ACTIVE, resumed.state.status)
            assertEquals(0, resumed.state.consecutiveFailures)
            assertNull(resumed.state.lastError)
            assertEquals(epoch(2026, 12, 24, 9, 0), resumed.state.nextRunAtMs)

            // Failure followed by success resets counter
            repository.recordFailure(created.id, runAt + 30, "transient")
            repository.recordSuccess(created.id, runAt + 31)
            val afterSuccess = repository.findById("alice", created.id)!!
            assertEquals(0, afterSuccess.state.consecutiveFailures)
            assertEquals(ScheduledRunStatus.SUCCEEDED, afterSuccess.state.lastStatus)
            assertNull(afterSuccess.state.lastError)
        }

    @Test
    fun `recordManualFailure records run state without pausing or rescheduling`() =
        runTest {
            val repository = repo()
            val created = repository.create(draft())
            val runAt = epoch(2026, 12, 23, 9, 0)

            // Drive to maxConsecutiveFailures - 1 (4 of 5) so a manual failure must NOT auto-pause
            repeat(4) { idx -> repository.recordFailure(created.id, runAt + idx, "auto-$idx") }

            repository.recordManualFailure(created.id, runAt + 10, "  manual boom  ")
            val afterManual = repository.findById("alice", created.id)!!
            assertEquals(runAt + 10, afterManual.state.lastRunAtMs, "Manual failure must stamp lastRunAt with runAtMs")
            assertEquals(ScheduledRunStatus.FAILED, afterManual.state.lastStatus, "Manual failure must mark lastStatus FAILED")
            assertEquals("manual boom", afterManual.state.lastError, "Manual failure error must be trimmed")
            assertEquals(ScheduledPromptStatus.ACTIVE, afterManual.state.status, "Manual failure must never change schedule status")
            assertEquals(4, afterManual.state.consecutiveFailures, "Manual failure must not increment consecutiveFailures")
            assertEquals(
                created.state.nextRunAtMs,
                afterManual.state.nextRunAtMs,
                "Manual failure must leave nextRunAt untouched",
            )

            // Blank errors normalize to Unknown error
            repository.recordManualFailure(created.id, runAt + 20, "   ")
            val afterBlank = repository.findById("alice", created.id)!!
            assertEquals("Unknown error", afterBlank.state.lastError, "Blank manual failure error must normalize to Unknown error")

            // Overlong errors truncate at MAX_ERROR_LENGTH
            repository.recordManualFailure(created.id, runAt + 30, "x".repeat(ScheduledPromptRepository.MAX_ERROR_LENGTH + 50))
            val afterLong = repository.findById("alice", created.id)!!
            assertEquals(
                ScheduledPromptRepository.MAX_ERROR_LENGTH,
                afterLong.state.lastError?.length,
                "Manual failure error must truncate at MAX_ERROR_LENGTH",
            )
            assertEquals(ScheduledPromptStatus.ACTIVE, afterLong.state.status, "Repeated manual failures must never auto-pause")
        }

    @Test
    fun `recordManualFailure works on paused schedules and rejects blank ids`() =
        runTest {
            val repository = repo()
            val created = repository.create(draft())
            repository.update("alice", created.id, ScheduledPromptUpdate(status = ScheduledPromptStatus.PAUSED))

            repository.recordManualFailure(created.id, 123L, "boom")
            val after = repository.findById("alice", created.id)!!
            assertEquals(ScheduledPromptStatus.PAUSED, after.state.status, "Manual failure must not resume a paused schedule")
            assertNull(after.state.nextRunAtMs, "Manual failure must not set a next run time on paused schedules")
            assertEquals(ScheduledRunStatus.FAILED, after.state.lastStatus, "Manual failure on paused schedule still records FAILED run status")

            // Active schedule keeps its status and schedule time
            val active = repository.create(draft(title = "Active"))
            repository.recordManualFailure(active.id, 456L, "boom")
            val afterActive = repository.findById("alice", active.id)!!
            assertEquals(ScheduledPromptStatus.ACTIVE, afterActive.state.status, "Manual failure must keep ACTIVE status")
            assertNotNull(afterActive.state.nextRunAtMs, "Manual failure must keep the scheduled next run time")

            assertFailsWith<IllegalArgumentException> {
                repository.recordManualFailure("   ", 789L, "boom")
            }
        }

    @Test
    fun `persists weekly and monthly specs accurately and rejects invalid inputs`() =
        runTest {
            val repository = repo()
            val weekly =
                repository.create(
                    draft(
                        title = "Weekly",
                        spec = ScheduleSpec.Weekly(setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY), LocalTime.of(18, 30)),
                        notifyMode = NotifyMode.CONDITIONAL,
                    ),
                )
            val loadedWeekly = repository.findById("alice", weekly.id)!!
            assertEquals(weekly.rule.spec, loadedWeekly.rule.spec)
            assertEquals(NotifyMode.CONDITIONAL, loadedWeekly.content.notifyMode)

            val monthly =
                repository.create(
                    draft(
                        title = "Monthly",
                        spec = ScheduleSpec.Monthly(31, LocalTime.of(20, 0)),
                    ),
                )
            assertEquals(monthly.rule.spec, repository.findById("alice", monthly.id)!!.rule.spec)

            // Updating title preserves nextRunAtMs
            val renamed = repository.update("alice", monthly.id, ScheduledPromptUpdate(title = "Monthly v2"))!!
            assertEquals(monthly.state.nextRunAtMs, renamed.state.nextRunAtMs)

            // Past ONCE rejected on create and update
            assertFailsWith<IllegalArgumentException> {
                repository.create(draft(spec = ScheduleSpec.Once(clockMs.get() - 1_000L)))
            }
            assertFailsWith<IllegalArgumentException> {
                repository.update("alice", monthly.id, ScheduledPromptUpdate(spec = ScheduleSpec.Once(clockMs.get())))
            }
            assertFailsWith<IllegalArgumentException> {
                repository.create(draft(title = "   "))
            }
            assertFailsWith<IllegalArgumentException> {
                repository.create(draft(title = "a".repeat(121)))
            }
        }
}
