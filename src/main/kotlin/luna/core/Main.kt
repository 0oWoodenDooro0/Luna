package luna.core

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.event.gateway.ReadyEvent
import dev.kord.core.on
import dev.kord.gateway.Intent
import dev.kord.gateway.PrivilegedIntent
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.cookie
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import luna.config.EnvReader
import luna.core.ai.AiTraceConfig
import luna.core.ai.AiTraceRecorder
import luna.core.ai.DefaultSocialPeekLinkEnricher
import luna.core.ai.JsonlAiTraceRecorder
import luna.core.ai.SocialPeekLinkEnricher
import luna.plugin.DefaultPluginContext
import luna.plugin.PluginContext
import luna.plugin.PluginLoader
import luna.plugin.PluginStateStorage
import luna.sqlite.SqliteConfig
import luna.sqlite.SqliteRuntime
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * LunaHost central runtime container and infrastructure orchestrator.
 * Responsible for configuration loading, database connection pooling,
 * Ktor server bootstrapping, Kord bot lifecycle, and plugin discovery.
 */
class LunaHost(
    customConfig: Map<String, Any?>? = null,
    val pluginLoader: PluginLoader = PluginLoader(),
    private val kordFactory: ((String) -> Kord)? = null,
    private val ownerErrorDmSender: (suspend (Snowflake, String) -> Unit)? = null,
    customSqliteRuntime: SqliteRuntime? = null,
    customLinkEnricher: SocialPeekLinkEnricher? = null,
) {
    val env: EnvReader
    val coreConfig: LunaCoreConfig
    val adminConfig: AdminConfig
    val aiTraceConfig: AiTraceConfig
    val aiTraceRecorder: AiTraceRecorder
    val errorNotifyConfig: ErrorNotifyConfig
    val ownerErrorNotifier: OwnerErrorNotifier
    val sqliteRuntime: SqliteRuntime
    val pluginStateStorage: PluginStateStorage
    val linkEnricher: SocialPeekLinkEnricher
    private val ownsSqliteRuntime: Boolean
    private val ownsLinkEnricher: Boolean

    var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null
        private set

    var pluginContext: PluginContext? = null
        private set

    var kord: Kord? = null
        private set

    var interactionRouter: luna.plugin.InteractionRouter? = null
        private set

    private var ownerErrorAppender: OwnerErrorLogbackAppender? = null
    private var previousUncaughtExceptionHandler: Thread.UncaughtExceptionHandler? = null
    private var installedUncaughtExceptionHandler: Thread.UncaughtExceptionHandler? = null
    private var readyListenerJob: Job? = null

    init {
        env =
            if (customConfig != null) {
                EnvReader.of(ConfigLoader.toStringMap(customConfig))
            } else {
                EnvReader.load(auditDrift = false)
            }
        // Fail-fast validation against LunaCoreConfig and AdminConfig data models
        coreConfig = LunaCoreConfig.from(env)
        adminConfig = AdminConfig.from(env)

        aiTraceConfig = AiTraceConfig.from(env)
        aiTraceRecorder = JsonlAiTraceRecorder.fromConfig(aiTraceConfig, env)
        errorNotifyConfig = ErrorNotifyConfig.from(env)
        ownerErrorNotifier =
            OwnerErrorNotifier(
                config = errorNotifyConfig,
                env = env,
                dmSender = ownerErrorDmSender,
            )

        val configuredVecPath =
            env.string("SQLITE_VEC_EXTENSION_PATH") ?: DEFAULT_SQLITE_VEC_EXTENSION_PATH
        sqliteRuntime = customSqliteRuntime ?: initSqliteRuntime(vecExtensionPath = configuredVecPath)
        ownsSqliteRuntime = customSqliteRuntime == null
        pluginStateStorage = PluginStateStorage(sqliteRuntime)
        linkEnricher = customLinkEnricher ?: DefaultSocialPeekLinkEnricher(youtubeApiKey = env.string("YOUTUBE_API_KEY"))
        ownsLinkEnricher = customLinkEnricher == null

        // Temporarily attach appender during init audit so pre-ReadyEvent [CONFIG_DRIFT] alerts
        // are captured and buffered without leaving a dangling appender if start() is not called.
        attachOwnerErrorAppender()
        try {
            val rawConfig = env.toMap()
            // Run startup drift audit to fail fast on missing required variables and report drift
            ConfigLoader.auditDrift(rawConfig)
            // Startup audit log emitting active configuration with secrets masked
            ConfigLoader.auditLog(rawConfig)
        } catch (t: Throwable) {
            runBlocking { ownerErrorNotifier.flushAndClose() }
            if (ownsSqliteRuntime) {
                sqliteRuntime.shutdown()
            }
            if (ownsLinkEnricher) {
                runCatching { linkEnricher.close() }.onFailure { e ->
                    System.err.println("Error during SocialPeekLinkEnricher cleanup: ${e.message}")
                }
            }
            throw t
        } finally {
            detachOwnerErrorAppender()
        }
    }

    @OptIn(PrivilegedIntent::class)
    suspend fun start(loginKord: Boolean = true): PluginContext {
        attachOwnerErrorAppender()
        installUncaughtExceptionHandler()

        // 1. Initialize Ktor embeddedServer (port, session cookie)
        val serverPort = coreConfig.port

        val ktorServer =
            embeddedServer(Netty, port = serverPort, host = "0.0.0.0") {
                install(Sessions) {
                    cookie<UserSession>("LUNA_SESSION")
                }
            }
        this.server = ktorServer
        val routing = ktorServer.application.routing { }

        try {
            ktorServer.start(wait = false)
        } catch (e: Exception) {
            System.err.println("⚠️ Ktor HTTP 伺服器啟動失敗（Port $serverPort 可能已被占用）：${e.message}")
        }

        // 2. Initialize Kord client with token
        val token = coreConfig.botToken
        val kordClient =
            if (kordFactory != null) {
                kordFactory.invoke(token)
            } else {
                Kord(token)
            }
        this.kord = kordClient
        ownerErrorNotifier.bindKord(kordClient)
        registerReadyListener(kordClient)

        // 3. Build DefaultPluginContext providing kord, routing, sqlite, interaction router, data dir, and EnvReader
        val interactionRouter = luna.plugin.InteractionRouter()
        interactionRouter.attachTo(kordClient)
        this.interactionRouter = interactionRouter
        val context =
            DefaultPluginContext(
                kord = kordClient,
                routing = routing,
                sqlite = sqliteRuntime,
                aiTraceRecorder = aiTraceRecorder,
                env = env,
                interactionRouter = interactionRouter,
                dataDir =
                    java.nio.file.Path
                        .of(".data"),
                linkEnricher = linkEnricher,
            )
        this.pluginContext = context

        // 4. Discover and initialize enabled plugins via PluginStateStorage and start them
        pluginLoader.initializePlugins(context, pluginStateStorage, interactionRouter)
        pluginLoader.startPlugins()

        // 5. Register host-level /plugin administrative command (always active regardless of plugin states)
        val pluginCommand =
            PluginCommand(
                adminConfig = adminConfig,
                pluginLoader = pluginLoader,
                secretRedactor = SecretRedactor.fromConfig(env.toMap(), redactInlineKeyValues = true),
            )
        runCatching {
            pluginCommand.register(kordClient)
        }.onFailure { e ->
            JsonLogger.log(
                layer = "PLUGIN",
                component = "LunaHost",
                operation = "registerPluginCommand",
                data = mapOf("warning" to (e.message ?: "Could not register /plugin slash command")),
                status = "DEGRADED",
            )
        }
        interactionRouter.registerCommand(pluginCommand, component = "PluginCommand", includeOptions = true)

        // 6. Register JVM shutdown hook calling PluginLoader.shutdownPlugins()
        registerShutdownHook()

        // 7. Login to Kord gateway if requested
        if (loginKord) {
            kordClient.login {
                @OptIn(PrivilegedIntent::class)
                intents += Intent.MessageContent
            }
        }

        return context
    }

    suspend fun shutdown() {
        try {
            readyListenerJob?.cancel()
            readyListenerJob = null
        } catch (_: Exception) {
        }
        try {
            pluginLoader.shutdownPlugins()
        } catch (e: Exception) {
            System.err.println("Error during plugin shutdown: ${e.message}")
        }
        if (ownsLinkEnricher) {
            try {
                linkEnricher.close()
            } catch (e: Exception) {
                System.err.println("Error during SocialPeekLinkEnricher shutdown: ${e.message}")
            }
        }
        try {
            aiTraceRecorder.flushAndClose()
        } catch (e: Exception) {
            System.err.println("Error during AI trace flush: ${e.message}")
        }
        detachOwnerErrorAppender()
        restoreUncaughtExceptionHandler()
        try {
            ownerErrorNotifier.bindKord(null)
            ownerErrorNotifier.flushAndClose()
        } catch (e: Exception) {
            System.err.println("Error during OwnerErrorNotifier flush: ${e.message}")
        }
        try {
            server?.stop(1000, 2000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
        if (ownsSqliteRuntime) {
            try {
                sqliteRuntime.shutdown()
            } catch (e: Exception) {
                System.err.println("Error during SQLite runtime shutdown: ${e.message}")
            }
        }
    }

    private fun attachOwnerErrorAppender() {
        val loggerContext = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
        val rootLogger = loggerContext.getLogger(Logger.ROOT_LOGGER_NAME)
        rootLogger.detachAppender(OwnerErrorLogbackAppender.APPENDER_NAME)

        val appender =
            OwnerErrorLogbackAppender(ownerErrorNotifier).apply {
                context = loggerContext
                name = OwnerErrorLogbackAppender.APPENDER_NAME
                start()
            }
        rootLogger.addAppender(appender)
        ownerErrorAppender = appender
    }

    private fun detachOwnerErrorAppender() {
        val appender = ownerErrorAppender ?: return
        ownerErrorAppender = null
        runCatching {
            val loggerContext = LoggerFactory.getILoggerFactory() as? LoggerContext
            loggerContext?.getLogger(Logger.ROOT_LOGGER_NAME)?.detachAppender(appender)
            appender.stop()
        }
    }

    private fun installUncaughtExceptionHandler() {
        if (installedUncaughtExceptionHandler != null) return
        val uncaughtLogger = LoggerFactory.getLogger("luna.core.UncaughtException")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val handler =
            Thread.UncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    uncaughtLogger.error(
                        "Uncaught exception in thread '{}': {}",
                        thread.name,
                        throwable.message ?: throwable::class.simpleName ?: "Unknown error",
                        throwable,
                    )
                }
                if (previous != null && previous !== installedUncaughtExceptionHandler) {
                    previous.uncaughtException(thread, throwable)
                }
            }
        previousUncaughtExceptionHandler = previous
        installedUncaughtExceptionHandler = handler
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    private fun restoreUncaughtExceptionHandler() {
        val installed = installedUncaughtExceptionHandler ?: return
        val previous = previousUncaughtExceptionHandler
        installedUncaughtExceptionHandler = null
        previousUncaughtExceptionHandler = null
        if (Thread.getDefaultUncaughtExceptionHandler() === installed) {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    private fun registerReadyListener(kordClient: Kord) {
        val hasValidContext =
            runCatching {
                kordClient.coroutineContext.fold(true) { acc, _ -> acc }
            }.getOrDefault(false)
        if (!hasValidContext) return

        runCatching {
            readyListenerJob =
                kordClient.on<ReadyEvent> {
                    ownerErrorNotifier.onReady()
                }
        }
    }

    private fun registerShutdownHook() {
        Runtime.getRuntime().addShutdownHook(
            Thread {
                runBlocking {
                    shutdown()
                }
            },
        )
    }

    companion object {
        const val DEFAULT_SQLITE_VEC_EXTENSION_PATH = SqliteConfig.DEFAULT_VEC_EXTENSION_PATH

        fun initSqliteRuntime(
            dbPath: String = ".data/luna.db",
            vecExtensionPath: String? = DEFAULT_SQLITE_VEC_EXTENSION_PATH,
            maxReaders: Int = SqliteConfig.DEFAULT_MAX_READERS,
        ): SqliteRuntime =
            SqliteRuntime.open(
                SqliteConfig(
                    dbPath = dbPath,
                    maxReaders = maxReaders,
                    vecExtensionPath = vecExtensionPath,
                ),
            )

        fun loadConfig(): Map<String, Any?> = ConfigLoader.loadConfig()
    }
}

@OptIn(PrivilegedIntent::class)
suspend fun main(args: Array<String>) {
    if (EnvSyncCli.handleCli(args)) {
        return
    }
    LunaHost().start()
}

@OptIn(PrivilegedIntent::class)
suspend fun main() {
    main(emptyArray())
}
