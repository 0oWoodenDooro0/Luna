package luna.assistant.schedule

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.gemini.GeminiInteractionTool
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal object AssistantScheduleToolDeclarations {
    private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    fun all(): List<GeminiInteractionTool> =
        listOf(
            createTool(),
            listTool(),
            updateTool(),
            deleteTool(),
            runNowTool(),
        )

    fun toJson(prompt: ScheduledPrompt): JsonObject =
        buildJsonObject {
            put("id", prompt.id)
            put("title", prompt.content.title)
            put("prompt", prompt.content.prompt)
            put("schedule_kind", prompt.rule.spec.kind.name)
            put("timezone", prompt.rule.timezone.id)
            put("notify_mode", prompt.content.notifyMode.name)
            put("execution_mode", prompt.content.executionMode.name)
            prompt.content.pipeline?.let { pipeline ->
                put("pipeline_summary", pipeline.summarizeSteps())
            }
            put("status", prompt.state.status.name)
            put("consecutive_failures", prompt.state.consecutiveFailures)
            when (val spec = prompt.rule.spec) {
                is ScheduleSpec.Once -> {
                    put("run_at", formatInstant(spec.runAtMs, prompt.rule.timezone))
                }

                is ScheduleSpec.Daily -> {
                    put("time_of_day", spec.timeOfDay.format(TIME_FORMATTER))
                }

                is ScheduleSpec.Weekly -> {
                    put("time_of_day", spec.timeOfDay.format(TIME_FORMATTER))
                    put(
                        "days_of_week",
                        buildJsonArray {
                            spec.daysOfWeek
                                .map { it.value }
                                .sorted()
                                .forEach { add(JsonPrimitive(it)) }
                        },
                    )
                }

                is ScheduleSpec.Monthly -> {
                    put("time_of_day", spec.timeOfDay.format(TIME_FORMATTER))
                    put("day_of_month", spec.dayOfMonth)
                }

                is ScheduleSpec.Interval -> {
                    put("interval_minutes", spec.intervalMinutes)
                }
            }
            prompt.state.nextRunAtMs?.let { put("next_run_at", formatInstant(it, prompt.rule.timezone)) }
            prompt.state.lastRunAtMs?.let { put("last_run_at", formatInstant(it, prompt.rule.timezone)) }
            prompt.state.lastStatus?.let { put("last_status", it.name) }
            prompt.state.lastError?.let { put("last_error", it) }
        }

    private fun formatInstant(
        epochMs: Long,
        zone: ZoneId,
    ): String = Instant.ofEpochMilli(epochMs).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun createTool(): GeminiInteractionTool =
        GeminiInteractionTool.function(
            name = AssistantScheduleToolHandler.TOOL_SCHEDULE_CREATE,
            description =
                "Create a recurring or one-shot Scheduled Prompt that runs automatically " +
                    "and pushes the result to the user's chat channel. The prompt is automatically " +
                    "refined and verified against the user's currently available unattended tools before saving.",
            parameters =
                buildJsonObject {
                    put("type", "object")
                    put("properties", scheduleRuleProperties(includeIdentity = true, includeStatus = false))
                    put(
                        "required",
                        buildJsonArray {
                            add(JsonPrimitive("title"))
                            add(JsonPrimitive("prompt"))
                            add(JsonPrimitive("schedule_kind"))
                        },
                    )
                },
        )

    private fun listTool(): GeminiInteractionTool =
        GeminiInteractionTool.function(
            name = AssistantScheduleToolHandler.TOOL_SCHEDULE_LIST,
            description = "List all Scheduled Prompts owned by the current user, including status and next run time.",
            parameters =
                buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {})
                },
        )

    private fun updateTool(): GeminiInteractionTool =
        GeminiInteractionTool.function(
            name = AssistantScheduleToolHandler.TOOL_SCHEDULE_UPDATE,
            description =
                "Update, pause (status=PAUSED), or resume (status=ACTIVE) an existing Scheduled Prompt by schedule_id. " +
                    "When changing schedule timing, provide schedule_kind together with its required timing fields. " +
                    "When prompt is updated, it is automatically refined and verified against currently available unattended tools.",
            parameters =
                buildJsonObject {
                    put("type", "object")
                    put("properties", scheduleRuleProperties(includeIdentity = false, includeStatus = true))
                    put("required", buildJsonArray { add(JsonPrimitive("schedule_id")) })
                },
        )

    private fun deleteTool(): GeminiInteractionTool =
        GeminiInteractionTool.function(
            name = AssistantScheduleToolHandler.TOOL_SCHEDULE_DELETE,
            description = "Permanently delete a Scheduled Prompt owned by the current user by schedule_id.",
            parameters =
                buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put(
                                "schedule_id",
                                buildJsonObject {
                                    put("type", "string")
                                    put("description", "Id of the scheduled prompt to delete.")
                                },
                            )
                        },
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("schedule_id")) })
                },
        )

    private fun runNowTool(): GeminiInteractionTool =
        GeminiInteractionTool.function(
            name = AssistantScheduleToolHandler.TOOL_SCHEDULE_RUN_NOW,
            description =
                "Immediately trigger an out-of-band execution of an existing Scheduled Prompt owned by the current " +
                    "user by schedule_id, without changing its status or next scheduled run time. The result will " +
                    "be pushed to the user's chat channel once execution finishes.",
            parameters =
                buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put(
                                "schedule_id",
                                buildJsonObject {
                                    put("type", "string")
                                    put("description", "Id of the scheduled prompt to run immediately.")
                                },
                            )
                        },
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("schedule_id")) })
                },
        )

    private fun scheduleRuleProperties(
        includeIdentity: Boolean,
        includeStatus: Boolean,
    ): JsonObject =
        buildJsonObject {
            if (!includeIdentity) {
                put("schedule_id", stringProp("Id of the scheduled prompt to update."))
            }
            put("title", stringProp("Short human-readable title (max 120 chars)."))
            put("prompt", stringProp("Natural-language instruction executed when the schedule fires."))
            put("schedule_kind", stringProp("One of: ONCE, DAILY, WEEKLY, MONTHLY, INTERVAL."))
            put("time_of_day", stringProp("24-hour HH:mm local time (required for DAILY, WEEKLY, MONTHLY)."))
            put(
                "days_of_week",
                buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "integer") })
                    put("description", "ISO weekday numbers 1 (Monday) to 7 (Sunday), required for WEEKLY.")
                },
            )
            put("day_of_month", intProp("Day of month 1-31 (clamped to month end), required for MONTHLY."))
            put("interval_minutes", intProp("Repeat interval in minutes (minimum 15), required for INTERVAL."))
            put("run_at", stringProp("ISO-8601 timestamp (future only), required for ONCE."))
            put("timezone", stringProp("Optional IANA timezone ID (defaults to assistant timezone)."))
            put("notify_mode", stringProp("ALWAYS (default) or CONDITIONAL (allow silent skip when nothing actionable)."))
            if (includeStatus) {
                put("status", stringProp("ACTIVE (resume) or PAUSED (pause)."))
            }
        }

    private fun stringProp(description: String): JsonObject =
        buildJsonObject {
            put("type", "string")
            put("description", description)
        }

    private fun intProp(description: String): JsonObject =
        buildJsonObject {
            put("type", "integer")
            put("description", description)
        }
}
