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
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext
import java.util.concurrent.atomic.AtomicBoolean

class CurtlyPlugin(
    private val customStorage: UrlStorage? = null,
    private val customService: CurtlyService? = null,
    private val customAuthService: AuthService? = null,
) : LunaPlugin {
    override val name: String = "curtly"

    private val activeGate = AtomicBoolean(false)
    private val routesMounted = AtomicBoolean(false)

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

        // 1. Initialize URL & analytics tables in SQLite via context.sqlite
        val storage = customStorage ?: ExposedUrlStorage(sqlite = context.sqlite, autoCreateTable = true)
        val service = customService ?: CurtlyService(storage = storage, baseUrl = baseUrl, enableAuditMode = true)

        val userStorage = UserStorage(context.sqlite)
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

        context.interactionRouter.registerCommand(shortenCommand, component = "ShortenCommand", includeOptions = true)
        context.interactionRouter.registerCommand(myUrlsCommand, component = "MyUrlsCommand", includeOptions = true)

        // 3. Mount Ktor routing once and gate runtime traffic via activeGate
        activeGate.set(true)
        if (routesMounted.compareAndSet(false, true)) {
            context.routing.curtlyRouting(
                curtlyService = service,
                authService = authService,
                baseUrl = baseUrl,
                redirectUri = redirectUri,
                isEnabled = { activeGate.get() },
            )
        }
    }

    override suspend fun shutdown() {
        activeGate.set(false)
    }
}
