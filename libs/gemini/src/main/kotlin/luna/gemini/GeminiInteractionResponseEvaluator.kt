package luna.gemini

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.Logger

/**
 * Mutable per-attempt trace state populated during HTTP submission, polling, and response evaluation.
 */
internal class ExecutionTraceState {
    var pollingAttempts: Int = 0
    var httpStatus: Int? = null
    var responseRaw: String? = null
    var finishReason: String? = null
    var usageMetadata: GeminiUsageMetadata? = null
    var urlContextResults: List<UrlContextResultEntry> = emptyList()
    var googleSearchQueries: List<String> = emptyList()
    var rawCitations: List<GroundingCitation> = emptyList()
    var filteredCitations: List<GroundingCitation> = emptyList()
}

/**
 * Evaluates completed `/v1beta/interactions` responses and classifies HTTP errors / safety blocks.
 */
internal object GeminiInteractionResponseEvaluator {
    private val jsonParser = GeminiHttpClientFactory.json

    fun evaluateCompletedResponse(
        response: GeminiInteractionResponse,
        traceContext: InteractionTraceContext,
        traceState: ExecutionTraceState,
        apiKey: String,
        logger: Logger,
    ): InteractionExecutionResult {
        val interactionId = response.id
        val parsedStatus = response.parsedStatus()
        traceState.usageMetadata = response.usage
        traceState.finishReason = response.resolvedFinishReason()

        if (response.isIncompleteStatus()) {
            logger.warn(
                "Gemini interaction {} returned status=incomplete (output may be truncated by max_output_tokens; outputTokens={})",
                interactionId ?: "unknown",
                response.usage?.candidatesTokenCount,
            )
        }

        val urlContextResults = response.extractUrlContextResults()
        val googleSearchQueries = response.extractGoogleSearchQueries()
        val rawCitations = response.extractRawCitations()
        val filteredCitations = response.extractFilteredGroundingCitations(excludedUrls = traceContext.inputUrls)

        traceState.urlContextResults = urlContextResults
        traceState.googleSearchQueries = googleSearchQueries
        traceState.rawCitations = rawCitations
        traceState.filteredCitations = filteredCitations

        for (entry in urlContextResults) {
            if (!entry.isSuccess) {
                logger.error(
                    "Gemini url_context_result non-success for interactionId={}: retrieved_url={}, status={}",
                    interactionId ?: "unknown",
                    GeminiSecretRedactor.redactString(entry.retrievedUrl, apiKey),
                    entry.status,
                )
            }
        }

        if (parsedStatus == InteractionStatus.FAILED || parsedStatus == InteractionStatus.CANCELLED || response.error != null) {
            val isSafety =
                GeminiFinishReasons.isSafetyBlock(response.finishReason) ||
                    GeminiFinishReasons.isSafetyBlock(response.error?.status)
            val errorMsg = response.error?.message ?: "Agentic video processing failed"
            logger.error(
                "Gemini interaction {} failed: {}",
                interactionId ?: "unknown",
                GeminiSecretRedactor.redactString(errorMsg, apiKey),
            )
            return if (isSafety) {
                InteractionExecutionResult.Error.SafetyBlock(
                    message = errorMsg,
                    finishReason = response.finishReason ?: response.error?.status,
                )
            } else {
                InteractionExecutionResult.Error.Generic(errorMsg)
            }
        }

        val functionCalls = response.extractFunctionCalls()
        if (parsedStatus == InteractionStatus.REQUIRES_ACTION || functionCalls.isNotEmpty()) {
            return buildFunctionCallResult(
                interactionId = interactionId,
                functionCalls = functionCalls,
                urlContextResults = urlContextResults,
                googleSearchQueries = googleSearchQueries,
                usageMetadata = response.usage,
                logger = logger,
            )
        }

        val rawOutput = response.extractOutputText()
        if (rawOutput.isBlank()) {
            if (GeminiFinishReasons.isSafetyBlock(response.finishReason)) {
                val msg = "Gemini interaction blocked due to finishReason: ${response.finishReason}"
                logger.error("Gemini interaction {} safety blocked: {}", interactionId ?: "unknown", msg)
                return InteractionExecutionResult.Error.SafetyBlock(
                    message = msg,
                    finishReason = response.finishReason,
                )
            }
            logger.error("Gemini interaction {} completed with empty output", interactionId ?: "unknown")
            return InteractionExecutionResult.Error.EmptyOutput(
                "Gemini interaction output is empty or sanitized to blank",
            )
        }

        val sanitized =
            if (traceContext.stripOutputEmojis) {
                EmojiSanitizer.stripEmojis(rawOutput, allowedCustomEmojiIds = traceContext.allowedCustomEmojiIds).trim()
            } else {
                rawOutput.trim()
            }
        if (sanitized.isBlank()) {
            logger.error("Gemini interaction {} completed with empty or emoji-only output", interactionId ?: "unknown")
            return InteractionExecutionResult.Error.EmptyOutput(
                "Gemini interaction output is empty or sanitized to blank",
            )
        }

        return InteractionExecutionResult.Success(
            interactionId = interactionId,
            text = sanitized,
            citations = filteredCitations,
            rawCitations = rawCitations,
            urlContextResults = urlContextResults,
            googleSearchQueries = googleSearchQueries,
            usageMetadata = response.usage,
        )
    }

