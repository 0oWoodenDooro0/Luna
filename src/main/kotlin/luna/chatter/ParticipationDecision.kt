package luna.chatter

import luna.gemini.GeminiDecisionAnswer

/**
 * Evaluated Participation Decision outcome for a dialogue state.
 *
 * @property shouldParticipate Whether Luna should participate in the conversation (`noul >= threshold`).
 * @property noul Calibrated `noul` yes probability (`0.01..0.99`), or null if evaluation failed.
 * @property confidence Confidence value reported by Gemini (`max(noul, 1 - noul)`), if present.
 * @property rawAnswer Complete raw answer object if received.
 */
data class ParticipationDecision(
    val shouldParticipate: Boolean,
    val noul: Double? = null,
    val confidence: Double? = null,
    val rawAnswer: GeminiDecisionAnswer? = null,
)
