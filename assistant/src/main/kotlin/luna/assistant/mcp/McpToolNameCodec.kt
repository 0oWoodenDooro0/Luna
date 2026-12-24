package luna.assistant.mcp

/** Parsed components of a namespaced MCP tool name (`mcp__<alias>__<toolName>`). */
data class ParsedMcpToolName(
    val alias: String,
    val toolName: String,
)

/**
 * Pure, dependency-free codec for `mcp__<alias>__<tool>` namespaced tool identifiers shared
 * across [McpToolNamespace] and [luna.assistant.schedule.UnattendedToolPolicy].
 */
object McpToolNameCodec {
    const val PREFIX = "mcp__"
    const val SEPARATOR = "__"
    private val INVALID_NAME_CHARS = Regex("[^a-zA-Z0-9_-]")

    /** Converts `(alias, toolName)` into a Gemini-safe function name `mcp__<alias>__<sanitizedToolName>`. */
    fun format(
        alias: String,
        toolName: String,
    ): String {
        val sanitizedTool = toolName.trim().replace(INVALID_NAME_CHARS, "_")
        return "$PREFIX${alias.trim()}$SEPARATOR$sanitizedTool"
    }

    /**
     * Parses a namespaced `mcp__<alias>__<tool>` identifier into its `(alias, toolName)` pair,
     * or returns `null` when [name] is not a valid namespaced MCP tool identifier.
     */
    fun parse(name: String): ParsedMcpToolName? {
        val trimmed = name.trim()
        if (!trimmed.startsWith(PREFIX, ignoreCase = true)) return null
        val sepIndex = trimmed.indexOf(SEPARATOR, startIndex = PREFIX.length)
        if (sepIndex <= PREFIX.length) return null
        val alias = trimmed.substring(PREFIX.length, sepIndex)
        val toolName = trimmed.substring(sepIndex + SEPARATOR.length)
        if (alias.isBlank() || toolName.isBlank()) return null
        return ParsedMcpToolName(alias = alias, toolName = toolName)
    }
}
