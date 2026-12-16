package luna.assistant.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.assistant.config.AssistantConfig
import luna.assistant.domain.AssistantPrincipal
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
import luna.assistant.domain.PrincipalRepository
import luna.assistant.mcp.BuiltinMcpProvisioner
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.mcp.McpDiscoveredTool
import luna.assistant.mcp.McpToolCatalog
import luna.assistant.mcp.McpToolNamespace
import luna.assistant.memory.AssembledContext
import luna.assistant.memory.AssistantMemoryToolHandler
import luna.assistant.memory.ContextAssembler
import luna.assistant.memory.ContextAssemblyInput
import luna.assistant.memory.ConversationRecord
import luna.assistant.memory.ConversationRepository
import luna.assistant.memory.ConversationTurnDraft
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.MemoryToolResult
import luna.assistant.memory.MessageRole
import luna.assistant.memory.PersonalMemoryHit
import luna.assistant.memory.PersonalMemoryStore
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.TokenCalibration
import luna.assistant.memory.TokenEstimator
import luna.gemini.AiTraceFailureCategory
import luna.gemini.GeminiEmbeddingClient
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.slf4j.LoggerFactory
import java.util.Base64
import java.util.UUID

/** Grouped memory and context dependencies for [PersonalAssistantEngine]. */
class AssistantMemoryServices(
    val memoryStore: PersonalMemoryStore,
    val conversationRepository: ConversationRepository,
    val rollingSummarizer: RollingSummarizer,
    val memoryDistiller: MemoryDistiller,
    val embeddingClient: GeminiEmbeddingClient? = null,
)

/** Grouped runtime collaborators and clocks for [PersonalAssistantEngine]. */
class AssistantEngineRuntime(
    val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    val clockMs: () -> Long = System::currentTimeMillis,
    val tokenCalibration: TokenCalibration = TokenCalibration(),
    val turnLock: PrincipalTurnLock = PrincipalTurnLock(),
)

/**
 * Channel-agnostic Personal Assistant orchestration engine.
 *
 * Coordinates per-principal concurrency serialization, token-budgeted context assembly,
 * per-principal MCP tool discovery (restricted to the configured allowlisted tool prefixes),
 * bounded multi-turn Gemini tool loops, transcript persistence, token calibration, and
 * asynchronous summarization/distillation. Every inbound message—including text starting
 * with `/`—is treated as ordinary natural-language conversation: there are no slash commands.
 */
