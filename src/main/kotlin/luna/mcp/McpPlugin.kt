package luna.mcp

import luna.core.Command
import luna.core.JsonLogger
import luna.mcp.data.McpClientRepository
import luna.mcp.data.McpWebhookRepository
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext

/**
 * Luna plugin implementing Discord webhook and client management for Model Context Protocol (MCP) integrations.
 */
class McpPlugin(
    private val clientCommandFactory: (McpClientRepository, McpWebhookRepository, String) -> Command = { clientRepo, webhookRepo, baseUrl ->
        McpClientCommand(clientRepo, webhookRepo, baseUrl)
    },
) : LunaPlugin {
    override val name: String = "mcp"

    var clientRepository: McpClientRepository? = null
        private set

    var webhookRepository: McpWebhookRepository? = null
        private set

    var clientCommand: Command? = null
        private set

    override suspend fun initialize(context: PluginContext) {
        val clientRepo = McpClientRepository(context.database)
        clientRepository = clientRepo

        val webhookRepo = McpWebhookRepository(context.database)
        webhookRepository = webhookRepo

        val baseUrl = context.env.string("MCP_PUBLIC_BASE_URL", McpClientCommand.DEFAULT_PUBLIC_BASE_URL)

        val mcpCommand = clientCommandFactory(clientRepo, webhookRepo, baseUrl)
        clientCommand = mcpCommand
        mcpCommand.register(context.kord)

        context.interactionRouter.registerSlashCommand(mcpCommand.name) { interaction ->
            try {
                mcpCommand.handle(interaction)
                JsonLogger.log(
                    layer = "COMMAND",
                    component = mcpCommand.javaClass.simpleName,
                    operation = "handle",
                    data =
                        mapOf(
                            "userId" to interaction.user.id.toString(),
                            "command" to mcpCommand.name,
                        ),
                )
            } catch (e: Exception) {
                JsonLogger.error(
                    layer = "COMMAND",
                    component = mcpCommand.javaClass.simpleName,
                    operation = "handle",
                    data =
                        mapOf(
                            "userId" to interaction.user.id.toString(),
                            "command" to mcpCommand.name,
                        ),
                    errorMessage = e.message,
                )
                throw e
            }
        }
    }
}
