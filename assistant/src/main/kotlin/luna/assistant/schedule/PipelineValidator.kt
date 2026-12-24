package luna.assistant.schedule

import kotlinx.serialization.SerializationException

sealed interface PipelineValidationResult {
    data object Valid : PipelineValidationResult

    data class Invalid(
        val reasons: List<String>,
    ) : PipelineValidationResult
}

sealed interface PipelineParseResult {
    data class Valid(
        val pipeline: ScheduledPipeline,
    ) : PipelineParseResult

    data class Invalid(
        val reasons: List<String>,
    ) : PipelineParseResult
}

/**
 * Pure Kotlin static validator enforcing version, step-count caps, typed slot dependencies,
 * and bounded parameters for [ScheduledPipeline] definitions before persistence.
 */
object PipelineValidator {
    const val MAX_PIPELINE_STEPS = 10
    const val MIN_BEFORE_DAYS = 0
    const val MAX_BEFORE_DAYS = 3650
    const val MIN_WITHIN_DAYS = 1
    const val MAX_WITHIN_DAYS = 3650
    const val MIN_MAX_MESSAGES = 1
    const val MAX_MAX_MESSAGES = 500
    const val MAX_EXTRA_QUERY_LENGTH = 256
    const val MAX_LABEL_NAME_LENGTH = 100
    const val MAX_LABEL_LIST_SIZE = 50
    const val MIN_DECISION_THRESHOLD = 0.01
    const val MAX_DECISION_THRESHOLD = 0.99
    const val MAX_INSTRUCTION_LENGTH = 500
    const val MAX_LABEL_DESCRIPTIONS_SIZE = 100
    const val MAX_LABEL_DESCRIPTION_LENGTH = 300

    fun parseAndValidate(rawJson: String): PipelineParseResult {
        if (rawJson.isBlank()) {
            return PipelineParseResult.Invalid(listOf("Pipeline JSON must not be blank"))
        }
        val pipeline =
            try {
                PipelineJson.codec.decodeFromString(ScheduledPipeline.serializer(), rawJson)
            } catch (e: SerializationException) {
                return PipelineParseResult.Invalid(
                    listOf("Invalid pipeline JSON: ${e.message ?: "deserialization failed"}"),
                )
            } catch (e: IllegalArgumentException) {
                return PipelineParseResult.Invalid(
                    listOf("Invalid pipeline JSON: ${e.message ?: "malformed input"}"),
                )
            }
        return when (val result = validate(pipeline)) {
            PipelineValidationResult.Valid -> PipelineParseResult.Valid(pipeline)
            is PipelineValidationResult.Invalid -> PipelineParseResult.Invalid(result.reasons)
        }
    }

    fun validate(pipeline: ScheduledPipeline): PipelineValidationResult {
        val reasons = mutableListOf<String>()
        if (pipeline.version != ScheduledPipeline.CURRENT_VERSION) {
            reasons += "Unsupported pipeline version: ${pipeline.version} (expected ${ScheduledPipeline.CURRENT_VERSION})"
        }
        if (pipeline.steps.isEmpty()) {
            reasons += "Pipeline steps must not be empty"
        } else if (pipeline.steps.size > MAX_PIPELINE_STEPS) {
            reasons += "Pipeline must contain at most $MAX_PIPELINE_STEPS steps (got ${pipeline.steps.size})"
        }

        val availableSlots = mutableSetOf<PipelineSlot>()
        pipeline.steps.forEachIndexed { index, step ->
            val prefix = "step[$index]"
            validateStep(step, prefix, availableSlots, reasons)
        }

        return if (reasons.isEmpty()) {
            PipelineValidationResult.Valid
        } else {
            PipelineValidationResult.Invalid(reasons.toList())
        }
    }

    private fun validateStep(
        step: PipelineStep,
        prefix: String,
        availableSlots: MutableSet<PipelineSlot>,
        reasons: MutableList<String>,
    ) {
        when (step) {
            is PipelineStep.GmailFetchLabels -> {
                validateLabelNames(step.includeNames, "$prefix.include_names", reasons)
                validateLabelNames(step.excludeNames, "$prefix.exclude_names", reasons)
                availableSlots += PipelineSlot.LABELS
            }

            is PipelineStep.GmailFetchMessages -> {
                validateFetchMessages(step, prefix, reasons)
                availableSlots += PipelineSlot.MESSAGES
            }

            is PipelineStep.DecisionFilterEmails -> {
                if (PipelineSlot.MESSAGES !in availableSlots) {
                    reasons += "$prefix (decision_filter_emails) requires MESSAGES slot before execution"
                }
                validateInstruction(step.instruction, "$prefix.instruction", reasons)
                validateThreshold(step.threshold, "$prefix.threshold", reasons)
                availableSlots += PipelineSlot.MESSAGES
            }

            is PipelineStep.DecisionChoiceLabel -> {
                validateChoiceLabel(step, prefix, availableSlots, reasons)
                availableSlots += PipelineSlot.ASSIGNMENTS
            }

            is PipelineStep.GmailApplyLabels -> {
                validateApplyLabels(step, prefix, availableSlots, reasons)
                availableSlots += PipelineSlot.REPORT
            }
        }
    }

