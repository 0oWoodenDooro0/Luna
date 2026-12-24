package luna.gemini

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Default model identifier for the Google Gemini Decisions API (`POST /v1beta/decisions`).
 */
const val DEFAULT_DECISION_MODEL: String = "gemini-decision-2"

/**
 * Request payload for Google Gemini Decisions API (`POST /v1beta/decisions`).
 */
@Serializable
data class GeminiDecisionRequest(
    val model: String,
    val input: List<GeminiDecisionInputBlock>,
    val questions: Map<String, GeminiDecisionQuestion>,
)

/**
 * Interactions-style input block for Gemini Decisions API (`text` or low-resolution `image`).
 */
@Serializable
data class GeminiDecisionInputBlock(
    val type: String,
    val text: String? = null,
    val uri: String? = null,
    @SerialName("mime_type")
    val mimeType: String? = null,
    val resolution: String? = null,
) {
    companion object {
        const val TYPE_TEXT = "text"
        const val TYPE_IMAGE = "image"
        const val RESOLUTION_LOW = "low"

        fun text(text: String): GeminiDecisionInputBlock =
            GeminiDecisionInputBlock(
                type = TYPE_TEXT,
                text = text,
            )

        fun image(
            uri: String,
            mimeType: String,
            resolution: String = RESOLUTION_LOW,
        ): GeminiDecisionInputBlock =
            GeminiDecisionInputBlock(
                type = TYPE_IMAGE,
                uri = uri,
                mimeType = mimeType,
                resolution = resolution,
            )
    }
}

/**
 * Question descriptor in the Gemini Decisions API schema.
 *
 * Supports binary `noul` evaluation and closed-set single-select `choice` evaluation
 * (requiring 2..255 [criteria] entries).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class GeminiDecisionQuestion(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    val type: String = TYPE_NOUL,
    val instructions: String,
    val criteria: Map<String, String>? = null,
) {
    companion object {
        const val TYPE_NOUL = "noul"
        const val TYPE_CHOICE = "choice"
        const val MIN_CHOICE_CRITERIA = 2
        const val MAX_CHOICE_CRITERIA = 255

        fun noul(instructions: String): GeminiDecisionQuestion =
            GeminiDecisionQuestion(
                type = TYPE_NOUL,
                instructions = instructions,
            )

        fun choice(
            instructions: String,
            criteria: Map<String, String>,
        ): GeminiDecisionQuestion {
            validateChoiceCriteria(criteria)
            return GeminiDecisionQuestion(
                type = TYPE_CHOICE,
                instructions = instructions,
                criteria = criteria.toSortedMap(),
            )
        }

        fun validateChoiceCriteria(criteria: Map<String, String>?) {
            require(criteria != null) {
                "Choice decision question requires non-null criteria with $MIN_CHOICE_CRITERIA..$MAX_CHOICE_CRITERIA entries"
            }
            require(criteria.size in MIN_CHOICE_CRITERIA..MAX_CHOICE_CRITERIA) {
                "Choice decision question criteria size must be in $MIN_CHOICE_CRITERIA..$MAX_CHOICE_CRITERIA, got ${criteria.size}"
            }
            require(criteria.keys.all { it.isNotBlank() }) {
                "Choice decision question criteria keys must not be blank"
            }
        }
    }
}

/**
 * Response payload from Google Gemini Decisions API (`POST /v1beta/decisions`).
 */
@Serializable
data class GeminiDecisionResponse(
    val model: String? = null,
    val answers: Map<String, GeminiDecisionAnswer> = emptyMap(),
    val error: GeminiApiErrorDetails? = null,
)

/**
 * Answer payload for an individual question in a Gemini Decisions API response.
 *
 * For `noul` questions, `noul` is the calibrated yes probability (`0.01..0.99`), while `confidence`
 * equals `max(noul, 1 - noul)` and must NOT be compared against a participation threshold.
 * For `choice` questions, `choice` holds the selected key from `criteria`, `confidence` holds the
 * calibrated confidence, and `probabilities` maps option keys to calibrated probabilities.
 */
@Serializable
data class GeminiDecisionAnswer(
    val type: String? = null,
    val noul: Double? = null,
    val choice: String? = null,
    val confidence: Double? = null,
    val probabilities: Map<String, Double> = emptyMap(),
)

/**
 * Request specification for single-select `choice` evaluation via [GeminiDecisionApiClient.evaluateChoice].
 */
data class GeminiDecisionChoiceRequest(
    val input: List<GeminiDecisionInputBlock>,
    val instructions: String,
    val criteria: Map<String, String>,
    val questionKey: String = GeminiDecisionApiClient.DEFAULT_CHOICE_QUESTION_KEY,
    val model: String = DEFAULT_DECISION_MODEL,
)

/**
 * Transport-level outcome from [GeminiDecisionApiClient.decide].
 */
sealed class GeminiDecisionApiResult {
    data class Success(
        val response: GeminiDecisionResponse,
        val httpStatus: Int,
        val rawBody: String,
    ) : GeminiDecisionApiResult()

    data class Failure(
        val reason: String,
        val failureCategory: AiTraceFailureCategory,
        val httpStatus: Int? = null,
        val rawBody: String? = null,
        val cause: Throwable? = null,
    ) : GeminiDecisionApiResult()
}

/**
 * Evaluated single-select `choice` outcome from [GeminiDecisionApiClient.evaluateChoice].
 */
sealed class GeminiDecisionChoiceResult {
    data class Success(
        val questionKey: String,
        val choice: String,
        val confidence: Double,
        val probabilities: Map<String, Double>,
        val rawAnswer: GeminiDecisionAnswer,
    ) : GeminiDecisionChoiceResult()

    data class Failure(
        val reason: String,
        val failureCategory: AiTraceFailureCategory,
        val httpStatus: Int? = null,
        val rawBody: String? = null,
        val cause: Throwable? = null,
    ) : GeminiDecisionChoiceResult()
}
