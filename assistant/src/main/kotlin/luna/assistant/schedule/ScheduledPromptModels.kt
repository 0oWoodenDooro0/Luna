package luna.assistant.schedule

import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId

enum class ScheduleKind {
    ONCE,
    DAILY,
    WEEKLY,
    MONTHLY,
    INTERVAL,
}

enum class NotifyMode {
    ALWAYS,
    CONDITIONAL,
}

enum class ScheduledPromptStatus {
    ACTIVE,
    PAUSED,
    COMPLETED,
    MISSED,
}

enum class ScheduledRunStatus {
    SUCCEEDED,
    SILENT_SKIP,
    FAILED,
    MISSED,
}

/**
 * Structured recurrence definition evaluated in a schedule's [ZoneId].
 */
sealed interface ScheduleSpec {
    val kind: ScheduleKind

    data class Once(
        val runAtMs: Long,
    ) : ScheduleSpec {
        override val kind: ScheduleKind get() = ScheduleKind.ONCE
    }

    data class Daily(
        val timeOfDay: LocalTime,
    ) : ScheduleSpec {
        override val kind: ScheduleKind get() = ScheduleKind.DAILY
    }

    data class Weekly(
        val daysOfWeek: Set<DayOfWeek>,
        val timeOfDay: LocalTime,
    ) : ScheduleSpec {
        init {
            require(daysOfWeek.isNotEmpty()) { "daysOfWeek must not be empty" }
        }

        override val kind: ScheduleKind get() = ScheduleKind.WEEKLY
    }

    data class Monthly(
        val dayOfMonth: Int,
        val timeOfDay: LocalTime,
    ) : ScheduleSpec {
        init {
            require(dayOfMonth in MIN_DAY_OF_MONTH..MAX_DAY_OF_MONTH) {
                "dayOfMonth must be in $MIN_DAY_OF_MONTH..$MAX_DAY_OF_MONTH"
            }
        }

        override val kind: ScheduleKind get() = ScheduleKind.MONTHLY
    }

    data class Interval(
        val intervalMinutes: Int,
    ) : ScheduleSpec {
        init {
            require(intervalMinutes >= MIN_INTERVAL_MINUTES) {
                "intervalMinutes must be at least $MIN_INTERVAL_MINUTES"
            }
        }

        override val kind: ScheduleKind get() = ScheduleKind.INTERVAL
    }

    companion object {
        const val MIN_INTERVAL_MINUTES = 15
        const val MIN_DAY_OF_MONTH = 1
        const val MAX_DAY_OF_MONTH = 31
    }
}

data class ScheduleOwner(
    val assistantUserId: String,
    val channel: String,
    val externalUserId: String,
)

data class ScheduleContent(
    val title: String,
    val prompt: String,
    val notifyMode: NotifyMode = NotifyMode.ALWAYS,
    val executionMode: ScheduleExecutionMode = ScheduleExecutionMode.PROMPT,
    val pipeline: ScheduledPipeline? = null,
)

data class ScheduleRule(
    val spec: ScheduleSpec,
    val timezone: ZoneId,
)

data class ScheduleState(
    val status: ScheduledPromptStatus,
    val nextRunAtMs: Long?,
    val lastRunAtMs: Long? = null,
    val lastStatus: ScheduledRunStatus? = null,
    val lastError: String? = null,
    val consecutiveFailures: Int = 0,
)

data class ScheduleTimestamps(
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class ScheduledPrompt(
    val id: String,
    val owner: ScheduleOwner,
    val content: ScheduleContent,
    val rule: ScheduleRule,
    val state: ScheduleState,
    val timestamps: ScheduleTimestamps,
)

data class ScheduledPromptDraft(
    val owner: ScheduleOwner,
    val content: ScheduleContent,
    val rule: ScheduleRule,
)

data class ScheduledPromptUpdate(
    val title: String? = null,
    val prompt: String? = null,
    val notifyMode: NotifyMode? = null,
    val spec: ScheduleSpec? = null,
    val timezone: ZoneId? = null,
    val status: ScheduledPromptStatus? = null,
    val executionMode: ScheduleExecutionMode? = null,
    val pipeline: ScheduledPipeline? = null,
    val clearPipeline: Boolean = false,
)

sealed interface DueScheduledPromptClaim {
    val prompt: ScheduledPrompt

    data class Runnable(
        override val prompt: ScheduledPrompt,
    ) : DueScheduledPromptClaim

    data class Missed(
        override val prompt: ScheduledPrompt,
    ) : DueScheduledPromptClaim
}

data class ScheduleFailureOutcome(
    val prompt: ScheduledPrompt,
    val consecutiveFailures: Int,
    val autoPaused: Boolean,
)
