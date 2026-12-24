package luna.assistant.engine

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpToolCatalog
import luna.assistant.memory.AssistantMemoryToolHandler
import luna.assistant.memory.MemoryToolResult
import luna.assistant.schedule.AssistantScheduleToolHandler
import luna.assistant.schedule.ScheduleOwner
import luna.assistant.schedule.ScheduleToolCapability
import luna.assistant.schedule.ScheduleToolResult
import luna.assistant.schedule.ToolPolicyDecision
import luna.assistant.schedule.UnattendedToolPolicy
import luna.gemini.AiTraceFailureCategory
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionTool
import luna.gemini.ToolExecutionOutcome
import org.slf4j.LoggerFactory

/**
 * Centralizes Gemini function-tool declarations and dispatch for [PersonalAssistantEngine] across
 * built-in memory tools, optional schedule management tools, and per-principal MCP tools.
 *
 * During scheduled runs (`enforceUnattendedPolicy = true`), schedule tools are omitted and
 * [UnattendedToolPolicy] is enforced on both declarations and every invoked tool call.
 */
internal class AssistantToolDispatcher(
    private val memoryToolHandler: AssistantMemoryToolHandler,
    private val httpMcpClient: HttpMcpClient,
    private val scheduleToolHandler: AssistantScheduleToolHandler?,
) {
    fun buildInteractiveTools(mcpCatalog: McpToolCatalog): List<GeminiInteractionTool> =
        memoryToolHandler.toolDeclarations() +
            scheduleToolHandler?.toolDeclarations().orEmpty() +
            mcpCatalog.geminiTools

    fun buildScheduledTools(mcpCatalog: McpToolCatalog): List<GeminiInteractionTool> =
        (memoryToolHandler.toolDeclarations() + mcpCatalog.geminiTools).filter { tool ->
            val name = tool.name ?: return@filter false
            isAllowedScheduledTool(name, mcpCatalog.resolve(name)?.originalToolName)
        }

    fun hasAllowedToolFamily(
        mcpCatalog: McpToolCatalog,
        prefix: String,
        enforceUnattendedPolicy: Boolean,
    ): Boolean {
        if (!enforceUnattendedPolicy) return mcpCatalog.hasToolFamily(prefix)
        return mcpCatalog.geminiTools.any { tool ->
            val name = tool.name ?: return@any false
            val original = mcpCatalog.resolve(name)?.originalToolName ?: return@any false
            original.trim().startsWith(prefix) && isAllowedScheduledTool(name, original)
        }
    }

    private fun isAllowedScheduledTool(
        exposedName: String,
        originalName: String?,
    ): Boolean =
        UnattendedToolPolicy.isToolAllowedInDeclarations(exposedName) &&
            (originalName == null || UnattendedToolPolicy.isToolAllowedInDeclarations(originalName))

    suspend fun execute(
        principalId: String,
        mcpCatalog: McpToolCatalog,
        call: GeminiInteractionFunctionCall,
        traceEntries: MutableList<String>,
        scheduleOwner: ScheduleOwner? = null,
        enforceUnattendedPolicy: Boolean = false,
    ): ToolExecutionOutcome {
        if (enforceUnattendedPolicy) {
            val originalName = mcpCatalog.resolve(call.name)?.originalToolName
            val decision = UnattendedToolPolicy.evaluateCall(call.name, originalName, call.arguments)
            if (decision is ToolPolicyDecision.Blocked) {
                logger.warn(
                    "status=DEGRADED unattended tool call blocked for principal={} tool={}: {}",
                    principalId,
                    call.name,
                    decision.reason,
                )
                traceEntries.add("${call.name}:blocked")
                return ToolExecutionOutcome.Result(
                    buildJsonObject {
                        put("isError", true)
                        put("blocked", true)
                        put("error", decision.reason)
                    },
                )
            }
        }

        if (call.name in MEMORY_TOOL_NAMES) {
            return executeMemoryTool(principalId, call, traceEntries)
        }

        if (call.name in SCHEDULE_TOOL_NAMES && !enforceUnattendedPolicy && scheduleToolHandler != null && scheduleOwner != null) {
            val availableTools =
                buildScheduledTools(mcpCatalog).mapNotNull { tool ->
                    tool.name?.let { name -> ScheduleToolCapability(name = name, description = tool.description.orEmpty()) }
                }
            return executeScheduleTool(call, scheduleOwner, scheduleToolHandler, availableTools, traceEntries)
        }

        return executeMcpTool(principalId, mcpCatalog, call, traceEntries)
    }

    private suspend fun executeMemoryTool(
        principalId: String,
        call: GeminiInteractionFunctionCall,
        traceEntries: MutableList<String>,
    ): ToolExecutionOutcome =
        when (val result = memoryToolHandler.execute(call.name, call.arguments, principalId)) {
            is MemoryToolResult.Success -> {
                traceEntries.add("${call.name}:ok")
                ToolExecutionOutcome.Result(result.payload)
            }

            is MemoryToolResult.Failure -> {
                traceEntries.add("${call.name}:err")
                ToolExecutionOutcome.Result(buildJsonObject { put("error", result.message) })
            }
        }

    private suspend fun executeScheduleTool(
        call: GeminiInteractionFunctionCall,
        owner: ScheduleOwner,
        handler: AssistantScheduleToolHandler,
        availableTools: List<ScheduleToolCapability>,
        traceEntries: MutableList<String>,
    ): ToolExecutionOutcome =
        when (val result = handler.execute(call.name, call.arguments, owner, availableTools)) {
            is ScheduleToolResult.Success -> {
                traceEntries.add("${call.name}:ok")
                ToolExecutionOutcome.Result(result.payload)
            }

            is ScheduleToolResult.Failure -> {
                traceEntries.add("${call.name}:err")
                ToolExecutionOutcome.Result(buildJsonObject { put("error", result.message) })
            }
        }

    private suspend fun executeMcpTool(
        principalId: String,
        mcpCatalog: McpToolCatalog,
        call: GeminiInteractionFunctionCall,
        traceEntries: MutableList<String>,
    ): ToolExecutionOutcome {
        val target =
            mcpCatalog.resolve(call.name)
                ?: return ToolExecutionOutcome.Abort(
                    message = "Unauthorized or unknown tool '${call.name}' for principal",
                    failureCategory = AiTraceFailureCategory.PARSE_ERROR,
                )

        return runCatching {
            httpMcpClient.callTool(target.binding, target.originalToolName, call.arguments)
        }.onFailure { err ->
            if (err is CancellationException) throw err
            logger.warn(
                "status=DEGRADED MCP callTool failed for principal={} tool={}: {}",
                principalId,
                call.name,
                err.message,
            )
        }.fold(
            onSuccess = { res ->
                traceEntries.add("${call.name}:${if (res.isError) "err" else "ok"}")
                val truncated = res.text.length > MAX_TOOL_RESULT_CHARS
                ToolExecutionOutcome.Result(
                    buildJsonObject {
                        put("isError", res.isError)
                        put("text", if (truncated) res.text.take(MAX_TOOL_RESULT_CHARS) else res.text)
                        if (truncated) {
                            put("truncated", true)
                            put("originalLength", res.text.length)
                        }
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

    companion object {
        private const val MAX_TOOL_RESULT_CHARS = 32_000

        private val MEMORY_TOOL_NAMES =
            setOf(
                AssistantMemoryToolHandler.TOOL_MEMORY_SAVE,
                AssistantMemoryToolHandler.TOOL_MEMORY_SEARCH,
                AssistantMemoryToolHandler.TOOL_MEMORY_FORGET,
                AssistantMemoryToolHandler.TOOL_HISTORY_SEARCH,
            )

        private val SCHEDULE_TOOL_NAMES =
            setOf(
                AssistantScheduleToolHandler.TOOL_SCHEDULE_CREATE,
                AssistantScheduleToolHandler.TOOL_SCHEDULE_LIST,
                AssistantScheduleToolHandler.TOOL_SCHEDULE_UPDATE,
                AssistantScheduleToolHandler.TOOL_SCHEDULE_DELETE,
                AssistantScheduleToolHandler.TOOL_SCHEDULE_RUN_NOW,
            )

        private val logger = LoggerFactory.getLogger(AssistantToolDispatcher::class.java)
    }
}
