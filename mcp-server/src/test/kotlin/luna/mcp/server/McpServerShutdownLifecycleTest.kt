package luna.mcp.server

import luna.gmail.GmailApiClient
import luna.gmail.GmailDatabase
import luna.gmail.GmailOAuthService
import luna.gmail.GmailValidationException
import luna.mcp.data.McpDatabase
import luna.mcp.data.McpWebhookRepository
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Covers who owns the Ktor `HttpClient` instances an MCP server startup creates, and whether
 * [McpServerMain] releases them (and the SQLite runtimes behind them) on every shutdown path:
 * graceful stop, failed startup, and repeated or partially failing teardown.
 *
 * SQLite release is observed through the WAL sidecars: SQLite deletes `<db>-wal`/`<db>-shm` when the
 * last connection to a WAL database closes, so a runtime that is never shut down leaves them behind.
 */
class McpServerShutdownLifecycleTest {
    @TempDir
    lateinit var tempDir: Path

    private val openedRuntimes = mutableListOf<SqliteRuntime>()

    @AfterEach
    fun tearDown() {
        openedRuntimes.forEach { runtime -> runCatching { runtime.shutdown() } }
        openedRuntimes.clear()
    }

    @Test
    fun `buildServerPlugins owns the Gmail collaborators and releases them on handle close`() {
        val handle = buildPlugins(activeGmail("owned.db"))

        assertEquals(
            2,
            handle.ownedCloseables.size,
            "an active Gmail wiring must hand back exactly the OAuth service and API client it created",
        )
        val oauthService = handle.ownedCloseables.filterIsInstance<GmailOAuthService>().single()
        val apiClient = handle.ownedCloseables.filterIsInstance<GmailApiClient>().single()
        assertFalse(oauthService.isClosed, "Gmail OAuth HttpClient must stay open while the server runs")
        assertFalse(apiClient.isClosed, "Gmail API HttpClient must stay open while the server runs")

        handle.close()

        assertTrue(oauthService.isClosed, "handle.close() must close the HttpClient owned by GmailOAuthService")
        assertTrue(apiClient.isClosed, "handle.close() must close the HttpClient owned by GmailApiClient")
        assertTrue(handle.gmailSqlite?.isClosed == true, "handle.close() must shut down the Gmail SqliteRuntime")

        handle.close()
        assertTrue(oauthService.isClosed, "repeated handle.close() must stay idempotent")
        assertTrue(apiClient.isClosed, "repeated handle.close() must stay idempotent")
    }

    @Test
    fun `handle close releases owned closeables newest first`() {
        val closeOrder = mutableListOf<String>()
        val handle =
            McpServerMain.ServerPluginsHandle(
                plugins = emptyList(),
                gmailSqlite = gmailRuntime("lifo-gmail.db"),
                ownedCloseables =
                    listOf(
                        RecordingCloseable("oauth-service", closeOrder),
                        RecordingCloseable("api-client", closeOrder),
                    ),
            )

        handle.close()

        assertEquals(
            listOf("api-client", "oauth-service"),
            closeOrder,
            "owned closeables must be released in reverse creation order",
        )
    }

    @Test
    fun `buildServerPlugins tracks no owned closeables when Gmail is disabled or incomplete`() {
        val disabled =
            McpServerMain.buildServerPlugins(
                McpServerConfig(ledgerEnabled = false, portfolioEnabled = false, gmail = GmailPluginConfig(enabled = false)),
                broadcaster(),
                webhookRepository("mcp-disabled.db"),
            )
        disabled.use { handle ->
            assertTrue(handle.ownedCloseables.isEmpty(), "disabled Gmail must not own any closeable")
        }

        val incomplete =
            McpServerMain.buildServerPlugins(
                McpServerConfig(ledgerEnabled = false, portfolioEnabled = false, gmail = GmailPluginConfig(enabled = true)),
                broadcaster(),
                webhookRepository("mcp-incomplete.db"),
            )
        incomplete.use { handle ->
            assertTrue(handle.ownedCloseables.isEmpty(), "Gmail with missing credentials must not own any closeable")
        }
    }

