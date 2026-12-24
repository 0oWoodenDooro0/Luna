package luna.assistant.mcp

import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull

class McpToolNameCodecTest {
    @Test
    fun `format builds mcp namespaced name and sanitizes invalid characters`() {
        assertEquals(
            "mcp__ledger__get_summary",
            McpToolNameCodec.format("ledger", "get.summary"),
            "Dot in tool name must be sanitized to underscore",
        )
        assertEquals(
            "mcp__luna__gmail_search_messages",
            McpToolNameCodec.format("  luna  ", "  gmail_search_messages  "),
            "Leading and trailing whitespace on alias and toolName must be trimmed",
        )
        assertEquals(
            "mcp__srv-1__v2_list_items",
            McpToolNameCodec.format("srv-1", "v2/list:items"),
            "Non-alphanumeric characters outside _ and - must be replaced with underscore",
        )
    }

    @Test
    fun `parse extracts alias and toolName from valid namespaced identifiers`() {
        assertEquals(
            ParsedMcpToolName(alias = "luna", toolName = "gmail_trash"),
            McpToolNameCodec.parse("mcp__luna__gmail_trash"),
            "Standard namespaced tool must parse into alias and toolName",
        )
        assertEquals(
            ParsedMcpToolName(alias = "G", toolName = "Gmail_Trash"),
            McpToolNameCodec.parse("  MCP__G__Gmail_Trash  "),
            "Prefix match must be case-insensitive and preserve trimmed alias/tool casing",
        )
        assertEquals(
            ParsedMcpToolName(alias = "a", toolName = "b__gmail_modify_labels"),
            McpToolNameCodec.parse("mcp__a__b__gmail_modify_labels"),
            "First separator after mcp__ must split alias from the remainder",
        )
    }

    @Test
    fun `parse returns null for non-namespaced or malformed identifiers`() {
        val malformed =
            listOf(
                "",
                "   ",
                "memory_save",
                "mcp__",
                "mcp____tool",
                "mcp__alias__",
                "mcp__alias",
                "mcp_luna__tool",
                "xmcp__luna__tool",
                "mcp__   __tool",
                "mcp__alias__   ",
            )
        for (input in malformed) {
            assertNull(
                McpToolNameCodec.parse(input),
                "Malformed or non-namespaced name '$input' must not parse as a namespaced MCP tool",
            )
        }
    }

    @Test
    fun `property - format and parse round-trip across randomized aliases and tool names`() {
        val rng = Random(seed = 20261224)
        val aliasChars = "abcdefghijklmnopqrstuvwxyz0123456789-"
        val toolChars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-"

        repeat(200) { iteration ->
            val alias =
                (1..rng.nextInt(1, 12))
                    .map { aliasChars[rng.nextInt(aliasChars.length)] }
                    .joinToString("")
            val toolName =
                (1..rng.nextInt(1, 24))
                    .map { toolChars[rng.nextInt(toolChars.length)] }
                    .joinToString("")

            val formatted = McpToolNameCodec.format(alias, toolName)
            val parsed = McpToolNameCodec.parse(formatted)

            assertEquals(
                ParsedMcpToolName(alias = alias, toolName = toolName),
                parsed,
                "Iteration $iteration: round-trip failed for alias='$alias', toolName='$toolName', formatted='$formatted'",
            )
        }
    }
}
