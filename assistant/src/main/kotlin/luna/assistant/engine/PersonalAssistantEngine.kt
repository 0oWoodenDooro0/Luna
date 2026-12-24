package luna.assistant.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
import luna.assistant.memory.ConversationRepository
import luna.assistant.memory.ConversationTurnDraft
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.MessageRole
import luna.assistant.memory.PersonalMemoryStore
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.TokenCalibration
import luna.assistant.memory.TokenEstimator
import luna.assistant.schedule.AssistantScheduleToolHandler
import luna.assistant.schedule.NotifyMode
import luna.assistant.schedule.ScheduleExecutionMode
import luna.assistant.schedule.ScheduleOwner
import luna.assistant.schedule.ScheduledPipeline
import luna.assistant.schedule.ScheduledPipelineExecutor
import luna.assistant.schedule.ScheduledPrompt
import luna.gemini.GeminiEmbeddingClient
import luna.gemini.InteractionExecutionResult
import org.slf4j.LoggerFactory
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
 * bounded multi-turn Gemini tool loops, transcript persistence, token calibration,
 * asynchronous summarization/distillation, and unattended [ScheduledPrompt] execution.
 * Every inbound message—including text starting with `/`—is treated as ordinary natural-language
 * conversation: there are no slash commands.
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
    scheduleToolHandler: AssistantScheduleToolHandler? = null,
    private val pipelineExecutor: ScheduledPipelineExecutor? = null,
) : AssistantTurnHandler,
    ScheduledPromptExecutor {
    private val memoryToolHandler =
        AssistantMemoryToolHandler(
            memoryStore = memoryServices.memoryStore,
            conversationRepository = memoryServices.conversationRepository,
            embeddingClient = memoryServices.embeddingClient,
        )
    private val toolDispatcher = AssistantToolDispatcher(memoryToolHandler, httpMcpClient, scheduleToolHandler)
    private val contextBuilder =
        AssistantTurnContextBuilder(
            config = config,
            memoryServices = memoryServices,
            runtime = runtime,
            toolDispatcher = toolDispatcher,
            scheduleToolsAvailable = scheduleToolHandler != null,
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

    /** Executes one due [ScheduledPrompt] under the principal's turn lock and unattended guardrails. */
    override suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome {
        val startMs = runtime.clockMs()
        val result =
            runtime.turnLock.withLock(prompt.owner.assistantUserId) {
                val principal = principalRepository.findPrincipal(prompt.owner.assistantUserId)
                if (principal == null) {
                    logger.warn(
                        "status=DEGRADED scheduled prompt principal not found: scheduleId={} principal={}",
                        prompt.id,
                        prompt.owner.assistantUserId,
                    )
                    ScheduledExecutionResult(
                        outcome = ScheduledPromptRunOutcome.Failed("找不到對應的使用者身分，無法執行排程任務。"),
                        toolTrace = "none",
                    )
                } else {
                    executeScheduledPrompt(principal, prompt)
                }
            }
        val outcomeLabel =
            when (result.outcome) {
                is ScheduledPromptRunOutcome.Delivered -> "DELIVERED"
                ScheduledPromptRunOutcome.SilentSkip -> "SILENT_SKIP"
                is ScheduledPromptRunOutcome.Failed -> "FAILED"
            }
        val durationMs = (runtime.clockMs() - startMs).coerceAtLeast(0L)
        logger.info(
            "Scheduled prompt executed scheduleId={} mode={} outcome={} toolTrace={} durationMs={}",
            prompt.id,
            prompt.content.executionMode,
            outcomeLabel,
            result.toolTrace,
            durationMs,
        )
        return result.outcome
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

        val execution =
            runExecution(
                principal = principal,
                spec =
                    TurnExecutionSpec(
                        channel = turn.channel,
                        externalUserId = turn.externalUserId,
                        displayName = turn.displayName,
                        queryText = trimmedText,
                        userText = userText,
                        images = turn.images,
                        receivedAtEpochMs = turn.receivedAtEpochMs,
                        scheduledRunContext = null,
                    ),
            )

        return when (val result = execution.result) {
            is InteractionExecutionResult.Success -> {
                val replyText = result.text.trim()
                if (replyText.isEmpty()) {
                    logger.warn("status=DEGRADED Gemini returned blank text for principal={}", principal.id)
                    OutboundReply("抱歉，我暫時無法產生回覆，請稍後再試。", isError = true)
                } else {
                    persistAndSchedulePostTurn(principal.id, execution, replyText, result.usageMetadata?.promptTokenCount)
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

    private suspend fun executeScheduledPrompt(
        principal: AssistantPrincipal,
        prompt: ScheduledPrompt,
    ): ScheduledExecutionResult {
        if (prompt.content.executionMode == ScheduleExecutionMode.PIPELINE) {
            return executeScheduledPipeline(principal, prompt)
        }
        val taggedUserText = "[排程任務：${prompt.content.title}] ${prompt.content.prompt}"
        val execution =
            runExecution(
                principal = principal,
                spec =
                    TurnExecutionSpec(
                        channel = prompt.owner.channel,
                        externalUserId = prompt.owner.externalUserId,
                        displayName = null,
                        queryText = prompt.content.prompt.trim(),
                        userText = taggedUserText,
                        images = emptyList(),
                        receivedAtEpochMs = runtime.clockMs(),
                        scheduledRunContext = ScheduledRunPromptContext(prompt.content.title, prompt.content.notifyMode),
                    ),
            )

        val outcome =
            when (val result = execution.result) {
                is InteractionExecutionResult.Success -> {
                    val replyText = result.text.trim()
                    if (replyText.isEmpty()) {
                        logger.warn(
                            "status=DEGRADED scheduled prompt returned blank text: scheduleId={} principal={}",
                            prompt.id,
                            principal.id,
                        )
                        ScheduledPromptRunOutcome.Failed("模型未產生有效回覆")
                    } else if (replyText == AssistantSystemPromptBuilder.SILENT_SKIP_SENTINEL) {
                        if (prompt.content.notifyMode == NotifyMode.CONDITIONAL) {
                            ScheduledPromptRunOutcome.SilentSkip
                        } else {
                            logger.warn(
                                "status=DEGRADED Gemini returned SILENT_SKIP for ALWAYS scheduleId={} principal={}",
                                prompt.id,
                                principal.id,
                            )
                            ScheduledPromptRunOutcome.Failed("排程回覆無效")
                        }
                    } else {
                        persistAndSchedulePostTurn(principal.id, execution, replyText, result.usageMetadata?.promptTokenCount)
                        ScheduledPromptRunOutcome.Delivered(replyText)
                    }
                }

                is InteractionExecutionResult.Error.MaxTurnsExceeded -> {
                    logger.warn(
                        "status=DEGRADED scheduled prompt exceeded maxTurns={}: scheduleId={} principal={}: {}",
                        result.maxTurns,
                        prompt.id,
                        principal.id,
                        result.message,
                    )
                    ScheduledPromptRunOutcome.Failed("工具執行步驟過多，請縮小任務範圍後再試。")
                }

                is InteractionExecutionResult.Error -> {
                    logger.warn(
                        "status=DEGRADED scheduled prompt failed: scheduleId={} principal={}: {}",
                        prompt.id,
                        principal.id,
                        result.message,
                    )
                    ScheduledPromptRunOutcome.Failed("執行排程任務時發生錯誤，請稍後再試。")
                }

                is InteractionExecutionResult.FunctionCall -> {
                    logger.warn(
                        "status=DEGRADED scheduled prompt ended in unresolved FunctionCall: scheduleId={} principal={}",
                        prompt.id,
                        principal.id,
                    )
                    ScheduledPromptRunOutcome.Failed("工具執行步驟過多，請縮小任務範圍後再試。")
                }
            }
        return ScheduledExecutionResult(outcome, summarizeToolTrace(execution.traceEntries))
    }

    private suspend fun runExecution(
        principal: AssistantPrincipal,
        spec: TurnExecutionSpec,
    ): ExecutionResult {
        val isScheduled = spec.scheduledRunContext != null
        val uncompressed = contextBuilder.runPreTurnIdleSummarization(principal.id)
        builtinMcpProvisioner?.ensureProvisioned(principal, spec.channel, spec.externalUserId)
        val mcpCatalog = discoverPrincipalMcpCatalog(principal.id)
        val assembled =
            contextBuilder.assembleTurnContext(
                principalId = principal.id,
                sessionId = currentSessionId(principal.id),
                spec = spec,
                uncompressed = uncompressed,
                mcpCatalog = mcpCatalog,
            )
        val allTools =
            if (isScheduled) {
                toolDispatcher.buildScheduledTools(mcpCatalog)
            } else {
                toolDispatcher.buildInteractiveTools(mcpCatalog)
            }
        val request = contextBuilder.buildInteractionRequest(assembled, spec, allTools)
        val traceEntries = mutableListOf<String>()
        val owner = ScheduleOwner(principal.id, spec.channel, spec.externalUserId)
        val result =
            llmPort.interactWithTools(request = request, maxTurns = config.maxToolSteps) { call ->
                toolDispatcher.execute(
                    principalId = principal.id,
                    mcpCatalog = mcpCatalog,
                    call = call,
                    traceEntries = traceEntries,
                    scheduleOwner = owner,
                    enforceUnattendedPolicy = isScheduled,
                )
            }
        return ExecutionResult(spec, assembled, traceEntries, result)
    }

    private suspend fun executeScheduledPipeline(
        principal: AssistantPrincipal,
        prompt: ScheduledPrompt,
    ): ScheduledExecutionResult {
        val executor = pipelineExecutor
        if (executor == null) {
            logger.warn(
                "status=DEGRADED scheduled pipeline executor not configured: scheduleId={} principal={}",
                prompt.id,
                principal.id,
            )
            return ScheduledExecutionResult(
                outcome = ScheduledPromptRunOutcome.Failed("排程管線執行器尚未啟用，請稍後再試。"),
                toolTrace = "none",
            )
        }
        val pipeline = prompt.content.pipeline
        if (pipeline == null) {
            logger.warn(
                "status=DEGRADED scheduled pipeline is null: scheduleId={} principal={}",
                prompt.id,
                principal.id,
            )
            return ScheduledExecutionResult(
                outcome = ScheduledPromptRunOutcome.Failed("排程管線設定損毀，請重新建立或更新此排程。"),
                toolTrace = "none",
            )
        }
        builtinMcpProvisioner?.ensureProvisioned(principal, prompt.owner.channel, prompt.owner.externalUserId)
        val mcpCatalog = discoverPrincipalMcpCatalog(principal.id)
        val outcome = executor.execute(principal, prompt, mcpCatalog)
        if (outcome is ScheduledPromptRunOutcome.Delivered) {
            persistPipelineSummaryTurn(principal.id, prompt, outcome.replyText)
        }
        return ScheduledExecutionResult(outcome, summarizePipelineTrace(pipeline))
    }

    private fun formatCompactToolTrace(traceEntries: List<String>): String? =
        traceEntries
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
            ?.take(MAX_TOOL_TRACE_CHARS)

    private fun summarizeToolTrace(traceEntries: List<String>): String = formatCompactToolTrace(traceEntries) ?: "none"

    private fun summarizePipelineTrace(pipeline: ScheduledPipeline): String {
        val stepNames = pipeline.steps.map { it.stepTypeName }
        if (stepNames.isEmpty()) return "none"
        return "pipeline(${stepNames.joinToString(", ")})".take(MAX_TOOL_TRACE_CHARS)
    }

    private suspend fun persistPipelineSummaryTurn(
        principalId: String,
        prompt: ScheduledPrompt,
        replyText: String,
    ) {
        val sessionId = currentSessionId(principalId)
        val nowMs = runtime.clockMs()
        val taggedUserText = "[排程任務：${prompt.content.title}] ${prompt.content.prompt}"
        val convRepo = memoryServices.conversationRepository
        convRepo.appendMessage(
            assistantUserId = principalId,
            turn =
                ConversationTurnDraft(
                    channel = prompt.owner.channel,
                    role = MessageRole.USER,
                    content = taggedUserText,
                    estimatedTokens = TokenEstimator.estimateTurn(taggedUserText),
                    sessionId = sessionId,
                    hasImage = false,
                    createdAt = nowMs,
                ),
        )
        convRepo.appendMessage(
            assistantUserId = principalId,
            turn =
                ConversationTurnDraft(
                    channel = prompt.owner.channel,
                    role = MessageRole.ASSISTANT,
                    content = replyText,
                    estimatedTokens = TokenEstimator.estimateTurn(replyText),
                    sessionId = sessionId,
                    toolTrace = PIPELINE_TOOL_TRACE,
                    hasImage = false,
                    createdAt = nowMs,
                ),
        )
        memoryServices.memoryDistiller.scheduleDistillation(principalId)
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

    private suspend fun persistAndSchedulePostTurn(
        principalId: String,
        execution: ExecutionResult,
        replyText: String,
        promptTokenCount: Int?,
    ) {
        val spec = execution.spec
        val assembled = execution.assembled
        val sessionId = currentSessionId(principalId)
        val nowMs = runtime.clockMs()
        val convRepo = memoryServices.conversationRepository
        val userMessageId =
            convRepo.appendMessage(
                assistantUserId = principalId,
                turn =
                    ConversationTurnDraft(
                        channel = spec.channel,
                        role = MessageRole.USER,
                        content = spec.userText,
                        estimatedTokens = TokenEstimator.estimateTurn(spec.userText, spec.images.size),
                        sessionId = sessionId,
                        hasImage = spec.images.isNotEmpty(),
                        createdAt = spec.receivedAtEpochMs,
                    ),
            )

        if (promptTokenCount != null && promptTokenCount > 0) {
            if (assembled.estimatedInputTokens > 0) {
                runtime.tokenCalibration.record(assembled.estimatedInputTokens, promptTokenCount)
            }
            convRepo.updateCalibratedTokens(principalId, userMessageId, promptTokenCount)
        }

        val compactTrace = formatCompactToolTrace(execution.traceEntries)

        convRepo.appendMessage(
            assistantUserId = principalId,
            turn =
                ConversationTurnDraft(
                    channel = spec.channel,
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

    private data class ExecutionResult(
        val spec: TurnExecutionSpec,
        val assembled: AssembledContext,
        val traceEntries: List<String>,
        val result: InteractionExecutionResult,
    )

    private data class ScheduledExecutionResult(
        val outcome: ScheduledPromptRunOutcome,
        val toolTrace: String,
    )

    companion object {
        private const val IMAGE_PLACEHOLDER = "[Image attached]"
        private const val MAX_TOOL_TRACE_CHARS = 500
        private const val MAX_TRACKED_SESSIONS = 1024
        private const val PIPELINE_TOOL_TRACE = "pipeline:ok"

        private val logger = LoggerFactory.getLogger(PersonalAssistantEngine::class.java)
    }
}
