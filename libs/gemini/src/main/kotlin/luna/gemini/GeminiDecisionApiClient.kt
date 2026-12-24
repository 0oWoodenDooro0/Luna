package luna.gemini

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.net.SocketTimeoutException

/**
 * Shared transport-level client for Google Gemini Decisions API (`POST /v1beta/decisions`).
 *
 * Supports both binary `noul` and single-select `choice` questions (2..255 criteria options).
 * Enforces strict fail-closed degradation on invalid requests, HTTP 429, HTTP 5xx, non-2xx
 * responses, timeouts, API errors, and malformed JSON without caching transient failures.
 */
class GeminiDecisionApiClient(
    httpClient: HttpClient? = null,
    private val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : AutoCloseable {
    private val ownsHttpClient: Boolean = httpClient == null
    private val httpClient: HttpClient =
        httpClient
            ?: GeminiHttpClientFactory.create(
                requestTimeoutMs = defaultTimeoutMs,
                connectTimeoutMs = defaultTimeoutMs,
                socketTimeoutMs = defaultTimeoutMs,
                installContentNegotiation = false,
            )
    private val logger = LoggerFactory.getLogger(GeminiDecisionApiClient::class.java)

    /**
     * Posts [request] to `POST {baseUrl}/v1beta/decisions` and returns a fail-closed [GeminiDecisionApiResult].
     */
    suspend fun decide(
        baseUrl: String = DEFAULT_BASE_URL,
        apiKey: String,
        request: GeminiDecisionRequest,
        timeoutMs: Long = defaultTimeoutMs,
    ): GeminiDecisionApiResult {
        val cleanApiKey = apiKey.trim()
        val validationFailure = validateRequest(baseUrl, cleanApiKey, request, timeoutMs)
        if (validationFailure != null) return validationFailure

        val endpoint = decisionEndpoint(baseUrl)
        val normalizedRequest = normalizeRequest(request)
        val requestJson = jsonParser.encodeToString(GeminiDecisionRequest.serializer(), normalizedRequest)

        return try {
            val response: HttpResponse =
                httpClient.post(endpoint) {
                    header(API_KEY_HEADER, cleanApiKey)
                    contentType(ContentType.Application.Json)
                    applyGeminiTimeout(
                        httpClient,
                        requestTimeoutMs = timeoutMs,
                        connectTimeoutMs = timeoutMs,
                        socketTimeoutMs = timeoutMs,
                    )
                    setBody(requestJson)
                }
            val httpStatus = response.status.value
            val rawBody = readBodyTextSafely(response, httpStatus, cleanApiKey)
            evaluateResponse(response, httpStatus, rawBody, cleanApiKey)
        } catch (e: HttpRequestTimeoutException) {
            val reason = sanitize("request timeout after ${timeoutMs}ms: ${e.message}", cleanApiKey)
            logger.warn("Gemini Decisions API request timed out after {}ms: {}", timeoutMs, sanitize(e.message, cleanApiKey))
            GeminiDecisionApiResult.Failure(reason, AiTraceFailureCategory.TIMEOUT, cause = e)
        } catch (e: SocketTimeoutException) {
            val reason = sanitize("socket timeout after ${timeoutMs}ms: ${e.message}", cleanApiKey)
            logger.warn("Gemini Decisions API socket timed out after {}ms: {}", timeoutMs, sanitize(e.message, cleanApiKey))
            GeminiDecisionApiResult.Failure(reason, AiTraceFailureCategory.TIMEOUT, cause = e)
        } catch (e: TimeoutCancellationException) {
            val reason = sanitize("coroutine timeout: ${e.message}", cleanApiKey)
            logger.warn("Gemini Decisions API coroutine timed out: {}", sanitize(e.message, cleanApiKey))
            GeminiDecisionApiResult.Failure(reason, AiTraceFailureCategory.TIMEOUT, cause = e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = sanitize("unexpected error: ${e.message}", cleanApiKey)
            logger.warn("Unexpected failure invoking Gemini Decisions API: {}", sanitize(e.message, cleanApiKey), e)
            GeminiDecisionApiResult.Failure(reason, AiTraceFailureCategory.UNEXPECTED_ERROR, cause = e)
        }
    }

    /**
     * Evaluates a single-select `choice` question with alphabetically sorted criteria keys.
     * Fails closed if the selected choice is missing, not in [GeminiDecisionChoiceRequest.criteria],
     * or lacks a finite numeric confidence score.
     */
    suspend fun evaluateChoice(
        baseUrl: String = DEFAULT_BASE_URL,
        apiKey: String,
        request: GeminiDecisionChoiceRequest,
        timeoutMs: Long = defaultTimeoutMs,
    ): GeminiDecisionChoiceResult {
        val questionKey = request.questionKey.trim()
        if (questionKey.isBlank()) {
            return GeminiDecisionChoiceResult.Failure("Decision question key is blank", AiTraceFailureCategory.CONTEXT_ERROR)
        }
        val criteriaError =
            runCatching { GeminiDecisionQuestion.validateChoiceCriteria(request.criteria) }
                .exceptionOrNull()
        if (criteriaError != null) {
            return GeminiDecisionChoiceResult.Failure(
                reason = criteriaError.message ?: "invalid choice criteria",
                failureCategory = AiTraceFailureCategory.CONTEXT_ERROR,
                cause = criteriaError,
            )
        }

        val sortedCriteria = request.criteria.toSortedMap()
        val decisionRequest =
            GeminiDecisionRequest(
                model = request.model,
                input = request.input,
                questions =
                    mapOf(
                        questionKey to
                            GeminiDecisionQuestion(
                                type = GeminiDecisionQuestion.TYPE_CHOICE,
                                instructions = request.instructions,
                                criteria = sortedCriteria,
                            ),
                    ),
            )

        return when (val result = decide(baseUrl = baseUrl, apiKey = apiKey, request = decisionRequest, timeoutMs = timeoutMs)) {
            is GeminiDecisionApiResult.Failure -> {
                GeminiDecisionChoiceResult.Failure(
                    reason = result.reason,
                    failureCategory = result.failureCategory,
                    httpStatus = result.httpStatus,
                    rawBody = result.rawBody,
                    cause = result.cause,
                )
            }

            is GeminiDecisionApiResult.Success -> {
                parseChoiceAnswer(questionKey, sortedCriteria.keys, result)
            }
        }
    }

    private fun parseChoiceAnswer(
        questionKey: String,
        allowedChoices: Set<String>,
        result: GeminiDecisionApiResult.Success,
    ): GeminiDecisionChoiceResult {
        val answer =
            result.response.answers[questionKey]
                ?: return GeminiDecisionChoiceResult.Failure(
                    reason = "missing '$questionKey' answer",
                    failureCategory = AiTraceFailureCategory.PARSE_ERROR,
                    httpStatus = result.httpStatus,
                    rawBody = result.rawBody,
                )
        val choice = answer.choice?.takeIf { it.isNotBlank() }
        if (choice == null || choice !in allowedChoices) {
            return GeminiDecisionChoiceResult.Failure(
                reason = "invalid or unknown choice '${answer.choice}' for '$questionKey'",
                failureCategory = AiTraceFailureCategory.PARSE_ERROR,
                httpStatus = result.httpStatus,
                rawBody = result.rawBody,
            )
        }
        val confidence = answer.confidence
        if (confidence == null || confidence.isNaN() || confidence.isInfinite()) {
            return GeminiDecisionChoiceResult.Failure(
                reason = "missing valid numeric 'confidence' score for '$questionKey'",
                failureCategory = AiTraceFailureCategory.PARSE_ERROR,
                httpStatus = result.httpStatus,
                rawBody = result.rawBody,
            )
        }
        return GeminiDecisionChoiceResult.Success(
            questionKey = questionKey,
            choice = choice,
            confidence = confidence,
            probabilities = answer.probabilities,
            rawAnswer = answer,
        )
    }

    private fun validateRequest(
        baseUrl: String,
        cleanApiKey: String,
        request: GeminiDecisionRequest,
        timeoutMs: Long,
    ): GeminiDecisionApiResult.Failure? {
        if (cleanApiKey.isBlank()) {
            return GeminiDecisionApiResult.Failure("GEMINI_API_KEY is not configured", AiTraceFailureCategory.NOT_CONFIGURED)
        }
        if (baseUrl.isBlank()) {
            return GeminiDecisionApiResult.Failure("Gemini base URL is blank", AiTraceFailureCategory.CONTEXT_ERROR)
        }
        if (timeoutMs <= 0L) {
            return GeminiDecisionApiResult.Failure("Decision timeout must be positive, got ${timeoutMs}ms", AiTraceFailureCategory.CONTEXT_ERROR)
        }
        if (request.model
                .trim()
                .removePrefix("models/")
                .isBlank()
        ) {
            return GeminiDecisionApiResult.Failure("Decision model is blank", AiTraceFailureCategory.CONTEXT_ERROR)
        }
        if (request.input.isEmpty()) {
            return GeminiDecisionApiResult.Failure("Decision input is empty", AiTraceFailureCategory.CONTEXT_ERROR)
        }
        if (request.questions.isEmpty()) {
            return GeminiDecisionApiResult.Failure("Decision questions map is empty", AiTraceFailureCategory.CONTEXT_ERROR)
        }
        for ((key, question) in request.questions) {
            if (key.isBlank()) {
                return GeminiDecisionApiResult.Failure("Decision question key is blank", AiTraceFailureCategory.CONTEXT_ERROR)
            }
            if (question.instructions.isBlank()) {
                return GeminiDecisionApiResult.Failure("Decision question '$key' instructions are blank", AiTraceFailureCategory.CONTEXT_ERROR)
            }
            when (question.type) {
                GeminiDecisionQuestion.TYPE_NOUL -> {
                    Unit
                }

                GeminiDecisionQuestion.TYPE_CHOICE -> {
                    val error = runCatching { GeminiDecisionQuestion.validateChoiceCriteria(question.criteria) }.exceptionOrNull()
                    if (error != null) {
                        return GeminiDecisionApiResult.Failure(
                            reason = error.message ?: "invalid choice criteria for '$key'",
                            failureCategory = AiTraceFailureCategory.CONTEXT_ERROR,
                            cause = error,
                        )
                    }
                }

                else -> {
                    return GeminiDecisionApiResult.Failure(
                        reason = "Unsupported decision question type '${question.type}' for '$key'",
                        failureCategory = AiTraceFailureCategory.CONTEXT_ERROR,
                    )
                }
            }
        }
        return null
    }

    private fun normalizeRequest(request: GeminiDecisionRequest): GeminiDecisionRequest {
        val cleanModel = request.model.trim().removePrefix("models/")
        val normalizedQuestions =
            request.questions.mapValues { (_, question) ->
                if (question.type == GeminiDecisionQuestion.TYPE_CHOICE && question.criteria != null) {
                    question.copy(criteria = question.criteria.toSortedMap())
                } else {
                    question
                }
            }
        return request.copy(model = cleanModel, questions = normalizedQuestions)
    }

    private suspend fun readBodyTextSafely(
        response: HttpResponse,
        httpStatus: Int,
        apiKey: String,
    ): String? =
        try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val causeType = e::class.simpleName ?: e::class.java.name
            val errDetail = sanitize(e.message, apiKey).ifBlank { "no message" }
            logger.warn(
                "Gemini Decisions API response body read failed status=DEGRADED httpStatus={} cause={} err={}",
                httpStatus,
                causeType,
                errDetail,
            )
            null
        }

    private fun evaluateResponse(
        response: HttpResponse,
        httpStatus: Int,
        rawBody: String?,
        apiKey: String,
    ): GeminiDecisionApiResult {
        val safeRawBody = sanitizeNullable(rawBody, apiKey)
        return when {
            response.status == HttpStatusCode.TooManyRequests -> {
                val retryAfter = response.headers[HttpHeaders.RetryAfter]
                logger.warn("Gemini Decisions API rate limit exceeded (HTTP 429). Retry-After: {}", retryAfter)
                GeminiDecisionApiResult.Failure(
                    reason = "HTTP 429 rate limit exceeded",
                    failureCategory = AiTraceFailureCategory.RATE_LIMIT,
                    httpStatus = httpStatus,
                    rawBody = safeRawBody,
                )
            }

            httpStatus >= 500 -> {
                logger.warn("Gemini Decisions API upstream server error (HTTP {}): {}", httpStatus, safeRawBody.orEmpty())
                GeminiDecisionApiResult.Failure(
                    reason = "HTTP $httpStatus upstream server error",
                    failureCategory = AiTraceFailureCategory.HTTP_ERROR,
                    httpStatus = httpStatus,
                    rawBody = safeRawBody,
                )
            }

            !response.status.isSuccess() -> {
                val errorBody = safeRawBody.orEmpty()
                logger.warn("Gemini Decisions API returned HTTP {}: {}", httpStatus, errorBody)
                GeminiDecisionApiResult.Failure(
                    reason = "HTTP $httpStatus: $errorBody",
                    failureCategory = AiTraceFailureCategory.HTTP_ERROR,
                    httpStatus = httpStatus,
                    rawBody = safeRawBody,
                )
            }

            else -> {
                val parsedResponse =
                    try {
                        val bodyText = rawBody?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("empty response body")
                        jsonParser.decodeFromString<GeminiDecisionResponse>(bodyText)
                    } catch (ex: Exception) {
                        val reason = sanitize("malformed JSON payload: ${ex.message}", apiKey)
                        logger.warn("Failed to parse Gemini Decisions API response payload: {}", sanitize(ex.message, apiKey))
                        return GeminiDecisionApiResult.Failure(
                            reason = reason,
                            failureCategory = AiTraceFailureCategory.PARSE_ERROR,
                            httpStatus = httpStatus,
                            rawBody = safeRawBody,
                            cause = ex,
                        )
                    }

                if (parsedResponse.error != null) {
                    val rawError = parsedResponse.error.message ?: parsedResponse.error.status ?: "unknown error"
                    val errorMsg = sanitize(rawError, apiKey)
                    logger.warn("Gemini Decisions API reported error: {}", errorMsg)
                    return GeminiDecisionApiResult.Failure(
                        reason = "API error response: $errorMsg",
                        failureCategory = AiTraceFailureCategory.HTTP_ERROR,
                        httpStatus = httpStatus,
                        rawBody = safeRawBody,
                    )
                }

                GeminiDecisionApiResult.Success(
                    response = parsedResponse,
                    httpStatus = httpStatus,
                    rawBody = rawBody.orEmpty(),
                )
            }
        }
    }

    private fun sanitize(
        text: String?,
        secret: String,
    ): String = GeminiSecretRedactor.redactString(text, secret).orEmpty()

    private fun sanitizeNullable(
        text: String?,
        secret: String,
    ): String? = GeminiSecretRedactor.redactString(text, secret)

    override fun close() {
        if (ownsHttpClient) {
            httpClient.close()
        }
    }

    companion object {
        const val API_KEY_HEADER = "x-goog-api-key"
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val DEFAULT_CHOICE_QUESTION_KEY = "choice"

        val jsonParser: Json = GeminiHttpClientFactory.json

        /**
         * Builds the canonical `POST /v1beta/decisions` endpoint URL from [baseUrl].
         */
        fun decisionEndpoint(baseUrl: String): String {
            val cleanBaseUrl = baseUrl.trim().trimEnd('/').removeSuffix("/v1beta")
            return "$cleanBaseUrl/v1beta/decisions"
        }
    }
}
