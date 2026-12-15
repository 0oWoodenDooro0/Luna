package luna.mcp.server

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import luna.ledger.LedgerDatabase
import luna.ledger.LedgerRepository
import luna.ledger.LedgerService
import luna.mcp.data.McpClientRepository
import luna.mcp.data.McpDatabase
import luna.mcp.data.McpWebhookRepository
import luna.portfolio.PortfolioDatabase
import luna.portfolio.PortfolioRepository
import luna.portfolio.PortfolioService
import luna.sqlite.SqliteRuntime
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.time.ZoneId
import kotlin.system.exitProcess

object McpServerMain {
    private val logger = LoggerFactory.getLogger(McpServerMain::class.java)

    internal data class ServerPluginsHandle(
        val plugins: List<McpServerPlugin>,
        val ledgerSqlite: SqliteRuntime? = null,
        val portfolioSqlite: SqliteRuntime? = null,
    ) : Closeable {
        override fun close() {
            runCatching { portfolioSqlite?.shutdown() }
            runCatching { ledgerSqlite?.shutdown() }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "client") {
            val exitCode =
                try {
                    val config = McpServerConfig.load()
                    runClientCli(args, config.dbPath)
                } catch (t: Throwable) {
                    logger.error("Failed to run MCP client CLI: {}", t.message, t)
                    McpClientCli.EXIT_FAILURE
                }
            exitProcess(exitCode)
        }

        val config =
            try {
                McpServerConfig.load()
            } catch (e: Exception) {
                logger.error("Failed to load MCP server configuration: {}", e.message)
                throw e
            }

        config.auditLog(logger)

        logger.info("Starting standalone MCP server on port {} with database path {}", config.port, config.dbPath)

        val mcpSqlite = McpDatabase.connect(config.dbPath)
        val repository = McpWebhookRepository(mcpSqlite)
        val clientRepository = McpClientRepository(mcpSqlite)
        val broadcaster = DiscordWebhookBroadcaster(repository)
        val authConfig = config.toOAuthConfig()

        logger.info(
            "MCP server publicBaseUrl={}",
            authConfig.publicBaseUrl,
        )

        val pluginsHandle =
            try {
                buildServerPlugins(config, broadcaster, repository)
            } catch (t: Throwable) {
                runCatching { mcpSqlite.shutdown() }
                throw t
            }

        val server =
            embeddedServer(CIO, port = config.port, host = "0.0.0.0") {
                mcpServerModule(
                    broadcaster = broadcaster,
                    authConfig = authConfig,
                    clientRepository = clientRepository,
                    plugins = pluginsHandle.plugins,
                    internalProvisionSecret = config.internalProvisionSecret,
                )
            }

        Runtime.getRuntime().addShutdownHook(
            Thread {
                logger.info("Shutting down MCP server...")
                shutdownServer(
                    stopServer = { server.stop(1000, 2000) },
                    mcpSqlite = mcpSqlite,
                    ledgerSqlite = pluginsHandle.ledgerSqlite,
                    portfolioSqlite = pluginsHandle.portfolioSqlite,
                )
            },
        )

        server.start(wait = true)
    }

    internal fun runClientCli(
        args: Array<String>,
        dbPath: String,
    ): Int {
        val sqlite = McpDatabase.connect(dbPath)
        try {
            val clientRepository = McpClientRepository(sqlite)
            val tokenProvider = McpOAuthProvider(clientRepository = clientRepository)
            val cli =
                McpClientCli(clientRepository) { clientId ->
                    tokenProvider.revokeClientTokens(clientId)
                }
            return runBlocking { cli.execute(args.drop(1).toList(), System.out, System.err) }
        } finally {
            sqlite.shutdown()
        }
    }

    internal fun shutdownServer(
        stopServer: () -> Unit,
        mcpSqlite: SqliteRuntime,
        ledgerSqlite: SqliteRuntime?,
        portfolioSqlite: SqliteRuntime? = null,
    ) {
        try {
            stopServer()
        } finally {
            runCatching { portfolioSqlite?.shutdown() }
                .onFailure { logger.warn("Failed to shut down portfolio SqliteRuntime cleanly", it) }
            runCatching { ledgerSqlite?.shutdown() }
                .onFailure { logger.warn("Failed to shut down ledger SqliteRuntime cleanly", it) }
            runCatching { mcpSqlite.shutdown() }
                .onFailure { logger.warn("Failed to shut down MCP SqliteRuntime cleanly", it) }
        }
    }

    internal fun buildServerPlugins(
        config: McpServerConfig,
        broadcaster: DiscordWebhookBroadcaster,
        repository: McpWebhookRepository,
    ): ServerPluginsHandle {
        var ledgerSqlite: SqliteRuntime? = null
        var portfolioSqlite: SqliteRuntime? = null
        val plugins =
            try {
                buildList<McpServerPlugin> {
                    add(DiscordWebhookPlugin(broadcaster, repository))
                    if (config.ledgerEnabled) {
                        logger.info(
                            "Enabling LedgerPlugin with dbPath={} currency={} timezone={}",
                            config.ledgerDbPath,
                            config.ledgerDefaultCurrency,
                            config.ledgerTimezone,
                        )
                        val openedLedger = LedgerDatabase.connect(config.ledgerDbPath)
                        ledgerSqlite = openedLedger
                        val ledgerService = LedgerService(LedgerRepository(openedLedger))
                        add(
                            LedgerPlugin(
                                ledgerService = ledgerService,
                                defaultCurrency = config.ledgerDefaultCurrency,
                                timezone = ZoneId.of(config.ledgerTimezone),
                                allowedUserIds = config.ledgerAllowedUserIds,
                            ),
                        )
                    }
                    if (config.portfolioEnabled) {
                        logger.info(
                            "Enabling PortfolioPlugin with dbPath={} timezone={}",
                            config.portfolioDbPath,
                            config.portfolioTimezone,
                        )
                        val openedPortfolio = PortfolioDatabase.connect(config.portfolioDbPath)
                        portfolioSqlite = openedPortfolio
                        val portfolioService = PortfolioService(PortfolioRepository(openedPortfolio))
                        add(
                            PortfolioPlugin(
                                portfolioService = portfolioService,
                                timezone = ZoneId.of(config.portfolioTimezone),
                                allowedUserIds = config.portfolioAllowedUserIds,
                            ),
                        )
                    }
                }
            } catch (t: Throwable) {
                runCatching { portfolioSqlite?.shutdown() }
                runCatching { ledgerSqlite?.shutdown() }
                throw t
            }
        return ServerPluginsHandle(
            plugins = plugins,
            ledgerSqlite = ledgerSqlite,
            portfolioSqlite = portfolioSqlite,
        )
    }
}

fun main(args: Array<String>) = McpServerMain.main(args)