    @Test
    fun `buildServerPlugins releases Gmail resources when startup fails`() {
        val dbName = "failed-startup-gmail.db"
        val failure =
            assertThrows<GmailValidationException> {
                McpServerMain.buildServerPlugins(
                    // A blank public base URL clears GmailPluginConfig activation but fails once the
                    // Gmail runtime is open, i.e. after Gmail resources already exist.
                    McpServerConfig(
                        ledgerEnabled = false,
                        portfolioEnabled = false,
                        publicBaseUrl = "",
                        gmail = activeGmail(dbName),
                    ),
                    broadcaster(),
                    webhookRepository("mcp-failed.db"),
                )
            }

        assertEquals("publicBaseUrl must not be blank", failure.message, "startup must rethrow the original failure")
        assertTrue(Files.exists(tempDir.resolve(dbName)), "the Gmail database must have been opened before the failure")
        assertFalse(
            Files.exists(tempDir.resolve("$dbName-wal")),
            "a failed startup must shut the Gmail SqliteRuntime down instead of leaking it",
        )
    }

    @Test
    fun `shutdownServer keeps owned resources open until stopServer finishes then closes them`() {
        val handle = buildPlugins(activeGmail("graceful.db"))
        val broadcaster = broadcaster()
        val oauthService = handle.ownedCloseables.filterIsInstance<GmailOAuthService>().single()
        val apiClient = handle.ownedCloseables.filterIsInstance<GmailApiClient>().single()

        val observedDuringStop = mutableListOf<Boolean>()
        McpServerMain.shutdownServer(
            stopServer = {
                observedDuringStop +=
                    listOf(
                        broadcaster.isClosed,
                        oauthService.isClosed,
                        apiClient.isClosed,
                        handle.gmailSqlite?.isClosed == true,
                    )
            },
            mcpSqlite = mcpRuntime("graceful-mcp.db"),
            pluginsHandle = handle,
            ownedCloseables = listOf(broadcaster),
        )

        assertEquals(
            listOf(false, false, false, false),
            observedDuringStop,
            "graceful shutdown must leave every owned resource alive until stopServer returns",
        )
        assertTrue(broadcaster.isClosed, "shutdownServer must close the broadcaster HttpClient")
        assertTrue(oauthService.isClosed, "shutdownServer must close the Gmail OAuth HttpClient")
        assertTrue(apiClient.isClosed, "shutdownServer must close the Gmail API HttpClient")
        assertTrue(handle.gmailSqlite?.isClosed == true, "shutdownServer must shut down the Gmail SqliteRuntime")
    }

    @Test
    fun `repeated shutdownServer calls and a prior handle close stay idempotent`() {
        val handle = buildPlugins(activeGmail("idempotent.db"))
        val broadcaster = broadcaster()
        val mcpSqlite = mcpRuntime("idempotent-mcp.db")
        val oauthService = handle.ownedCloseables.filterIsInstance<GmailOAuthService>().single()

        McpServerMain.shutdownServer(stopServer = {}, mcpSqlite = mcpSqlite, pluginsHandle = handle, ownedCloseables = listOf(broadcaster))
        handle.close()
        McpServerMain.shutdownServer(stopServer = {}, mcpSqlite = mcpSqlite, pluginsHandle = handle, ownedCloseables = listOf(broadcaster))

        assertTrue(broadcaster.isClosed, "repeated shutdownServer must keep the broadcaster HttpClient closed")
        assertTrue(oauthService.isClosed, "repeated shutdownServer must stay idempotent")
        assertTrue(mcpSqlite.isClosed, "repeated shutdownServer must keep the MCP SqliteRuntime closed")
    }

