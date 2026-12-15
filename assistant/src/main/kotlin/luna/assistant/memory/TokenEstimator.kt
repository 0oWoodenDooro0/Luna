package luna.assistant.memory

import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Conservative local heuristic token estimator for `Token-Budgeted Context Assembly`.
 *
 * CJK characters are charged ~1.5 chars/token (`ceil(cjk * 0.7)`), ASCII/Latin characters
 * ~4 chars/token, and each image a flat [IMAGE_TOKEN_COST]. Real Gemini `usage` token counts
 * refine subsequent estimates through [TokenCalibration].
 */
object TokenEstimator {
    /** Flat token charge for a single attached image (LINE Content API images, receipts, etc.). */
    const val IMAGE_TOKEN_COST = 1_000

    /** Small fixed per-message overhead approximating role framing and message delimiters. */
    const val PER_MESSAGE_OVERHEAD_TOKENS = 4

    /** Tokens per CJK character (~1.5 chars/token), intentionally conservative. */
    private const val CJK_TOKENS_PER_CHAR = 0.7

    /** Chars per Latin/ASCII token (~4 chars/token). */
    private const val LATIN_CHARS_PER_TOKEN = 4.0

    /**
     * Estimates the token count of [text] alone using the CJK/Latin mixed-script heuristic.
     */
    fun estimateContent(text: String): Int {
        if (text.isEmpty()) return 0
        var cjkChars = 0
        var otherChars = 0
        var index = 0
        while (index < text.length) {
            val codePoint =
                if (Character.isHighSurrogate(text[index]) && index + 1 < text.length) {
                    val combined = Character.toCodePoint(text[index], text[index + 1])
                    index += 2
                    combined
                } else {
                    index += 1
                    text[index - 1].code
                }
            if (isCjkCodePoint(codePoint)) {
                cjkChars++
            } else {
                otherChars++
            }
        }
        val cjkTokens = ceil(cjkChars * CJK_TOKENS_PER_CHAR).toInt()
        val otherTokens = ceil(otherChars / LATIN_CHARS_PER_TOKEN).toInt()
        return cjkTokens + otherTokens
    }

    /**
     * Estimates the token cost of a single persisted conversation turn, including [imageCount]
     * flat image charges and the small per-message overhead.
     */
    fun estimateTurn(
        content: String,
        imageCount: Int = 0,
    ): Int {
        val safeImageCount = imageCount.coerceAtLeast(0)
        return estimateContent(content) + safeImageCount * IMAGE_TOKEN_COST + PER_MESSAGE_OVERHEAD_TOKENS
    }

    private fun isCjkCodePoint(codePoint: Int): Boolean =
        codePoint in 0x3000..0x303F || // CJK Symbols and Punctuation
            codePoint in 0x3040..0x309F || // Hiragana
            codePoint in 0x30A0..0x30FF || // Katakana
            codePoint in 0x3400..0x4DBF || // CJK Extension A
            codePoint in 0x4E00..0x9FFF || // CJK Unified Ideographs
            codePoint in 0xAC00..0xD7AF || // Hangul Syllables
            codePoint in 0xF900..0xFAFF // CJK Compatibility Ideographs
}

/**
 * Calibration helper that records real Gemini `usage` `promptTokenCount` observations and
 * applies their running mean actual/estimated ratio to future heuristic estimates.
 *
 * Retains at most [maxSamples] recent samples (bounded per Coding Standard Rule 1).
 */
class TokenCalibration(
    private val maxSamples: Int = DEFAULT_MAX_SAMPLES,
) {
    init {
        require(maxSamples >= 1) { "maxSamples must be >= 1, got $maxSamples" }
    }

    private val lock = Any()
    private val samples = ArrayDeque<Double>()

    /** Number of samples currently retained for calibration. */
    val sampleCount: Int
        get() = synchronized(lock) { samples.size }

    /**
     * Records one observed calibration pair: the heuristic [estimatedTokens] for a prompt and
     * the real [actualPromptTokens] reported by Gemini `usage` metadata.
     */
    fun record(
        estimatedTokens: Int,
        actualPromptTokens: Int,
    ) {
        require(estimatedTokens > 0) { "estimatedTokens must be > 0 to calibrate, got $estimatedTokens" }
        require(actualPromptTokens >= 0) { "actualPromptTokens must be >= 0, got $actualPromptTokens" }
        val ratio = actualPromptTokens.toDouble() / estimatedTokens
        synchronized(lock) {
            samples.addLast(ratio)
            while (samples.size > maxSamples) {
                samples.removeFirst()
            }
        }
    }

    /** Mean actual/estimated ratio across retained samples, or `null` when no samples exist. */
    fun meanRatio(): Double? =
        synchronized(lock) {
            if (samples.isEmpty()) null else samples.average()
        }

    /**
     * Applies the calibrated mean ratio to [estimatedTokens]; falls back to the raw estimate
     * when no calibration samples have been recorded yet.
     */
    fun calibratedEstimate(estimatedTokens: Int): Int {
        val ratio = meanRatio() ?: return estimatedTokens
        return (estimatedTokens * ratio).roundToInt().coerceAtLeast(0)
    }

    companion object {
        const val DEFAULT_MAX_SAMPLES = 64
    }
}
