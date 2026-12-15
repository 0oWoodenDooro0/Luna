package luna.core.ai

import io.ktor.client.HttpClient
import luna.gemini.AiTraceFailureCategory
import luna.gemini.GeminiAttemptOutcome
import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiTraceAttempt
import luna.gemini.GeminiTraceSession
import luna.gemini.GeminiTraceSink
import luna.gemini.InteractionExecutionResult
import luna.gemini.InteractionTraceContext
import luna.gemini.NoOpGeminiTraceSink

/**
 * Adapts Luna's Discord-aware [AiTraceRecorder] to `:libs:gemini`'s platform-agnostic [GeminiTraceSink]
 * while preserving `AiTraceDiscordContext` and JSONL trace fields.
 */
object AiTraceGeminiAdapter {
    const val KEY_PIPELINE = "pipeline"
    const val KEY_TRIGGER = "trigger"

    fun resolvePipeline(metadata: Map<String, String>): AiTracePipeline =
        metadata[KEY_PIPELINE]?.let { raw ->
            runCatching { AiTracePipeline.valueOf(raw) }.getOrNull()
        } ?: AiTracePipeline.SUMMARY

    fun resolveTrigger(metadata: Map<String, String>): AiTraceTrigger =
        metadata[KEY_TRIGGER]?.let { raw ->
            runCatching { AiTraceTrigger.valueOf(raw) }.getOrNull()
        } ?: AiTraceTrigger.REACTION
}

fun AiTraceRecorder.asGeminiTraceSink(): GeminiTraceSink =
    if (this === NoOpAiTraceRecorder) {
        NoOpGeminiTraceSink
    } else {
        RecorderBackedGeminiTraceSink(this)
    }

fun InteractionTraceContext.withDiscordTrace(
    pipeline: AiTracePipeline = AiTracePipeline.SUMMARY,
    trigger: AiTraceTrigger = AiTraceTrigger.REACTION,
): InteractionTraceContext =
    copy(
        metadata =
            metadata +
                mapOf(
                    AiTraceGeminiAdapter.KEY_PIPELINE to pipeline.name,
                    AiTraceGeminiAdapter.KEY_TRIGGER to trigger.name,
                ),
    )

fun createDiscordGeminiInteractionClient(
    httpClient: HttpClient,
    traceRecorder: AiTraceRecorder = NoOpAiTraceRecorder,
    pollingDelayMs: Long = GeminiInteractionClient.DEFAULT_POLLING_DELAY_MS,
    maxPollingAttempts: Int = GeminiInteractionClient.DEFAULT_MAX_POLLING_ATTEMPTS,
    requestTimeoutMs: Long? = null,
    connectTimeoutMs: Long? = null,
    socketTimeoutMs: Long? = null,
): GeminiInteractionClient =
    GeminiInteractionClient(
        httpClient = httpClient,
        pollingDelayMs = pollingDelayMs,
        maxPollingAttempts = maxPollingAttempts,
        traceSink = traceRecorder.asGeminiTraceSink(),
        requestTimeoutMs = requestTimeoutMs,
        connectTimeoutMs = connectTimeoutMs,
        socketTimeoutMs = socketTimeoutMs,
    )

private class RecorderBackedGeminiTraceSink(
    private val recorder: AiTraceRecorder,
) : GeminiTraceSink {
    override suspend fun withSession(
        metadata: Map<String, String>,
        secret: String?,
        block: suspend (session: GeminiTraceSession?, isStandalone: Boolean) -> InteractionExecutionResult,
    ): InteractionExecutionResult {
        val pipeline = AiTraceGeminiAdapter.resolvePipeline(metadata)
        val trigger = AiTraceGeminiAdapter.resolveTrigger(metadata)
        return recorder.withActiveOrStandaloneSession(
            pipeline = pipeline,
            trigger = trigger,
            discord =
                AiTraceDiscordContext(
                    channelId = "standalone",
                    messageId = "standalone",
                ),
            secret = secret,
            onStandaloneException = { session, e ->
                val localRedactor = AiTraceRedactor(listOfNotNull(secret?.takeIf { it.isNotBlank() }))
                session.fail(
                    failureCategory = AiTraceFailureCategory.UNEXPECTED_ERROR,
                    errorSummary = localRedactor.redactString(e.message) ?: e::class.simpleName ?: "Unexpected error",
                )
            },
        ) { session, isStandalone ->
            val adapter = session?.let(::AiTraceSessionAdapter)
            val result = block(adapter, isStandalone)
            if (isStandalone && session != null) {
                completeStandaloneSession(session = session, secret = secret, result = result)
            }
            result
        }
    }

    private fun completeStandaloneSession(
        session: AiTraceSession,
        secret: String?,
        result: InteractionExecutionResult,
    ) {
        when (result) {
            is InteractionExecutionResult.Success -> {
                session.complete(finalOutput = result.text, citations = result.citations)
            }

            is InteractionExecutionResult.FunctionCall -> {
                session.complete(finalOutput = null, citations = emptyList())
            }

            is InteractionExecutionResult.Error -> {
                val localRedactor = AiTraceRedactor(listOfNotNull(secret?.takeIf { it.isNotBlank() }))
                session.fail(
                    failureCategory = result.failureCategory,
                    errorSummary = localRedactor.redactString(result.message),
                )
            }
        }
    }
}

private class AiTraceSessionAdapter(
    private val session: AiTraceSession,
) : GeminiTraceSession {
    override val isEnabled: Boolean
        get() = session.isEnabled

    override fun recordAttempt(attempt: GeminiTraceAttempt) {
        val stage =
            runCatching { AiAttemptStage.valueOf(attempt.stage) }
                .getOrDefault(AiAttemptStage.SUMMARY_GENERATE)
        val parsedOutcome =
            when (attempt.parsedOutcome) {
                GeminiAttemptOutcome.SUCCESS -> AiAttemptOutcome.SUCCESS
                GeminiAttemptOutcome.TOOL_CALL -> AiAttemptOutcome.TOOL_CALL
                GeminiAttemptOutcome.ERROR -> AiAttemptOutcome.ERROR
            }
        val mappedRequest =
            attempt.request?.let { req ->
                AiAttemptRequest(
                    payload = req.payload,
                    hasImages = req.hasImages,
                    imageCount = req.imageCount,
                    hasVideo = req.hasVideo,
                    videoDurationSeconds = req.videoDurationSeconds,
                    transcriptLength = req.transcriptLength,
                    webUrlCount = req.webUrlCount,
                    enabledTools = req.enabledTools,
                )
            }
        session.recordAttempt(
            stage = stage,
            variant = attempt.variant,
            model = attempt.model,
            endpoint = attempt.endpoint,
            latencyMs = attempt.latencyMs,
            httpStatus = attempt.httpStatus,
            request = mappedRequest,
            responseRaw = attempt.responseRaw,
            finishReason = attempt.finishReason,
            usageMetadata = attempt.usageMetadata,
            pollingAttempts = attempt.pollingAttempts,
            parsedOutcome = parsedOutcome,
            errorMessage = attempt.errorMessage,
            urlContextResults = attempt.urlContextResults,
            googleSearchQueries = attempt.googleSearchQueries,
            rawCitations = attempt.rawCitations,
            filteredCitations = attempt.filteredCitations,
        )
    }
}
