package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import luna.gemini.GeminiInteractionTool
import org.slf4j.LoggerFactory
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

sealed interface ScheduleToolResult {
    data class Success(
        val payload: JsonObject,
    ) : ScheduleToolResult

    data class Failure(
        val message: String,
    ) : ScheduleToolResult
}

/**
 * Gemini function-tool surface for managing and manually firing [ScheduledPrompt] records:
 * `schedule_create`, `schedule_list`, `schedule_update`, `schedule_delete`, and `schedule_run_now`.
 * Every call is strictly scoped to [ScheduleOwner] and fails open with `WARN` `status=DEGRADED`
 * logs on storage errors.
 */
class AssistantScheduleToolHandler(
    private val repository: ScheduledPromptRepository,
    private val defaultTimezone: ZoneId = DEFAULT_TIMEZONE,
    private val clock: () -> Long = System::currentTimeMillis,
    private val manualTrigger: ScheduledPromptTrigger? = null,
    private val promptRefiner: SchedulePromptRefiner? = null,
) {
    fun toolDeclarations(): List<GeminiInteractionTool> = AssistantScheduleToolDeclarations.all()

    suspend fun execute(
        toolName: String,
        arguments: JsonObject,
        owner: ScheduleOwner,
        availableTools: List<ScheduleToolCapability> = emptyList(),
    ): ScheduleToolResult {
        val normalizedOwner =
            ScheduleOwner(
                assistantUserId = owner.assistantUserId.trim(),
                channel = owner.channel.trim(),
                externalUserId = owner.externalUserId.trim(),
            )
        if (normalizedOwner.assistantUserId.isEmpty() ||
            normalizedOwner.channel.isEmpty() ||
            normalizedOwner.externalUserId.isEmpty()
        ) {
            return ScheduleToolResult.Failure("owner assistantUserId, channel, and externalUserId must not be blank")
        }
        return when (toolName.trim()) {
            TOOL_SCHEDULE_CREATE -> createSchedule(arguments, normalizedOwner, availableTools)
            TOOL_SCHEDULE_LIST -> listSchedules(normalizedOwner)
            TOOL_SCHEDULE_UPDATE -> updateSchedule(arguments, normalizedOwner, availableTools)
            TOOL_SCHEDULE_DELETE -> deleteSchedule(arguments, normalizedOwner)
            TOOL_SCHEDULE_RUN_NOW -> runScheduleNow(arguments, normalizedOwner)
            else -> ScheduleToolResult.Failure("unknown tool '$toolName'")
        }
    }

    private suspend fun createSchedule(
        arguments: JsonObject,
        owner: ScheduleOwner,
        availableTools: List<ScheduleToolCapability>,
    ): ScheduleToolResult =
        runToolAction(TOOL_SCHEDULE_CREATE, owner.assistantUserId) {
            val title = arguments.requireNonBlank("title")
            require(title.length <= ScheduledPromptRepository.MAX_TITLE_LENGTH) {
                "title must be at most ${ScheduledPromptRepository.MAX_TITLE_LENGTH} characters"
            }
            val rawPrompt = arguments.requireNonBlank("prompt")
            val zone = arguments.parseOptionalTimezone() ?: defaultTimezone
            val notifyMode = arguments.parseOptionalNotifyMode() ?: NotifyMode.ALWAYS
            val kind = arguments.parseScheduleKind()
            val spec = arguments.parseScheduleSpec(kind, zone, clock())
            val refinement = refinePromptOrThrow(title, rawPrompt, availableTools, owner.assistantUserId)
            val effectivePrompt = refinement?.effectivePrompt ?: rawPrompt
            val created =
                repository.create(
                    ScheduledPromptDraft(
                        owner = owner,
                        content =
                            ScheduleContent(
                                title = title,
                                prompt = effectivePrompt,
                                notifyMode = notifyMode,
                                executionMode = refinement?.executionMode ?: ScheduleExecutionMode.PROMPT,
                                pipeline = refinement?.pipeline,
                            ),
                        rule = ScheduleRule(spec = spec, timezone = zone),
                    ),
                )
            withRefinementMetadata(AssistantScheduleToolDeclarations.toJson(created), refinement)
        }

    private suspend fun listSchedules(owner: ScheduleOwner): ScheduleToolResult =
        runToolAction(TOOL_SCHEDULE_LIST, owner.assistantUserId) {
            val schedules = repository.listByPrincipal(owner.assistantUserId)
            buildJsonObject {
                put(
                    "schedules",
                    buildJsonArray {
                        schedules.forEach { add(AssistantScheduleToolDeclarations.toJson(it)) }
                    },
                )
            }
        }

    private suspend fun updateSchedule(
        arguments: JsonObject,
        owner: ScheduleOwner,
        availableTools: List<ScheduleToolCapability>,
    ): ScheduleToolResult =
        runToolAction(TOOL_SCHEDULE_UPDATE, owner.assistantUserId) {
            val scheduleId = arguments.requireNonBlank("schedule_id")
            val existing =
                repository.findById(owner.assistantUserId, scheduleId)
                    ?: throw IllegalArgumentException("scheduled prompt '$scheduleId' not found")
            val title =
                arguments.optionalString("title")?.also {
                    require(it.length <= ScheduledPromptRepository.MAX_TITLE_LENGTH) {
                        "title must be at most ${ScheduledPromptRepository.MAX_TITLE_LENGTH} characters"
                    }
                }
            val rawPrompt = arguments.optionalString("prompt")
            val notifyMode = arguments.parseOptionalNotifyMode()
            val status = arguments.parseOptionalEditableStatus()
            val zone = arguments.parseOptionalTimezone()
            val hasTimingFields = TIMING_FIELDS.any { it in arguments }
            val rawKind = arguments.optionalString("schedule_kind")
            if (rawKind == null && hasTimingFields) {
                throw IllegalArgumentException("schedule_update requires 'schedule_kind' when modifying schedule timing")
            }
            val effectiveZone = zone ?: existing.rule.timezone
            val spec =
                rawKind?.let {
                    val kind = parseKindValue(it)
                    arguments.parseScheduleSpec(kind, effectiveZone, clock())
                }
            val refinement =
                rawPrompt?.let {
                    refinePromptOrThrow(title ?: existing.content.title, it, availableTools, owner.assistantUserId)
                }
            val effectivePrompt = refinement?.effectivePrompt ?: rawPrompt
            val targetMode = if (rawPrompt != null) refinement?.executionMode ?: ScheduleExecutionMode.PROMPT else null
            val targetPipeline = if (rawPrompt != null) refinement?.pipeline else null
            val updated =
                repository.update(
                    assistantUserId = owner.assistantUserId,
                    id = scheduleId,
                    update =
                        ScheduledPromptUpdate(
                            title = title,
                            prompt = effectivePrompt,
                            notifyMode = notifyMode,
                            spec = spec,
                            timezone = zone,
                            status = status,
                            executionMode = targetMode,
                            pipeline = targetPipeline,
                            clearPipeline = targetMode == ScheduleExecutionMode.PROMPT,
                        ),
                ) ?: throw IllegalArgumentException("scheduled prompt '$scheduleId' not found")
            withRefinementMetadata(AssistantScheduleToolDeclarations.toJson(updated), refinement)
        }

    private suspend fun refinePromptOrThrow(
        title: String,
        rawPrompt: String,
        availableTools: List<ScheduleToolCapability>,
        userId: String,
    ): PromptRefinementOutcome? {
        val refiner = promptRefiner ?: return null
        val result =
            try {
                refiner.refineAndVerify(
                    SchedulePromptRefinementRequest(
                        title = title,
                        prompt = rawPrompt,
                        availableTools = availableTools,
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logger.warn("status=DEGRADED schedule prompt refiner failed for principal {}: {}", userId, e.message)
                SchedulePromptRefinementResult.Degraded(e.message ?: "refiner threw unexpectedly")
            }

        return when (result) {
            is SchedulePromptRefinementResult.Compatible -> {
                val polished = result.refinedPrompt.trim()
                val warnings = result.warnings.map { it.trim() }.filter { it.isNotEmpty() }
                when {
                    result.executionMode == ScheduleExecutionMode.PIPELINE && result.pipeline != null -> {
                        PromptRefinementOutcome(
                            effectivePrompt = polished.ifEmpty { result.pipeline.summarizeSteps() },
                            originalPrompt = rawPrompt,
                            refined = true,
                            warnings = warnings,
                            degradedWarning = null,
                            executionMode = ScheduleExecutionMode.PIPELINE,
                            pipeline = result.pipeline,
                        )
                    }

                    result.executionMode == ScheduleExecutionMode.PIPELINE -> {
                        logger.warn(
                            "status=DEGRADED schedule prompt refiner returned PIPELINE mode without pipeline for principal {}",
                            userId,
                        )
                        PromptRefinementOutcome(
                            effectivePrompt = polished.ifEmpty { rawPrompt },
                            originalPrompt = rawPrompt,
                            refined = polished.isNotEmpty(),
                            warnings = warnings + GeminiSchedulePromptRefiner.PIPELINE_DEGRADED_FALLBACK_WARNING,
                            degradedWarning = if (polished.isEmpty()) DEGRADED_REFINEMENT_WARNING else null,
                        )
                    }

                    polished.isEmpty() -> {
                        logger.warn("status=DEGRADED schedule prompt refiner returned blank refined prompt for principal {}", userId)
                        PromptRefinementOutcome(
                            effectivePrompt = rawPrompt,
                            originalPrompt = rawPrompt,
                            refined = false,
                            warnings = emptyList(),
                            degradedWarning = DEGRADED_REFINEMENT_WARNING,
                        )
                    }

                    else -> {
                        PromptRefinementOutcome(
                            effectivePrompt = polished,
                            originalPrompt = rawPrompt,
                            refined = true,
                            warnings = warnings,
                            degradedWarning = null,
                        )
                    }
                }
            }

            is SchedulePromptRefinementResult.Incompatible -> {
                val reasonList = result.reasons.map { it.trim() }.filter { it.isNotEmpty() }
                val message =
                    buildString {
                        append("排程內容超出目前排程可用的工具或安全範圍：")
                        append(reasonList.joinToString("；"))
                        result.suggestedPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { suggestion ->
                            append("\n建議調整方向：").append(suggestion)
                        }
                    }
                throw IllegalArgumentException(message)
            }

            is SchedulePromptRefinementResult.Degraded -> {
                PromptRefinementOutcome(
                    effectivePrompt = rawPrompt,
                    originalPrompt = rawPrompt,
                    refined = false,
                    warnings = emptyList(),
                    degradedWarning = DEGRADED_REFINEMENT_WARNING,
                )
            }
        }
    }

    private fun withRefinementMetadata(
        base: JsonObject,
        refinement: PromptRefinementOutcome?,
    ): JsonObject {
        if (refinement == null) return base
        return buildJsonObject {
            for ((k, v) in base) {
                put(k, v)
            }
            put("refined", refinement.refined)
            if (refinement.refined && refinement.effectivePrompt != refinement.originalPrompt) {
                put("original_prompt", refinement.originalPrompt)
            }
            if (refinement.warnings.isNotEmpty()) {
                put(
                    "warnings",
                    buildJsonArray {
                        refinement.warnings.forEach { add(JsonPrimitive(it)) }
                    },
                )
            }
            refinement.degradedWarning?.let { put("refinement_warning", it) }
        }
    }

    private data class PromptRefinementOutcome(
        val effectivePrompt: String,
        val originalPrompt: String,
        val refined: Boolean,
        val warnings: List<String>,
        val degradedWarning: String?,
        val executionMode: ScheduleExecutionMode = ScheduleExecutionMode.PROMPT,
        val pipeline: ScheduledPipeline? = null,
    )

    private suspend fun deleteSchedule(
        arguments: JsonObject,
        owner: ScheduleOwner,
    ): ScheduleToolResult =
        runToolAction(TOOL_SCHEDULE_DELETE, owner.assistantUserId) {
            val scheduleId = arguments.requireNonBlank("schedule_id")
            val deleted = repository.delete(owner.assistantUserId, scheduleId)
            buildJsonObject {
                put("schedule_id", scheduleId)
                put("deleted", deleted)
            }
        }

    private suspend fun runScheduleNow(
        arguments: JsonObject,
        owner: ScheduleOwner,
    ): ScheduleToolResult =
        runToolAction(TOOL_SCHEDULE_RUN_NOW, owner.assistantUserId) {
            val scheduleId = arguments.requireNonBlank("schedule_id")
            val existing =
                repository.findById(owner.assistantUserId, scheduleId)
                    ?: throw IllegalArgumentException("scheduled prompt '$scheduleId' not found")
            val trigger = manualTrigger ?: throw IllegalStateException("immediate schedule execution is not available")
            if (!trigger.triggerNow(existing)) {
                throw IllegalStateException("failed to queue immediate execution for scheduled prompt '$scheduleId'")
            }
            buildJsonObject {
                put("schedule_id", existing.id)
                put("title", existing.content.title)
                put("status", existing.state.status.name)
                put("notify_mode", existing.content.notifyMode.name)
                put("queued", true)
            }
        }

    private suspend fun runToolAction(
        toolName: String,
        userId: String,
        block: suspend () -> JsonObject,
    ): ScheduleToolResult =
        try {
            ScheduleToolResult.Success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: ActiveScheduleCapExceededException) {
            ScheduleToolResult.Failure(e.message ?: "active scheduled prompt limit reached")
        } catch (e: IllegalArgumentException) {
            ScheduleToolResult.Failure(e.message ?: "invalid arguments for $toolName")
        } catch (e: IllegalStateException) {
            logger.warn("status=DEGRADED {} failed for principal {}: {}", toolName, userId, e.message)
            ScheduleToolResult.Failure(e.message ?: "$toolName failed")
        } catch (e: Exception) {
            logger.warn("status=DEGRADED {} failed for principal {}: {}", toolName, userId, e.message)
            ScheduleToolResult.Failure("$toolName failed: ${e.message}")
        }

    private fun JsonObject.parseScheduleKind(): ScheduleKind = parseKindValue(requireNonBlank("schedule_kind"))

    private fun parseKindValue(raw: String): ScheduleKind =
        ScheduleKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            ?: throw IllegalArgumentException("invalid schedule_kind '$raw' (expected ONCE, DAILY, WEEKLY, MONTHLY, or INTERVAL)")

    private fun JsonObject.parseScheduleSpec(
        kind: ScheduleKind,
        zone: ZoneId,
        nowMs: Long,
    ): ScheduleSpec =
        when (kind) {
            ScheduleKind.ONCE -> {
                val runAtMs = parseRunAtEpochMs(requireNonBlank("run_at"), zone)
                if (runAtMs <= nowMs) {
                    throw IllegalArgumentException("run_at must be in the future")
                }
                ScheduleSpec.Once(runAtMs)
            }

            ScheduleKind.DAILY -> {
                ScheduleSpec.Daily(parseStrictTime(requireNonBlank("time_of_day")))
            }

            ScheduleKind.WEEKLY -> {
                ScheduleSpec.Weekly(
                    daysOfWeek = parseDaysOfWeek(),
                    timeOfDay = parseStrictTime(requireNonBlank("time_of_day")),
                )
            }

            ScheduleKind.MONTHLY -> {
                ScheduleSpec.Monthly(
                    dayOfMonth = requireStrictInt("day_of_month"),
                    timeOfDay = parseStrictTime(requireNonBlank("time_of_day")),
                )
            }

            ScheduleKind.INTERVAL -> {
                ScheduleSpec.Interval(requireStrictInt("interval_minutes"))
            }
        }

    private fun JsonObject.parseDaysOfWeek(): Set<DayOfWeek> {
        val array =
            this["days_of_week"] as? JsonArray
                ?: throw IllegalArgumentException("WEEKLY schedule requires 'days_of_week' array of ISO integers 1..7")
        if (array.isEmpty()) {
            throw IllegalArgumentException("days_of_week must not be empty")
        }
        return array
            .map { elem ->
                val primitive = elem as? JsonPrimitive
                val day = if (primitive != null && !primitive.isString) primitive.intOrNull else null
                if (day == null || day !in 1..7) {
                    throw IllegalArgumentException("days_of_week entries must be integers in 1..7, got '$elem'")
                }
                DayOfWeek.of(day)
            }.toSet()
    }

    private fun parseStrictTime(raw: String): LocalTime {
        if (!TIME_REGEX.matches(raw)) {
            throw IllegalArgumentException("invalid time_of_day '$raw' (expected HH:mm)")
        }
        return runCatching { LocalTime.parse(raw, STRICT_TIME_FORMATTER) }
            .getOrElse { throw IllegalArgumentException("invalid time_of_day '$raw' (expected 00:00..23:59)") }
    }

    private fun parseRunAtEpochMs(
        raw: String,
        zone: ZoneId,
    ): Long =
        runCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }
            .recoverCatching { ZonedDateTime.parse(raw).toInstant().toEpochMilli() }
            .recoverCatching {
                LocalDateTime
                    .parse(raw)
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
            }.getOrElse { throw IllegalArgumentException("invalid run_at '$raw' (expected ISO-8601 timestamp)") }

    private fun JsonObject.parseOptionalTimezone(): ZoneId? {
        val raw = optionalString("timezone") ?: return null
        return runCatching { ZoneId.of(raw) }
            .getOrElse { throw IllegalArgumentException("invalid timezone '$raw'") }
    }

    private fun JsonObject.parseOptionalNotifyMode(): NotifyMode? {
        val raw = optionalString("notify_mode") ?: return null
        return NotifyMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            ?: throw IllegalArgumentException("invalid notify_mode '$raw' (expected ALWAYS or CONDITIONAL)")
    }

    private fun JsonObject.parseOptionalEditableStatus(): ScheduledPromptStatus? {
        val raw = optionalString("status") ?: return null
        return when {
            raw.equals(ScheduledPromptStatus.ACTIVE.name, ignoreCase = true) -> ScheduledPromptStatus.ACTIVE
            raw.equals(ScheduledPromptStatus.PAUSED.name, ignoreCase = true) -> ScheduledPromptStatus.PAUSED
            else -> throw IllegalArgumentException("invalid status '$raw' (expected ACTIVE or PAUSED)")
        }
    }

    private fun JsonObject.requireNonBlank(name: String): String {
        val primitive = this[name] as? JsonPrimitive
        val value = if (primitive != null && primitive.isString) primitive.content.trim() else ""
        if (value.isEmpty()) throw IllegalArgumentException("missing or blank '$name'")
        return value
    }

    private fun JsonObject.optionalString(name: String): String? {
        val elem = this[name] ?: return null
        val primitive = elem as? JsonPrimitive ?: throw IllegalArgumentException("'$name' must be a string")
        if (!primitive.isString) throw IllegalArgumentException("'$name' must be a string")
        return primitive.content.trim().also {
            if (it.isEmpty()) throw IllegalArgumentException("'$name' must not be blank")
        }
    }

    private fun JsonObject.requireStrictInt(name: String): Int {
        val primitive = this[name] as? JsonPrimitive
        val value = if (primitive != null && !primitive.isString) primitive.intOrNull else null
        return value ?: throw IllegalArgumentException("missing or invalid integer '$name'")
    }

    companion object {
        const val TOOL_SCHEDULE_CREATE = "schedule_create"
        const val TOOL_SCHEDULE_LIST = "schedule_list"
        const val TOOL_SCHEDULE_UPDATE = "schedule_update"
        const val TOOL_SCHEDULE_DELETE = "schedule_delete"
        const val TOOL_SCHEDULE_RUN_NOW = "schedule_run_now"
        val DEFAULT_TIMEZONE: ZoneId = ZoneId.of("Asia/Taipei")

        private const val DEGRADED_REFINEMENT_WARNING =
            "暫時無法透過 AI 檢核與潤飾排程內容，已保留原始設定。"
        private val TIMING_FIELDS = setOf("time_of_day", "days_of_week", "day_of_month", "interval_minutes", "run_at")
        private val TIME_REGEX = Regex("^\\d{2}:\\d{2}$")
        private val STRICT_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)
        private val logger = LoggerFactory.getLogger(AssistantScheduleToolHandler::class.java)
    }
}
