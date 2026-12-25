package luna.preview

import dev.socialpeek.SocialPeekClient
import luna.core.Command
import luna.core.JsonLogger
import luna.core.ai.SocialPeekLinkEnricher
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

    var previewService: SocialPreviewService? = null
        private set

    var youtubeApiKey: String? = null
        private set

    var peekClient: SocialPeekClient? = null
        private set

    var linkEnricher: SocialPeekLinkEnricher? = null
        private set

    private var ownsCustomEnricher: Boolean = false

    override suspend fun initialize(context: PluginContext) {
        val storage = PreviewSettingsStorage(context.sqlite)
        settingsStorage = storage

        val apiKey = context.env.string("YOUTUBE_API_KEY")
        this.youtubeApiKey = apiKey

        val command = commandFactory(storage)
        previewCommand = command
        command.register(context.kord)

        context.interactionRouter.registerCommand(command)

        // Test seam: an injected clientFactory owns its own SocialPeekClient, adapted into an
        // enricher this plugin closes on shutdown. Production always adopts the host-owned
        // context.linkEnricher and never constructs a SocialPeekClient or touches SocialPeek.defaultClient.
        val enricher: SocialPeekLinkEnricher =
            if (clientFactory != null) {
                val customClient = requireNotNull(clientFactory.invoke(apiKey))
                this.peekClient = customClient
                ownsCustomEnricher = true
                SocialPeekLinkEnricher.fromClient(customClient)
            } else {
                if (apiKey.isNullOrBlank()) {
                    JsonLogger.log(
                        layer = "PLUGIN",
                        component = "SocialPreviewPlugin",
                        operation = "initialize",
                        data = mapOf("youtubeApiKey" to "not_configured", "mode" to "degraded_oembed"),
                        status = "DEGRADED",
                    )
                }
                this.peekClient = null
                ownsCustomEnricher = false
                context.linkEnricher
            }
        this.linkEnricher = enricher

        val service = SocialPreviewService(settingsStorage = storage, linkEnricher = enricher)
        previewService = service
        service.register(context.kord, scope = context.pluginScope)
    }

    override suspend fun shutdown() {
        // Only close an enricher backed by a plugin-owned client; never close the host-owned one.
        if (ownsCustomEnricher) {
            linkEnricher?.close()
            ownsCustomEnricher = false
        }
    }
}
