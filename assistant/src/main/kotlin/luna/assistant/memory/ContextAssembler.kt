package luna.assistant.memory

import kotlin.math.max

/**
 * Inputs for one `Token-Budgeted Context Assembly` pass. [recentTurns] must be chronological
 * (oldest first), as returned by `ConversationRepository.getRecentUncompressed`; [currentTurn]
 * is the live user turn being answered and is always preserved, truncated cleanly if oversized.
 */
data class ContextAssemblyInput(
    val systemInstruction: String = "",
    val memoryBlock: String = "",
    val summaryBlock: String = "",
    val recentTurns: List<ConversationRecord> = emptyList(),
    val currentTurn: ConversationRecord? = null,
)

/**
 * Result of `Token-Budgeted Context Assembly`: budget-fitted blocks and turns whose
 * [estimatedInputTokens] never exceeds the configured [ContextAssembler.totalInputBudget]
 * (except for the documented non-truncatable image-charge edge case on the current turn).
 */
data class AssembledContext(
    val systemInstruction: String,
    val memoryBlock: String,
    val summaryBlock: String,
    val recentTurns: List<ConversationRecord>,
    val estimatedInputTokens: Int,
    val workingWindowTokens: Int,
    val workingWindowBudget: Int,
    val uncompressedTurnCount: Int,
)

/**
 * Pure `Token-Budgeted Context Assembly` engine.
 *
 * Reserves fixed quotas for the system instruction, `Personal Memory` Top-K block, and
 * `Rolling Context Summary`, then fits the newest uncompressed turns into the remainder.
 * The current user turn always survives (cleanly truncated when oversized); historical turns
 * that no longer fit are skipped rather than truncated.
 */