    private fun validateFetchMessages(
        step: PipelineStep.GmailFetchMessages,
        prefix: String,
        reasons: MutableList<String>,
    ) {
        if (step.beforeDays !in MIN_BEFORE_DAYS..MAX_BEFORE_DAYS) {
            reasons += "$prefix.before_days must be in $MIN_BEFORE_DAYS..$MAX_BEFORE_DAYS (got ${step.beforeDays})"
        }
        val withinDays = step.withinDays
        if (withinDays != null) {
            if (withinDays !in MIN_WITHIN_DAYS..MAX_WITHIN_DAYS) {
                reasons += "$prefix.within_days must be in $MIN_WITHIN_DAYS..$MAX_WITHIN_DAYS (got $withinDays)"
            } else if (withinDays <= step.beforeDays) {
                reasons += "$prefix.within_days ($withinDays) must be greater than before_days (${step.beforeDays})"
            }
        }
        if (step.maxMessages !in MIN_MAX_MESSAGES..MAX_MAX_MESSAGES) {
            reasons += "$prefix.max_messages must be in $MIN_MAX_MESSAGES..$MAX_MAX_MESSAGES (got ${step.maxMessages})"
        }
        val extraQuery = step.extraQuery
        if (extraQuery != null) {
            if (extraQuery.length > MAX_EXTRA_QUERY_LENGTH) {
                reasons += "$prefix.extra_query must be at most $MAX_EXTRA_QUERY_LENGTH characters"
            }
            if (extraQuery.any { it.isISOControl() }) {
                reasons += "$prefix.extra_query must not contain control characters"
            }
        }
    }

    private fun validateChoiceLabel(
        step: PipelineStep.DecisionChoiceLabel,
        prefix: String,
        availableSlots: Set<PipelineSlot>,
        reasons: MutableList<String>,
    ) {
        if (PipelineSlot.LABELS !in availableSlots) {
            reasons += "$prefix (decision_choice_label) requires LABELS slot before execution"
        }
        if (PipelineSlot.MESSAGES !in availableSlots) {
            reasons += "$prefix (decision_choice_label) requires MESSAGES slot before execution"
        }
        validateThreshold(step.threshold, "$prefix.threshold", reasons)
        val hint = step.instructionHint
        if (hint != null && hint.length > MAX_INSTRUCTION_LENGTH) {
            reasons += "$prefix.instruction_hint must be at most $MAX_INSTRUCTION_LENGTH characters"
        }
        if (step.labelDescriptions.size > MAX_LABEL_DESCRIPTIONS_SIZE) {
            reasons += "$prefix.label_descriptions must have at most $MAX_LABEL_DESCRIPTIONS_SIZE entries"
        }
        step.labelDescriptions.forEach { (key, value) ->
            if (key.isBlank() || key.length > MAX_LABEL_DESCRIPTION_LENGTH) {
                reasons += "$prefix.label_descriptions key must be non-blank and at most $MAX_LABEL_DESCRIPTION_LENGTH characters"
            }
            if (value.isBlank() || value.length > MAX_LABEL_DESCRIPTION_LENGTH) {
                reasons += "$prefix.label_descriptions value for '$key' must be non-blank and at most $MAX_LABEL_DESCRIPTION_LENGTH characters"
            }
        }
    }

    private fun validateApplyLabels(
        step: PipelineStep.GmailApplyLabels,
        prefix: String,
        availableSlots: Set<PipelineSlot>,
        reasons: MutableList<String>,
    ) {
        val hasAssignments = PipelineSlot.ASSIGNMENTS in availableSlots
        val hasMessages = PipelineSlot.MESSAGES in availableSlots
        if (!hasAssignments && !hasMessages) {
            reasons += "$prefix (gmail_apply_labels) requires ASSIGNMENTS or MESSAGES slot before execution"
        } else if (!hasAssignments && !step.archive && !step.markRead && step.addLabelNames.isEmpty()) {
            reasons += "$prefix (gmail_apply_labels) without ASSIGNMENTS must enable at least one action (archive, mark_read, or add_label_names)"
        }
        if (hasAssignments && step.addLabelNames.isNotEmpty()) {
            reasons += "$prefix (gmail_apply_labels) cannot combine add_label_names with ASSIGNMENTS from decision_choice_label"
        }
        if (step.addLabelNames.isNotEmpty() && PipelineSlot.LABELS !in availableSlots) {
            reasons += "$prefix (gmail_apply_labels) with add_label_names requires LABELS slot before execution"
        }
        validateLabelNames(step.addLabelNames, "$prefix.add_label_names", reasons)
    }

    private fun validateLabelNames(
        names: List<String>,
        field: String,
        reasons: MutableList<String>,
    ) {
        if (names.size > MAX_LABEL_LIST_SIZE) {
            reasons += "$field must contain at most $MAX_LABEL_LIST_SIZE items (got ${names.size})"
        }
        names.forEachIndexed { index, name ->
            if (name.isBlank()) {
                reasons += "$field[$index] must not be blank"
            } else if (name.length > MAX_LABEL_NAME_LENGTH) {
                reasons += "$field[$index] must be at most $MAX_LABEL_NAME_LENGTH characters"
            }
        }
    }

    private fun validateThreshold(
        threshold: Double,
        field: String,
        reasons: MutableList<String>,
    ) {
        if (!threshold.isFinite() || threshold !in MIN_DECISION_THRESHOLD..MAX_DECISION_THRESHOLD) {
            reasons += "$field must be finite and in $MIN_DECISION_THRESHOLD..$MAX_DECISION_THRESHOLD (got $threshold)"
        }
    }

    private fun validateInstruction(
        instruction: String,
        field: String,
        reasons: MutableList<String>,
    ) {
        if (instruction.isBlank()) {
            reasons += "$field must not be blank"
        } else if (instruction.length > MAX_INSTRUCTION_LENGTH) {
            reasons += "$field must be at most $MAX_INSTRUCTION_LENGTH characters"
        }
    }
}
