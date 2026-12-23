package luna.assistant.schedule

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.min

sealed interface DueClaimDecision {
    data class Run(
        val nextRunAtMs: Long?,
        val nextStatus: ScheduledPromptStatus,
    ) : DueClaimDecision

    data object MarkMissed : DueClaimDecision
}

/**
 * Pure deterministic next-run and misfire evaluator for [ScheduleSpec] rules.
 * Recurring misfires advance directly to the next future occurrence without backfilling;
 * `ONCE` schedules fire within [ONCE_GRACE_WINDOW_MS] (inclusive) and otherwise become `MISSED`.
 */
object ScheduleNextRunCalculator {
    const val ONCE_GRACE_WINDOW_MINUTES: Long = 15L
    const val ONCE_GRACE_WINDOW_MS: Long = ONCE_GRACE_WINDOW_MINUTES * 60_000L
    private const val MILLIS_PER_MINUTE: Long = 60_000L

    /**
     * Computes the initial `next_run_at` when creating or resuming a schedule at [nowMs].
     * Returns `null` for a `ONCE` schedule whose timestamp is not strictly after [nowMs].
     */
    fun computeInitialNextRun(
        spec: ScheduleSpec,
        zone: ZoneId,
        nowMs: Long,
    ): Long? =
        when (spec) {
            is ScheduleSpec.Once -> spec.runAtMs.takeIf { it > nowMs }
            is ScheduleSpec.Daily -> nextDaily(spec.timeOfDay, zone, nowMs)
            is ScheduleSpec.Weekly -> nextWeekly(spec, zone, nowMs)
            is ScheduleSpec.Monthly -> nextMonthly(spec, zone, nowMs)
            is ScheduleSpec.Interval -> nowMs + spec.intervalMinutes.toLong() * MILLIS_PER_MINUTE
        }

    /**
     * Evaluates a due `ACTIVE` schedule at [nowMs] given its previously scheduled [scheduledRunAtMs].
     */
    fun evaluateDueClaim(
        spec: ScheduleSpec,
        zone: ZoneId,
        scheduledRunAtMs: Long,
        nowMs: Long,
    ): DueClaimDecision =
        when (spec) {
            is ScheduleSpec.Once -> {
                if (nowMs - scheduledRunAtMs > ONCE_GRACE_WINDOW_MS) {
                    DueClaimDecision.MarkMissed
                } else {
                    DueClaimDecision.Run(
                        nextRunAtMs = null,
                        nextStatus = ScheduledPromptStatus.COMPLETED,
                    )
                }
            }

            is ScheduleSpec.Daily -> {
                DueClaimDecision.Run(
                    nextRunAtMs = nextDaily(spec.timeOfDay, zone, nowMs),
                    nextStatus = ScheduledPromptStatus.ACTIVE,
                )
            }

            is ScheduleSpec.Weekly -> {
                DueClaimDecision.Run(
                    nextRunAtMs = nextWeekly(spec, zone, nowMs),
                    nextStatus = ScheduledPromptStatus.ACTIVE,
                )
            }

            is ScheduleSpec.Monthly -> {
                DueClaimDecision.Run(
                    nextRunAtMs = nextMonthly(spec, zone, nowMs),
                    nextStatus = ScheduledPromptStatus.ACTIVE,
                )
            }

            is ScheduleSpec.Interval -> {
                DueClaimDecision.Run(
                    nextRunAtMs = nextIntervalAligned(spec.intervalMinutes, scheduledRunAtMs, nowMs),
                    nextStatus = ScheduledPromptStatus.ACTIVE,
                )
            }
        }

    private fun nextDaily(
        timeOfDay: LocalTime,
        zone: ZoneId,
        afterMs: Long,
    ): Long {
        val today = Instant.ofEpochMilli(afterMs).atZone(zone).toLocalDate()
        val candidate = today.toEpochMs(timeOfDay, zone)
        return if (candidate > afterMs) candidate else today.plusDays(1).toEpochMs(timeOfDay, zone)
    }

    private fun nextWeekly(
        spec: ScheduleSpec.Weekly,
        zone: ZoneId,
        afterMs: Long,
    ): Long {
        val startDate = Instant.ofEpochMilli(afterMs).atZone(zone).toLocalDate()
        for (offset in 0L..7L) {
            val date = startDate.plusDays(offset)
            if (date.dayOfWeek !in spec.daysOfWeek) continue
            val candidate = date.toEpochMs(spec.timeOfDay, zone)
            if (candidate > afterMs) return candidate
        }
        error("No weekly occurrence found within 8 days for days=${spec.daysOfWeek}")
    }

    private fun nextMonthly(
        spec: ScheduleSpec.Monthly,
        zone: ZoneId,
        afterMs: Long,
    ): Long {
        var yearMonth = YearMonth.from(Instant.ofEpochMilli(afterMs).atZone(zone))
        repeat(3) {
            val effectiveDay = min(spec.dayOfMonth, yearMonth.lengthOfMonth())
            val candidate = yearMonth.atDay(effectiveDay).toEpochMs(spec.timeOfDay, zone)
            if (candidate > afterMs) return candidate
            yearMonth = yearMonth.plusMonths(1)
        }
        error("No monthly occurrence found within 3 months for dayOfMonth=${spec.dayOfMonth}")
    }

    private fun nextIntervalAligned(
        intervalMinutes: Int,
        scheduledRunAtMs: Long,
        nowMs: Long,
    ): Long {
        val intervalMs = intervalMinutes.toLong() * MILLIS_PER_MINUTE
        if (nowMs < scheduledRunAtMs) {
            return nowMs + intervalMs
        }
        val elapsedMs = nowMs - scheduledRunAtMs
        val steps = (elapsedMs / intervalMs) + 1L
        return scheduledRunAtMs + steps * intervalMs
    }

    private fun LocalDate.toEpochMs(
        timeOfDay: LocalTime,
        zone: ZoneId,
    ): Long = atTime(timeOfDay).atZone(zone).toInstant().toEpochMilli()
}
