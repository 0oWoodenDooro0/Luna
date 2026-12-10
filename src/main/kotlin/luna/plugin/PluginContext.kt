package luna.plugin

import dev.kord.core.Kord
import io.ktor.server.routing.Routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import luna.config.EnvReader
import luna.core.ai.AiTraceRecorder
import luna.core.ai.NoOpAiTraceRecorder
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import java.nio.file.Path

/**
 * The unified runtime boundary injected by Luna Host into each plugin during initialization,
 * providing managed access to Kord, Ktor Routing, the shared [SqliteRuntime], an [InteractionRouter],
 * a plugin-scoped [CoroutineScope], a persistent [dataDir], and typed [EnvReader] configuration.
 */
interface PluginContext {
    val kord: Kord
    val routing: Routing
    val database: Database
    val sqlite: SqliteRuntime
        get() = SqliteRuntime.fromDatabase(database)
    val aiTraceRecorder: AiTraceRecorder
        get() = NoOpAiTraceRecorder
    val env: EnvReader
        get() = EnvReader.of()
    val interactionRouter: InteractionRouter
        get() = InteractionRouter()
    val pluginScope: CoroutineScope
        get() = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val dataDir: Path
        get() = Path.of(".data")
}

/**
 * Default implementation of [PluginContext] backed by capability references and [EnvReader].
 */
class DefaultPluginContext(
    override val kord: Kord,
    override val routing: Routing,
    override val database: Database,
    override val aiTraceRecorder: AiTraceRecorder = NoOpAiTraceRecorder,
    override val env: EnvReader = EnvReader.of(),
    override val interactionRouter: InteractionRouter = InteractionRouter(),
    override val pluginScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    override val dataDir: Path = Path.of(".data"),
    override val sqlite: SqliteRuntime = SqliteRuntime.fromDatabase(database),
) : PluginContext {
    internal fun withPluginScope(scope: CoroutineScope): DefaultPluginContext =
        DefaultPluginContext(
            kord = kord,
            routing = routing,
            database = database,
            aiTraceRecorder = aiTraceRecorder,
            env = env,
            interactionRouter = interactionRouter,
            pluginScope = scope,
            dataDir = dataDir,
            sqlite = sqlite,
        )
}
