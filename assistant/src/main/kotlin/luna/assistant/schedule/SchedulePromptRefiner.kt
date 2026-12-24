package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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
 * currently available unattended tools and guardrails, and refines compatible prompts into clear,
 * unambiguous execution instructions before persistence.
 */
fun interface SchedulePromptRefiner {
    suspend fun refineAndVerify(request: SchedulePromptRefinementRequest): SchedulePromptRefinementResult
}

/**
 * Default [SchedulePromptRefiner] backed by the Gemini Interactions API.
 *
 * Returns [SchedulePromptRefinementResult.Compatible] with a refined Traditional Chinese prompt,
 * [SchedulePromptRefinementResult.Incompatible] with concrete reasons and an optional feasible
 * alternative, or fails open to [SchedulePromptRefinementResult.Degraded] with a `WARN`
 * `status=DEGRADED` log on API or parse errors.
 */
class GeminiSchedulePromptRefiner(
    private val client: GeminiInteractionClient,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String = GeminiSummaryGenerator.DEFAULT_SUMMARY_MODEL,
) : SchedulePromptRefiner {
    override suspend fun refineAndVerify(request: SchedulePromptRefinementRequest): SchedulePromptRefinementResult {
        val result =
            try {
                client.interact(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    request =
                        GeminiInteractionRequest(
                            model = model,
                            systemInstruction = SYSTEM_INSTRUCTION,
                            input = listOf(GeminiInteractionInput.text(buildPrompt(request))),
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
                parseResponse(result.text)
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

    private fun buildPrompt(request: SchedulePromptRefinementRequest): String =
        buildString {
            append("Review and refine the following Scheduled Prompt before it is saved.\n\n")
            append("## Proposed Schedule\n")
            append("- Title: ").append(request.title.trim()).append('\n')
            append("- Raw Prompt:\n").append(request.prompt.trim()).append("\n\n")
            append("## Currently Available Unattended Tools\n")
            if (request.availableTools.isEmpty()) {
                append("(No external or memory tools are currently enabled; only pure text reminders, ")
                append("reasoning, or conversation-context summaries are supported.)\n")
            } else {
                for (tool in request.availableTools) {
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
            append("\n## Unattended Execution Guardrails\n")
            append("- Pure reminders, summaries, or text outputs that do not require unavailable external tools ")
            append("ARE compatible.\n")
            append("- When Gmail organization tools are present in the available list above, reversible Gmail ")
            append("triage (search, read, list/create labels, modify labels, archive/unarchive, mark read/unread, ")
            append("star/unstar, untrash) IS compatible up to ")
            append(UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE)
            append(" messages per batch call.\n")
            append("- Sending emails, creating drafts, permanent deletion, `gmail_trash`, `gmail_disconnect`, ")
            append("`delete_*`, `remove_*`, `memory_forget`, and `schedule_*` are NEVER available during ")
            append("unattended scheduled runs.\n")
            append("- Any action requiring a service/capability not present in the available tools list ")
            append("(for example calendar editing, sending messages/emails, web posting, or deleting records) ")
            append("is incompatible.\n\n")
            append("## Instructions\n")
            append("1. Decide if the proposed prompt's requested actions and scope fit the available unattended ")
            append("tools and guardrails.\n")
            append("2. If compatible (`compatible: true`), polish the prompt into clear, concise, actionable ")
            append("Traditional Chinese steps aligned with the available tools while preserving the user's intent, ")
            append("and optionally add short `warnings` for relevant limits (e.g. batch cap of ")
            append(UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE)
            append(" per call or OAuth prerequisite).\n")
            append("3. If incompatible (`compatible: false`), explain each unsupported/blocked action concisely ")
            append("in Traditional Chinese inside `unsupported_reasons`, and optionally provide a feasible ")
            append("Traditional Chinese `suggested_prompt` within current capabilities.\n")
            append("4. Respond with strict JSON ONLY matching:\n")
            append(
                """{"compatible": boolean, "refined_prompt": string?, "warnings": [string], """ +
                    """"unsupported_reasons": [string], "suggested_prompt": string?}""",
            )
        }

    private fun parseResponse(text: String): SchedulePromptRefinementResult {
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

        val compatible = dto.compatible
        if (compatible == null) {
            logger.warn("status=DEGRADED schedule prompt refiner response omitted 'compatible' boolean")
            return SchedulePromptRefinementResult.Degraded("missing compatible flag")
        }

        return if (compatible) {
            val refined = dto.refinedPrompt?.trim().orEmpty()
            if (refined.isEmpty()) {
                logger.warn("status=DEGRADED schedule prompt refiner returned compatible=true with blank refined_prompt")
                SchedulePromptRefinementResult.Degraded("blank refined_prompt")
            } else {
                val warnings = dto.warnings.map { it.trim() }.filter { it.isNotEmpty() }
                SchedulePromptRefinementResult.Compatible(refinedPrompt = refined, warnings = warnings)
            }
        } else {
            val reasons = dto.unsupportedReasons.map { it.trim() }.filter { it.isNotEmpty() }
            if (reasons.isEmpty()) {
                logger.warn("status=DEGRADED schedule prompt refiner returned compatible=false with empty unsupported_reasons")
                SchedulePromptRefinementResult.Degraded("empty unsupported_reasons")
            } else {
                val suggestion = dto.suggestedPrompt?.trim()?.takeIf { it.isNotEmpty() }
                SchedulePromptRefinementResult.Incompatible(reasons = reasons, suggestedPrompt = suggestion)
            }
        }
    }

    @Serializable
    private data class RefinerResponseDto(
        val compatible: Boolean? = null,
        @SerialName("refined_prompt")
        val refinedPrompt: String? = null,
        val warnings: List<String> = emptyList(),
        @SerialName("unsupported_reasons")
        val unsupportedReasons: List<String> = emptyList(),
        @SerialName("suggested_prompt")
        val suggestedPrompt: String? = null,
    )

    companion object {
        private const val MAX_TOOL_DESCRIPTION_CHARS = 240

        private const val SYSTEM_INSTRUCTION =
            "You are the schedule prompt reviewer and refiner of a Personal Assistant. " +
                "You check whether a scheduled prompt's requested actions match the principal's " +
                "currently available unattended tools and safety guardrails, and refine compatible " +
                "prompts into clear, faithful Traditional Chinese instructions. " +
                "Never invent unsupported tools. Respond with strict JSON only."

        private val logger = LoggerFactory.getLogger(GeminiSchedulePromptRefiner::class.java)
    }
}
