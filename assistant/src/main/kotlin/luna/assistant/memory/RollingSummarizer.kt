package luna.assistant.memory

import org.slf4j.LoggerFactory

/**
 * Drives `Rolling Context Summary` maintenance for one [Assistant Principal]: decides when the
 * uncompressed backlog must be folded ([shouldSummarize]) and performs the fold ([summarize]),
 * delegating prose generation to a [SummaryGenerator] and failing open (with a `WARN`
 * `status=DEGRADED` log) whenever generation is unavailable.
 */
class RollingSummarizer(
    private val conversationRepository: ConversationRepository,
    private val summaryGenerator: SummaryGenerator,
) {
    /**
     * Returns `true` when the working window should be summarized: forced, working tokens above
     * [WORKING_WINDOW_TRIGGER_RATIO] of [workingWindowBudget], more than [MAX_UNCOMPRESSED_TURNS]
     * uncompressed turns, or idle beyond [IDLE_SUMMARIZATION_MS] with uncompressed turns pending.
     */
    fun shouldSummarize(
        workingWindowTokens: Int,
        workingWindowBudget: Int,
        uncompressedTurnCount: Int,
        lastMessageAtMs: Long?,
        nowMs: Long,
        force: Boolean = false,
    ): Boolean {
        if (force) return true
        if (workingWindowBudget > 0 && workingWindowTokens > WORKING_WINDOW_TRIGGER_RATIO * workingWindowBudget) {
            return true
        }
        if (uncompressedTurnCount > MAX_UNCOMPRESSED_TURNS) return true
        val lastMessageAt = lastMessageAtMs ?: return false
        return uncompressedTurnCount > 0 && (nowMs - lastMessageAt) > IDLE_SUMMARIZATION_MS
    }

    /**
     * Folds the oldest uncompressed turns (keeping the newest [KEEP_RECENT_TURNS] intact) into a
     * new `Rolling Context Summary`, persists it, and marks the folded messages summarized.
     * Never throws: generator failures degrade to a no-op result with `performed = false`.
     */
    suspend fun summarize(
        assistantUserId: String,
        keepRecentTurns: Int = KEEP_RECENT_TURNS,
    ): SummarizationResult {
        val normalizedUserId = assistantUserId.trim()
        require(normalizedUserId.isNotEmpty()) { "assistantUserId must not be blank" }
        val safeKeep = keepRecentTurns.coerceAtLeast(0)

        val uncompressed = conversationRepository.getRecentUncompressed(normalizedUserId, limit = MAX_BACKLOG_SCAN)
        if (uncompressed.size <= safeKeep) {
            return SummarizationResult(performed = false)
        }

        val turnsToFold = uncompressed.take(uncompressed.size - safeKeep)
        val cursor = turnsToFold.last().id
        val previousSummary = conversationRepository.getLatestSummary(normalizedUserId)?.summaryText

        val generated =
            runCatching {
                summaryGenerator.generateSummary(
                    SummaryGenerationRequest(previousSummary = previousSummary, turns = turnsToFold),
                )
            }.onFailure { error ->
                logger.warn(
                    "status=DEGRADED rolling summary generation failed for assistantUserId={}; backlog stays uncompressed: {}",
                    normalizedUserId,
                    error.message,
                )
            }.getOrNull()

        val normalizedText = generated?.trim()
        if (normalizedText.isNullOrEmpty()) {
            return SummarizationResult(performed = false, degraded = true)
        }

        val summaryTokens = TokenEstimator.estimateContent(normalizedText)
        conversationRepository.saveSummary(normalizedUserId, normalizedText, summaryTokens, cursor)
        val marked = conversationRepository.markMessagesSummarized(normalizedUserId, cursor)

        return SummarizationResult(
            performed = true,
            foldedTurnCount = marked,
            coveredUntilMessageId = cursor,
            summaryText = normalizedText,
            summaryTokens = summaryTokens,
        )
    }

    companion object {
        /** Summarize once working tokens exceed 70% of the working window budget. */
        const val WORKING_WINDOW_TRIGGER_RATIO = 0.70

        /** Summarize once more than 20 turns await compression. */
        const val MAX_UNCOMPRESSED_TURNS = 20

        /** Summarize after 2 hours of conversation idle with turns pending. */
        const val IDLE_SUMMARIZATION_MS = 2 * 60 * 60 * 1000L

        /** Most recent turns kept verbatim (never folded) for conversational continuity. */
        const val KEEP_RECENT_TURNS = 5

        /** Upper bound of backlog turns scanned per summarization pass. */
        const val MAX_BACKLOG_SCAN = 200

        private val logger = LoggerFactory.getLogger(RollingSummarizer::class.java)
    }
}
