package luna.assistant.memory

import kotlinx.serialization.Serializable
import luna.assistant.db.AssistantJson
import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import org.slf4j.LoggerFactory

/**
 * Default [MemoryExtractor] backed by the Gemini Interactions API. The model returns a JSON
 * array of `{category, content, importance?}` objects; unparseable responses degrade to an
 * empty fact list with a `WARN` `status=DEGRADED` log.
 */
class GeminiMemoryExtractor(
    private val client: GeminiInteractionClient,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String = GeminiSummaryGenerator.DEFAULT_SUMMARY_MODEL,
) : MemoryExtractor {
    override suspend fun extractFacts(turns: List<ConversationRecord>): List<ExtractedFact> {
        if (turns.isEmpty()) return emptyList()
        val result =
            client.interact(
                baseUrl = baseUrl,
                apiKey = apiKey,
                request =
                    GeminiInteractionRequest(
                        model = model,
                        systemInstruction = SYSTEM_INSTRUCTION,
                        input = listOf(GeminiInteractionInput.text(buildPrompt(turns))),
                    ),
            )
        val text = (result as? InteractionExecutionResult.Success)?.text ?: return emptyList()
        return parseFacts(text)
    }

    private fun buildPrompt(turns: List<ConversationRecord>): String =
        buildString {
            append("Extract durable facts about the user from the conversation excerpt below.\n")
            append("Durable facts are stable preferences, plans, names, dates, relationships, ")
            append("commitments, and standing instructions worth remembering long-term.\n")
            append("Respond with ONLY a JSON array; each element: ")
            append("{\"category\": string, \"content\": string, \"importance\": integer 1-10}.\n")
            append("Use an empty array when nothing durable is present.\n")
            append("\nConversation excerpt:\n")
            for (turn in turns) {
                append(turn.role.wireName)
                append(": ")
                append(turn.content.trim())
                append('\n')
            }
        }

    private fun parseFacts(text: String): List<ExtractedFact> {
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) {
            logger.warn("status=DEGRADED memory extractor response contained no JSON array")
            return emptyList()
        }
        val parsed =
            runCatching {
                AssistantJson.codec.decodeFromString<List<ExtractedFactDto>>(
                    text.substring(start, end + 1),
                )
            }.onFailure { error ->
                logger.warn(
                    "status=DEGRADED failed to parse memory extractor response: {}",
                    error.message,
                )
            }.getOrDefault(emptyList())
        return parsed.mapNotNull { dto ->
            val category = dto.category.trim()
            val content = dto.content.trim()
            if (category.isEmpty() || content.isEmpty()) {
                null
            } else {
                ExtractedFact(
                    category = category,
                    content = content,
                    importance = (dto.importance ?: 5).coerceIn(MIN_IMPORTANCE, MAX_IMPORTANCE),
                )
            }
        }
    }

    @Serializable
    private data class ExtractedFactDto(
        val category: String,
        val content: String,
        val importance: Int? = null,
    )

    companion object {
        private const val MIN_IMPORTANCE = 1
        private const val MAX_IMPORTANCE = 10

        private const val SYSTEM_INSTRUCTION =
            "You are the long-term memory extraction component of a Personal Assistant. " +
                "You extract only durable, user-relevant facts. You never invent facts. " +
                "You respond with strict JSON only."

        private val logger = LoggerFactory.getLogger(GeminiMemoryExtractor::class.java)
    }
}
