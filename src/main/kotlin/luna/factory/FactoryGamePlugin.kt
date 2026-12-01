package luna.factory

import luna.core.Command
import luna.factory.storage.FactoryGameDatabase
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext
import org.jetbrains.exposed.v1.jdbc.Database
import java.nio.file.Path

/**
 * Thin Luna plugin adapter for Factory Game.
 * Uses [PluginContext.interactionRouter] and [PluginContext.dataDir] while keeping game domain
 * logic and SQLite persistence isolated in `:libs:factory-game`.
 */
class FactoryGamePlugin(
    val factoryCommand: Command = FactoryCommand(),
    private val databaseOpener: (Path) -> Database = FactoryGameDatabase::open,
) : LunaPlugin {
    override val name: String = "factory-game"
    override val defaultEnabled: Boolean = false

    internal var gameDatabase: Database? = null
        private set

    override suspend fun initialize(context: PluginContext) {
        val dbPath = resolveDatabasePath(context)
        gameDatabase = databaseOpener(dbPath)
        factoryCommand.register(context.kord)
        context.interactionRouter.registerSlashCommand(factoryCommand.name) { interaction ->
            factoryCommand.handle(interaction)
        }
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

    companion object {
        const val PLUGIN_NAME: String = "factory-game"
        const val ENV_DB_PATH: String = "FACTORY_GAME_DB_PATH"
    }
}
