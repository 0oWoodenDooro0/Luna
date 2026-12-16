package luna.mcp.server

import luna.gmail.GmailDatabase
import luna.mcp.data.McpDatabase
import luna.mcp.data.McpWebhookRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Covers [McpServerMain]'s Gmail activation matrix and runtime shutdown, which are wiring concerns
 * rather than [GmailPlugin] tool behaviour.
 */
class GmailServerWiringTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `buildServerPlugins wires GmailPlugin only when gmail is active`() {
        val broadcaster = DiscordWebhookBroadcaster(McpWebhookRepository(McpDatabase.connect(db("mcp.db"))))

        val disabled =
            McpServerConfig(
                ledgerEnabled = false,
                portfolioEnabled = false,
                gmail = GmailPluginConfig(enabled = false),
            )
        McpServerMain
            .buildServerPlugins(disabled, broadcaster, McpWebhookRepository(McpDatabase.connect(db("mcp-disabled.db"))))
            .use { handle ->
                assertEquals(listOf("discord-webhook"), handle.plugins.map { it.name }, "gmail must be absent when disabled")
                assertNull(handle.gmailSqlite, "gmailSqlite must be null when gmail is disabled")
            }
        assertTrue(
            Files.notExists(tempDir.resolve("gmail-disabled.db")),
            "gmail.db must not be created when gmail is disabled",
        )

        val incomplete =
            McpServerConfig(
                ledgerEnabled = false,
                portfolioEnabled = false,
                gmail = GmailPluginConfig(enabled = true),
            )
        McpServerMain
            .buildServerPlugins(incomplete, broadcaster, McpWebhookRepository(McpDatabase.connect(db("mcp-incomplete.db"))))
            .use { handle ->
                assertEquals(
                    listOf("discord-webhook"),
                    handle.plugins.map { it.name },
                    "gmail must be skipped when credentials are incomplete",
                )
                assertNull(handle.gmailSqlite, "gmailSqlite must be null when credentials are incomplete")
            }
        assertTrue(
            Files.notExists(tempDir.resolve("gmail-incomplete.db")),
            "gmail.db must not be created when credentials are incomplete",
        )

        val active =
            McpServerConfig(
                ledgerEnabled = false,
                portfolioEnabled = false,
                gmail =
                    GmailPluginConfig(
                        enabled = true,
                        clientId = "client-id",
                        clientSecret = "client-secret",
                        tokenEncryptionKey = "token-encryption-key",
                        dbPath = db("gmail.db"),
                    ),
            )
        McpServerMain
            .buildServerPlugins(active, broadcaster, McpWebhookRepository(McpDatabase.connect(db("mcp-active.db"))))
            .use { handle ->
                assertEquals(
                    listOf("discord-webhook", "gmail"),
                    handle.plugins.map { it.name },
                    "gmail must be wired when active",
                )
                assertNotNull(handle.gmailSqlite, "gmailSqlite must be opened when gmail is active")
            }
        assertTrue(Files.exists(tempDir.resolve("gmail.db")), "gmail.db must be created when gmail is active")
    }

    @Test
    fun `shutdownServer closes the gmail runtime`() {
        val mcpSqlite = McpDatabase.connect(db("shutdown-mcp.db"))
        val gmailSqlite = GmailDatabase.connect(db("shutdown-gmail.db"))

        McpServerMain.shutdownServer(
            stopServer = {},
            mcpSqlite = mcpSqlite,
            ledgerSqlite = null,
            gmailSqlite = gmailSqlite,
        )

        assertTrue(mcpSqlite.isClosed, "MCP SqliteRuntime must be closed after shutdownServer")
        assertTrue(gmailSqlite.isClosed, "Gmail SqliteRuntime must be closed after shutdownServer")
    }

    @Test
    fun `shutdownServer still closes the gmail runtime when server stop throws`() {
        val mcpSqlite = McpDatabase.connect(db("shutdown-throw-mcp.db"))
        val gmailSqlite = GmailDatabase.connect(db("shutdown-throw-gmail.db"))

        val failure =
            assertThrows<IllegalStateException> {
                McpServerMain.shutdownServer(
                    stopServer = { error("simulated stop failure") },
                    mcpSqlite = mcpSqlite,
                    ledgerSqlite = null,
                    gmailSqlite = gmailSqlite,
                )
            }

        assertEquals("simulated stop failure", failure.message, "shutdownServer must rethrow the stop failure")
        assertTrue(mcpSqlite.isClosed, "MCP SqliteRuntime must close even when server.stop throws")
        assertTrue(gmailSqlite.isClosed, "Gmail SqliteRuntime must close even when server.stop throws")
    }

    private fun db(name: String): String = tempDir.resolve(name).toString()
}
