package luna.assistant

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import luna.assistant.config.AssistantConfig
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.SqlitePrincipalRepository
import luna.assistant.engine.AssistantEngineRuntime
import luna.assistant.engine.AssistantMemoryServices
import luna.assistant.engine.GeminiAssistantLlmPort
import luna.assistant.engine.PersonalAssistantEngine
import luna.assistant.engine.PrincipalTurnLock
import luna.assistant.line.LineChannelAdapter
import luna.assistant.line.LineMessagingClient
import luna.assistant.line.LineSignatureVerifier
import luna.assistant.mcp.BindingSecretCipher
import luna.assistant.mcp.BuiltinMcpProvisioner
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.GeminiMemoryExtractor
import luna.assistant.memory.GeminiSummaryGenerator
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.assistant.memory.TokenCalibration
import luna.assistant.schedule.AssistantScheduleToolHandler
import luna.assistant.schedule.GeminiPipelineDecisionPort
import luna.assistant.schedule.GeminiSchedulePromptRefiner
import luna.assistant.schedule.ScheduledPipelineExecutor
import luna.assistant.schedule.ScheduledPromptRepository
import luna.assistant.schedule.ScheduledPromptRunner
import luna.assistant.schedule.ScheduledPromptTrigger
import luna.assistant.schedule.SqliteScheduledPromptRepository
import luna.config.EnvReader
import luna.gemini.GeminiDecisionApiClient
import luna.gemini.GeminiEmbeddingClient
import luna.gemini.GeminiHttpClientFactory
import luna.gemini.GeminiInteractionClient
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO as ServerCIO

/** Grouped LINE channel collaborators for [AssistantRuntime]. */
class AssistantLineRuntime(
    val signatureVerifier: LineSignatureVerifier,
    val channelAdapter: LineChannelAdapter,
)

/** Grouped schedule collaborators for [AssistantRuntime]. */
class AssistantScheduleRuntime(
    val repository: ScheduledPromptRepository,
    val runner: ScheduledPromptRunner,
    val toolHandler: AssistantScheduleToolHandler,
)

/**
 * Live composition-root handle holding all resources owned by the Personal Assistant service.
 */
class AssistantRuntime(
    val config: AssistantConfig,
    val database: AssistantDatabase,
    val line: AssistantLineRuntime,
    val engine: PersonalAssistantEngine,
    val schedule: AssistantScheduleRuntime,
    private val backgroundScope: CoroutineScope,
    private val ownedCloseables: List<AutoCloseable>,
) : Closeable {
    override fun close() {
        runCatching { schedule.runner.stopAndDrainBlocking() }
        runCatching { backgroundScope.cancel() }
        ownedCloseables.forEach { closeable ->
            runCatching { closeable.close() }
        }
        runCatching { database.close() }
    }
}

/**
 * Composition root for the standalone Personal Assistant service.
 */
object AssistantBootstrap {
    private val logger = LoggerFactory.getLogger(AssistantBootstrap::class.java)
    private const val DEFAULT_HTTP_TIMEOUT_MS = 30_000L
    private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L

