package luna.assistant.memory

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TokenEstimatorTest {
    @Test
    fun `estimateContent counts latin text at roughly four chars per token`() {
        assertEquals(3, TokenEstimator.estimateContent("hello world"), "11 latin chars should ceil to 3 tokens at 4 chars/token")
        assertEquals(1, TokenEstimator.estimateContent("hi"), "2 latin chars should estimate to 1 token")
        assertEquals(0, TokenEstimator.estimateContent(""), "Empty text should estimate to 0 tokens")
    }

    @Test
    fun `estimateContent counts CJK text at roughly 1_5 chars per token`() {
        // 5 CJK chars * 0.7 = 3.5 -> ceil 4
        assertEquals(4, TokenEstimator.estimateContent("こんにちは"), "5 hiragana chars should estimate to 4 tokens")
        // 4 CJK chars * 0.7 = 2.8 -> ceil 3
        assertEquals(3, TokenEstimator.estimateContent("你好世界"), "4 han chars should estimate to 3 tokens")
    }

    @Test
    fun `estimateContent mixes CJK and latin segments conservatively`() {
        // "hello" (5 latin -> ceil(5/4)=2) + "你好" (2 CJK -> ceil(1.4)=2) = 4
        assertEquals(4, TokenEstimator.estimateContent("hello你好"), "Mixed latin+CJK should sum both segment estimates")
    }

    @Test
    fun `estimateTurn adds image cost and per-message overhead`() {
        val base = TokenEstimator.estimateContent("show me my receipt")
        assertEquals(
            base + TokenEstimator.IMAGE_TOKEN_COST + TokenEstimator.PER_MESSAGE_OVERHEAD_TOKENS,
            TokenEstimator.estimateTurn("show me my receipt", imageCount = 1),
            "A single image turn should add IMAGE_TOKEN_COST plus per-message overhead",
        )
        assertEquals(
            base + 2 * TokenEstimator.IMAGE_TOKEN_COST + TokenEstimator.PER_MESSAGE_OVERHEAD_TOKENS,
            TokenEstimator.estimateTurn("show me my receipt", imageCount = 2),
            "Two images should add twice IMAGE_TOKEN_COST",
        )
        assertEquals(
            base + TokenEstimator.PER_MESSAGE_OVERHEAD_TOKENS,
            TokenEstimator.estimateTurn("show me my receipt"),
            "Text-only turns should add only the small per-message overhead",
        )
    }

    @Test
    fun `estimateTurn is never lower than the raw content estimate`() {
        val content = "請幫我看這張收據並記錄金額"
        val estimate = TokenEstimator.estimateTurn(content, imageCount = 1)
        assertTrue(
            estimate >= TokenEstimator.estimateContent(content),
            "Turn estimate ($estimate) must be >= raw content estimate for CJK content",
        )
    }

    @Test
    fun `calibration records real prompt token counts and scales future estimates`() {
        val calibration = TokenCalibration()
        assertNull(calibration.meanRatio(), "Fresh calibration must have no mean ratio")
        assertEquals(123, calibration.calibratedEstimate(123), "Without samples, calibrated estimate must equal raw estimate")

        calibration.record(estimatedTokens = 100, actualPromptTokens = 150)
        assertEquals(1.5, calibration.meanRatio() ?: -1.0, 1e-9, "Single 100 estimated -> 150 actual sample should yield a 1.5 ratio")
        assertEquals(300, calibration.calibratedEstimate(200), "Calibrated estimate should apply the 1.5 mean ratio")

        calibration.record(estimatedTokens = 100, actualPromptTokens = 50)
        assertEquals(1.0, calibration.meanRatio() ?: -1.0, 1e-9, "Mean of 1.5 and 0.5 should be 1.0")
        assertEquals(200, calibration.calibratedEstimate(200), "With mean ratio 1.0, calibrated estimate equals raw estimate")
    }

    @Test
    fun `calibration keeps only the most recent bounded samples`() {
        val calibration = TokenCalibration(maxSamples = 4)
        repeat(10) { calibration.record(estimatedTokens = 100, actualPromptTokens = 100) }
        assertEquals(4, calibration.sampleCount, "Calibration should retain at most maxSamples samples")

        // Evicted early samples must not influence the mean: all remaining samples are 2.0.
        repeat(4) { calibration.record(estimatedTokens = 100, actualPromptTokens = 200) }
        assertEquals(2.0, calibration.meanRatio() ?: -1.0, 1e-9, "Mean ratio should reflect only retained recent samples")
    }

    @Test
    fun `calibration rejects non-positive estimated token counts`() {
        val calibration = TokenCalibration()
        assertThrows<IllegalArgumentException> {
            calibration.record(estimatedTokens = 0, actualPromptTokens = 10)
        }
        assertThrows<IllegalArgumentException> {
            calibration.record(estimatedTokens = -5, actualPromptTokens = 10)
        }
    }
}
