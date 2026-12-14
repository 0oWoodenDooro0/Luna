package luna.core

import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.rest.builder.interaction.boolean
import dev.kord.rest.builder.interaction.string
import dev.kord.rest.builder.interaction.subCommand
import luna.plugin.PluginLoader
import luna.plugin.PluginRuntimeStatus
import luna.plugin.PluginToggleResult

/**
 * Host-level Discord slash command (`/plugin`) allowing authorized Bot Operators
 * (`LUNA_ADMIN_DISCORD_USER_IDS`) to inspect and hot-toggle [luna.plugin.LunaPlugin] modules at runtime.
 */
class PluginCommand(
    private val adminConfig: AdminConfig,
    private val pluginLoader: PluginLoader,
    private val secretRedactor: SecretRedactor = SecretRedactor(redactInlineKeyValues = true),
) : Command {
    override val name: String = "plugin"
    override val description: String = "管理 Luna 外掛的即時啟用與停用狀態（僅限管理員）"

    override suspend fun register(kord: Kord) {
        kord.createGlobalChatInputCommand(name, description) {
            subCommand("list", "查看所有已安裝外掛的目前啟用狀態")
            subCommand("toggle", "即時開啟或關閉指定外掛") {
                string("plugin", "選擇要切換的外掛") {
                    required = true
                    pluginLoader.discoveredPlugins
                        .take(MAX_DISCORD_CHOICES)
                        .forEach { plugin ->
                            choice(plugin.name, plugin.name)
                        }
                }
                boolean("enabled", "是否啟用此外掛") {
                    required = true
                }
            }
        }
    }

    override suspend fun handle(interaction: ChatInputCommandInteraction) {
        val response = interaction.deferEphemeralResponse()
        val userId = interaction.user.id

        if (!adminConfig.isConfigured) {
            JsonLogger.warn(
                layer = "COMMAND",
                component = "PluginCommand",
                operation = "authorize",
                data = mapOf("userId" to userId.toString(), "reason" to "admin_allowlist_unconfigured"),
                message = "Rejected /plugin invocation because LUNA_ADMIN_DISCORD_USER_IDS is not configured",
            )
            response.respond {
                content = "❌ 尚未設定管理員名單（`${AdminConfig.ENV_KEY}`），此指令目前停用。"
            }
            return
        }

        if (!adminConfig.isAdmin(userId)) {
            JsonLogger.warn(
                layer = "COMMAND",
                component = "PluginCommand",
                operation = "authorize",
                data = mapOf("userId" to userId.toString(), "reason" to "not_in_admin_allowlist"),
                message = "Rejected unauthorized /plugin invocation",
            )
            response.respond {
                content = "❌ 你沒有權限執行此管理指令（僅限 Bot Operator）。"
            }
            return
        }

        val subCommand = interaction.command as? SubCommand
        val replyText =
            when (subCommand?.name) {
                "list" -> formatPluginList(pluginLoader.listPluginStatuses())
                "toggle" -> handleToggle(subCommand, operatorId = userId.toString())
                else -> "❌ 未知的子指令，請使用 `/plugin list` 或 `/plugin toggle`。"
            }

        response.respond {
            content = truncateMessage(replyText)
        }
    }

    private suspend fun handleToggle(
        subCommand: SubCommand,
        operatorId: String,
    ): String {
        val pluginName = subCommand.strings["plugin"]?.trim().orEmpty()
        val enabled = subCommand.booleans["enabled"]
        if (pluginName.isEmpty() || enabled == null) {
            return "❌ 請指定外掛名稱與開關狀態。"
        }

        val result = pluginLoader.setPluginEnabled(pluginName, enabled = enabled, updatedBy = operatorId)
        return when (result) {
            is PluginToggleResult.Changed -> {
                JsonLogger.log(
                    layer = "COMMAND",
                    component = "PluginCommand",
                    operation = "toggle",
                    data =
                        mapOf(
                            "userId" to operatorId,
                            "plugin" to result.status.name,
                            "targetEnabled" to enabled,
                            "alreadyInState" to result.alreadyInState,
                            "outcome" to if (result.alreadyInState) "unchanged" else "changed",
                        ),
                )
                if (result.alreadyInState) {
                    val stateLabel = if (result.status.enabled) "啟用" else "停用"
                    "ℹ️ 外掛 **${result.status.name}** 目前已經是${stateLabel}狀態。"
                } else if (result.status.enabled) {
                    "✅ 已即時啟用外掛 **${result.status.name}**（狀態已持久化至 SQLite）。"
                } else {
                    "⏸️ 已即時停用外掛 **${result.status.name}**（已停止監聽與路由並持久化至 SQLite）。"
                }
            }

            is PluginToggleResult.NotFound -> {
                JsonLogger.warn(
                    layer = "COMMAND",
                    component = "PluginCommand",
                    operation = "toggle",
                    data =
                        mapOf(
                            "userId" to operatorId,
                            "plugin" to result.pluginName,
                            "targetEnabled" to enabled,
                            "outcome" to "not_found",
                        ),
                    message = "Operator requested unknown plugin '${result.pluginName}'",
                )
                val available =
                    if (result.availablePlugins.isEmpty()) {
                        "（無）"
                    } else {
                        result.availablePlugins.joinToString(", ") { "`$it`" }
                    }
                "❌ 找不到外掛 `${result.pluginName}`。可用外掛：$available"
            }

            is PluginToggleResult.Failed -> {
                val safeReason = secretRedactor.redact(result.reason).orEmpty().ifBlank { "未知錯誤" }
                JsonLogger.error(
                    layer = "COMMAND",
                    component = "PluginCommand",
                    operation = "toggle",
                    data =
                        mapOf(
                            "userId" to operatorId,
                            "plugin" to result.pluginName,
                            "targetEnabled" to result.targetEnabled,
                            "outcome" to "failed",
                        ),
                    errorMessage = safeReason,
                )
                val actionLabel = if (result.targetEnabled) "啟用" else "停用"
                "❌ 切換外掛 **${result.pluginName}** 為${actionLabel}失敗：$safeReason"
            }
        }
    }

    private fun formatPluginList(statuses: List<PluginRuntimeStatus>): String {
        if (statuses.isEmpty()) {
            return "📦 目前沒有已安裝的外掛。"
        }
        val enabledCount = statuses.count { it.enabled }
        val lines =
            statuses.joinToString("\n") { status ->
                val icon = if (status.enabled) "✅" else "⏸️"
                val label = if (status.enabled) "啟用中" else "已停用"
                val updatedMeta = formatUpdateMetadata(status)
                "- $icon **${status.name}** — $label$updatedMeta"
            }
        return buildString {
            appendLine("🧩 **Luna 外掛狀態（已啟用 $enabledCount / 共 ${statuses.size}）**")
            append(lines)
        }
    }

    private fun formatUpdateMetadata(status: PluginRuntimeStatus): String {
        val updatedAtMs = status.updatedAtEpochMs ?: return "（預設）"
        val epochSec = updatedAtMs / 1000L
        val bySuffix =
            status.updatedBy
                ?.takeIf { it.isNotBlank() }
                ?.let { " by `$it`" }
                .orEmpty()
        return "（最後更新：<t:$epochSec:R>$bySuffix）"
    }

    companion object {
        private const val MAX_DISCORD_CHOICES = 25
        internal const val DISCORD_MESSAGE_MAX_LENGTH = 2000

        internal fun truncateMessage(
            text: String,
            maxLength: Int = DISCORD_MESSAGE_MAX_LENGTH,
        ): String {
            if (text.length <= maxLength) return text
            if (maxLength <= 3) return "...".take(maxLength)
            return text.take(maxLength - 3) + "..."
        }
    }
}