    fun build(
        config: AssistantConfig,
        vecExtensionPath: String? = null,
        startScheduler: Boolean = true,
    ): AssistantRuntime {
        val database =
            AssistantDatabase.connect(
                dbPath = config.dbPath,
                vecExtensionPath = vecExtensionPath,
                embeddingDimensions = AssistantDatabase.DEFAULT_EMBEDDING_DIMENSIONS,
            )
        val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ownedCloseables = mutableListOf<AutoCloseable>()

        try {
            val geminiHttpClient = GeminiHttpClientFactory.create()
            ownedCloseables += geminiHttpClient
            val mcpHttpClientEngine = createServiceHttpClient(allowRedirects = false)
            ownedCloseables += mcpHttpClientEngine
            val lineHttpClient = createServiceHttpClient()
            ownedCloseables += lineHttpClient

            val principalRepository = SqlitePrincipalRepository(database.sqlite)
            val cipher = BindingSecretCipher(config.masterKey)
            val mcpUrlValidator = McpUrlValidator(trustedHosts = config.effectiveTrustedMcpHosts())
            val mcpBindingRepository =
                McpBindingRepository(
                    sqlite = database.sqlite,
                    cipher = cipher,
                    maxBindings = config.maxMcpBindings,
                )
            val httpMcpClient =
                HttpMcpClient(
                    httpClient = mcpHttpClientEngine,
                    urlValidator = mcpUrlValidator,
                )
            val builtinMcpProvisioner =
                if (config.isBuiltinMcpEnabled) {
                    BuiltinMcpProvisioner(
                        endpointUrl = config.builtinMcpUrl,
                        alias = config.builtinMcpAlias,
                        provisionSecret = config.builtinMcpProvisionSecret,
                        httpClient = mcpHttpClientEngine,
                        urlValidator = mcpUrlValidator,
                        principalRepository = principalRepository,
                        mcpBindingRepository = mcpBindingRepository,
                        httpMcpClient = httpMcpClient,
                    )
                } else {
                    null
                }

            val geminiClient = GeminiInteractionClient(httpClient = geminiHttpClient)
            val embeddingClient =
                GeminiEmbeddingClient(
                    httpClient = geminiHttpClient,
                    apiKey = config.geminiApiKey,
                    model = config.embeddingModel,
                    outputDimensionality = AssistantDatabase.DEFAULT_EMBEDDING_DIMENSIONS,
                )
            val conversationRepository = SqliteConversationRepository(database.sqlite)
            val memoryStore = SqlitePersonalMemoryStore(database)
            val summaryGenerator =
                GeminiSummaryGenerator(
                    client = geminiClient,
                    baseUrl = GeminiAssistantLlmPort.DEFAULT_BASE_URL,
                    apiKey = config.geminiApiKey,
                    model = config.geminiModel,
                )
            val rollingSummarizer =
                RollingSummarizer(
                    conversationRepository = conversationRepository,
                    summaryGenerator = summaryGenerator,
                )
            val memoryExtractor =
                GeminiMemoryExtractor(
                    client = geminiClient,
                    baseUrl = GeminiAssistantLlmPort.DEFAULT_BASE_URL,
                    apiKey = config.geminiApiKey,
                    model = config.geminiModel,
                )
            val memoryDistiller =
                MemoryDistiller(
                    conversationRepository = conversationRepository,
                    memoryStore = memoryStore,
                    extractor = memoryExtractor,
                    debounceMs = MemoryDistiller.DEFAULT_DEBOUNCE_MS,
                    scope = backgroundScope,
                )
            val llmPort =
                GeminiAssistantLlmPort(
                    client = geminiClient,
                    apiKey = config.geminiApiKey,
                    baseUrl = GeminiAssistantLlmPort.DEFAULT_BASE_URL,
                )
            val scheduledPromptRepository =
                SqliteScheduledPromptRepository(
                    sqlite = database.sqlite,
                    maxActivePerPrincipal = config.maxScheduledPrompts,
                )
            val runnerRef = AtomicReference<ScheduledPromptTrigger?>(null)
            val schedulePromptRefiner =
                GeminiSchedulePromptRefiner(
                    client = geminiClient,
                    baseUrl = GeminiAssistantLlmPort.DEFAULT_BASE_URL,
                    apiKey = config.geminiApiKey,
                    model = config.geminiModel,
                )
            val decisionHttpClient =
                GeminiHttpClientFactory.create(
                    requestTimeoutMs = GeminiDecisionApiClient.DEFAULT_TIMEOUT_MS,
                    connectTimeoutMs = GeminiDecisionApiClient.DEFAULT_TIMEOUT_MS,
                    socketTimeoutMs = GeminiDecisionApiClient.DEFAULT_TIMEOUT_MS,
                    installContentNegotiation = false,
                )
            ownedCloseables += decisionHttpClient
            val decisionApiClient = GeminiDecisionApiClient(httpClient = decisionHttpClient)
            val pipelineDecisionPort =
                GeminiPipelineDecisionPort(
                    apiClient = decisionApiClient,
                    apiKey = config.geminiApiKey,
                    model = config.decisionModel,
                )
            val scheduledPipelineExecutor =
                ScheduledPipelineExecutor(
                    httpMcpClient = httpMcpClient,
                    decisionPort = pipelineDecisionPort,
                )
            val scheduleToolHandler =
                AssistantScheduleToolHandler(
                    repository = scheduledPromptRepository,
                    defaultTimezone = config.timezone,
                    manualTrigger =
                        ScheduledPromptTrigger {
                            runnerRef.get()?.triggerNow(it) == true
                        },
                    promptRefiner = schedulePromptRefiner,
                )
            val engine =
                PersonalAssistantEngine(
                    config = config,
                    principalRepository = principalRepository,
                    mcpBindingRepository = mcpBindingRepository,
                    httpMcpClient = httpMcpClient,
                    memoryServices =
                        AssistantMemoryServices(
                            memoryStore = memoryStore,
                            conversationRepository = conversationRepository,
                            rollingSummarizer = rollingSummarizer,
                            memoryDistiller = memoryDistiller,
                            embeddingClient = embeddingClient,
                        ),
                    llmPort = llmPort,
                    runtime =
                        AssistantEngineRuntime(
                            backgroundScope = backgroundScope,
                            tokenCalibration = TokenCalibration(),
                            turnLock = PrincipalTurnLock(),
                        ),
                    builtinMcpProvisioner = builtinMcpProvisioner,
                    scheduleToolHandler = scheduleToolHandler,
                    pipelineExecutor = scheduledPipelineExecutor,
                )

            val lineMessagingClient =
                LineMessagingClient(
                    httpClient = lineHttpClient,
                    channelAccessToken = config.lineChannelAccessToken,
                )
            val lineSignatureVerifier = LineSignatureVerifier(channelSecret = config.lineChannelSecret)
            val lineChannelAdapter =
                LineChannelAdapter(
                    turnEngine = engine,
                    messagingClient = lineMessagingClient,
                    dispatchScope = backgroundScope,
                )
            val scheduledPromptRunner =
                ScheduledPromptRunner(
                    repository = scheduledPromptRepository,
                    executor = engine,
                    channelAdapters = mapOf(lineChannelAdapter.channelName to lineChannelAdapter),
                    scope = backgroundScope,
                    pollIntervalMs = config.schedulerPollIntervalSeconds * 1_000L,
                )
            runnerRef.set(scheduledPromptRunner)
            if (startScheduler) {
                scheduledPromptRunner.start()
            }

            return AssistantRuntime(
                config = config,
                database = database,
                line =
                    AssistantLineRuntime(
                        signatureVerifier = lineSignatureVerifier,
                        channelAdapter = lineChannelAdapter,
                    ),
                engine = engine,
                schedule =
                    AssistantScheduleRuntime(
                        repository = scheduledPromptRepository,
                        runner = scheduledPromptRunner,
                        toolHandler = scheduleToolHandler,
                    ),
                backgroundScope = backgroundScope,
                ownedCloseables = ownedCloseables.toList(),
            )
        } catch (t: Throwable) {
            runCatching { backgroundScope.cancel() }
            ownedCloseables.forEach { runCatching { it.close() } }
            runCatching { database.close() }
            throw t
        }
    }

