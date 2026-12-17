package luna.assistant.engine

import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.InteractionTraceContext
import luna.gemini.ToolExecutionOutcome
import luna.gemini.ToolLoopOptions

/**
 * Seam wrapping Gemini Interactions API tool-loop execution for [PersonalAssistantEngine].
 * Production wires [GeminiAssistantLlmPort]; tests inject deterministic fakes.
 */
interface AssistantLlmPort {
    suspend fun interactWithTools(
        request: GeminiInteractionRequest,
        maxTurns: Int,
        toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
    ): InteractionExecutionResult
}

/**
 * Production [AssistantLlmPort] delegating to [GeminiInteractionClient.interactWithTools].
 */
class GeminiAssistantLlmPort(
    private val client: GeminiInteractionClient,
    private val apiKey: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
) : AssistantLlmPort {
    override suspend fun interactWithTools(
        request: GeminiInteractionRequest,
        maxTurns: Int,
        toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
    ): InteractionExecutionResult =
        client.interactWithTools(
            baseUrl = baseUrl,
            apiKey = apiKey,
            request = request,
            traceContext =
                InteractionTraceContext(
                    stage = ASSISTANT_STAGE,
                    stripOutputEmojis = false,
                ),
            options =
                ToolLoopOptions(
                    maxTurns = maxTurns,
                    continuationStage = ASSISTANT_CONTINUATION_STAGE,
                    gracefulWrapUpMessage = STEP_LIMIT_WRAP_UP_MESSAGE,
                ),
            toolExecutor = toolExecutor,
        )

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        private const val ASSISTANT_STAGE = "ASSISTANT_TURN"
        private const val ASSISTANT_CONTINUATION_STAGE = "ASSISTANT_TOOL_CONTINUATION"
        private const val STEP_LIMIT_WRAP_UP_MESSAGE =
            "已達單輪工具執行步數上限，請停止呼叫任何工具，直接以繁體中文彙整目前已完成的操作、已查到的結果與尚未處理的部分，並告知使用者可於下一則訊息回覆「繼續」以接著處理。"
    }
}
