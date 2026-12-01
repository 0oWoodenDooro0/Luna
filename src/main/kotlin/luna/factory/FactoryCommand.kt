package luna.factory

import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.respondEphemeral
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.rest.builder.interaction.string
import dev.kord.rest.builder.interaction.subCommand
import luna.core.Command
import luna.factory.docs.MachineDocCatalog

/**
 * Slash command entrypoint (`/factory`) for Factory Game.
 * Exposes `/factory docs [machine]` backed by [MachineDocCatalog].
 */
class FactoryCommand : Command {
    override val name: String = COMMAND_NAME
    override val description: String = "行星開荒自動工廠（Factory Game）指令與機器文件"

    override suspend fun register(kord: Kord) {
        kord.createGlobalChatInputCommand(name, description) {
            subCommand(SUBCOMMAND_DOCS, "查詢各機器與基地設施的規格與 Lua 模組 API 文件") {
                string(OPTION_MACHINE, "機器名稱或 ID（留空顯示所有機器清單）") {
                    required = false
                    MachineDocCatalog.all.forEach { doc ->
                        choice(doc.displayName, doc.id)
                    }
                }
            }
        }
    }

    override suspend fun handle(interaction: ChatInputCommandInteraction) {
        val subCommand = interaction.command as? SubCommand
        val responseText =
            when (subCommand?.name) {
                SUBCOMMAND_DOCS -> resolveDocsResponse(subCommand.strings[OPTION_MACHINE])
                else -> "未知的子指令，請使用 `/factory docs` 查看機器文件。"
            }
        interaction.respondEphemeral {
            content = responseText
        }
    }

    internal fun resolveDocsResponse(machineQuery: String?): String {
        val query = machineQuery?.trim().orEmpty()
        if (query.isEmpty()) {
            return MachineDocCatalog.listOverviewForDiscord()
        }
        val doc = MachineDocCatalog.findByIdOrAlias(query)
        if (doc == null) {
            val validIds = MachineDocCatalog.all.joinToString("、") { "`${it.id}`" }
            return "找不到機器「$query」。可查詢的機器 ID：$validIds。"
        }
        return MachineDocCatalog.formatForDiscord(doc)
    }

    companion object {
        const val COMMAND_NAME: String = "factory"
        const val SUBCOMMAND_DOCS: String = "docs"
        const val OPTION_MACHINE: String = "machine"
    }
}
