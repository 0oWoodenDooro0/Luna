package luna.assistant.schedule

import luna.assistant.db.AssistantJson
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.ZoneId
import java.util.UUID
import luna.assistant.db.AssistantScheduledPromptsTable as T

/**
 * [SqliteRuntime]-backed [ScheduledPromptRepository] enforcing principal isolation,
 * per-principal active caps, atomic due-job claiming, and consecutive-failure auto-pause.
 */
class SqliteScheduledPromptRepository(
    private val sqlite: SqliteRuntime,
    private val maxActivePerPrincipal: Int = ScheduledPromptRepository.DEFAULT_MAX_ACTIVE_PER_PRINCIPAL,
    private val maxConsecutiveFailures: Int = ScheduledPromptRepository.DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val clock: () -> Long = System::currentTimeMillis,
) : ScheduledPromptRepository {
    init {
        require(maxActivePerPrincipal >= 1) { "maxActivePerPrincipal must be >= 1" }
        require(maxConsecutiveFailures >= 1) { "maxConsecutiveFailures must be >= 1" }
    }

    override suspend fun create(draft: ScheduledPromptDraft): ScheduledPrompt {
        val userId = draft.owner.assistantUserId.requireNonBlank("assistantUserId")
        val channel = draft.owner.channel.requireNonBlank("channel")
        val externalUserId = draft.owner.externalUserId.requireNonBlank("externalUserId")
        val title = draft.content.title.requireValidTitle()
        val prompt = draft.content.prompt.requireNonBlank("prompt")
        val targetMode = draft.content.executionMode
        val targetPipeline = draft.content.pipeline
        validateModeAndPipeline(targetMode, targetPipeline)
        val encodedPipeline = encodePipeline(targetPipeline)
        val nowMs = clock()
        val nextRunAtMs = requireInitialNextRun(draft.rule.spec, draft.rule.timezone, nowMs)
        val newId = UUID.randomUUID().toString()
        val fields = ScheduledPromptRowMapper.encodeSpec(draft.rule.spec)

        return sqlite.write {
            enforceActiveCap(userId)
            T.insert { row ->
                row[id] = newId
                row[assistantUserId] = userId
                row[T.channel] = channel
                row[T.externalUserId] = externalUserId
                row[T.title] = title
                row[T.prompt] = prompt
                row[scheduleKind] = draft.rule.spec.kind.name
                row[timezone] = draft.rule.timezone.id
                row[timeOfDay] = fields.timeOfDay
                row[daysOfWeek] = fields.daysOfWeek
                row[dayOfMonth] = fields.dayOfMonth
                row[intervalMinutes] = fields.intervalMinutes
                row[runAt] = fields.runAt
                row[notifyMode] = draft.content.notifyMode.name
                row[executionMode] = targetMode.name
                row[pipelineJson] = encodedPipeline
                row[status] = ScheduledPromptStatus.ACTIVE.name
                row[nextRunAt] = nextRunAtMs
                row[lastRunAt] = null
                row[lastStatus] = null
                row[lastError] = null
                row[consecutiveFailures] = 0
                row[createdAt] = nowMs
                row[updatedAt] = nowMs
            }
            requireNotNull(findByIdTx(newId))
        }
    }

    override suspend fun listByPrincipal(assistantUserId: String): List<ScheduledPrompt> {
        val userId = assistantUserId.trim()
        if (userId.isEmpty()) return emptyList()
        return sqlite.read {
            T
                .selectAll()
                .where { T.assistantUserId eq userId }
                .orderBy(T.createdAt to SortOrder.ASC, T.id to SortOrder.ASC)
                .map(ScheduledPromptRowMapper::toScheduledPrompt)
        }
    }

    override suspend fun findById(
        assistantUserId: String,
        id: String,
    ): ScheduledPrompt? {
        val userId = assistantUserId.trim()
        val scheduleId = id.trim()
        if (userId.isEmpty() || scheduleId.isEmpty()) return null
        return sqlite.read { findScopedTx(userId, scheduleId) }
    }

    override suspend fun update(
        assistantUserId: String,
        id: String,
        update: ScheduledPromptUpdate,
    ): ScheduledPrompt? {
        val userId = assistantUserId.trim()
        val scheduleId = id.trim()
        if (userId.isEmpty() || scheduleId.isEmpty()) return null
        val nowMs = clock()

        return sqlite.write {
            val existing = findScopedTx(userId, scheduleId) ?: return@write null
            val mergedTitle = update.title?.requireValidTitle() ?: existing.content.title
            val mergedPrompt = update.prompt?.requireNonBlank("prompt") ?: existing.content.prompt
            val mergedNotify = update.notifyMode ?: existing.content.notifyMode
            require(!(update.clearPipeline && update.pipeline != null)) {
                "Cannot both set and clear pipeline"
            }
            val mergedMode = update.executionMode ?: existing.content.executionMode
            val pipelineChanged = update.executionMode != null || update.pipeline != null || update.clearPipeline
            val mergedPipeline =
                when {
                    update.clearPipeline -> null
                    update.pipeline != null -> update.pipeline
                    update.executionMode == ScheduleExecutionMode.PROMPT -> null
                    else -> existing.content.pipeline
                }
            if (pipelineChanged) {
                validateModeAndPipeline(mergedMode, mergedPipeline)
            }
            val mergedSpec = update.spec ?: existing.rule.spec
            val mergedZone = update.timezone ?: existing.rule.timezone
            val targetStatus = update.status ?: existing.state.status
            val resuming = targetStatus == ScheduledPromptStatus.ACTIVE && existing.state.status != ScheduledPromptStatus.ACTIVE
            val ruleChanged = update.spec != null || update.timezone != null

            if (resuming) enforceActiveCap(userId)

            val newNextRunAt =
                when {
                    targetStatus != ScheduledPromptStatus.ACTIVE -> null
                    resuming || ruleChanged -> requireInitialNextRun(mergedSpec, mergedZone, nowMs)
                    else -> existing.state.nextRunAtMs
                }
            val encoded = ScheduledPromptRowMapper.encodeSpec(mergedSpec)

            T.update(where = { (T.assistantUserId eq userId) and (T.id eq scheduleId) }) { row ->
                row[title] = mergedTitle
                row[prompt] = mergedPrompt
                row[notifyMode] = mergedNotify.name
                row[executionMode] = mergedMode.name
                if (pipelineChanged) {
                    row[pipelineJson] = encodePipeline(mergedPipeline)
                }
                row[scheduleKind] = mergedSpec.kind.name
                row[timezone] = mergedZone.id
                row[timeOfDay] = encoded.timeOfDay
                row[daysOfWeek] = encoded.daysOfWeek
                row[dayOfMonth] = encoded.dayOfMonth
                row[intervalMinutes] = encoded.intervalMinutes
                row[runAt] = encoded.runAt
                row[status] = targetStatus.name
                row[nextRunAt] = newNextRunAt
                if (resuming) {
                    row[consecutiveFailures] = 0
                    row[lastError] = null
                }
                row[updatedAt] = nowMs
            }
            requireNotNull(findByIdTx(scheduleId))
        }
    }

    override suspend fun delete(
        assistantUserId: String,
        id: String,
    ): Boolean {
        val userId = assistantUserId.trim()
        val scheduleId = id.trim()
        if (userId.isEmpty() || scheduleId.isEmpty()) return false
        return sqlite.write {
            T.deleteWhere { (T.assistantUserId eq userId) and (T.id eq scheduleId) } > 0
        }
    }

    override suspend fun claimDuePrompts(
        nowMs: Long,
        limit: Int,
    ): List<DueScheduledPromptClaim> {
        val boundedLimit = limit.coerceIn(1, ScheduledPromptRepository.MAX_CLAIM_LIMIT)
        return sqlite.write {
            val dueRows =
                T
                    .selectAll()
                    .where {
                        (T.status eq ScheduledPromptStatus.ACTIVE.name) and T.nextRunAt.isNotNull() and (T.nextRunAt lessEq nowMs)
                    }.orderBy(T.nextRunAt to SortOrder.ASC, T.id to SortOrder.ASC)
                    .limit(boundedLimit)
                    .map(ScheduledPromptRowMapper::toScheduledPrompt)
            dueRows.map { due -> applyDueClaim(due, nowMs) }
        }
    }

    private fun applyDueClaim(
        due: ScheduledPrompt,
        nowMs: Long,
    ): DueScheduledPromptClaim {
        val scheduledRunAtMs = due.state.nextRunAtMs ?: nowMs
        return when (val decision = ScheduleNextRunCalculator.evaluateDueClaim(due.rule.spec, due.rule.timezone, scheduledRunAtMs, nowMs)) {
            DueClaimDecision.MarkMissed -> {
                T.update(where = { T.id eq due.id }) { row ->
                    row[status] = ScheduledPromptStatus.MISSED.name
                    row[lastStatus] = ScheduledRunStatus.MISSED.name
                    row[nextRunAt] = null
                    row[updatedAt] = nowMs
                }
                DueScheduledPromptClaim.Missed(
                    due.copy(
                        state =
                            due.state.copy(
                                status = ScheduledPromptStatus.MISSED,
                                lastStatus = ScheduledRunStatus.MISSED,
                                nextRunAtMs = null,
                            ),
                        timestamps = due.timestamps.copy(updatedAtMs = nowMs),
                    ),
                )
            }

            is DueClaimDecision.Run -> {
                T.update(where = { T.id eq due.id }) { row ->
                    row[status] = decision.nextStatus.name
                    row[nextRunAt] = decision.nextRunAtMs
                    row[updatedAt] = nowMs
                }
                DueScheduledPromptClaim.Runnable(
                    due.copy(
                        state = due.state.copy(status = decision.nextStatus, nextRunAtMs = decision.nextRunAtMs),
                        timestamps = due.timestamps.copy(updatedAtMs = nowMs),
                    ),
                )
            }
        }
    }

    override suspend fun recordSuccess(
        id: String,
        runAtMs: Long,
    ) = recordTerminalOutcome(id, runAtMs, ScheduledRunStatus.SUCCEEDED)

    override suspend fun recordSilentSkip(
        id: String,
        runAtMs: Long,
    ) = recordTerminalOutcome(id, runAtMs, ScheduledRunStatus.SILENT_SKIP)

    override suspend fun recordFailure(
        id: String,
        runAtMs: Long,
        errorMessage: String,
    ): ScheduleFailureOutcome {
        val scheduleId = id.requireNonBlank("id")
        val truncatedError = normalizeErrorMessage(errorMessage)
        val nowMs = clock()
        return sqlite.write {
            val existing = findByIdTx(scheduleId) ?: throw NoSuchElementException("Scheduled prompt not found: $scheduleId")
            val failures = existing.state.consecutiveFailures + 1
            val shouldPause = failures >= maxConsecutiveFailures
            val nextStatus = if (shouldPause) ScheduledPromptStatus.PAUSED else existing.state.status
            val nextRun = if (shouldPause) null else existing.state.nextRunAtMs

            T.update(where = { T.id eq scheduleId }) { row ->
                row[lastRunAt] = runAtMs
                row[lastStatus] = ScheduledRunStatus.FAILED.name
                row[lastError] = truncatedError
                row[consecutiveFailures] = failures
                row[status] = nextStatus.name
                row[nextRunAt] = nextRun
                row[updatedAt] = nowMs
            }
            val updated =
                existing.copy(
                    state =
                        existing.state.copy(
                            status = nextStatus,
                            nextRunAtMs = nextRun,
                            lastRunAtMs = runAtMs,
                            lastStatus = ScheduledRunStatus.FAILED,
                            lastError = truncatedError,
                            consecutiveFailures = failures,
                        ),
                    timestamps = existing.timestamps.copy(updatedAtMs = nowMs),
                )
            ScheduleFailureOutcome(prompt = updated, consecutiveFailures = failures, autoPaused = shouldPause)
        }
    }

    override suspend fun recordManualFailure(
        id: String,
        runAtMs: Long,
        errorMessage: String,
    ) {
        val scheduleId = id.requireNonBlank("id")
        val truncatedError = normalizeErrorMessage(errorMessage)
        val nowMs = clock()
        sqlite.write {
            T.update(where = { T.id eq scheduleId }) { row ->
                row[lastRunAt] = runAtMs
                row[lastStatus] = ScheduledRunStatus.FAILED.name
                row[lastError] = truncatedError
                row[updatedAt] = nowMs
            }
        }
    }

    private fun normalizeErrorMessage(errorMessage: String): String =
        errorMessage.trim().ifEmpty { "Unknown error" }.take(ScheduledPromptRepository.MAX_ERROR_LENGTH)

    private suspend fun recordTerminalOutcome(
        id: String,
        runAtMs: Long,
        runStatus: ScheduledRunStatus,
    ) {
        val scheduleId = id.requireNonBlank("id")
        val nowMs = clock()
        sqlite.write {
            T.update(where = { T.id eq scheduleId }) { row ->
                row[lastRunAt] = runAtMs
                row[lastStatus] = runStatus.name
                row[lastError] = null
                row[consecutiveFailures] = 0
                row[updatedAt] = nowMs
            }
        }
    }

    private fun findByIdTx(scheduleId: String): ScheduledPrompt? =
        T
            .selectAll()
            .where { T.id eq scheduleId }
            .singleOrNull()
            ?.let(ScheduledPromptRowMapper::toScheduledPrompt)

    private fun findScopedTx(
        userId: String,
        scheduleId: String,
    ): ScheduledPrompt? =
        T
            .selectAll()
            .where { (T.assistantUserId eq userId) and (T.id eq scheduleId) }
            .singleOrNull()
            ?.let(ScheduledPromptRowMapper::toScheduledPrompt)

    private fun enforceActiveCap(userId: String) {
        val activeCount =
            T
                .selectAll()
                .where { (T.assistantUserId eq userId) and (T.status eq ScheduledPromptStatus.ACTIVE.name) }
                .count()
        if (activeCount >= maxActivePerPrincipal) {
            throw ActiveScheduleCapExceededException(
                "Active scheduled prompt limit reached ($maxActivePerPrincipal per principal)",
            )
        }
    }

    private fun requireInitialNextRun(
        spec: ScheduleSpec,
        zone: ZoneId,
        nowMs: Long,
    ): Long =
        ScheduleNextRunCalculator.computeInitialNextRun(spec, zone, nowMs)
            ?: throw IllegalArgumentException("ONCE schedule timestamp must be in the future")

    private fun String.requireNonBlank(field: String): String = trim().also { require(it.isNotEmpty()) { "$field must not be blank" } }

    private fun String.requireValidTitle(): String =
        requireNonBlank("title").also {
            require(it.length <= ScheduledPromptRepository.MAX_TITLE_LENGTH) {
                "title must be at most ${ScheduledPromptRepository.MAX_TITLE_LENGTH} characters"
            }
        }

    private fun validateModeAndPipeline(
        mode: ScheduleExecutionMode,
        pipeline: ScheduledPipeline?,
    ) {
        when (mode) {
            ScheduleExecutionMode.PROMPT -> {
                require(pipeline == null) { "PROMPT executionMode must not include a pipeline" }
            }

            ScheduleExecutionMode.PIPELINE -> {
                val nonNullPipeline = requireNotNull(pipeline) { "PIPELINE executionMode requires a valid pipeline" }
                when (val result = PipelineValidator.validate(nonNullPipeline)) {
                    PipelineValidationResult.Valid -> {
                        Unit
                    }

                    is PipelineValidationResult.Invalid -> {
                        throw IllegalArgumentException(
                            "Invalid pipeline: ${result.reasons.joinToString("; ")}",
                        )
                    }
                }
            }
        }
    }

    private fun encodePipeline(pipeline: ScheduledPipeline?): String? = pipeline?.let { AssistantJson.codec.encodeToString(ScheduledPipeline.serializer(), it) }
}
