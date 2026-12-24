package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import luna.assistant.db.AssistantJson
import luna.assistant.memory.GeminiSummaryGenerator
import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import org.slf4j.LoggerFactory

/** Describes a single tool available during unattended scheduled prompt execution. */
data class ScheduleToolCapability(
    val name: String,
    val description: String,
)

/** Input payload for AI schedule prompt refinement and tool-capability verification. */
data class SchedulePromptRefinementRequest(
    val title: String,
    val prompt: String,
    val availableTools: List<ScheduleToolCapability>,
)

/** Outcome of verifying and refining a scheduled prompt against currently available unattended tools. */
sealed interface SchedulePromptRefinementResult {
    data class Compatible(
        val refinedPrompt: String,
        val warnings: List<String> = emptyList(),
        val executionMode: ScheduleExecutionMode = ScheduleExecutionMode.PROMPT,
        val pipeline: ScheduledPipeline? = null,
    ) : SchedulePromptRefinementResult

    data class Incompatible(
        val reasons: List<String>,
        val suggestedPrompt: String? = null,
    ) : SchedulePromptRefinementResult

    data class Degraded(
        val reason: String,
    ) : SchedulePromptRefinementResult
}

/**
 * Verifies whether a proposed scheduled prompt's requested actions and scope fit the principal's
 * currently available unattended tools and guardrails, and refines compatible prompts into either
 * a validated deterministic [ScheduledPipeline] (`PIPELINE` mode) or clear, unambiguous
 * execution instructions (`PROMPT` mode) before persistence.
 */
fun interface SchedulePromptRefiner {
    suspend fun refineAndVerify(request: SchedulePromptRefinementRequest): SchedulePromptRefinementResult
}

/**
 * Dual-mode [SchedulePromptRefiner] backed by the Gemini Interactions API.
 *
 * Compiles repeatable bulk Gmail workflows into statically validated [ScheduledPipeline] definitions
 * when all required Gmail tools are available, keeps free-form or multi-service schedules in
 * `PROMPT` mode, rejects unsupported/destructive requests as [SchedulePromptRefinementResult.Incompatible],
 * and degrades safely (`WARN status=DEGRADED`) on invalid pipelines or transient API/parse failures.
 */