    private fun buildFunctionCallResult(
        interactionId: String?,
        functionCalls: List<GeminiInteractionFunctionCall>,
        urlContextResults: List<UrlContextResultEntry>,
        googleSearchQueries: List<String>,
        usageMetadata: GeminiUsageMetadata?,
        logger: Logger,
    ): InteractionExecutionResult {
        if (functionCalls.isEmpty()) {
            logger.error("Gemini interaction {} returned requires_action with no function_call steps", interactionId ?: "unknown")
            return InteractionExecutionResult.Error.Generic(
                message = "Gemini interaction returned requires_action with no function_call steps",
                failureCategory = AiTraceFailureCategory.PARSE_ERROR,
            )
        }
        if (interactionId.isNullOrBlank()) {
            logger.error("Gemini interaction returned function_call with no interaction ID")
            return InteractionExecutionResult.Error.Generic(
                message = "Gemini interaction returned function_call with no interaction ID",
                failureCategory = AiTraceFailureCategory.PARSE_ERROR,
            )
        }
        return InteractionExecutionResult.FunctionCall(
            interactionId = interactionId,
            functionCalls = functionCalls,
            urlContextResults = urlContextResults,
            googleSearchQueries = googleSearchQueries,
            usageMetadata = usageMetadata,
        )
    }

    fun classifyHttpError(
        statusCode: Int,
        errorBody: String,
        traceState: ExecutionTraceState,
        apiKey: String,
        logger: Logger,
        pollingInteractionId: String? = null,
    ): InteractionExecutionResult.Error {
        val safetyReason = extractSafetyBlockReason(errorBody)
        if (safetyReason != null) {
            traceState.finishReason = safetyReason
            logger.warn(
                "Gemini interaction{} blocked by safety/policy filter (HTTP {}, reason={}): {}",
                pollingInteractionId?.let { " polling for $it" }.orEmpty(),
                statusCode,
                safetyReason,
                GeminiSecretRedactor.redactString(errorBody, apiKey),
            )
            return InteractionExecutionResult.Error.SafetyBlock(
                message = "Gemini API error ($statusCode): $errorBody",
                finishReason = safetyReason,
            )
        }
        if (pollingInteractionId != null) {
            logger.error("Gemini interaction polling failed for {} with HTTP {}", pollingInteractionId, statusCode)
            return InteractionExecutionResult.Error.ApiError(
                statusCode = statusCode,
                message = "Error polling interaction: $statusCode",
            )
        }
        logger.error(
            "Gemini interaction failed with HTTP {}: {}",
            statusCode,
            GeminiSecretRedactor.redactString(errorBody, apiKey),
        )
        return InteractionExecutionResult.Error.ApiError(
            statusCode = statusCode,
            message = "Gemini API error ($statusCode): $errorBody",
        )
    }

    private fun extractSafetyBlockReason(errorBody: String): String? {
        if (errorBody.isBlank()) return null
        val errorObj =
            runCatching {
                jsonParser.parseToJsonElement(errorBody).jsonObject["error"] as? JsonObject
            }.getOrNull() ?: return null
        val code = (errorObj["code"] as? JsonPrimitive)?.contentOrNull
        val status = (errorObj["status"] as? JsonPrimitive)?.contentOrNull
        return when {
            GeminiFinishReasons.isSafetyBlock(code) -> code!!.trim().uppercase()
            GeminiFinishReasons.isSafetyBlock(status) -> status!!.trim().uppercase()
            else -> null
        }
    }
}
