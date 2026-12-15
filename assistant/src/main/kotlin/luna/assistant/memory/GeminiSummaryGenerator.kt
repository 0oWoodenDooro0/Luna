package luna.assistant.memory

import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult

/**
 * Default [SummaryGenerator] backed by the Gemini Interactions API. Exceptions propagate to
 * [RollingSummarizer], which fails open with a `WARN` `status=DEGRADED` log.
 */
class GeminiSummaryGenerator(
    private val client: GeminiInteractionClient,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String = DEFAULT_SUMMARY_MODEL,
) : SummaryGenerator {
    override suspend fun generateSummary(request: SummaryGenerationRequest): String? {
        val result =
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
        return (result as? InteractionExecutionResult.Success)
            ?.text
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun buildPrompt(request: SummaryGenerationRequest): String =
        buildString {
            append("Condense the conversation excerpt below into a single rolling summary.\n")
            append("Fold in the previous summary when present. Preserve durable facts: ")
            append("preferences, plans, names, dates, commitments, and open questions.\n")
            append("Omit small talk and anything already covered by the previous summary.\n")
            if (!request.previousSummary.isNullOrBlank()) {
                append("\nPrevious summary:\n")
                append(request.previousSummary.trim())
                append('\n')
            }
            append("\nConversation excerpt:\n")
            for (turn in request.turns) {
                append(turn.role.wireName)
                append(": ")
                append(turn.content.trim())
                append('\n')
            }
        }

    companion object {
        /** Aligns with `AssistantConfig.geminiModel`. */
        const val DEFAULT_SUMMARY_MODEL = "gemini-3.5-flash-lite"

        private const val SYSTEM_INSTRUCTION =
            "You are the memory compaction component of a Personal Assistant. " +
                "You write concise, factual rolling summaries of past conversations. " +
                "You never invent facts and never address the user directly."
    }
}
