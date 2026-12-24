package luna.assistant.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.gemini.GeminiInteractionTool

/** Tool metadata discovered from an MCP server via `tools/list`. */
data class McpDiscoveredTool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
)

/** Result returned by an MCP server `tools/call` invocation. */
data class McpToolCallResult(
    val text: String,
    val isError: Boolean = false,
)

/** Resolved target for a namespaced Gemini function call within a principal's active bindings. */
data class ResolvedMcpToolTarget(
    val binding: McpBindingRecord,
    val originalToolName: String,
)

/**
 * Per-principal catalog mapping namespaced Gemini function declarations (`mcp__<alias>__<tool>`)
 * back to the owning [McpBindingRecord] and original MCP tool name.
 */
class McpToolCatalog(
    val geminiTools: List<GeminiInteractionTool>,
    private val targetsByGeminiName: Map<String, ResolvedMcpToolTarget>,
) {
    fun isEmpty(): Boolean = geminiTools.isEmpty()

    /** Whether any active tool's original MCP name starts with [prefix], used to detect active tool families. */
    fun hasToolFamily(prefix: String): Boolean = targetsByGeminiName.values.any { it.originalToolName.trim().startsWith(prefix) }

    /** Resolves a Gemini `function_call` name strictly within this principal's catalog. */
    fun resolve(geminiToolName: String): ResolvedMcpToolTarget? = targetsByGeminiName[geminiToolName]

    /** Resolves the first active tool target whose original MCP name matches [originalToolName]. */
    fun findByOriginalName(originalToolName: String): ResolvedMcpToolTarget? {
        val target = originalToolName.trim()
        return targetsByGeminiName.values.firstOrNull { it.originalToolName.trim() == target }
    }
}

/** Helpers for namespacing MCP tools into Gemini function declarations without cross-server collisions. */
object McpToolNamespace {
    private const val PREFIX = "mcp__"
    private const val SEPARATOR = "__"
    private val INVALID_NAME_CHARS = Regex("[^a-zA-Z0-9_-]")

    /** Converts `(alias, toolName)` into a Gemini-safe function name `mcp__<alias>__<sanitizedToolName>`. */
    fun toGeminiName(
        alias: String,
        toolName: String,
    ): String {
        val sanitizedTool = toolName.trim().replace(INVALID_NAME_CHARS, "_")
        return "$PREFIX${alias.trim()}$SEPARATOR$sanitizedTool"
    }

    /**
     * Builds a [McpToolCatalog] for a single principal from their active [bindings] and discovered tools.
     *
     * When [allowedToolPrefixes] contains at least one non-blank prefix, only discovered tools whose
     * trimmed name starts with one of the prefixes are included; excluded tools appear in neither
     * [McpToolCatalog.geminiTools] nor [McpToolCatalog.resolve]. An empty/blank list keeps all tools.
     */
    fun buildCatalog(
        bindings: List<McpBindingRecord>,
        toolsByAlias: Map<String, List<McpDiscoveredTool>>,
        allowedToolPrefixes: Collection<String> = emptyList(),
    ): McpToolCatalog {
        val prefixes = allowedToolPrefixes.map { it.trim() }.filter { it.isNotEmpty() }
        val geminiTools = mutableListOf<GeminiInteractionTool>()
        val targets = LinkedHashMap<String, ResolvedMcpToolTarget>()

        for (binding in bindings) {
            if (!binding.enabled) continue
            val discovered = toolsByAlias[binding.alias].orEmpty()
            for (tool in discovered) {
                val trimmedToolName = tool.name.trim()
                if (prefixes.isNotEmpty() && prefixes.none { trimmedToolName.startsWith(it) }) continue
                val geminiName = toGeminiName(binding.alias, tool.name)
                if (targets.containsKey(geminiName)) continue
                val parameters = normalizeSchema(tool.inputSchema)
                geminiTools.add(
                    GeminiInteractionTool.function(
                        name = geminiName,
                        description = "[${binding.alias}] ${tool.description}".trim(),
                        parameters = parameters,
                    ),
                )
                targets[geminiName] =
                    ResolvedMcpToolTarget(
                        binding = binding,
                        originalToolName = tool.name,
                    )
            }
        }

        return McpToolCatalog(
            geminiTools = geminiTools,
            targetsByGeminiName = targets,
        )
    }

    private fun normalizeSchema(schema: JsonObject): JsonObject {
        if (schema.containsKey("type")) return schema
        return buildJsonObject {
            put("type", "object")
            for ((k, v) in schema) {
                put(k, v)
            }
        }
    }
}
