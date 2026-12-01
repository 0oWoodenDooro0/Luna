package luna.curtly

import luna.core.AuthService
import luna.core.Command
import luna.core.HttpDiscordOAuthClient
import luna.core.JsonLogger
import luna.core.UserStorage
import luna.curtly.adapter.MyUrlsCommand
import luna.curtly.adapter.ShortenCommand
import luna.curtly.adapter.curtlyRouting
import luna.curtly.engine.CurtlyService
import luna.curtly.engine.ExposedUrlStorage
import luna.curtly.engine.UrlStorage
import luna.plugin.InteractionRouter
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext

class CurtlyPlugin(
    private val customStorage: UrlStorage? = null,
    private val customService: CurtlyService? = null,
    private val customAuthService: AuthService? = null,
) : LunaPlugin {
    override val name: String = "curtly"

    override suspend fun initialize(context: PluginContext) {
        val rawBaseUrl = context.env.string("BASE_URL", "http://localhost:8080/s/")

        val baseUrl =
            if (!rawBaseUrl.contains("/s")) {
                if (rawBaseUrl.endsWith("/")) "${rawBaseUrl}s/" else "$rawBaseUrl/s/"
            } else {
                rawBaseUrl
            }

        val redirectUri = context.env.string("DISCORD_REDIRECT_URI")

        val discordClientId = context.env.string("DISCORD_CLIENT_ID", "")

        val discordClientSecret = context.env.string("DISCORD_CLIENT_SECRET", "")

        // 1. Initialize URL & analytics tables in SQLite via context.database
        val storage = customStorage ?: ExposedUrlStorage(database = context.database, autoCreateTable = true)
        val service = customService ?: CurtlyService(storage = storage, baseUrl = baseUrl, enableAuditMode = true)

        val userStorage = UserStorage(context.database)
        val oauthClient = HttpDiscordOAuthClient(clientId = discordClientId, clientSecret = discordClientSecret)
        val authService = customAuthService ?: AuthService(userStorage, discordOAuthClient = oauthClient)

        // 2. Register /shorten and /myurls commands via context.kord
        val shortenCommand = ShortenCommand(service)
        val myUrlsCommand = MyUrlsCommand(service, baseUrl)

        try {
            shortenCommand.register(context.kord)
            myUrlsCommand.register(context.kord)
        } catch (e: Exception) {
            JsonLogger.log(
                layer = "PLUGIN",
                component = "CurtlyPlugin",
                operation = "registerCommands",
                data = mapOf("warning" to (e.message ?: "Could not register Kord slash commands")),
                status = "SKIPPED",
            )
        }

        registerSlashCommandRoute(context.interactionRouter, shortenCommand, "ShortenCommand")
        registerSlashCommandRoute(context.interactionRouter, myUrlsCommand, "MyUrlsCommand")

        // 3. Mount Ktor routing (/s/{key} redirect, /api/shorten, dashboard, OAuth) via context.routing
        context.routing.curtlyRouting(
            curtlyService = service,
            authService = authService,
            baseUrl = baseUrl,
            redirectUri = redirectUri,
        )
    }

    private fun registerSlashCommandRoute(
        router: InteractionRouter,
        command: Command,
        componentName: String,
    ) {
        router.registerSlashCommand(command.name) { interaction ->
            val userId = interaction.user.id.toString()
            val options = interaction.command.options.mapValues { it.value.toString() }
            try {
                command.handle(interaction)
                JsonLogger.log(
                    layer = "COMMAND",
                    component = componentName,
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
                    component = componentName,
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
}