    internal fun shutdownServer(
        stopServer: () -> Unit,
        runtime: AssistantRuntime,
    ) {
        runCatching { stopServer() }.onFailure { logger.warn("Error stopping assistant HTTP server: {}", it.message) }
        runCatching { runtime.close() }.onFailure { logger.warn("Error closing assistant runtime: {}", it.message) }
    }

    /**
     * Builds a service [HttpClient]. The MCP engine must be built with `allowRedirects = false`:
     * every MCP destination is SSRF-validated per request, and following redirects could bounce
     * the client to an unvalidated target.
     */
    private fun createServiceHttpClient(allowRedirects: Boolean = true): HttpClient =
        HttpClient(ClientCIO) {
            followRedirects = allowRedirects
            install(HttpTimeout) {
                requestTimeoutMillis = DEFAULT_HTTP_TIMEOUT_MS
                connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
                socketTimeoutMillis = DEFAULT_HTTP_TIMEOUT_MS
            }
        }
}

/**
 * Standalone entrypoint for the Luna Personal Assistant service.
 */
fun main() {
    val logger = LoggerFactory.getLogger(AssistantBootstrap::class.java)
    val env = EnvReader.load()
    val config = AssistantConfig.fromEnv(env)
    val vecExtensionPath = env.string("SQLITE_VEC_EXTENSION_PATH")

    logger.info(
        "Starting standalone Personal Assistant on port {} (db={}, model={}, vectorExt={})",
        config.port,
        config.dbPath,
        config.geminiModel,
        vecExtensionPath ?: "<none>",
    )

    val runtime = AssistantBootstrap.build(config = config, vecExtensionPath = vecExtensionPath)
    val server =
        embeddedServer(ServerCIO, port = config.port, host = "0.0.0.0") {
            assistantServerModule(
                lineSignatureVerifier = runtime.line.signatureVerifier,
                lineEventDispatcher = runtime.line.channelAdapter,
            )
        }

    Runtime.getRuntime().addShutdownHook(
        Thread {
            logger.info("Shutting down Personal Assistant...")
            AssistantBootstrap.shutdownServer(
                stopServer = { server.stop(1000, 2000) },
                runtime = runtime,
            )
        },
    )

    server.start(wait = true)
}