    @Test
    fun `shutdownServer closes owned resources and rethrows when stopServer fails`() {
        val handle = buildPlugins(activeGmail("failing-stop.db"))
        val broadcaster = broadcaster()
        val mcpSqlite = mcpRuntime("failing-stop-mcp.db")
        val apiClient = handle.ownedCloseables.filterIsInstance<GmailApiClient>().single()

        val failure =
            assertThrows<IllegalStateException> {
                McpServerMain.shutdownServer(
                    stopServer = { error("simulated stop failure") },
                    mcpSqlite = mcpSqlite,
                    pluginsHandle = handle,
                    ownedCloseables = listOf(broadcaster),
                )
            }

        assertEquals("simulated stop failure", failure.message, "shutdownServer must rethrow the stop failure")
        assertTrue(broadcaster.isClosed, "the broadcaster HttpClient must close even when stopServer throws")
        assertTrue(apiClient.isClosed, "the Gmail API HttpClient must close even when stopServer throws")
        assertTrue(handle.gmailSqlite?.isClosed == true, "the Gmail SqliteRuntime must close even when stopServer throws")
        assertTrue(mcpSqlite.isClosed, "the MCP SqliteRuntime must close even when stopServer throws")
    }

    @Test
    fun `shutdownServer isolates a throwing closeable and still closes the rest`() {
        val closeOrder = mutableListOf<String>()
        val handle =
            McpServerMain.ServerPluginsHandle(
                plugins = emptyList(),
                gmailSqlite = gmailRuntime("throwing-gmail.db"),
                ownedCloseables =
                    listOf(
                        RecordingCloseable("boom-in-handle", closeOrder, IllegalStateException("simulated close failure")),
                        RecordingCloseable("handle-survivor", closeOrder),
                    ),
            )
        val broadcaster = broadcaster()
        val mcpSqlite = mcpRuntime("throwing-mcp.db")
        val survivor = RecordingCloseable("survivor", closeOrder)

        McpServerMain.shutdownServer(
            stopServer = {},
            mcpSqlite = mcpSqlite,
            pluginsHandle = handle,
            ownedCloseables = listOf(survivor, broadcaster),
        )

        assertEquals(
            listOf("handle-survivor", "boom-in-handle", "survivor"),
            closeOrder,
            "a throwing closeable must not block the recorded resources closed after it",
        )
        assertTrue(broadcaster.isClosed, "a throwing closeable must not block the broadcaster HttpClient")
        assertTrue(handle.gmailSqlite?.isClosed == true, "a throwing closeable must not block the Gmail SqliteRuntime")
        assertTrue(mcpSqlite.isClosed, "a throwing closeable must not block graceful termination")
    }

    private fun buildPlugins(gmail: GmailPluginConfig): McpServerMain.ServerPluginsHandle =
        McpServerMain.buildServerPlugins(
            McpServerConfig(ledgerEnabled = false, portfolioEnabled = false, gmail = gmail),
            broadcaster(),
            webhookRepository("mcp-plugins.db"),
        )

    private fun activeGmail(dbName: String): GmailPluginConfig =
        GmailPluginConfig(
            enabled = true,
            clientId = "client-id",
            clientSecret = "client-secret",
            tokenEncryptionKey = "token-encryption-key",
            dbPath = tempDir.resolve(dbName).toString(),
        )

    private fun broadcaster(): DiscordWebhookBroadcaster = DiscordWebhookBroadcaster(webhookRepository("mcp-broadcaster.db"))

    private fun webhookRepository(dbName: String): McpWebhookRepository = McpWebhookRepository(mcpRuntime(dbName))

    private fun gmailRuntime(dbName: String): SqliteRuntime = GmailDatabase.connect(tempDir.resolve(dbName).toString()).also(openedRuntimes::add)

    private fun mcpRuntime(dbName: String): SqliteRuntime = McpDatabase.connect(tempDir.resolve(dbName).toString()).also(openedRuntimes::add)

    /** Records the order shutdown actually released resources, optionally failing like a broken socket. */
    private class RecordingCloseable(
        private val name: String,
        private val closeOrder: MutableList<String>,
        private val failure: IllegalStateException? = null,
    ) : AutoCloseable {
        override fun close() {
            closeOrder += name
            failure?.let { throw it }
        }
    }
}
