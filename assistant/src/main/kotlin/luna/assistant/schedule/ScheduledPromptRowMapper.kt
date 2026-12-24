package luna.assistant.schedule

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import luna.assistant.db.AssistantJson
import luna.assistant.db.AssistantScheduledPromptsTable
import org.jetbrains.exposed.v1.core.ResultRow
import org.slf4j.LoggerFactory
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class EncodedScheduleSpec(
    val timeOfDay: String? = null,
    val daysOfWeek: String? = null,
    val dayOfMonth: Int? = null,
    val intervalMinutes: Int? = null,
    val runAt: Long? = null,
)

internal object ScheduledPromptRowMapper {
    private val logger = LoggerFactory.getLogger(ScheduledPromptRowMapper::class.java)
    private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val INT_LIST_SERIALIZER = ListSerializer(Int.serializer())

    fun encodeSpec(spec: ScheduleSpec): EncodedScheduleSpec =
        when (spec) {
            is ScheduleSpec.Once -> {
                EncodedScheduleSpec(runAt = spec.runAtMs)
            }

            is ScheduleSpec.Daily -> {
                EncodedScheduleSpec(timeOfDay = spec.timeOfDay.format(TIME_FORMATTER))
            }

            is ScheduleSpec.Weekly -> {
                EncodedScheduleSpec(
                    timeOfDay = spec.timeOfDay.format(TIME_FORMATTER),
                    daysOfWeek =
                        AssistantJson.codec.encodeToString(
                            INT_LIST_SERIALIZER,
                            spec.daysOfWeek.map { it.value }.sorted(),
                        ),
                )
            }

            is ScheduleSpec.Monthly -> {
                EncodedScheduleSpec(
                    timeOfDay = spec.timeOfDay.format(TIME_FORMATTER),
                    dayOfMonth = spec.dayOfMonth,
                )
            }

            is ScheduleSpec.Interval -> {
                EncodedScheduleSpec(intervalMinutes = spec.intervalMinutes)
            }
        }

    fun toScheduledPrompt(row: ResultRow): ScheduledPrompt {
        val kind = ScheduleKind.valueOf(row[AssistantScheduledPromptsTable.scheduleKind])
        val time = row[AssistantScheduledPromptsTable.timeOfDay]?.let { LocalTime.parse(it, TIME_FORMATTER) }
        val spec =
            when (kind) {
                ScheduleKind.ONCE -> {
                    ScheduleSpec.Once(requireNotNull(row[AssistantScheduledPromptsTable.runAt]))
                }

                ScheduleKind.DAILY -> {
                    ScheduleSpec.Daily(requireNotNull(time))
                }

                ScheduleKind.WEEKLY -> {
                    val rawDays = requireNotNull(row[AssistantScheduledPromptsTable.daysOfWeek])
                    val isoDays = AssistantJson.codec.decodeFromString(INT_LIST_SERIALIZER, rawDays)
                    ScheduleSpec.Weekly(isoDays.map(DayOfWeek::of).toSet(), requireNotNull(time))
                }

                ScheduleKind.MONTHLY -> {
                    ScheduleSpec.Monthly(requireNotNull(row[AssistantScheduledPromptsTable.dayOfMonth]), requireNotNull(time))
                }

                ScheduleKind.INTERVAL -> {
                    ScheduleSpec.Interval(requireNotNull(row[AssistantScheduledPromptsTable.intervalMinutes]))
                }
            }
        val scheduleId = row[AssistantScheduledPromptsTable.id]
        val executionMode = parseExecutionMode(row[AssistantScheduledPromptsTable.executionMode], scheduleId)
        val pipeline = parsePipeline(row[AssistantScheduledPromptsTable.pipelineJson], scheduleId)
        return ScheduledPrompt(
            id = scheduleId,
            owner =
                ScheduleOwner(
                    assistantUserId = row[AssistantScheduledPromptsTable.assistantUserId],
                    channel = row[AssistantScheduledPromptsTable.channel],
                    externalUserId = row[AssistantScheduledPromptsTable.externalUserId],
                ),
            content =
                ScheduleContent(
                    title = row[AssistantScheduledPromptsTable.title],
                    prompt = row[AssistantScheduledPromptsTable.prompt],
                    notifyMode = NotifyMode.valueOf(row[AssistantScheduledPromptsTable.notifyMode]),
                    executionMode = executionMode,
                    pipeline = pipeline,
                ),
            rule = ScheduleRule(spec = spec, timezone = ZoneId.of(row[AssistantScheduledPromptsTable.timezone])),
            state =
                ScheduleState(
                    status = ScheduledPromptStatus.valueOf(row[AssistantScheduledPromptsTable.status]),
                    nextRunAtMs = row[AssistantScheduledPromptsTable.nextRunAt],
                    lastRunAtMs = row[AssistantScheduledPromptsTable.lastRunAt],
                    lastStatus = row[AssistantScheduledPromptsTable.lastStatus]?.let(ScheduledRunStatus::valueOf),
                    lastError = row[AssistantScheduledPromptsTable.lastError],
                    consecutiveFailures = row[AssistantScheduledPromptsTable.consecutiveFailures],
                ),
            timestamps =
                ScheduleTimestamps(
                    createdAtMs = row[AssistantScheduledPromptsTable.createdAt],
                    updatedAtMs = row[AssistantScheduledPromptsTable.updatedAt],
                ),
        )
    }

    private fun parseExecutionMode(
        rawMode: String,
        scheduleId: String,
    ): ScheduleExecutionMode =
        ScheduleExecutionMode.entries.firstOrNull { it.name == rawMode }
            ?: run {
                logger.warn(
                    "status=DEGRADED unknown execution_mode={} for scheduleId={}; defaulting to PROMPT",
                    rawMode,
                    scheduleId,
                )
                ScheduleExecutionMode.PROMPT
            }

    private fun parsePipeline(
        rawPipeline: String?,
        scheduleId: String,
    ): ScheduledPipeline? =
        rawPipeline?.let { json ->
            runCatching {
                AssistantJson.codec.decodeFromString(ScheduledPipeline.serializer(), json)
            }.onFailure { error ->
                logger.warn(
                    "status=DEGRADED failed to parse pipeline_json for scheduleId={}: {}",
                    scheduleId,
                    error.message,
                )
            }.getOrNull()
        }
}
