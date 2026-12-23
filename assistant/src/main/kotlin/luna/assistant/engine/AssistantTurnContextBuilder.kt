package luna.assistant.engine

import luna.assistant.config.AssistantConfig
import luna.assistant.domain.InboundImage
import luna.assistant.mcp.McpToolCatalog
import luna.assistant.memory.AssembledContext
import luna.assistant.memory.ContextAssembler
import luna.assistant.memory.ContextAssemblyInput
import luna.assistant.memory.ConversationRecord
import luna.assistant.memory.MessageRole
import luna.assistant.memory.PersonalMemoryHit
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.TokenEstimator
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.GeminiInteractionTool
import org.slf4j.LoggerFactory
import java.util.Base64

internal data class TurnExecutionSpec(
    val channel: String,
    val externalUserId: String,
    val displayName: String?,
    val queryText: String,
    val userText: String,
    val images: List<InboundImage>,
    val receivedAtEpochMs: Long,
    val scheduledRunContext: ScheduledRunPromptContext?,
)

/**
 * Assembles token-budgeted context (system prompt, `Personal Memory`, `Rolling Context Summary`,
 * recent uncompressed turns, and current/synthetic user message) and builds the Gemini request
 * for both live interactive turns and unattended scheduled runs.
 */
internal class AssistantTurnContextBuilder(
    private val config: AssistantConfig,
    private val memoryServices: AssistantMemoryServices,
    private val runtime: AssistantEngineRuntime,
    private val toolDispatcher: AssistantToolDispatcher,
    private val scheduleToolsAvailable: Boolean,
) {
    private val contextAssembler = ContextAssembler(config.contextTokenBudget, runtime.tokenCalibration)
    private val systemPromptBuilder = AssistantSystemPromptBuilder(config.timezone, runtime.clockMs)

    suspend fun runPreTurnIdleSummarization(principalId: String): List<ConversationRecord> {
        val convRepo = memoryServices.conversationRepository
        val initial = convRepo.getRecentUncompressed(principalId, RollingSummarizer.MAX_BACKLOG_SCAN)
        val lastAt = convRepo.getLastMessageTimestamp(principalId)
        val shouldRoll =
            memoryServices.rollingSummarizer.shouldSummarize(
                workingWindowTokens = 0,
                workingWindowBudget = 0,
                uncompressedTurnCount = initial.size,
                lastMessageAtMs = lastAt,
                nowMs = runtime.clockMs(),
            )
        if (!shouldRoll) return initial

        val summaryResult = memoryServices.rollingSummarizer.summarize(principalId)
        return if (summaryResult.performed) {
            convRepo.getRecentUncompressed(principalId, RollingSummarizer.MAX_BACKLOG_SCAN)
        } else {
            initial
        }
    }

    suspend fun assembleTurnContext(
        principalId: String,
        sessionId: String,
        spec: TurnExecutionSpec,
        uncompressed: List<ConversationRecord>,
        mcpCatalog: McpToolCatalog,
    ): AssembledContext {
        val isScheduled = spec.scheduledRunContext != null
        val memoryHits = retrieveTopMemories(principalId, spec.queryText, fallbackToTopWhenEmpty = isScheduled)
        val memoryBlock =
            memoryHits.joinToString("\n") { hit -> "- [${hit.memory.category}] ${hit.memory.content}" }
        val summaryBlock =
            memoryServices.conversationRepository
                .getLatestSummary(principalId)
                ?.summaryText
                .orEmpty()
        val currentTurnDraft =
            ConversationRecord(
                id = CURRENT_TURN_SENTINEL_ID,
                role = MessageRole.USER,
                content = spec.userText,
                toolTrace = null,
                hasImage = spec.images.isNotEmpty(),
                estimatedTokens = TokenEstimator.estimateTurn(spec.userText, spec.images.size),
                calibratedTokens = null,
                summarized = false,
                sessionId = sessionId,
                createdAt = spec.receivedAtEpochMs,
            )
        return contextAssembler.assemble(
            ContextAssemblyInput(
                systemInstruction =
                    systemPromptBuilder.build(
                        displayName = spec.displayName,
                        hasLedgerTools = toolDispatcher.hasAllowedToolFamily(mcpCatalog, LEDGER_TOOL_FAMILY_PREFIX, isScheduled),
                        hasGmailTools = toolDispatcher.hasAllowedToolFamily(mcpCatalog, GMAIL_TOOL_FAMILY_PREFIX, isScheduled),
                        hasScheduleTools = !isScheduled && scheduleToolsAvailable,
                        scheduledRunContext = spec.scheduledRunContext,
                    ),
                memoryBlock = memoryBlock,
                summaryBlock = summaryBlock,
                recentTurns = uncompressed,
                currentTurn = currentTurnDraft,
            ),
        )
    }

    fun buildInteractionRequest(
        assembled: AssembledContext,
        spec: TurnExecutionSpec,
        tools: List<GeminiInteractionTool>,
    ): GeminiInteractionRequest {
        val fullSystemInstruction =
            buildString {
                append(assembled.systemInstruction)
                if (assembled.memoryBlock.isNotBlank()) {
                    append("\n\n## 個人長期記憶\n")
                    append(assembled.memoryBlock)
                }
                if (assembled.summaryBlock.isNotBlank()) {
                    append("\n\n## 過去對話摘要\n")
                    append(assembled.summaryBlock)
                }
            }

        val inputs = mutableListOf<GeminiInteractionInput>()
        for (image in spec.images) {
            val b64 = Base64.getEncoder().encodeToString(image.bytes)
            inputs.add(GeminiInteractionInput.imageData(data = b64, mimeType = image.mimeType))
        }

        val historicalTurns = assembled.recentTurns.filter { it.id != CURRENT_TURN_SENTINEL_ID }
        val currentContent =
            assembled.recentTurns
                .firstOrNull { it.id == CURRENT_TURN_SENTINEL_ID }
                ?.content
                ?: spec.userText
        val promptText =
            if (historicalTurns.isEmpty()) {
                currentContent
            } else {
                val historyTranscript =
                    historicalTurns.joinToString("\n") { record ->
                        val prefix = if (record.hasImage) "[圖片] " else ""
                        "${record.role.wireName}: $prefix${record.content}"
                    }
                buildString {
                    append("<conversation_history>\n")
                    append(historyTranscript)
                    append("\n</conversation_history>\n\n<current_user_message>\n")
                    append(currentContent)
                    append("\n</current_user_message>")
                }
            }
        inputs.add(GeminiInteractionInput.text(promptText))

        return GeminiInteractionRequest(
            model = config.geminiModel,
            systemInstruction = fullSystemInstruction,
            input = inputs,
            tools = tools.takeIf { it.isNotEmpty() },
            background = false,
        )
    }

    private suspend fun retrieveTopMemories(
        principalId: String,
        queryText: String,
        fallbackToTopWhenEmpty: Boolean,
    ): List<PersonalMemoryHit> {
        if (queryText.isEmpty()) {
            return listTopMemories(principalId)
        }
        val queryEmbedding =
            memoryServices.embeddingClient?.let { client ->
                runCatching { client.embedQuery(queryText) }
                    .onFailure { err ->
                        logger.warn(
                            "status=DEGRADED query embedding failed for principal={}; falling back to lexical memory search: {}",
                            principalId,
                            err.message,
                        )
                    }.getOrNull()
            }
        val hits =
            memoryServices.memoryStore.searchMemories(
                assistantUserId = principalId,
                query = queryText,
                limit = MEMORY_TOP_K,
                queryEmbedding = queryEmbedding,
            )
        if (hits.isEmpty() && fallbackToTopWhenEmpty) {
            return listTopMemories(principalId)
        }
        return hits
    }

    private suspend fun listTopMemories(principalId: String): List<PersonalMemoryHit> =
        memoryServices.memoryStore.listMemories(principalId, limit = MEMORY_TOP_K).map {
            PersonalMemoryHit(it, score = 1.0)
        }

    companion object {
        private const val CURRENT_TURN_SENTINEL_ID = -1L
        private const val MEMORY_TOP_K = 8
        private const val LEDGER_TOOL_FAMILY_PREFIX = "ledger_"
        private const val GMAIL_TOOL_FAMILY_PREFIX = "gmail_"

        private val logger = LoggerFactory.getLogger(AssistantTurnContextBuilder::class.java)
    }
}
