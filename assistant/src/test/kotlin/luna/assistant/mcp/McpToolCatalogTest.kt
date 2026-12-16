package luna.assistant.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.gemini.GeminiInteractionTool
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpToolCatalogTest {
    private fun binding(
        id: String,
        alias: String,
        enabled: Boolean = true,
    ): McpBindingRecord =
        McpBindingRecord(
            summary =
                McpBindingSummary(
                    id = id,
                    assistantUserId = "principal-1",
                    alias = alias,
                    endpointUrl = "https://$alias.example.com/mcp",
                    authType = McpAuthType.BEARER,
                    enabled = enabled,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok-$alias"),
        )

    @Test
    fun `namespaces tools per alias and resolves back strictly within catalog`() {
        val ledgerBinding = binding("b1", "ledger")
        val portfolioBinding = binding("b2", "portfolio")
        val disabledBinding = binding("b3", "disabled", enabled = false)

        val sharedTool =
            McpDiscoveredTool(
                name = "get.summary",
                description = "Fetch summary",
                inputSchema =
                    buildJsonObject {
                        put("type", "object")
                    },
            )

        val catalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(ledgerBinding, portfolioBinding, disabledBinding),
                toolsByAlias =
                    mapOf(
                        "ledger" to listOf(sharedTool),
                        "portfolio" to listOf(sharedTool),
                        "disabled" to listOf(sharedTool),
                    ),
            )

        assertEquals(2, catalog.geminiTools.size, "Disabled binding tools must not be included")
        val names = catalog.geminiTools.map { it.name }
        assertTrue("mcp__ledger__get_summary" in names, "Expected sanitized ledger tool name in $names")
        assertTrue("mcp__portfolio__get_summary" in names, "Expected sanitized portfolio tool name in $names")
        assertTrue(
            catalog.geminiTools.all { it.type == GeminiInteractionTool.TYPE_FUNCTION },
            "All catalog tools must be Gemini function declarations",
        )

        val resolvedLedger = catalog.resolve("mcp__ledger__get_summary")
        assertNotNull(resolvedLedger, "Ledger tool must resolve")
        assertEquals("ledger", resolvedLedger.binding.alias)
        assertEquals("get.summary", resolvedLedger.originalToolName)

        assertNull(catalog.resolve("mcp__disabled__get_summary"), "Disabled tool must not resolve")
        assertNull(catalog.resolve("mcp__otheruser__get_summary"), "Unknown binding tool must not resolve")
    }

    @Test
    fun `allowed tool prefixes keep matching tools and exclude everything else from declarations and resolution`() {
        val lunaBinding = binding("b-luna", "luna")

        fun tool(name: String): McpDiscoveredTool =
            McpDiscoveredTool(
                name = name,
                description = "Tool $name",
                inputSchema = buildJsonObject { put("type", "object") },
            )

        val catalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(lunaBinding),
                toolsByAlias =
                    mapOf(
                        "luna" to
                            listOf(
                                tool("ledger_add_entry"),
                                tool("send_discord_message"),
                                tool("list_targets"),
                                tool("portfolio_record_trade"),
                            ),
                    ),
                allowedToolPrefixes = listOf("ledger_"),
            )

        val names = catalog.geminiTools.map { it.name }
        assertEquals(listOf("mcp__luna__ledger_add_entry"), names, "Only ledger_-prefixed tools may be declared to Gemini")
        assertNotNull(catalog.resolve("mcp__luna__ledger_add_entry"), "Allowed ledger tool must resolve")
        assertNull(
            catalog.resolve("mcp__luna__send_discord_message"),
            "Excluded tool must not resolve even if Gemini hallucinates its namespaced name",
        )
        assertNull(catalog.resolve("mcp__luna__list_targets"), "Excluded tool must not resolve")
        assertNull(
            catalog.resolve("mcp__luna__portfolio_record_trade"),
            "Excluded tool must not resolve even if Gemini hallucinates its namespaced name",
        )
    }

    @Test
    fun `hasToolFamily detects active tool families from original tool names respecting prefix filters`() {
        val lunaBinding = binding("b-luna", "luna")

        fun tool(name: String): McpDiscoveredTool =
            McpDiscoveredTool(
                name = name,
                description = "Tool $name",
                inputSchema = buildJsonObject { put("type", "object") },
            )

        val mixedCatalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(lunaBinding),
                toolsByAlias =
                    mapOf(
                        "luna" to
                            listOf(
                                tool("ledger_add_entry"),
                                tool("gmail_search_messages"),
                                tool("send_discord_message"),
                            ),
                    ),
            )
        assertTrue(mixedCatalog.hasToolFamily("ledger_"), "Mixed catalog must detect the ledger_ tool family")
        assertTrue(mixedCatalog.hasToolFamily("gmail_"), "Mixed catalog must detect the gmail_ tool family")
        assertFalse(mixedCatalog.hasToolFamily("portfolio_"), "Catalog without portfolio tools must not detect the portfolio_ family")

        val filteredCatalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(lunaBinding),
                toolsByAlias =
                    mapOf(
                        "luna" to
                            listOf(
                                tool("ledger_add_entry"),
                                tool("gmail_search_messages"),
                            ),
                    ),
                allowedToolPrefixes = listOf("ledger_"),
            )
        assertTrue(filteredCatalog.hasToolFamily("ledger_"), "Prefix-filtered catalog must still detect the allowed ledger_ family")
        assertFalse(
            filteredCatalog.hasToolFamily("gmail_"),
            "gmail_ tools excluded by allowedToolPrefixes must not activate the gmail_ family",
        )

        val untrimmedCatalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(lunaBinding),
                toolsByAlias = mapOf("luna" to listOf(tool("  gmail_get_message  "))),
            )
        assertTrue(
            untrimmedCatalog.hasToolFamily("gmail_"),
            "Family detection must trim original tool names before prefix matching",
        )

        val emptyCatalog = McpToolNamespace.buildCatalog(bindings = emptyList(), toolsByAlias = emptyMap())
        assertFalse(emptyCatalog.hasToolFamily("ledger_"), "Empty catalog must not detect the ledger_ family")
        assertFalse(emptyCatalog.hasToolFamily("gmail_"), "Empty catalog must not detect the gmail_ family")
    }

    @Test
    fun `empty or blank allowed prefixes keep all discovered tools`() {
        val lunaBinding = binding("b-luna", "luna")
        val tool =
            McpDiscoveredTool(
                name = "send_discord_message",
                description = "Send message",
                inputSchema = buildJsonObject { put("type", "object") },
            )

        val defaultCatalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(lunaBinding),
                toolsByAlias = mapOf("luna" to listOf(tool)),
            )
        assertEquals(listOf("mcp__luna__send_discord_message"), defaultCatalog.geminiTools.map { it.name })

        val blankCatalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(lunaBinding),
                toolsByAlias = mapOf("luna" to listOf(tool)),
                allowedToolPrefixes = listOf("  ", ""),
            )
        assertEquals(listOf("mcp__luna__send_discord_message"), blankCatalog.geminiTools.map { it.name })
    }
}
