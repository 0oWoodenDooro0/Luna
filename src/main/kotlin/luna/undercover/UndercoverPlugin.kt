package luna.undercover

import dev.kord.common.entity.Snowflake
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.SelectMenuInteraction
import luna.core.Command
import luna.core.JsonLogger
import luna.plugin.InteractionRouter
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext
import luna.undercover.command.RevealCommand
import luna.undercover.command.UndercoverCommand

/**
 * Luna plugin encapsulating the Undercover party game commands and voting interaction.
 */
class UndercoverPlugin(
    val undercoverCommand: Command = UndercoverCommand(),
    val revealCommand: Command = RevealCommand(),
) : LunaPlugin {
    override val name: String = "undercover"

    override suspend fun initialize(context: PluginContext) {
        val kord = context.kord

        // Register slash commands to context.kord
        undercoverCommand.register(kord)
        revealCommand.register(kord)

        registerSlashCommandRoute(context.interactionRouter, undercoverCommand)
        registerSlashCommandRoute(context.interactionRouter, revealCommand)

        context.interactionRouter.registerSelectMenuPrefix(VOTE_COMPONENT_ID) { interaction ->
            if (interaction.componentId == VOTE_COMPONENT_ID) {
                handleVoteInteraction(interaction)
            }
        }
    }

    private fun registerSlashCommandRoute(
        router: InteractionRouter,
        command: Command,
    ) {
        router.registerSlashCommand(command.name) { interaction ->
            val userId = interaction.user.id.toString()
            val options = interaction.command.options.mapValues { it.value.toString() }
            try {
                command.handle(interaction)
                JsonLogger.log(
                    layer = "COMMAND",
                    component = command.javaClass.simpleName,
                    operation = "handle",
                    data =
                        mapOf(
                            "userId" to userId,
                            "command" to command.name,
                            "options" to options,
                        ),
                )
            } catch (e: Exception) {
                JsonLogger.error(
                    layer = "COMMAND",
                    component = command.javaClass.simpleName,
                    operation = "handle",
                    data =
                        mapOf(
                            "userId" to userId,
                            "command" to command.name,
                            "options" to options,
                        ),
                    errorMessage = e.message,
                )
                throw e
            }
        }
    }

    override suspend fun shutdown() {
        UndercoverManager.activeGames.clear()
    }

    internal suspend fun handleVoteInteraction(interaction: SelectMenuInteraction) {
        val guildId = interaction.data.guildId.value ?: return
        val voterId = interaction.user.id
        val game = UndercoverManager.activeGames[guildId]

        if (game == null) {
            val response = interaction.deferEphemeralResponse()
            response.respond { content = "目前沒有正在進行的遊戲！" }
            return
        }

        if (!game.players.containsKey(voterId)) {
            val response = interaction.deferEphemeralResponse()
            response.respond { content = "你沒有參與這場遊戲，無法投票喔！" }
            return
        }

        val votedUserIdString = interaction.values.firstOrNull() ?: return
        val votedUserId = Snowflake(votedUserIdString)

        game.votes[voterId] = votedUserId
        val votedUserName = game.players[votedUserId] ?: "未知玩家"

        val response = interaction.deferEphemeralResponse()
        response.respond { content = "你已秘密投票給：$votedUserName" }
    }

    companion object {
        const val VOTE_COMPONENT_ID = "undercover_vote"
    }
}
