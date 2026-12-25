package luna.plugin

import dev.kord.core.Kord
import io.ktor.server.routing.Routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import luna.config.EnvReader
import luna.core.ai.AiTraceRecorder
import luna.core.ai.DefaultSocialPeekLinkEnricher
import luna.core.ai.NoOpAiTraceRecorder
import luna.core.ai.SocialPeekLinkEnricher
import luna.sqlite.SqliteRuntime
import java.nio.file.Path

/**
 * The unified runtime boundary injected by Luna Host into each plugin during initialization,
 * providing managed access to Kord, Ktor Routing, the shared [SqliteRuntime], an [InteractionRegistrar],
 * a plugin-scoped [CoroutineScope], a persistent [dataDir], the host-owned [SocialPeekLinkEnricher],
 * and typed [EnvReader] configuration.
 */
interface PluginContext {
    val kord: Kord
    val routing: Routing
    val sqlite: SqliteRuntime
    val aiTraceRecorder: AiTraceRecorder
        get() = NoOpAiTraceRecorder
    val env: EnvReader
        get() = EnvReader.of()
    val interactionRouter: InteractionRegistrar
        get() = InteractionRouter()
    val pluginScope: CoroutineScope
        get() = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val dataDir: Path
        get() = Path.of(".data")
    val linkEnricher: SocialPeekLinkEnricher
        get() = DefaultSocialPeekLinkEnricher(youtubeApiKey = env.string("YOUTUBE_API_KEY"))
}

/**
 * Default implementation of [PluginContext] backed by capability references and [EnvReader].
 */
class DefaultPluginContext(
    override val kord: Kord,
    override val routing: Routing,
    override val sqlite: SqliteRuntime,
    override val aiTraceRecorder: AiTraceRecorder = NoOpAiTraceRecorder,
    override val env: EnvReader = EnvReader.of(),
    override val interactionRouter: InteractionRegistrar = InteractionRouter(),
    override val pluginScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    override val dataDir: Path = Path.of(".data"),
    override val linkEnricher: SocialPeekLinkEnricher =
        DefaultSocialPeekLinkEnricher(youtubeApiKey = env.string("YOUTUBE_API_KEY")),
) : PluginContext {
    internal fun withPluginScope(scope: CoroutineScope): DefaultPluginContext = forPlugin(scope = scope, scopedRouter = interactionRouter)

    internal fun forPlugin(
        scope: CoroutineScope,
        scopedRouter: InteractionRegistrar,
    ): DefaultPluginContext =
        DefaultPluginContext(
            kord = kord,
            routing = routing,
            sqlite = sqlite,
            aiTraceRecorder = aiTraceRecorder,
            env = env,
            interactionRouter = scopedRouter,
            pluginScope = scope,
            dataDir = dataDir,
            linkEnricher = linkEnricher,
        )
}
