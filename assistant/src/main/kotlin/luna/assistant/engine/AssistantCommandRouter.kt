package luna.assistant.engine

import luna.assistant.domain.OutboundReply
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.memory.ConversationRepository
import luna.assistant.memory.PersonalMemoryStore
import luna.assistant.memory.RollingSummarizer
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Deterministic slash-command router for `PersonalAssistantEngine`.
 *
 * Intercepts commands before transcript persistence or LLM calls so control-plane operations
 * (`/help`, `/mcp`, `/memory`, `/history`, `/new`) never pollute conversation history or token budgets.
 */
class AssistantCommandRouter(
    private val publicBaseUrl: String,
    private val mcpBindingRepository: McpBindingRepository,
    private val httpMcpClient: HttpMcpClient,
    private val memoryStore: PersonalMemoryStore,
    private val conversationRepository: ConversationRepository,
    private val rollingSummarizer: RollingSummarizer,
    private val timezone: ZoneId = ZoneId.of("Asia/Taipei"),
    private val onNewSession: (String) -> String = { UUID.randomUUID().toString() },
) {
    /** Routes a slash command for [assistantUserId]. Assumes [rawText] starts with `/`. */
    suspend fun route(
        assistantUserId: String,
        rawText: String,
    ): OutboundReply {
        val trimmed = rawText.trim()
        val parts = trimmed.split(WHITESPACE_REGEX)
        val command = parts.firstOrNull()?.lowercase().orEmpty()
        val args = parts.drop(1)

        return when (command) {
            "/help" -> helpReply()
            "/mcp" -> handleMcp(assistantUserId, args)
            "/memory" -> handleMemory(assistantUserId, args)
            "/history" -> handleHistory(assistantUserId, args)
            "/new" -> handleNewSession(assistantUserId)
            else -> OutboundReply("不支援的指令「$command」。請輸入 /help 查看可用指令。")
        }
    }

    private fun helpReply(): OutboundReply =
        OutboundReply(
            """
            可用指令一覽：
            • /help — 顯示此指令說明
            • /mcp add (或 /mcp bind) — 產生 5 分鐘單次綁定連結，安全新增個人 MCP 伺服器
            • /mcp list — 查看已綁定的 MCP 伺服器（不含密鑰）
            • /mcp toggle <alias> — 啟用或停用指定 MCP 伺服器
            • /mcp remove <alias> — 刪除指定 MCP 伺服器綁定
            • /mcp test <alias> — 測試 MCP 伺服器連線與可用工具
            • /memory list — 查看已儲存的個人長期記憶
            • /memory forget <id或關鍵字> — 刪除指定的個人記憶
            • /history [筆數|關鍵字] — 查看近期對話（預設 10 筆，最多 30 筆）或搜尋歷史紀錄
            • /new — 立即整理目前對話並開啟新話題階段
            """.trimIndent(),
        )

    private suspend fun handleMcp(
        assistantUserId: String,
        args: List<String>,
    ): OutboundReply {
        val subcommand = args.firstOrNull()?.lowercase().orEmpty()
        val targetAlias = args.getOrNull(1)?.trim().orEmpty()
        return when (subcommand) {
            "add", "bind" -> handleMcpAdd(assistantUserId)
            "list" -> handleMcpList(assistantUserId)
            "toggle" -> handleMcpToggle(assistantUserId, targetAlias)
            "remove" -> handleMcpRemove(assistantUserId, targetAlias)
            "test" -> handleMcpTest(assistantUserId, targetAlias)
            else -> OutboundReply("用法：/mcp add | list | toggle <alias> | remove <alias> | test <alias>", isError = true)
        }
    }

    private suspend fun handleMcpAdd(assistantUserId: String): OutboundReply {
        val baseUrl = publicBaseUrl.trim().trimEnd('/')
        if (baseUrl.isEmpty()) {
            return OutboundReply(
                "尚未設定 ASSISTANT_PUBLIC_BASE_URL，無法產生 Magic Link 綁定網址。請聯絡系統管理員完成設定。",
                isError = true,
            )
        }
        val token = mcpBindingRepository.issueMagicLinkToken(assistantUserId)
        return OutboundReply(
            "請於 5 分鐘內開啟以下單次連結完成 MCP 伺服器綁定（請勿在聊天室貼上密鑰）：\n$baseUrl/bind/$token",
        )
    }

    private suspend fun handleMcpList(assistantUserId: String): OutboundReply {
        val bindings = mcpBindingRepository.listBindings(assistantUserId)
        if (bindings.isEmpty()) {
            return OutboundReply("目前尚未綁定任何 MCP 伺服器。可使用 /mcp add 取得綁定連結。")
        }
        val lines =
            bindings.mapIndexed { idx, binding ->
                val status = if (binding.enabled) "啟用" else "停用"
                "${idx + 1}. ${binding.alias} [$status] (${binding.authType.wireName}) - ${binding.endpointUrl}"
            }
        return OutboundReply("已綁定的 MCP 伺服器：\n${lines.joinToString("\n")}")
    }

    private suspend fun handleMcpToggle(
        assistantUserId: String,
        alias: String,
    ): OutboundReply {
        if (alias.isEmpty()) {
            return OutboundReply("請提供要切換的伺服器別名，例如：/mcp toggle ledger", isError = true)
        }
        val existing =
            mcpBindingRepository.listBindings(assistantUserId).firstOrNull { it.alias == alias }
                ?: return OutboundReply("找不到名為「$alias」的 MCP 綁定。", isError = true)
        val nextState = !existing.enabled
        mcpBindingRepository.toggleBinding(assistantUserId, alias, nextState)
        val label = if (nextState) "已啟用" else "已停用"
        return OutboundReply("MCP 伺服器「$alias」$label。")
    }

    private suspend fun handleMcpRemove(
        assistantUserId: String,
        alias: String,
    ): OutboundReply {
        if (alias.isEmpty()) {
            return OutboundReply("請提供要刪除的伺服器別名，例如：/mcp remove ledger", isError = true)
        }
        val existing =
            mcpBindingRepository.listBindings(assistantUserId).firstOrNull { it.alias == alias }
                ?: return OutboundReply("找不到名為「$alias」的 MCP 綁定。", isError = true)
        val deleted = mcpBindingRepository.deleteBinding(assistantUserId, alias)
        if (!deleted) {
            return OutboundReply("找不到名為「$alias」的 MCP 綁定。", isError = true)
        }
        httpMcpClient.evictToken(existing.id)
        return OutboundReply("已移除 MCP 伺服器綁定「$alias」。")
    }

    private suspend fun handleMcpTest(
        assistantUserId: String,
        alias: String,
    ): OutboundReply {
        if (alias.isEmpty()) {
            return OutboundReply("請提供要測試的伺服器別名，例如：/mcp test ledger", isError = true)
        }
        val binding =
            mcpBindingRepository.getBinding(assistantUserId, alias)
                ?: return OutboundReply("找不到名為「$alias」的 MCP 綁定。", isError = true)

        return runCatching { httpMcpClient.listTools(binding) }
            .onFailure { err ->
                logger.warn("status=DEGRADED /mcp test failed for principal={} alias={}: {}", assistantUserId, alias, err.message)
            }.fold(
                onSuccess = { tools ->
                    val preview =
                        tools.take(MAX_PREVIEW_TOOLS).joinToString(", ") { it.name }.let { joined ->
                            if (tools.size > MAX_PREVIEW_TOOLS) "$joined ..." else joined
                        }
                    if (tools.isEmpty()) {
                        OutboundReply("MCP「$alias」連線成功，但目前沒有回報任何工具。")
                    } else {
                        OutboundReply("MCP「$alias」連線成功，共 ${tools.size} 個工具：$preview")
                    }
                },
                onFailure = { err ->
                    OutboundReply("MCP「$alias」連線測試失敗：${err.message ?: "未知錯誤"}", isError = true)
                },
            )
    }

    private suspend fun handleMemory(
        assistantUserId: String,
        args: List<String>,
    ): OutboundReply {
        val subcommand = args.firstOrNull()?.lowercase().orEmpty()
        return when (subcommand) {
            "list" -> {
                val memories = memoryStore.listMemories(assistantUserId, limit = MAX_MEMORY_LIST)
                if (memories.isEmpty()) {
                    return OutboundReply("目前尚未儲存任何個人長期記憶。")
                }
                val lines =
                    memories.map { mem ->
                        "[${mem.id}] (${mem.category}, 重要度 ${mem.importance}) ${mem.content}"
                    }
                OutboundReply("個人長期記憶（共 ${memories.size} 筆）：\n${lines.joinToString("\n")}")
            }

            "forget" -> {
                val query = args.drop(1).joinToString(" ").trim()
                if (query.isEmpty()) {
                    return OutboundReply("請提供記憶 ID 或關鍵字，例如：/memory forget <id或關鍵字>", isError = true)
                }
                if (memoryStore.forgetMemory(assistantUserId, query)) {
                    return OutboundReply("已刪除記憶「$query」。")
                }
                val hits = memoryStore.searchMemories(assistantUserId, query, limit = MAX_FORGET_CANDIDATES)
                when {
                    hits.isEmpty() -> {
                        OutboundReply("找不到符合「$query」的個人記憶。", isError = true)
                    }

                    hits.size == 1 -> {
                        val target = hits.first().memory
                        memoryStore.forgetMemory(assistantUserId, target.id)
                        OutboundReply("已刪除記憶 [${target.id}]：${target.content}")
                    }

                    else -> {
                        val candidates = hits.joinToString("\n") { "• [${it.memory.id}] ${it.memory.content}" }
                        OutboundReply("找到多筆符合的記憶，請改用 /memory forget <id> 指定刪除：\n$candidates")
                    }
                }
            }

            else -> {
                OutboundReply("用法：/memory list | /memory forget <id或關鍵字>", isError = true)
            }
        }
    }

    private suspend fun handleHistory(
        assistantUserId: String,
        args: List<String>,
    ): OutboundReply {
        val rawArg = args.joinToString(" ").trim()
        val countArg = rawArg.toIntOrNull()
        val records =
            when {
                rawArg.isEmpty() -> conversationRepository.listHistory(assistantUserId, DEFAULT_HISTORY_COUNT)
                countArg != null -> conversationRepository.listHistory(assistantUserId, countArg.coerceIn(1, MAX_HISTORY_COUNT))
                else -> conversationRepository.searchHistory(assistantUserId, rawArg, DEFAULT_HISTORY_COUNT)
            }
        if (records.isEmpty()) {
            return OutboundReply("找不到符合的對話紀錄。")
        }
        val lines =
            records.map { record ->
                val ts = HISTORY_TIME_FORMATTER.format(Instant.ofEpochMilli(record.createdAt).atZone(timezone))
                val snippet = record.content.replace('\n', ' ').take(MAX_HISTORY_SNIPPET_CHARS)
                "[$ts] ${record.role.wireName}: $snippet"
            }
        return OutboundReply("對話紀錄（共 ${records.size} 筆）：\n${lines.joinToString("\n")}")
    }

    private suspend fun handleNewSession(assistantUserId: String): OutboundReply {
        val summaryResult = rollingSummarizer.summarize(assistantUserId, keepRecentTurns = 0)
        onNewSession(assistantUserId)
        return when {
            summaryResult.degraded -> {
                OutboundReply("已開啟新話題階段（摘要服務暫時異常，未壓縮的對話紀錄已保留）。")
            }

            summaryResult.performed -> {
                OutboundReply("已整理 ${summaryResult.foldedTurnCount} 則對話並開啟新話題階段。")
            }

            else -> {
                OutboundReply("已開啟新話題階段。")
            }
        }
    }

    companion object {
        private const val DEFAULT_HISTORY_COUNT = 10
        private const val MAX_HISTORY_COUNT = 30
        private const val MAX_MEMORY_LIST = 25
        private const val MAX_FORGET_CANDIDATES = 5
        private const val MAX_PREVIEW_TOOLS = 10
        private const val MAX_HISTORY_SNIPPET_CHARS = 120
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val HISTORY_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
        private val logger = LoggerFactory.getLogger(AssistantCommandRouter::class.java)
    }
}
