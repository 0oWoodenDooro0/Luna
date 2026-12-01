package luna.factory

import kotlinx.coroutines.Job
import luna.core.Command
import luna.factory.service.FactoryGameService
import luna.factory.storage.FactoryGameDatabase
import luna.factory.storage.FactoryGameRepository
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext
import org.jetbrains.exposed.v1.jdbc.Database
import java.nio.file.Path

/**
 * Thin Luna plugin adapter for Factory Game.
 * Wires [FactoryGameService], [FactoryCommand], and [FactoryInteractionHandler] onto
 * [PluginContext.interactionRouter], [PluginContext.pluginScope], and [PluginContext.dataDir].
 */
class FactoryGamePlugin(
    val factoryCommand: Command = FactoryCommand(),
    private val databaseOpener: (Path) -> Database = FactoryGameDatabase::open,
    private val serviceBuilder: (Database) -> FactoryGameService = { db ->
        FactoryGameService(FactoryGameRepository(db))
    },
) : LunaPlugin {
    override val name: String = "factory-game"
    override val defaultEnabled: Boolean = false

    internal var gameDatabase: Database? = null
        private set

    internal var gameService: FactoryGameService? = null
        private set

    internal var tickJob: Job? = null
        private set

    private val interactionHandler = FactoryInteractionHandler(serviceProvider = { gameService })

    override suspend fun initialize(context: PluginContext) {
        val dbPath = resolveDatabasePath(context)
        val db = databaseOpener(dbPath)
        gameDatabase = db

        val service = serviceBuilder(db)
        gameService = service
        (factoryCommand as? FactoryCommand)?.bindService(service)

        tickJob = service.startLoop(context.pluginScope)

        factoryCommand.register(context.kord)
        context.interactionRouter.registerSlashCommand(factoryCommand.name) { interaction ->
            factoryCommand.handle(interaction)
        }
        interactionHandler.registerRoutes(context.interactionRouter)
    }

    override suspend fun shutdown() {
        tickJob?.cancel()
        tickJob = null
        gameService?.close()
        gameService = null
    }

    internal fun resolveDatabasePath(context: PluginContext): Path {
        val configured =
            context.env
                .string("FACTORY_GAME_DB_PATH")
                ?.trim()
                .orEmpty()
        return if (configured.isNotEmpty()) {
            Path.of(configured)
        } else {
            context.dataDir.resolve(FactoryGameDatabase.DEFAULT_DB_FILENAME)
        }
    }
}