class GeminiSchedulePromptRefiner(
    private val client: GeminiInteractionClient,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String = GeminiSummaryGenerator.DEFAULT_SUMMARY_MODEL,
) : SchedulePromptRefiner {
    override suspend fun refineAndVerify(request: SchedulePromptRefinementRequest): SchedulePromptRefinementResult {
        val hasGmailPipelineTools = hasRequiredGmailPipelineTools(request.availableTools)
        val result =
            try {
                client.interact(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    request =
                        GeminiInteractionRequest(
                            model = model,
                            systemInstruction = SYSTEM_INSTRUCTION,
                            input = listOf(GeminiInteractionInput.text(buildPrompt(request, hasGmailPipelineTools))),
                        ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logger.warn("status=DEGRADED schedule prompt refiner request threw: {}", e.message)
                return SchedulePromptRefinementResult.Degraded(e.message ?: "schedule prompt refiner request failed")
            }

        return when (result) {
            is InteractionExecutionResult.Success -> {
                parseResponse(result.text, hasGmailPipelineTools)
            }

            is InteractionExecutionResult.Error -> {
                logger.warn("status=DEGRADED schedule prompt refiner Gemini error: {}", result.message)
                SchedulePromptRefinementResult.Degraded(result.message)
            }

            is InteractionExecutionResult.FunctionCall -> {
                logger.warn("status=DEGRADED schedule prompt refiner unexpectedly returned FunctionCall")
                SchedulePromptRefinementResult.Degraded("unexpected function call response")
            }
        }
    }

    private fun buildPrompt(
        request: SchedulePromptRefinementRequest,
        hasGmailPipelineTools: Boolean,
    ): String =
        buildString {
            append("Review, classify execution mode, and refine the following Scheduled Prompt before it is saved.\n\n")
            append("## Proposed Schedule\n")
            append("- Title: ").append(request.title.trim()).append('\n')
            append("- Raw Prompt:\n").append(request.prompt.trim()).append("\n\n")
            appendAvailableTools(request.availableTools)
            appendGuardrails()
            if (hasGmailPipelineTools) {
                appendPipelineBlockCatalog()
            }
            appendInstructions(hasGmailPipelineTools)
        }

    private fun StringBuilder.appendAvailableTools(availableTools: List<ScheduleToolCapability>) {
        append("## Currently Available Unattended Tools\n")
        if (availableTools.isEmpty()) {
            append("(No external or memory tools are currently enabled; only pure text reminders, ")
            append("reasoning, or conversation-context summaries are supported.)\n")
        } else {
            for (tool in availableTools) {
                append("- `").append(tool.name.trim()).append("`: ")
                append(
                    tool.description
                        .trim()
                        .ifEmpty { "(no description)" }
                        .take(MAX_TOOL_DESCRIPTION_CHARS),
                )
                append('\n')
            }
        }
        append('\n')
    }

    private fun StringBuilder.appendGuardrails() {
        append("## Unattended Execution Guardrails\n")
        append("- Pure reminders, summaries, or text outputs that do not require unavailable external tools ")
        append("ARE compatible.\n")
        append("- When Gmail organization tools are present in the available list above, reversible ")
        append(
            "Gmail triage (search, read, list labels, plus " +
                UnattendedToolPolicy.formatCodeList(UnattendedToolPolicy.reversibleGmailTriageTools) +
                ") IS compatible up to ",
        )
        append(UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE)
        append(" messages per batch call.\n")
        append("- Sending emails, creating drafts, permanent deletion, ")
        append(
            UnattendedToolPolicy.formatCodeList(
                UnattendedToolPolicy.allBlockedPatterns,
                separator = ", ",
                lastSeparator = ", and ",
            ),
        )
        append(" are NEVER available during unattended scheduled runs.\n")
        append("- Any action requiring a service/capability not present in the available tools list ")
        append("(for example calendar editing, sending messages/emails, web posting, or deleting records) ")
        append("is incompatible.\n\n")
    }

    private fun StringBuilder.appendPipelineBlockCatalog() {
        val v = ScheduledPipeline.CURRENT_VERSION
        val defaultBefore = PipelineStep.DEFAULT_BEFORE_DAYS
        val defaultMax = PipelineStep.DEFAULT_MAX_MESSAGES
        val maxCap = PipelineValidator.MAX_MAX_MESSAGES
        val defaultThreshold = PipelineStep.DEFAULT_DECISION_THRESHOLD
        val minThreshold = PipelineValidator.MIN_DECISION_THRESHOLD
        val maxThreshold = PipelineValidator.MAX_DECISION_THRESHOLD
        append("## Deterministic Pipeline Block Catalog (version = $v)\n")
        append("Required Gmail tools are available. Whenever the request is a repeatable Gmail labeling, ")
        append("filtering, archiving, or mark-read workflow that fits these 5 blocks, set ")
        append("`\"execution_mode\": \"PIPELINE\"` and emit a valid linear `pipeline` JSON object:\n")
        append("1. `gmail_fetch_labels` (produces `LABELS`): ")
        append("""`{"type":"gmail_fetch_labels","include_names":[],"exclude_names":[]}`""")
        append(" (optional filters over user labels only).\n")
        append("2. `gmail_fetch_messages` (produces `MESSAGES`): ")
        append(
            """`{"type":"gmail_fetch_messages","before_days":$defaultBefore,"within_days":null,"only_inbox":true,""" +
                """"exclude_user_labeled":true,"extra_query":null,"max_messages":$defaultMax}`""",
        )
        append(
            " (defaults: `before_days=$defaultBefore`, `only_inbox=true`, `exclude_user_labeled=true`, " +
                "`max_messages=$defaultMax`, max $maxCap).\n",
        )
        append("3. `decision_filter_emails` (requires `MESSAGES`, produces `MESSAGES`): ")
        append("""`{"type":"decision_filter_emails","instruction":"...","threshold":$defaultThreshold}`""")
        append(" (default `threshold=$defaultThreshold`, range `$minThreshold..$maxThreshold`).\n")
        append("4. `decision_choice_label` (requires `LABELS` and `MESSAGES`, produces `ASSIGNMENTS`): ")
        append(
            """`{"type":"decision_choice_label","threshold":$defaultThreshold,"label_descriptions":{},"instruction_hint":null}`""",
        )
        append(" (default `threshold=$defaultThreshold`, single-select across fetched labels plus `other` fallback).\n")
        append("5. `gmail_apply_labels` (requires `ASSIGNMENTS`, or `MESSAGES` with `archive`/`mark_read`/`add_label_names`; ")
        append("produces `REPORT`): ")
        append("""`{"type":"gmail_apply_labels","archive":true,"mark_read":false,"add_label_names":[]}`""")
        append(
            " (defaults: `archive=true`, `mark_read=false`; `add_label_names` requires `LABELS` slot and " +
                "cannot be combined with `ASSIGNMENTS`).\n",
        )
        append("Ordering rules: emit `gmail_fetch_labels` and `gmail_fetch_messages` before any block requiring ")
        append("`LABELS` or `MESSAGES`; never invent unknown block types or keys (e.g. `gmail_trash`).\n")
        append("Use `\"execution_mode\": \"PIPELINE\"` for repeatable Gmail classification/filtering/archiving/mark-read ")
        append("workflows (e.g. daily inbox organization into existing user labels). ")
        append("Use `\"execution_mode\": \"PROMPT\"` with `\"pipeline\": null` for free-form reminders, ")
        append("text summaries, ledger+Gmail combos, or requests needing tools outside the 5 Gmail blocks.\n\n")
    }

    private fun StringBuilder.appendInstructions(hasGmailPipelineTools: Boolean) {
        append("## Instructions\n")
        append("1. Decide if the proposed prompt's requested actions and scope fit the available unattended ")
        append("tools and guardrails.\n")
        append("2. If compatible (`compatible: true`), polish `refined_prompt` into clear, concise, actionable ")
        append("Traditional Chinese steps preserving the user's intent, and optionally add short `warnings`.\n")
        if (hasGmailPipelineTools) {
            append("   Set `execution_mode` to `\"PIPELINE\"` with `pipeline` matching the v1 block catalog when ")
            append("the workflow fits those 5 Gmail blocks, otherwise `\"PROMPT\"` with `\"pipeline\": null`.\n")
        } else {
            append("   Set `\"execution_mode\": \"PROMPT\"` and `\"pipeline\": null`.\n")
        }
        append("3. If incompatible (`compatible: false`), explain each unsupported/blocked action concisely ")
        append("in Traditional Chinese inside `unsupported_reasons`, and optionally provide a feasible ")
        append("Traditional Chinese `suggested_prompt` within current capabilities.\n")
        append("4. Respond with strict JSON ONLY matching:\n")
        append(
            """{"compatible": boolean, "execution_mode": "PROMPT"|"PIPELINE", """ +
                """"refined_prompt": string?, "warnings": [string], "pipeline": object?, """ +
                """"unsupported_reasons": [string], "suggested_prompt": string?}""",
        )
    }

    private fun parseResponse(
        text: String,
        hasGmailPipelineTools: Boolean,
    ): SchedulePromptRefinementResult {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) {
            logger.warn("status=DEGRADED schedule prompt refiner response contained no JSON object")
            return SchedulePromptRefinementResult.Degraded("response contained no JSON object")
        }
        val dto =
            runCatching {
                AssistantJson.codec.decodeFromString<RefinerResponseDto>(text.substring(start, end + 1))
            }.onFailure { error ->
                logger.warn("status=DEGRADED failed to parse schedule prompt refiner response: {}", error.message)
            }.getOrNull()
                ?: return SchedulePromptRefinementResult.Degraded("malformed JSON response")

        val compatible =
            dto.compatible
                ?: run {
                    logger.warn("status=DEGRADED schedule prompt refiner response omitted 'compatible' boolean")
                    return SchedulePromptRefinementResult.Degraded("missing compatible flag")
                }

        return if (compatible) {
            parseCompatibleResponse(dto, hasGmailPipelineTools)
        } else {
            parseIncompatibleResponse(dto)
        }
    }

    private fun parseCompatibleResponse(
        dto: RefinerResponseDto,
        hasGmailPipelineTools: Boolean,
    ): SchedulePromptRefinementResult {
        val refined = dto.refinedPrompt?.trim().orEmpty()
        val warnings = dto.warnings.map { it.trim() }.filter { it.isNotEmpty() }
        val modeRaw =
            dto.executionMode
                ?.trim()
                ?.uppercase()
                .orEmpty()

        return when {
            modeRaw.isEmpty() || modeRaw == ScheduleExecutionMode.PROMPT.name -> {
                if (refined.isEmpty()) {
                    logger.warn("status=DEGRADED schedule prompt refiner returned compatible=true with blank refined_prompt")
                    SchedulePromptRefinementResult.Degraded("blank refined_prompt")
                } else {
                    SchedulePromptRefinementResult.Compatible(
                        refinedPrompt = refined,
                        warnings = warnings,
                        executionMode = ScheduleExecutionMode.PROMPT,
                        pipeline = null,
                    )
                }
            }

            modeRaw == ScheduleExecutionMode.PIPELINE.name -> {
                validateAndBuildPipelineResult(
                    refined = refined,
                    warnings = warnings,
                    rawPipeline = dto.pipeline,
                    hasGmailPipelineTools = hasGmailPipelineTools,
                )
            }

            else -> {
                degradePipelineFallback(
                    refined = refined,
                    warnings = warnings,
                    reasons = listOf("unknown execution_mode '${dto.executionMode}'"),
                )
            }
        }
    }

    private fun validateAndBuildPipelineResult(
        refined: String,
        warnings: List<String>,
        rawPipeline: JsonElement?,
        hasGmailPipelineTools: Boolean,
    ): SchedulePromptRefinementResult {
        if (!hasGmailPipelineTools) {
            return degradePipelineFallback(
                refined = refined,
                warnings = warnings,
                reasons = listOf("required Gmail tools are absent from availableTools"),
            )
        }
        val pipelineObj = rawPipeline as? JsonObject
        if (pipelineObj == null) {
            return degradePipelineFallback(
                refined = refined,
                warnings = warnings,
                reasons = listOf("execution_mode=PIPELINE missing valid 'pipeline' JSON object"),
            )
        }
        return when (val parsed = PipelineValidator.parseAndValidate(pipelineObj.toString())) {
            is PipelineParseResult.Valid -> {
                SchedulePromptRefinementResult.Compatible(
                    refinedPrompt = refined.ifBlank { parsed.pipeline.summarizeSteps() },
                    warnings = warnings,
                    executionMode = ScheduleExecutionMode.PIPELINE,
                    pipeline = parsed.pipeline,
                )
            }

            is PipelineParseResult.Invalid -> {
                degradePipelineFallback(
                    refined = refined,
                    warnings = warnings,
                    reasons = parsed.reasons,
                )
            }
        }
    }

    private fun degradePipelineFallback(
        refined: String,
        warnings: List<String>,
        reasons: List<String>,
    ): SchedulePromptRefinementResult {
        val reasonSummary = reasons.joinToString("; ")
        logger.warn("status=DEGRADED compiled scheduled pipeline rejected: {}", reasonSummary)
        return if (refined.isNotEmpty()) {
            SchedulePromptRefinementResult.Compatible(
                refinedPrompt = refined,
                warnings = warnings + PIPELINE_DEGRADED_FALLBACK_WARNING,
                executionMode = ScheduleExecutionMode.PROMPT,
                pipeline = null,
            )
        } else {
            SchedulePromptRefinementResult.Degraded("invalid pipeline: $reasonSummary")
        }
    }

    private fun parseIncompatibleResponse(dto: RefinerResponseDto): SchedulePromptRefinementResult {
        val reasons = dto.unsupportedReasons.map { it.trim() }.filter { it.isNotEmpty() }
        if (reasons.isEmpty()) {
            logger.warn("status=DEGRADED schedule prompt refiner returned compatible=false with empty unsupported_reasons")
            return SchedulePromptRefinementResult.Degraded("empty unsupported_reasons")
        }
        val suggestion = dto.suggestedPrompt?.trim()?.takeIf { it.isNotEmpty() }
        return SchedulePromptRefinementResult.Incompatible(reasons = reasons, suggestedPrompt = suggestion)
    }

    private fun hasRequiredGmailPipelineTools(availableTools: List<ScheduleToolCapability>): Boolean {
        val canonicalNames =
            availableTools
                .flatMap { UnattendedToolPolicy.extractNames(it.name) }
                .toSet()
        return REQUIRED_PIPELINE_GMAIL_TOOLS.all { it in canonicalNames }
    }

    @Serializable
    private data class RefinerResponseDto(
        val compatible: Boolean? = null,
        @SerialName("execution_mode")
        val executionMode: String? = null,
        @SerialName("refined_prompt")
        val refinedPrompt: String? = null,
        val warnings: List<String> = emptyList(),
        val pipeline: JsonElement? = null,
        @SerialName("unsupported_reasons")
        val unsupportedReasons: List<String> = emptyList(),
        @SerialName("suggested_prompt")
        val suggestedPrompt: String? = null,
    )

    companion object {
        internal const val PIPELINE_DEGRADED_FALLBACK_WARNING = "自動管線驗證未通過，已改用一般排程模式執行。"
        private const val MAX_TOOL_DESCRIPTION_CHARS = 240
        private val REQUIRED_PIPELINE_GMAIL_TOOLS =
            setOf(
                GmailPipelineMcpGateway.TOOL_LIST_LABELS,
                GmailPipelineMcpGateway.TOOL_SEARCH_MESSAGES,
                GmailPipelineMcpGateway.TOOL_MODIFY_LABELS,
            )

        private const val SYSTEM_INSTRUCTION =
            "You are the dual-mode schedule prompt compiler and reviewer of a Personal Assistant. " +
                "You check whether a scheduled prompt's requested actions match the principal's " +
                "currently available unattended tools and safety guardrails, compile eligible bulk " +
                "Gmail workflows into validated v1 deterministic pipelines, keep open-ended or " +
                "multi-service requests in PROMPT mode, and refine compatible instructions into clear, " +
                "faithful Traditional Chinese. Never invent unsupported tools or pipeline blocks. " +
                "Respond with strict JSON only."

        private val logger = LoggerFactory.getLogger(GeminiSchedulePromptRefiner::class.java)
    }
}
