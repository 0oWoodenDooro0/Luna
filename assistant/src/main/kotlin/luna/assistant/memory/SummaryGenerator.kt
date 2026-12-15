package luna.assistant.memory

/**
 * Inputs for one `Rolling Context Summary` generation pass: the previous summary (if any) and
 * the older uncompressed turns being folded into it.
 */
data class SummaryGenerationRequest(
    val previousSummary: String?,
    val turns: List<ConversationRecord>,
)

/**
 * Clean seam between `RollingSummarizer` and the model that writes summaries. The default
 * implementation is [GeminiSummaryGenerator]; tests inject fakes.
 */
fun interface SummaryGenerator {
    /**
     * Produces the next rolling summary, or `null` when generation is unavailable. Implementations
     * should let exceptions propagate; [RollingSummarizer] fails open on any failure.
     */
    suspend fun generateSummary(request: SummaryGenerationRequest): String?
}

/**
 * Outcome of one `RollingSummarizer.summarize` pass.
 */
data class SummarizationResult(
    val performed: Boolean,
    val foldedTurnCount: Int = 0,
    val coveredUntilMessageId: Long = 0,
    val summaryText: String? = null,
    val summaryTokens: Int = 0,
    val degraded: Boolean = false,
)
