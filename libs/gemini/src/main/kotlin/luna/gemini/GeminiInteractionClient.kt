package luna.gemini

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import java.net.SocketTimeoutException

/**
 * Unified client for Google Gemini `/v1beta/interactions` API (`steps` schema), supporting
 * synchronous execution (`background = false`), background polling (`background = true`),
 * multimodal inputs (`video`, `image`, `text`), built-in tools (`url_context`, `google_search`,
 * `function`), and stateful `previous_interaction_id` + `function_result` continuations.
 */
class GeminiInteractionClient(
    private val httpClient: HttpClient,
    private val pollingDelayMs: Long = DEFAULT_POLLING_DELAY_MS,
    private val maxPollingAttempts: Int = DEFAULT_MAX_POLLING_ATTEMPTS,
    private val traceSink: GeminiTraceSink = NoOpGeminiTraceSink,
    private val requestTimeoutMs: Long? = null,
    private val connectTimeoutMs: Long? = null,
    private val socketTimeoutMs: Long? = null,
) {
    private val logger = LoggerFactory.getLogger(GeminiInteractionClient::class.java)
    private val toolLoop = GeminiInteractionToolLoop(this)

    suspend fun interact(
        baseUrl: String,
        apiKey: String,
        request: GeminiInteractionRequest,
        traceContext: InteractionTraceContext = InteractionTraceContext(),
    ): InteractionExecutionResult {
        val validationError =
            when {
                request.previousInteractionId != null && request.previousInteractionId.isBlank() -> {
                    "previous_interaction_id cannot be blank"
                }

                request.input.isEmpty() -> {
                    if (request.previousInteractionId != null) {
                        "functionResults cannot be empty"
                    } else {
                        "Interaction input cannot be blank"
                    }
                }

                else -> {
                    null
                }
            }
        return interactInternal(
            baseUrl = baseUrl,
            apiKey = apiKey,
            request = request,
            traceContext = traceContext,
            validationError = validationError,
        )
    }

    suspend fun continueInteraction(
        baseUrl: String,
        apiKey: String,
        options: InteractionContinuationOptions,
        traceContext: InteractionTraceContext =
            InteractionTraceContext(stage = DEFAULT_CONTINUATION_STAGE),
    ): InteractionExecutionResult {
        val validationError =
            when {
                options.previousInteractionId.isBlank() -> "previous_interaction_id cannot be blank"
                options.functionResults.isEmpty() -> "functionResults cannot be empty"
                else -> null
            }
        val request =
            GeminiInteractionRequest(
                model = options.model,
                systemInstruction = options.systemInstruction,
                input = options.functionResults,
                tools = options.tools.takeIf { it.isNotEmpty() },
                generationConfig = options.maxOutputTokens?.let { GeminiInteractionGenerationConfig(maxOutputTokens = it) },
                background = options.background,
                previousInteractionId = options.previousInteractionId,
            )
        val effectiveTraceContext =
            if (traceContext.stage == null) {
                traceContext.copy(stage = DEFAULT_CONTINUATION_STAGE)
            } else {
                traceContext
            }
        return interactInternal(
            baseUrl = baseUrl,
            apiKey = apiKey,
            request = request,
            traceContext = effectiveTraceContext,
            validationError = validationError,
        )
    }

    /**
     * Executes an interaction and drives the bounded multi-turn tool-continuation loop until the
     * model produces a final [InteractionExecutionResult.Success], returns an [InteractionExecutionResult.Error],
     * or hits a protocol/turn guardrail.
     */
    suspend fun interactWithTools(
        baseUrl: String,
        apiKey: String,
        request: GeminiInteractionRequest,
        traceContext: InteractionTraceContext = InteractionTraceContext(),
        maxTurns: Int = DEFAULT_MAX_TOOL_TURNS,
        continuationStage: String = DEFAULT_CONTINUATION_STAGE,
        toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
    ): InteractionExecutionResult =
        interactWithTools(
            baseUrl = baseUrl,
            apiKey = apiKey,
            request = request,
            traceContext = traceContext,
            options = ToolLoopOptions(maxTurns = maxTurns, continuationStage = continuationStage),
            toolExecutor = toolExecutor,
        )

    /**
     * Executes an interaction with explicit [ToolLoopOptions] (supporting optional graceful
     * step-limit wrap-up).
     */
    suspend fun interactWithTools(
        baseUrl: String,
        apiKey: String,
        request: GeminiInteractionRequest,
        traceContext: InteractionTraceContext = InteractionTraceContext(),
        options: ToolLoopOptions,
        toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
    ): InteractionExecutionResult =
        traceSink.withSession(
            metadata = traceContext.metadata,
            secret = apiKey,
        ) { _, _ ->
            toolLoop.execute(
                baseUrl = baseUrl,
                apiKey = apiKey,
                request = request,
                traceContext = traceContext,
                options = options,
                toolExecutor = toolExecutor,
            )
        }

    private suspend fun interactInternal(
        baseUrl: String,
        apiKey: String,
        request: GeminiInteractionRequest,
        traceContext: InteractionTraceContext,
        validationError: String?,
    ): InteractionExecutionResult =
        traceSink.withSession(
            metadata = traceContext.metadata,
            secret = apiKey,
        ) { session, _ ->
            executeInteraction(
                baseUrl = baseUrl,
                apiKey = apiKey,
                request = request,
                traceContext = traceContext,
                validationError = validationError,
                session = session,
            )
        }

    private suspend fun executeInteraction(
        baseUrl: String,
        apiKey: String,
        request: GeminiInteractionRequest,
        traceContext: InteractionTraceContext,
        validationError: String?,
        session: GeminiTraceSession?,
    ): InteractionExecutionResult {
        val startNano = System.nanoTime()
        val cleanBaseUrl = baseUrl.trim().trimEnd('/').removeSuffix("/v1beta")
        val cleanModel = request.model.trim().removePrefix("models/")
        val rawEndpoint =
            if (apiKey.isBlank()) {
                "$cleanBaseUrl/v1beta/interactions"
            } else {
                "$cleanBaseUrl/v1beta/interactions?key=$apiKey"
            }
        val sanitizedEndpoint = GeminiSecretRedactor.sanitizeEndpoint(rawEndpoint)
        val requestPayload =
            request.copy(
                model = cleanModel,
                systemInstruction = request.systemInstruction?.takeIf { it.isNotBlank() },
                tools = request.tools?.takeIf { it.isNotEmpty() },
                previousInteractionId = request.previousInteractionId?.takeIf { it.isNotBlank() },
            )
        val effectiveTools = requestPayload.tools.orEmpty()
        val enabledToolNames =
            effectiveTools.map { tool ->
                tool.name?.takeIf { it.isNotBlank() && tool.type == GeminiInteractionTool.TYPE_FUNCTION } ?: tool.type
            }
        val imageCount =
            traceContext.imageCount
                ?: requestPayload.input.count { it.type == GeminiInteractionInput.TYPE_IMAGE }
        val hasImages = traceContext.hasImages ?: (imageCount > 0)
        val hasVideo =
            traceContext.hasVideo
                ?: requestPayload.input.any { it.type == GeminiInteractionInput.TYPE_VIDEO }
        val transcriptLength =
            traceContext.transcriptLength
                ?: requestPayload.input
                    .filter { it.type == GeminiInteractionInput.TYPE_TEXT }
                    .sumOf { it.text?.length ?: 0 }
        val resolvedStage =
            traceContext.stage
                ?: when {
                    requestPayload.previousInteractionId != null -> DEFAULT_CONTINUATION_STAGE
                    requestPayload.background -> DEFAULT_AGENTIC_STAGE
                    else -> DEFAULT_GENERATE_STAGE
                }

        val attemptRequest =
            if (session?.isEnabled == true) {
                GeminiAttemptRequest(
                    payload =
                        runCatching {
                            jsonParser.encodeToJsonElement(GeminiInteractionRequest.serializer(), requestPayload)
                        }.getOrNull(),
                    hasImages = hasImages,
                    imageCount = imageCount,
                    hasVideo = hasVideo,
                    videoDurationSeconds = traceContext.videoDurationSeconds,
                    transcriptLength = transcriptLength,
                    webUrlCount = traceContext.webUrlCount,
                    enabledTools = enabledToolNames,
                )
            } else {
                null
            }

        val traceState = ExecutionTraceState()
        val result =
            executeHttpAttempt(
                rawEndpoint = rawEndpoint,
                cleanBaseUrl = cleanBaseUrl,
                apiKey = apiKey,
                requestPayload = requestPayload,
                traceContext = traceContext,
                validationError = validationError,
                traceState = traceState,
            )

        if (session != null && session.isEnabled) {
            val latencyMs = ((System.nanoTime() - startNano) / 1_000_000L).coerceAtLeast(0L)
            val parsedOutcome =
                when (result) {
                    is InteractionExecutionResult.Success -> GeminiAttemptOutcome.SUCCESS
                    is InteractionExecutionResult.FunctionCall -> GeminiAttemptOutcome.TOOL_CALL
                    is InteractionExecutionResult.Error -> GeminiAttemptOutcome.ERROR
                }
            val rawError = (result as? InteractionExecutionResult.Error)?.message
            session.recordAttempt(
                GeminiTraceAttempt(
                    stage = resolvedStage,
                    variant = traceContext.variant,
                    model = cleanModel,
                    endpoint = sanitizedEndpoint,
                    latencyMs = latencyMs,
                    httpStatus = traceState.httpStatus,
                    request = attemptRequest,
                    responseRaw = traceState.responseRaw,
                    finishReason = traceState.finishReason,
                    usageMetadata = traceState.usageMetadata,
                    pollingAttempts = if (requestPayload.background) traceState.pollingAttempts else null,
                    parsedOutcome = parsedOutcome,
                    errorMessage = GeminiSecretRedactor.redactString(rawError, apiKey),
                    urlContextResults = traceState.urlContextResults,
                    googleSearchQueries = traceState.googleSearchQueries,
                    rawCitations = traceState.rawCitations,
                    filteredCitations = traceState.filteredCitations,
                ),
            )
        }

        return result
    }

    private suspend fun executeHttpAttempt(
        rawEndpoint: String,
        cleanBaseUrl: String,
        apiKey: String,
        requestPayload: GeminiInteractionRequest,
        traceContext: InteractionTraceContext,
        validationError: String?,
        traceState: ExecutionTraceState,
    ): InteractionExecutionResult {
        if (apiKey.isBlank()) {
            logger.warn("Gemini interaction aborted: API key is blank")
            return InteractionExecutionResult.Error.Generic(
                message = "Gemini API key is not configured",
                failureCategory = AiTraceFailureCategory.NOT_CONFIGURED,
            )
        }
        if (validationError != null) {
            logger.warn("Gemini interaction aborted: {}", validationError)
            return InteractionExecutionResult.Error.Generic(
                message = validationError,
                failureCategory = AiTraceFailureCategory.CONTEXT_ERROR,
            )
        }
        return try {
            val response: HttpResponse =
                httpClient.post(rawEndpoint) {
                    contentType(ContentType.Application.Json)
                    applyGeminiTimeout(httpClient, requestTimeoutMs, connectTimeoutMs, socketTimeoutMs)
                    setBody(requestPayload)
                }
            traceState.httpStatus = response.status.value
            val rawBody = readBodyTextSafely(response)
            traceState.responseRaw = rawBody

            if (response.status == HttpStatusCode.TooManyRequests) {
                val retryAfter = response.headers["Retry-After"]?.toLongOrNull()
                logger.error("Gemini interaction rate limited (HTTP 429, retryAfter={})", retryAfter)
                InteractionExecutionResult.Error.RateLimitExceeded(
                    message = "Gemini API rate limit exceeded (HTTP 429)",
                    retryAfterSeconds = retryAfter,
                )
            } else if (!response.status.isSuccess()) {
                GeminiInteractionResponseEvaluator.classifyHttpError(
                    statusCode = response.status.value,
                    errorBody = rawBody.orEmpty(),
                    traceState = traceState,
                    apiKey = apiKey,
                    logger = logger,
                )
            } else {
                val interaction =
                    jsonParser.decodeFromString<GeminiInteractionResponse>(
                        rawBody?.takeIf { it.isNotBlank() }
                            ?: throw SerializationException("Empty interaction response body"),
                    )
                handleSubmissionResponse(
                    interaction = interaction,
                    cleanBaseUrl = cleanBaseUrl,
                    apiKey = apiKey,
                    background = requestPayload.background,
                    traceContext = traceContext,
                    traceState = traceState,
                )
            }
        } catch (e: HttpRequestTimeoutException) {
            logger.error("Gemini interaction request timed out: {}", GeminiSecretRedactor.redactString(e.message, apiKey))
            InteractionExecutionResult.Error.Timeout(
                message = "Gemini API request timed out: ${e.message}",
                cause = e,
            )
        } catch (e: SocketTimeoutException) {
            logger.error("Gemini interaction socket timed out: {}", GeminiSecretRedactor.redactString(e.message, apiKey))
            InteractionExecutionResult.Error.Timeout(
                message = "Gemini API socket timed out: ${e.message}",
                cause = e,
            )
        } catch (e: TimeoutCancellationException) {
            logger.error("Gemini interaction coroutine timed out: {}", GeminiSecretRedactor.redactString(e.message, apiKey))
            InteractionExecutionResult.Error.Timeout(
                message = "Gemini API coroutine timed out: ${e.message}",
                cause = e,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SerializationException) {
            logger.error("Failed to parse Gemini interaction response: {}", GeminiSecretRedactor.redactString(e.message, apiKey))
            InteractionExecutionResult.Error.Generic(
                message = "Failed to parse Gemini interaction response: ${e.message}",
                cause = e,
                failureCategory = AiTraceFailureCategory.PARSE_ERROR,
            )
        } catch (e: Exception) {
            logger.error("Unexpected error invoking Gemini interaction: {}", GeminiSecretRedactor.redactString(e.message, apiKey), e)
            InteractionExecutionResult.Error.Generic(
                message = "Unexpected error invoking Gemini API: ${e.message}",
                cause = e,
            )
        }
    }

    private suspend fun handleSubmissionResponse(
        interaction: GeminiInteractionResponse,
        cleanBaseUrl: String,
        apiKey: String,
        background: Boolean,
        traceContext: InteractionTraceContext,
        traceState: ExecutionTraceState,
    ): InteractionExecutionResult {
        if (!background || interaction.isTerminalState()) {
            return GeminiInteractionResponseEvaluator.evaluateCompletedResponse(
                response = interaction,
                traceContext = traceContext,
                traceState = traceState,
                apiKey = apiKey,
                logger = logger,
            )
        }

        val interactionId = interaction.id
        if (interactionId.isNullOrBlank()) {
            logger.error("Gemini interactions submission returned no interaction ID")
            return InteractionExecutionResult.Error.Generic("No interaction ID returned from Gemini")
        }
        return pollInteraction(
            cleanBaseUrl = cleanBaseUrl,
            apiKey = apiKey,
            id = interactionId,
            traceContext = traceContext,
            traceState = traceState,
        )
    }

    private suspend fun pollInteraction(
        cleanBaseUrl: String,
        apiKey: String,
        id: String,
        traceContext: InteractionTraceContext,
        traceState: ExecutionTraceState,
    ): InteractionExecutionResult {
        val endpoint = "$cleanBaseUrl/v1beta/interactions/$id?key=$apiKey"
        var attempts = 0

        while (attempts < maxPollingAttempts) {
            attempts++
            traceState.pollingAttempts = attempts
            traceState.httpStatus = null
            traceState.responseRaw = null

            val response =
                httpClient.get(endpoint) {
                    applyGeminiTimeout(httpClient, requestTimeoutMs, connectTimeoutMs, socketTimeoutMs)
                }
            traceState.httpStatus = response.status.value
            val rawBody = readBodyTextSafely(response)
            traceState.responseRaw = rawBody

            if (response.status == HttpStatusCode.TooManyRequests) {
                val retryAfter = response.headers["Retry-After"]?.toLongOrNull()
                logger.error("Gemini interaction polling rate limited for {} (HTTP 429, retryAfter={})", id, retryAfter)
                return InteractionExecutionResult.Error.RateLimitExceeded(
                    message = "Gemini API rate limit exceeded (HTTP 429)",
                    retryAfterSeconds = retryAfter,
                )
            }
            if (!response.status.isSuccess()) {
                return GeminiInteractionResponseEvaluator.classifyHttpError(
                    statusCode = response.status.value,
                    errorBody = rawBody.orEmpty(),
                    traceState = traceState,
                    apiKey = apiKey,
                    logger = logger,
                    pollingInteractionId = id,
                )
            }

            val statusResponse =
                jsonParser.decodeFromString<GeminiInteractionResponse>(
                    rawBody?.takeIf { it.isNotBlank() } ?: throw SerializationException("Empty polling response body"),
                )
            if (statusResponse.isTerminalState()) {
                return GeminiInteractionResponseEvaluator.evaluateCompletedResponse(
                    response = statusResponse,
                    traceContext = traceContext,
                    traceState = traceState,
                    apiKey = apiKey,
                    logger = logger,
                )
            }

            delay(pollingDelayMs)
        }

        logger.error("Gemini interaction {} timed out after {} polling attempts", id, maxPollingAttempts)
        return InteractionExecutionResult.Error.Timeout(
            "Agentic video interaction timed out after $maxPollingAttempts attempts",
        )
    }

    private suspend fun readBodyTextSafely(response: HttpResponse): String? =
        try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    companion object {
        const val DEFAULT_POLLING_DELAY_MS = 2000L
        const val DEFAULT_MAX_POLLING_ATTEMPTS = 30
        const val DEFAULT_MAX_TOOL_TURNS = 8
        const val DEFAULT_GENERATE_STAGE = "SUMMARY_GENERATE"
        const val DEFAULT_CONTINUATION_STAGE = "SUMMARY_TOOL_CONTINUATION"
        const val DEFAULT_AGENTIC_STAGE = "AGENTIC_VIDEO"

        private val jsonParser = GeminiHttpClientFactory.json

        /**
         * Builds ordered Interactions API input blocks with multimodal media (`video`, `image`)
         * placed before `text`, omitting `mime_type` for YouTube URIs.
         */
        fun buildMultimodalInputs(
            promptText: String,
            imageAttachments: List<ChatImageAttachment> = emptyList(),
            videoUri: String? = null,
            videoMimeType: String? = null,
            videoProcessingMode: VideoProcessingMode = VideoProcessingMode.STATIC,
        ): List<GeminiInteractionInput> {
            val inputs = mutableListOf<GeminiInteractionInput>()
            val cleanVideoUri = videoUri?.trim()?.takeIf { it.isNotBlank() }
            if (cleanVideoUri != null) {
                inputs.add(
                    GeminiInteractionInput.video(
                        uri = cleanVideoUri,
                        processing = videoProcessingMode,
                        mimeType = videoMimeType,
                    ),
                )
            }
            for (attachment in imageAttachments) {
                if (attachment.url.isNotBlank() && attachment.mimeType.isNotBlank()) {
                    inputs.add(
                        GeminiInteractionInput.image(
                            uri = attachment.url,
                            mimeType = attachment.mimeType,
                        ),
                    )
                }
            }
            if (promptText.isNotBlank()) {
                inputs.add(GeminiInteractionInput.text(promptText))
            }
            return inputs
        }
    }
}