class PersonalAssistantEngine(
    private val config: AssistantConfig,
    private val principalRepository: PrincipalRepository,
    private val mcpBindingRepository: McpBindingRepository,
    private val httpMcpClient: HttpMcpClient,
    private val memoryServices: AssistantMemoryServices,
    private val llmPort: AssistantLlmPort,
    private val runtime: AssistantEngineRuntime = AssistantEngineRuntime(),
    private val builtinMcpProvisioner: BuiltinMcpProvisioner? = null,
) : AssistantTurnHandler {
    private val contextAssembler = ContextAssembler(config.contextTokenBudget, runtime.tokenCalibration)
    private val systemPromptBuilder = AssistantSystemPromptBuilder(config.timezone, runtime.clockMs)
    private val memoryToolHandler =
        AssistantMemoryToolHandler(
            memoryStore = memoryServices.memoryStore,
            conversationRepository = memoryServices.conversationRepository,
            embeddingClient = memoryServices.embeddingClient,
        )
    private val sessionLock = Any()
    private val activeSessions =
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_TRACKED_SESSIONS
        }

    /** Handles a single inbound turn from any [luna.assistant.domain.ChannelAdapter]. */
    override suspend fun handleTurn(turn: InboundTurn): OutboundReply {
        val principal =
            principalRepository.resolveOrCreate(
                channel = turn.channel,
                externalUserId = turn.externalUserId,
                displayName = turn.displayName,
            )
        return runtime.turnLock.withLock(principal.id) {
            handlePrincipalTurn(principal, turn)
        }
    }

    private suspend fun handlePrincipalTurn(
        principal: AssistantPrincipal,
        turn: InboundTurn,
    ): OutboundReply {
        val trimmedText = turn.text.trim()
        val userText =
            trimmedText.ifEmpty {
                if (turn.images.isNotEmpty()) IMAGE_PLACEHOLDER else ""
            }
        if (userText.isEmpty() && turn.images.isEmpty()) {
            return OutboundReply("請輸入訊息或圖片。")
        }

        val uncompressed = runPreTurnIdleSummarization(principal.id)
        builtinMcpProvisioner?.ensureProvisioned(principal, turn.channel, turn.externalUserId)
        val mcpCatalog = discoverPrincipalMcpCatalog(principal.id)
        val assembled =
            assembleTurnContext(
                principalId = principal.id,
                turn = turn,
                userText = userText,
                uncompressed = uncompressed,
                hasLedgerTools = mcpCatalog.hasToolFamily(LEDGER_TOOL_FAMILY_PREFIX),
                hasGmailTools = mcpCatalog.hasToolFamily(GMAIL_TOOL_FAMILY_PREFIX),
            )
        val allTools = memoryToolHandler.toolDeclarations() + mcpCatalog.geminiTools
        val request = buildInteractionRequest(assembled, turn, userText, allTools)

        val traceEntries = mutableListOf<String>()
        val result =
            llmPort.interactWithTools(
                request = request,
                maxTurns = config.maxToolSteps,
            ) { call ->
                executeToolCall(principal.id, mcpCatalog, call, traceEntries)
            }

        return when (result) {
            is InteractionExecutionResult.Success -> {
                val replyText = result.text.trim()
                if (replyText.isEmpty()) {
                    logger.warn("status=DEGRADED Gemini returned blank text for principal={}", principal.id)
                    OutboundReply("抱歉，我暫時無法產生回覆，請稍後再試。", isError = true)
                } else {
                    persistAndSchedulePostTurn(
                        principalId = principal.id,
                        turn = turn,
                        userText = userText,
                        replyText = replyText,
                        assembled = assembled,
                        traceEntries = traceEntries,
                        promptTokenCount = result.usageMetadata?.promptTokenCount,
                    )
                    OutboundReply(replyText)
                }
            }

            is InteractionExecutionResult.Error.MaxTurnsExceeded -> {
                logger.warn(
                    "status=DEGRADED Gemini tool loop exceeded maxTurns={} for principal={}: {}",
                    result.maxTurns,
                    principal.id,
                    result.message,
                )
                OutboundReply("抱歉，工具執行步驟過多，請縮小問題範圍後再試。", isError = true)
            }

            is InteractionExecutionResult.Error -> {
                logger.warn("status=DEGRADED Gemini turn failed for principal={}: {}", principal.id, result.message)
                OutboundReply("抱歉，我暫時無法處理您的請求，請稍後再試。", isError = true)
            }

            is InteractionExecutionResult.FunctionCall -> {
                logger.warn("status=DEGRADED Gemini tool loop ended in unresolved FunctionCall for principal={}", principal.id)
                OutboundReply("抱歉，工具執行步驟過多，請縮小問題範圍後再試。", isError = true)
            }
        }
    }

    private suspend fun runPreTurnIdleSummarization(principalId: String): List<ConversationRecord> {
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

    private suspend fun assembleTurnContext(
        principalId: String,
        turn: InboundTurn,
        userText: String,
        uncompressed: List<ConversationRecord>,
        hasLedgerTools: Boolean,
        hasGmailTools: Boolean,
    ): AssembledContext {
        val queryText = turn.text.trim()
        val memoryHits = retrieveTopMemories(principalId, queryText)
        val memoryBlock =
            if (memoryHits.isEmpty()) {
                ""
            } else {
                memoryHits.joinToString("\n") { hit ->
                    "- [${hit.memory.category}] ${hit.memory.content}"
                }
            }
        val summaryBlock =
            memoryServices.conversationRepository
                .getLatestSummary(principalId)
                ?.summaryText
                .orEmpty()
        val currentTurnDraft =
            ConversationRecord(
                id = CURRENT_TURN_SENTINEL_ID,
                role = MessageRole.USER,
                content = userText,
                toolTrace = null,
                hasImage = turn.images.isNotEmpty(),
                estimatedTokens = TokenEstimator.estimateTurn(userText, turn.images.size),
                calibratedTokens = null,
                summarized = false,
                sessionId = currentSessionId(principalId),
                createdAt = turn.receivedAtEpochMs,
            )
        return contextAssembler.assemble(
            ContextAssemblyInput(
                systemInstruction =
                    systemPromptBuilder.build(
                        displayName = turn.displayName,
                        hasLedgerTools = hasLedgerTools,
                        hasGmailTools = hasGmailTools,
                    ),
                memoryBlock = memoryBlock,
                summaryBlock = summaryBlock,
                recentTurns = uncompressed,
                currentTurn = currentTurnDraft,
            ),
        )
    }

    private suspend fun retrieveTopMemories(
        principalId: String,
        queryText: String,
    ): List<PersonalMemoryHit> {
        if (queryText.isEmpty()) {
            return memoryServices.memoryStore.listMemories(principalId, limit = MEMORY_TOP_K).map {
                PersonalMemoryHit(it, score = 1.0)
            }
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
        return memoryServices.memoryStore.searchMemories(
            assistantUserId = principalId,
            query = queryText,
            limit = MEMORY_TOP_K,
            queryEmbedding = queryEmbedding,
        )
    }

    private suspend fun discoverPrincipalMcpCatalog(principalId: String): McpToolCatalog {
        val bindings = mcpBindingRepository.listActiveBindingsWithCredentials(principalId)
        if (bindings.isEmpty()) return McpToolCatalog(emptyList(), emptyMap())

        val toolsByAlias = LinkedHashMap<String, List<McpDiscoveredTool>>()
        for (binding in bindings) {
            runCatching { httpMcpClient.listTools(binding) }
                .onSuccess { tools -> toolsByAlias[binding.alias] = tools }
                .onFailure { err ->
                    logger.warn(
                        "status=DEGRADED MCP tools/list failed for principal={} alias={}: {}",
                        principalId,
                        binding.alias,
                        err.message,
                    )
                }
        }
        return McpToolNamespace.buildCatalog(
            bindings = bindings,
            toolsByAlias = toolsByAlias,
            allowedToolPrefixes = config.builtinMcpAllowedToolPrefixes,
        )
    }

    private fun buildInteractionRequest(
        assembled: AssembledContext,
        turn: InboundTurn,
        fallbackUserText: String,
        tools: List<luna.gemini.GeminiInteractionTool>,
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
        for (image in turn.images) {
            val b64 = Base64.getEncoder().encodeToString(image.bytes)
            inputs.add(GeminiInteractionInput.imageData(data = b64, mimeType = image.mimeType))
        }

        val historicalTurns = assembled.recentTurns.filter { it.id != CURRENT_TURN_SENTINEL_ID }
        val currentContent =
            assembled.recentTurns
                .firstOrNull { it.id == CURRENT_TURN_SENTINEL_ID }
                ?.content
                ?: fallbackUserText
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

    private suspend fun executeToolCall(
        principalId: String,
        mcpCatalog: McpToolCatalog,
        call: GeminiInteractionFunctionCall,
        traceEntries: MutableList<String>,
    ): ToolExecutionOutcome {
        if (call.name in MEMORY_TOOL_NAMES) {
            return when (val result = memoryToolHandler.execute(call.name, call.arguments, principalId)) {
                is MemoryToolResult.Success -> {
                    traceEntries.add("${call.name}:ok")
                    ToolExecutionOutcome.Result(result.payload)
                }

                is MemoryToolResult.Failure -> {
                    traceEntries.add("${call.name}:err")
                    ToolExecutionOutcome.Result(buildJsonObject { put("error", result.message) })
                }
            }
        }

        val target =
            mcpCatalog.resolve(call.name)
                ?: return ToolExecutionOutcome.Abort(
                    message = "Unauthorized or unknown tool '${call.name}' for principal",
                    failureCategory = AiTraceFailureCategory.PARSE_ERROR,
                )

        return runCatching {
            httpMcpClient.callTool(target.binding, target.originalToolName, call.arguments)
        }.onFailure { err ->
            logger.warn(
                "status=DEGRADED MCP callTool failed for principal={} tool={}: {}",
                principalId,
                call.name,
                err.message,
            )
        }.fold(
            onSuccess = { res ->
                traceEntries.add("${call.name}:${if (res.isError) "err" else "ok"}")
                ToolExecutionOutcome.Result(
                    buildJsonObject {
                        put("isError", res.isError)
                        put("text", res.text.take(MAX_TOOL_RESULT_CHARS))
                    },
                )
            },
            onFailure = { err ->
                traceEntries.add("${call.name}:err")
                ToolExecutionOutcome.Result(
                    buildJsonObject {
                        put("isError", true)
                        put("error", JsonPrimitive(err.message ?: "MCP tool call failed").content)
                    },
                )
            },
        )
    }

    private suspend fun persistAndSchedulePostTurn(
        principalId: String,
        turn: InboundTurn,
        userText: String,
        replyText: String,
        assembled: AssembledContext,
        traceEntries: List<String>,
        promptTokenCount: Int?,
    ) {
        val sessionId = currentSessionId(principalId)
        val nowMs = runtime.clockMs()
        val convRepo = memoryServices.conversationRepository
        val userMessageId =
            convRepo.appendMessage(
                assistantUserId = principalId,
                turn =
                    ConversationTurnDraft(
                        channel = turn.channel,
                        role = MessageRole.USER,
                        content = userText,
                        estimatedTokens = TokenEstimator.estimateTurn(userText, turn.images.size),
                        sessionId = sessionId,
                        hasImage = turn.images.isNotEmpty(),
                        createdAt = turn.receivedAtEpochMs,
                    ),
            )

        if (promptTokenCount != null && promptTokenCount > 0) {
            if (assembled.estimatedInputTokens > 0) {
                runtime.tokenCalibration.record(assembled.estimatedInputTokens, promptTokenCount)
            }
            convRepo.updateCalibratedTokens(principalId, userMessageId, promptTokenCount)
        }

        val compactTrace =
            traceEntries
                .takeIf { it.isNotEmpty() }
                ?.joinToString(", ")
                ?.take(MAX_TOOL_TRACE_CHARS)

        convRepo.appendMessage(
            assistantUserId = principalId,
            turn =
                ConversationTurnDraft(
                    channel = turn.channel,
                    role = MessageRole.ASSISTANT,
                    content = replyText,
                    estimatedTokens = TokenEstimator.estimateTurn(replyText),
                    sessionId = sessionId,
                    toolTrace = compactTrace,
                    hasImage = false,
                    createdAt = nowMs,
                ),
        )

        schedulePostTurnMaintenance(principalId, assembled, nowMs)
    }

    private fun schedulePostTurnMaintenance(
        principalId: String,
        assembled: AssembledContext,
        nowMs: Long,
    ) {
        val shouldSummarizePostTurn =
            memoryServices.rollingSummarizer.shouldSummarize(
                workingWindowTokens = assembled.workingWindowTokens,
                workingWindowBudget = assembled.workingWindowBudget,
                uncompressedTurnCount = assembled.uncompressedTurnCount + 2,
                lastMessageAtMs = nowMs,
                nowMs = nowMs,
            )
        if (shouldSummarizePostTurn) {
            runtime.backgroundScope.launch {
                runCatching {
                    runtime.turnLock.withLock(principalId) {
                        memoryServices.rollingSummarizer.summarize(principalId)
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    logger.warn("status=DEGRADED post-turn rolling summarization failed for principal={}: {}", principalId, err.message)
                }
            }
        }
        memoryServices.memoryDistiller.scheduleDistillation(principalId)
    }

    private fun currentSessionId(principalId: String): String =
        synchronized(sessionLock) {
            activeSessions.getOrPut(principalId) { UUID.randomUUID().toString() }
        }

    companion object {
        private const val IMAGE_PLACEHOLDER = "[Image attached]"
        private const val CURRENT_TURN_SENTINEL_ID = -1L
        private const val MEMORY_TOP_K = 8
        private const val MAX_TOOL_TRACE_CHARS = 500
        private const val MAX_TOOL_RESULT_CHARS = 4_000
        private const val MAX_TRACKED_SESSIONS = 1024
        private const val LEDGER_TOOL_FAMILY_PREFIX = "ledger_"
        private const val GMAIL_TOOL_FAMILY_PREFIX = "gmail_"

        private val MEMORY_TOOL_NAMES =
            setOf(
                AssistantMemoryToolHandler.TOOL_MEMORY_SAVE,
                AssistantMemoryToolHandler.TOOL_MEMORY_SEARCH,
                AssistantMemoryToolHandler.TOOL_MEMORY_FORGET,
                AssistantMemoryToolHandler.TOOL_HISTORY_SEARCH,
            )

        private val logger = LoggerFactory.getLogger(PersonalAssistantEngine::class.java)
    }
}
