package luna.mcp.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.mcp.data.McpDatabase
import luna.mcp.data.McpWebhookRepository
import luna.portfolio.PortfolioDatabase
import luna.portfolio.PortfolioRepository
import luna.portfolio.PortfolioService
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class PortfolioPluginTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var sqlite: SqliteRuntime
    private lateinit var service: PortfolioService
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-11T02:00:00Z"), ZoneOffset.UTC)
    private val taipeiZone = ZoneId.of("Asia/Taipei")

    @BeforeEach
    fun setUp() {
        sqlite = PortfolioDatabase.connect(tempDir.resolve("portfolio.db").toString())
        service = PortfolioService(PortfolioRepository(sqlite), fixedClock)
    }

    @AfterEach
    fun tearDown() {
        sqlite.close()
    }

    @Test
    fun `exposes six portfolio tools and supports end-to-end US and TW trade lifecycle`() =
        runTest {
            val plugin = PortfolioPlugin(portfolioService = service, timezone = taipeiZone)
            val handler = McpProtocolHandler(plugins = listOf(plugin))
            val ownerAuth = McpAuthContext(clientId = "client-1", ownerId = "user-1")

            val listResponse =
                handler.handle(
                    requestBody = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""",
                    auth = ownerAuth,
                )
            val toolNames =
                Json
                    .parseToJsonElement(listResponse!!)
                    .jsonObject["result"]!!
                    .jsonObject["tools"]!!
                    .jsonArray
                    .map { it.jsonObject["name"]!!.jsonPrimitive.content }
                    .toSet()
            assertEquals(
                setOf(
                    PortfolioPlugin.TOOL_RECORD_TRADE,
                    PortfolioPlugin.TOOL_LIST_TRADES,
                    PortfolioPlugin.TOOL_GET_HOLDING,
                    PortfolioPlugin.TOOL_GET_SUMMARY,
                    PortfolioPlugin.TOOL_UPDATE_TRADE,
                    PortfolioPlugin.TOOL_DELETE_TRADE,
                ),
                toolNames,
            )

            // Record TW buy with JSON numbers & date string
            val twBuy =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_RECORD_TRADE,
                    buildJsonObject {
                        put("market", "TW")
                        put("symbol", "2330")
                        put("name", "台積電")
                        put("side", "BUY")
                        put("quantity", 1000)
                        put("price", 600)
                        put("fee", 855)
                        put("traded_at", "2026-12-01")
                    },
                )
            assertFalse(twBuy.isError, "TW buy should succeed: ${twBuy.text}")
            val twBuyJson = Json.parseToJsonElement(twBuy.text).jsonObject
            val twBuyId = twBuyJson["trade"]!!.jsonObject["id"]!!.jsonPrimitive.content
            assertEquals("1000", twBuyJson["position"]!!.jsonObject["quantity_held"]!!.jsonPrimitive.content)
            assertEquals("600.855", twBuyJson["position"]!!.jsonObject["average_cost"]!!.jsonPrimitive.content)

            // Record US fractional buy + partial sell
            val usBuy =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_RECORD_TRADE,
                    buildJsonObject {
                        put("market", "US")
                        put("symbol", "aapl")
                        put("name", "Apple")
                        put("side", "BUY")
                        put("quantity", "2.5")
                        put("price", "200")
                        put("traded_at", "2026-12-02")
                    },
                )
            assertFalse(usBuy.isError, "US buy should succeed: ${usBuy.text}")

            val usSell =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_RECORD_TRADE,
                    buildJsonObject {
                        put("market", "US")
                        put("symbol", "AAPL")
                        put("side", "SELL")
                        put("quantity", 1)
                        put("price", 240)
                        put("fee", 1)
                        put("traded_at", "2026-12-05")
                    },
                )
            assertFalse(usSell.isError, "US sell should succeed: ${usSell.text}")
            val usSellJson = Json.parseToJsonElement(usSell.text).jsonObject
            assertEquals("1.5", usSellJson["position"]!!.jsonObject["quantity_held"]!!.jsonPrimitive.content)
            assertEquals("39", usSellJson["position"]!!.jsonObject["realized_pnl"]!!.jsonPrimitive.content)

            // Query holding detail
            val holding =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_GET_HOLDING,
                    buildJsonObject {
                        put("market", "US")
                        put("symbol", "AAPL")
                    },
                )
            assertFalse(holding.isError, "get_holding should succeed: ${holding.text}")
            val holdingJson = Json.parseToJsonElement(holding.text).jsonObject
            assertTrue(holdingJson["found"]!!.jsonPrimitive.boolean, "Holding should be found")
            assertEquals("1.5", holdingJson["position"]!!.jsonObject["quantity_held"]!!.jsonPrimitive.content)
            assertEquals(2, holdingJson["trades"]!!.jsonArray.size)

            // Missing holding returns found=false cleanly
            val missing =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_GET_HOLDING,
                    buildJsonObject {
                        put("market", "US")
                        put("symbol", "GOOG")
                    },
                )
            assertFalse(missing.isError, "Missing holding should return non-error found=false")
            assertFalse(
                Json
                    .parseToJsonElement(missing.text)
                    .jsonObject["found"]!!
                    .jsonPrimitive.boolean,
                "Missing symbol must have found=false",
            )

            // Query summary
            val summary = callTool(handler, ownerAuth, PortfolioPlugin.TOOL_GET_SUMMARY, buildJsonObject {})
            assertFalse(summary.isError, "get_summary should succeed: ${summary.text}")
            val summaryJson = Json.parseToJsonElement(summary.text).jsonObject
            assertEquals(2, summaryJson["positions"]!!.jsonArray.size)
            assertEquals(2, summaryJson["totals_by_market_currency"]!!.jsonArray.size)

            // Update TW buy price and verify updated average cost
            val updated =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_UPDATE_TRADE,
                    buildJsonObject {
                        put("id", twBuyId)
                        put("price", 610)
                        put("note", "Adjusted fill")
                    },
                )
            assertFalse(updated.isError, "update_trade should succeed: ${updated.text}")
            val updatedJson = Json.parseToJsonElement(updated.text).jsonObject
            assertEquals("610.855", updatedJson["position"]!!.jsonObject["average_cost"]!!.jsonPrimitive.content)

            // List trades with date range filter
            val listed =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_LIST_TRADES,
                    buildJsonObject {
                        put("from", "2026-12-02")
                        put("to", "2026-12-05")
                    },
                )
            assertFalse(listed.isError, "list_trades should succeed: ${listed.text}")
            val listedJson = Json.parseToJsonElement(listed.text).jsonObject
            assertEquals(2, listedJson["count"]!!.jsonPrimitive.content.toInt())

            // Delete TW buy -> remaining_position is JsonNull
            val deleted =
                callTool(
                    handler,
                    ownerAuth,
                    PortfolioPlugin.TOOL_DELETE_TRADE,
                    buildJsonObject { put("id", twBuyId) },
                )
            assertFalse(deleted.isError, "delete_trade should succeed: ${deleted.text}")
            val deletedJson = Json.parseToJsonElement(deleted.text).jsonObject
            assertTrue(deletedJson["deleted"]!!.jsonPrimitive.boolean, "deleted flag must be true")
            assertEquals(JsonNull, deletedJson["remaining_position"])
        }

    @Test
    fun `enforces owner allowlist missing ownerId rejection and validation errors`() =
        runTest {
            val plugin =
                PortfolioPlugin(
                    portfolioService = service,
                    timezone = taipeiZone,
                    allowedUserIds = setOf("allowed-user"),
                )
            val handler = McpProtocolHandler(plugins = listOf(plugin))

            val blockedAuth = McpAuthContext(clientId = "c-blocked", ownerId = "other-user")
            val missingOwnerAuth = McpAuthContext(clientId = "c-missing", ownerId = null)
            val allowedAuth = McpAuthContext(clientId = "c-allowed", ownerId = "allowed-user")

            assertFalse(plugin.isEnabledFor(blockedAuth), "Unlisted user must be blocked by allowlist")
            assertFalse(plugin.isEnabledFor(missingOwnerAuth), "Null ownerId must be disabled")
            assertTrue(plugin.isEnabledFor(allowedAuth), "Allowlisted user must be enabled")

            // Direct execute against plugin tool rejects unauthorized caller cleanly
            val directToolResult =
                plugin.tools().first().execute(arguments = buildJsonObject {}, auth = blockedAuth)
            assertTrue(directToolResult is McpToolResult.Text && directToolResult.isError, "Direct unauthorized call must error")

            // Oversell returns isError=true
            val oversell =
                callTool(
                    handler,
                    allowedAuth,
                    PortfolioPlugin.TOOL_RECORD_TRADE,
                    buildJsonObject {
                        put("market", "US")
                        put("symbol", "NVDA")
                        put("side", "SELL")
                        put("quantity", 5)
                        put("price", 100)
                    },
                )
            assertTrue(oversell.isError, "Oversell must return isError=true")
            assertTrue(oversell.text.contains("Insufficient shares"), "Error should mention insufficient shares: ${oversell.text}")

            // Invalid date range returns isError=true
            val badRange =
                callTool(
                    handler,
                    allowedAuth,
                    PortfolioPlugin.TOOL_LIST_TRADES,
                    buildJsonObject {
                        put("from", "2026-12-10")
                        put("to", "2026-12-01")
                    },
                )
            assertTrue(badRange.isError, "Reversed date range must return isError=true")
        }

    @Test
    fun `McpServerMain wires PortfolioPlugin orthogonally to LedgerPlugin and closes runtimes cleanly`() =
        runTest {
            val mcpSqlite = McpDatabase.connect(tempDir.resolve("mcp.db").toString())
            val webhookRepo = McpWebhookRepository(mcpSqlite)
            val broadcaster = DiscordWebhookBroadcaster(webhookRepo, HttpClient(MockEngine { respondOk("ok") }))

            try {
                // Portfolio enabled, Ledger disabled
                val portfolioOnlyConfig =
                    McpServerConfig(
                        ledgerEnabled = false,
                        portfolioEnabled = true,
                        portfolioDbPath = tempDir.resolve("portfolio-only.db").toString(),
                        portfolioTimezone = "Asia/Taipei",
                        portfolioAllowedUserIds = setOf("user-1"),
                    )
                val handle = McpServerMain.buildServerPlugins(portfolioOnlyConfig, broadcaster, webhookRepo)
                assertEquals(listOf("discord-webhook", "portfolio"), handle.plugins.map { it.name })
                assertNotNull(handle.portfolioSqlite)
                assertTrue(handle.ledgerSqlite == null, "Ledger sqlite should be null when ledgerEnabled=false")

                McpServerMain.shutdownServer(
                    stopServer = {},
                    mcpSqlite = mcpSqlite,
                    ledgerSqlite = handle.ledgerSqlite,
                    portfolioSqlite = handle.portfolioSqlite,
                )
                assertTrue(handle.portfolioSqlite!!.isClosed, "Portfolio SqliteRuntime must be closed on shutdown")
                assertTrue(mcpSqlite.isClosed, "MCP SqliteRuntime must be closed on shutdown")
            } finally {
                if (!mcpSqlite.isClosed) mcpSqlite.close()
            }
        }

    private data class ToolCallOutput(
        val text: String,
        val isError: Boolean,
    )

    private suspend fun callTool(
        handler: McpProtocolHandler,
        auth: McpAuthContext,
        toolName: String,
        arguments: JsonObject,
    ): ToolCallOutput {
        val requestBody =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 99)
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", toolName)
                        put("arguments", arguments)
                    },
                )
            }.toString()
        val raw = handler.handle(requestBody, auth)!!
        val result = Json.parseToJsonElement(raw).jsonObject["result"]!!.jsonObject
        val text =
            result["content"]!!
                .jsonArray
                .first()
                .jsonObject["text"]!!
                .jsonPrimitive.content
        val isError = result["isError"]?.jsonPrimitive?.boolean ?: false
        return ToolCallOutput(text = text, isError = isError)
    }
}
