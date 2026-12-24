package luna.assistant.schedule

import luna.gemini.DEFAULT_DECISION_MODEL
import luna.gemini.GeminiDecisionApiClient
import luna.gemini.GeminiDecisionApiResult
import luna.gemini.GeminiDecisionChoiceRequest
import luna.gemini.GeminiDecisionChoiceResult
import luna.gemini.GeminiDecisionInputBlock
import luna.gemini.GeminiDecisionQuestion
import luna.gemini.GeminiDecisionRequest
import org.slf4j.LoggerFactory

sealed interface PipelineNoulDecision {
    data class Success(
        val noul: Double,
    ) : PipelineNoulDecision

    data class Degraded(
        val reason: String,
    ) : PipelineNoulDecision
}

sealed interface PipelineChoiceDecision {
    data class Success(
        val choice: String,
        val confidence: Double,
        val probabilities: Map<String, Double> = emptyMap(),
    ) : PipelineChoiceDecision

    data class Degraded(
        val reason: String,
    ) : PipelineChoiceDecision
}

/**
 * Decision evaluation port for deterministic scheduled pipeline blocks.
 * Production uses [GeminiPipelineDecisionPort] backed by `:libs:gemini` [GeminiDecisionApiClient].
 */
interface PipelineDecisionPort {
    suspend fun evaluateNoul(
        inputText: String,
        instruction: String,
    ): PipelineNoulDecision

    suspend fun evaluateChoice(
        inputText: String,
        instruction: String,
        criteria: Map<String, String>,
    ): PipelineChoiceDecision
}

/**
 * Fail-closed [PipelineDecisionPort] backed by [GeminiDecisionApiClient] (`gemini-decision-2` default).
 */
class GeminiPipelineDecisionPort(
    private val apiClient: GeminiDecisionApiClient,
    private val apiKey: String,
    private val model: String = DEFAULT_DECISION_MODEL,
    private val baseUrl: String = GeminiDecisionApiClient.DEFAULT_BASE_URL,
    private val timeoutMs: Long = GeminiDecisionApiClient.DEFAULT_TIMEOUT_MS,
) : PipelineDecisionPort {
    override suspend fun evaluateNoul(
        inputText: String,
        instruction: String,
    ): PipelineNoulDecision {
        val request =
            GeminiDecisionRequest(
                model = model,
                input = listOf(GeminiDecisionInputBlock.text(inputText)),
                questions = mapOf(NOUL_QUESTION_KEY to GeminiDecisionQuestion.noul(instruction)),
            )
        return when (
            val result =
                apiClient.decide(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    request = request,
                    timeoutMs = timeoutMs,
                )
        ) {
            is GeminiDecisionApiResult.Failure -> {
                logger.warn(
                    "status=DEGRADED pipeline noul decision failed category={}: {}",
                    result.failureCategory,
                    result.reason,
                )
                PipelineNoulDecision.Degraded(result.reason)
            }

            is GeminiDecisionApiResult.Success -> {
                val noul = result.response.answers[NOUL_QUESTION_KEY]?.noul
                if (noul == null || !noul.isFinite()) {
                    val reason = "missing valid numeric 'noul' score for '$NOUL_QUESTION_KEY'"
                    logger.warn("status=DEGRADED pipeline noul decision invalid: {}", reason)
                    PipelineNoulDecision.Degraded(reason)
                } else {
                    PipelineNoulDecision.Success(noul)
                }
            }
        }
    }

    override suspend fun evaluateChoice(
        inputText: String,
        instruction: String,
        criteria: Map<String, String>,
    ): PipelineChoiceDecision {
        val request =
            GeminiDecisionChoiceRequest(
                input = listOf(GeminiDecisionInputBlock.text(inputText)),
                instructions = instruction,
                criteria = criteria,
                questionKey = GeminiDecisionApiClient.DEFAULT_CHOICE_QUESTION_KEY,
                model = model,
            )
        return when (
            val result =
                apiClient.evaluateChoice(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    request = request,
                    timeoutMs = timeoutMs,
                )
        ) {
            is GeminiDecisionChoiceResult.Failure -> {
                logger.warn(
                    "status=DEGRADED pipeline choice decision failed category={}: {}",
                    result.failureCategory,
                    result.reason,
                )
                PipelineChoiceDecision.Degraded(result.reason)
            }

            is GeminiDecisionChoiceResult.Success -> {
                PipelineChoiceDecision.Success(
                    choice = result.choice,
                    confidence = result.confidence,
                    probabilities = result.probabilities,
                )
            }
        }
    }

    companion object {
        internal const val NOUL_QUESTION_KEY = "match"
        private val logger = LoggerFactory.getLogger(GeminiPipelineDecisionPort::class.java)
    }
}
