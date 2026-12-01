package luna.preview

import dev.socialpeek.SocialPeek
import dev.socialpeek.SocialPeekClient
import luna.core.Command
import luna.core.JsonLogger
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext

/**
 * Luna plugin implementation encapsulating the Social Preview capability.
 * Manages guild preview settings database schema, registers the /preview slash command,
 * and attaches message creation listeners for social media link resolution and preview generation.
 */
class SocialPreviewPlugin(
    private val commandFactory: (PreviewSettingsStorage) -> Command = { PreviewCommand(it) },
    private val clientFactory: ((String?) -> SocialPeekClient)? = null,
) : LunaPlugin {
    override val name: String = "social-preview"

    var settingsStorage: PreviewSettingsStorage? = null
        private set

    var previewCommand: Command? = null
        private set

    var youtubeApiKey: String? = null
        private set

    var peekClient: SocialPeekClient? = null
        private set

    override suspend fun initialize(context: PluginContext) {
        val storage = PreviewSettingsStorage(context.database)
        settingsStorage = storage

        val apiKey = context.env.string("YOUTUBE_API_KEY")
        this.youtubeApiKey = apiKey

        val command = commandFactory(storage)
        previewCommand = command
        command.register(context.kord)

        context.interactionRouter.registerSlashCommand(command.name) { interaction ->
            try {
                command.handle(interaction)
                JsonLogger.log(
                    layer = "COMMAND",
                    component = command.javaClass.simpleName,
                    operation = "handle",
                    data =
                        mapOf(
                            "userId" to interaction.user.id.toString(),
                            "command" to command.name,
                        ),
                )
            } catch (e: Exception) {
                JsonLogger.error(
                    layer = "COMMAND",
                    component = command.javaClass.simpleName,
                    operation = "handle",
                    data =
                        mapOf(
                            "userId" to interaction.user.id.toString(),
                            "command" to command.name,
                        ),
                    errorMessage = e.message,
                )
                throw e
            }
        }

        val client =
            clientFactory?.invoke(apiKey) ?: if (!apiKey.isNullOrBlank()) {
                SocialPeekClient(resolvers = SocialPeekClient.defaultResolvers(youtubeApiKey = apiKey))
            } else {
                JsonLogger.log(
                    layer = "PLUGIN",
                    component = "SocialPreviewPlugin",
                    operation = "initialize",
                    data = mapOf("youtubeApiKey" to "not_configured", "mode" to "degraded_oembed"),
                    status = "DEGRADED",
                )
                SocialPeek.defaultClient
            }
        this.peekClient = client

        SocialPreviewService.register(context.kord, storage, scope = context.pluginScope, peekClient = client)
    }
}