class ContextAssembler(
    private val totalInputBudget: Int = DEFAULT_TOTAL_INPUT_BUDGET,
    private val tokenCalibration: TokenCalibration? = null,
) {
    init {
        require(totalInputBudget > 0) { "totalInputBudget must be positive, got $totalInputBudget" }
    }

    /**
     * Fits [input] into [totalInputBudget], returning the assembled blocks, working window,
     * and token accounting used by `RollingSummarizer` decisions.
     */
    fun assemble(input: ContextAssemblyInput): AssembledContext {
        val (systemQuota, memoryQuota, summaryQuota) = scaledQuotas()
        val systemOut = truncateToTokenBudget(input.systemInstruction.trim(), systemQuota)
        val memoryOut = truncateToTokenBudget(input.memoryBlock.trim(), memoryQuota)
        val summaryOut = truncateToTokenBudget(input.summaryBlock.trim(), summaryQuota)
        val reservedTokens =
            calibratedContentEstimate(systemOut) +
                calibratedContentEstimate(memoryOut) +
                calibratedContentEstimate(summaryOut)
        val workingBudget = max(0, totalInputBudget - reservedTokens)

        val window = buildWindow(input)
        val included = fitTurns(window, workingBudget)
        val workingTokens = included.sumOf { turnWindowCost(it) }

        return AssembledContext(
            systemInstruction = systemOut,
            memoryBlock = memoryOut,
            summaryBlock = summaryOut,
            recentTurns = included,
            estimatedInputTokens = reservedTokens + workingTokens,
            workingWindowTokens = workingTokens,
            workingWindowBudget = workingBudget,
            uncompressedTurnCount = window.size,
        )
    }

    private fun scaledQuotas(): Triple<Int, Int, Int> {
        val quotaSum = SYSTEM_QUOTA_TOKENS + MEMORY_QUOTA_TOKENS + SUMMARY_QUOTA_TOKENS
        if (quotaSum <= totalInputBudget) {
            return Triple(SYSTEM_QUOTA_TOKENS, MEMORY_QUOTA_TOKENS, SUMMARY_QUOTA_TOKENS)
        }
        val scale = totalInputBudget.toDouble() / quotaSum
        return Triple(
            (SYSTEM_QUOTA_TOKENS * scale).toInt(),
            (MEMORY_QUOTA_TOKENS * scale).toInt(),
            (SUMMARY_QUOTA_TOKENS * scale).toInt(),
        )
    }

    private fun buildWindow(input: ContextAssemblyInput): List<ConversationRecord> {
        val current = input.currentTurn ?: return input.recentTurns
        if (input.recentTurns.any { it.id == current.id }) return input.recentTurns
        return input.recentTurns + current
    }

    private fun fitTurns(
        window: List<ConversationRecord>,
        workingBudget: Int,
    ): List<ConversationRecord> {
        if (workingBudget <= 0 || window.isEmpty()) return emptyList()
        val included = ArrayList<ConversationRecord>(window.size)
        var remaining = workingBudget
        val currentIndex = window.lastIndex
        for (index in window.lastIndex downTo 0) {
            val turn = window[index]
            val fullEstimate = turnWindowCost(turn)
            when {
                fullEstimate <= remaining -> {
                    included.add(turn)
                    remaining -= fullEstimate
                }

                index == currentIndex -> {
                    val emptyTurn = turn.copy(content = "", calibratedTokens = null)
                    val emptyCost = turnWindowCost(emptyTurn)
                    if (emptyCost <= remaining) {
                        val truncatedContent = truncateTurnContentToBudget(turn, remaining)
                        val truncated = turn.copy(content = truncatedContent, calibratedTokens = null)
                        val truncatedCost = turnWindowCost(truncated)
                        if (truncatedCost <= remaining) {
                            included.add(truncated)
                            remaining -= truncatedCost
                        }
                    }
                }
                // Oversized historical turns are skipped to keep message integrity.
            }
        }
        return included.reversed()
    }

    /**
     * Heuristic content estimate for [text], refined by the running [TokenCalibration] ratio when
     * calibration samples exist; falls back to the raw heuristic estimate otherwise.
     */
    private fun calibratedContentEstimate(text: String): Int {
        val raw = TokenEstimator.estimateContent(text)
        return tokenCalibration?.calibratedEstimate(raw) ?: raw
    }

    /**
     * Working-window cost of a persisted turn: the calibrated Gemini token count recorded for it
     * when available, otherwise the heuristic estimate refined by [tokenCalibration].
     */
    private fun turnWindowCost(turn: ConversationRecord): Int {
        turn.calibratedTokens?.let { return it }
        val raw = TokenEstimator.estimateTurn(turn.content, imageCount = if (turn.hasImage) 1 else 0)
        return tokenCalibration?.calibratedEstimate(raw) ?: raw
    }

    private fun truncateTurnContentToBudget(
        turn: ConversationRecord,
        remainingBudget: Int,
    ): String {
        val text = turn.content
        if (text.isEmpty() || remainingBudget <= 0) return ""
        val probe = turn.copy(calibratedTokens = null)
        if (turnWindowCost(probe) <= remainingBudget) return text
        if (turnWindowCost(probe.copy(content = ELLIPSIS)) > remainingBudget) return ""
        var low = 0
        var high = text.length
        while (low < high) {
            val mid = (low + high + 1) / 2
            val candidate = text.substring(0, mid) + ELLIPSIS
            if (turnWindowCost(probe.copy(content = candidate)) <= remainingBudget) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        var cut = low
        val lastSpace = text.lastIndexOf(' ', cut)
        if (lastSpace > 0 && lastSpace >= cut - (cut / 4).coerceAtLeast(1)) {
            cut = lastSpace
        }
        return text.substring(0, cut).trimEnd() + ELLIPSIS
    }

    /**
     * Cuts [text] to at most [tokenBudget] calibrated tokens on a word boundary when possible,
     * appending an ellipsis marker. Estimates are monotone in prefix length, so binary search
     * finds the largest fitting prefix exactly.
     */
    private fun truncateToTokenBudget(
        text: String,
        tokenBudget: Int,
    ): String {
        if (text.isEmpty() || tokenBudget <= 0) return ""
        if (calibratedContentEstimate(text) <= tokenBudget) return text
        if (calibratedContentEstimate(ELLIPSIS) > tokenBudget) return ""
        var low = 0
        var high = text.length
        while (low < high) {
            val mid = (low + high + 1) / 2
            val candidate = text.substring(0, mid) + ELLIPSIS
            if (calibratedContentEstimate(candidate) <= tokenBudget) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        var cut = low
        val lastSpace = text.lastIndexOf(' ', cut)
        if (lastSpace > 0 && lastSpace >= cut - (cut / 4).coerceAtLeast(1)) {
            cut = lastSpace
        }
        return text.substring(0, cut).trimEnd() + ELLIPSIS
    }

    companion object {
        /** Aligns with `AssistantConfig.DEFAULT_CONTEXT_TOKEN_BUDGET`. */
        const val DEFAULT_TOTAL_INPUT_BUDGET = 24_000

        /** Quota reserved for the system instruction. */
        const val SYSTEM_QUOTA_TOKENS = 1_000

        /** Quota reserved for the `Personal Memory` Top-K block. */
        const val MEMORY_QUOTA_TOKENS = 2_000

        /** Quota reserved for the `Rolling Context Summary`. */
        const val SUMMARY_QUOTA_TOKENS = 2_000

        private const val ELLIPSIS = "…"
    }
}
