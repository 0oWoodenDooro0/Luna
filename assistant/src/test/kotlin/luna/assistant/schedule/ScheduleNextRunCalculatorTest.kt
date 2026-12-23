package luna.assistant.schedule

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ScheduleNextRunCalculatorTest {
    private val taipei: ZoneId = ZoneId.of("Asia/Taipei")

    private fun epoch(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int = 0,
        zone: ZoneId = taipei,
    ): Long = ZonedDateTime.of(year, month, day, hour, minute, second, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `once schedule returns runAt when in future and null when past or equal`() {
        val now = epoch(2026, 12, 23, 9, 0)
        val future = epoch(2026, 12, 23, 10, 0)

        assertEquals(future, ScheduleNextRunCalculator.computeInitialNextRun(ScheduleSpec.Once(future), taipei, now))
        assertNull(ScheduleNextRunCalculator.computeInitialNextRun(ScheduleSpec.Once(now), taipei, now))
        assertNull(ScheduleNextRunCalculator.computeInitialNextRun(ScheduleSpec.Once(now - 1_000L), taipei, now))
    }

    @Test
    fun `once schedule fires within 15 minute grace window inclusive and misses beyond`() {
        val scheduled = epoch(2026, 12, 23, 9, 0)
        val spec = ScheduleSpec.Once(scheduled)

        val exactGrace = scheduled + ScheduleNextRunCalculator.ONCE_GRACE_WINDOW_MS
        assertEquals(
            DueClaimDecision.Run(nextRunAtMs = null, nextStatus = ScheduledPromptStatus.COMPLETED),
            ScheduleNextRunCalculator.evaluateDueClaim(spec, taipei, scheduled, exactGrace),
        )

        val justPastGrace = exactGrace + 1L
        assertEquals(
            DueClaimDecision.MarkMissed,
            ScheduleNextRunCalculator.evaluateDueClaim(spec, taipei, scheduled, justPastGrace),
        )
    }

    @Test
    fun `daily schedule picks same day future or next day and skips misfires without backfill`() {
        val spec = ScheduleSpec.Daily(LocalTime.of(9, 30))

        assertEquals(
            epoch(2026, 12, 23, 9, 30),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2026, 12, 23, 9, 29)),
        )
        assertEquals(
            epoch(2026, 12, 24, 9, 30),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2026, 12, 23, 9, 30)),
        )
        // Downtime misfire from Dec 20 09:30 to Dec 23 14:00 jumps straight to Dec 24 09:30
        val decision =
            ScheduleNextRunCalculator.evaluateDueClaim(
                spec = spec,
                zone = taipei,
                scheduledRunAtMs = epoch(2026, 12, 20, 9, 30),
                nowMs = epoch(2026, 12, 23, 14, 0),
            )
        assertEquals(
            DueClaimDecision.Run(
                nextRunAtMs = epoch(2026, 12, 24, 9, 30),
                nextStatus = ScheduledPromptStatus.ACTIVE,
            ),
            decision,
        )
    }

    @Test
    fun `weekly schedule selects next ISO weekday and wraps across week boundary`() {
        // 2026-12-23 is Wednesday (ISO 3)
        val spec =
            ScheduleSpec.Weekly(
                daysOfWeek = setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
                timeOfDay = LocalTime.of(8, 0),
            )

        assertEquals(
            epoch(2026, 12, 25, 8, 0),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2026, 12, 23, 10, 0)),
        )
        // After Friday 08:00, wraps to next Monday (Dec 28)
        assertEquals(
            epoch(2026, 12, 28, 8, 0),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2026, 12, 25, 8, 0)),
        )
        // Misfire from Dec 14 to Dec 25 09:00 jumps directly to Dec 28 08:00
        assertEquals(
            DueClaimDecision.Run(
                nextRunAtMs = epoch(2026, 12, 28, 8, 0),
                nextStatus = ScheduledPromptStatus.ACTIVE,
            ),
            ScheduleNextRunCalculator.evaluateDueClaim(
                spec = spec,
                zone = taipei,
                scheduledRunAtMs = epoch(2026, 12, 14, 8, 0),
                nowMs = epoch(2026, 12, 25, 9, 0),
            ),
        )
    }

    @Test
    fun `monthly schedule clamps day 31 across leap feb, non-leap feb, 30-day months, and year boundary`() {
        val spec = ScheduleSpec.Monthly(dayOfMonth = 31, timeOfDay = LocalTime.of(20, 0))

        // Non-leap Feb 2025 -> Feb 28
        assertEquals(
            epoch(2025, 2, 28, 20, 0),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2025, 2, 1, 9, 0)),
        )
        // Leap Feb 2024 -> Feb 29
        assertEquals(
            epoch(2024, 2, 29, 20, 0),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2024, 2, 1, 9, 0)),
        )
        // April 2026 -> Apr 30
        assertEquals(
            epoch(2026, 4, 30, 20, 0),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2026, 4, 1, 9, 0)),
        )
        // After Dec 31 20:00 -> Jan 31 next year
        assertEquals(
            epoch(2027, 1, 31, 20, 0),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, epoch(2026, 12, 31, 20, 0)),
        )
        // Misfire from Jan 2025 to Feb 28 21:00 -> Mar 31
        assertEquals(
            DueClaimDecision.Run(
                nextRunAtMs = epoch(2025, 3, 31, 20, 0),
                nextStatus = ScheduledPromptStatus.ACTIVE,
            ),
            ScheduleNextRunCalculator.evaluateDueClaim(
                spec = spec,
                zone = taipei,
                scheduledRunAtMs = epoch(2025, 1, 31, 20, 0),
                nowMs = epoch(2025, 2, 28, 21, 0),
            ),
        )
    }

    @Test
    fun `interval schedule advances without drift and skips missed intervals on downtime`() {
        val spec = ScheduleSpec.Interval(intervalMinutes = 30)
        val start = epoch(2026, 12, 23, 10, 0)

        assertEquals(
            start + 30 * 60_000L,
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, start),
        )
        // Polling jitter of 10s keeps grid aligned to 10:30
        assertEquals(
            DueClaimDecision.Run(
                nextRunAtMs = epoch(2026, 12, 23, 10, 30),
                nextStatus = ScheduledPromptStatus.ACTIVE,
            ),
            ScheduleNextRunCalculator.evaluateDueClaim(spec, taipei, start, start + 10_000L),
        )
        // Downtime from 10:00 to 11:20 jumps to 11:30
        assertEquals(
            DueClaimDecision.Run(
                nextRunAtMs = epoch(2026, 12, 23, 11, 30),
                nextStatus = ScheduledPromptStatus.ACTIVE,
            ),
            ScheduleNextRunCalculator.evaluateDueClaim(spec, taipei, start, epoch(2026, 12, 23, 11, 20)),
        )
        // Exact multiple boundary 10:00 -> 11:00 jumps strictly to 11:30
        assertEquals(
            DueClaimDecision.Run(
                nextRunAtMs = epoch(2026, 12, 23, 11, 30),
                nextStatus = ScheduledPromptStatus.ACTIVE,
            ),
            ScheduleNextRunCalculator.evaluateDueClaim(spec, taipei, start, epoch(2026, 12, 23, 11, 0)),
        )
    }

    @Test
    fun `schedule spec rejects invalid interval, day of month, and empty weekdays`() {
        assertFailsWith<IllegalArgumentException> { ScheduleSpec.Interval(14) }
        assertFailsWith<IllegalArgumentException> { ScheduleSpec.Interval(0) }
        assertFailsWith<IllegalArgumentException> { ScheduleSpec.Monthly(0, LocalTime.of(9, 0)) }
        assertFailsWith<IllegalArgumentException> { ScheduleSpec.Monthly(32, LocalTime.of(9, 0)) }
        assertFailsWith<IllegalArgumentException> { ScheduleSpec.Weekly(emptySet(), LocalTime.of(9, 0)) }
    }

    @Test
    fun `daily schedule honors configured timezone offset`() {
        val utc = ZoneId.of("UTC")
        val spec = ScheduleSpec.Daily(LocalTime.of(9, 0))
        val now = Instant.parse("2026-12-23T02:00:00Z").toEpochMilli()

        // In Taipei (UTC+8), 02:00Z is 10:00 local -> next run is 2026-12-24 09:00+08:00 (01:00Z)
        assertEquals(
            Instant.parse("2026-12-24T01:00:00Z").toEpochMilli(),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, taipei, now),
        )
        // In UTC, 02:00Z is 02:00 local -> next run is 2026-12-23 09:00Z
        assertEquals(
            Instant.parse("2026-12-23T09:00:00Z").toEpochMilli(),
            ScheduleNextRunCalculator.computeInitialNextRun(spec, utc, now),
        )
    }
}
