package luna.assistant.schedule

import kotlinx.serialization.json.JsonObject

/** Result of evaluating a tool invocation under [UnattendedToolPolicy]. */
sealed interface ToolPolicyDecision {
    data object Allowed : ToolPolicyDecision

    data class Blocked(
        val reason: String,
    ) : ToolPolicyDecision
}

/**
 * Pure policy enforcing the `Unattended Execution Guardrail` during scheduled prompt runs:
 * - Blocks recursive schedule tools (`schedule_*`), `memory_forget`, destructive tools containing
 *   a `delete` or `remove` segment (e.g. `delete_*`, `remove_*`, `ledger_delete_entry`,
 *   `portfolio_delete_trade`), `gmail_trash`, and `gmail_disconnect` (checking both exposed
 *   namespaced `mcp__<alias>__<tool>` names and original MCP tool names).
 * - Permits read tools, `memory_save`, `ledger_add_entry`, `ledger_update_entry`,
 *   `gmail_create_label`, and reversible Gmail triage mutations (including multi-message batches
 *   up to the MCP server's per-call cap).
 */
object UnattendedToolPolicy {
    private const val MCP_PREFIX = "mcp__"
    private const val MCP_SEPARATOR = "__"

    private val BLOCKED_PREFIXES = listOf("schedule_")
    private val BLOCKED_DESTRUCTIVE_SEGMENTS = setOf("delete", "remove")
    private val BLOCKED_EXACT_NAMES = setOf("memory_forget", "gmail_trash", "gmail_disconnect")
    private val SEGMENT_DELIMITERS = charArrayOf('_', '-', '.')

    /** Returns `true` if [toolName] may be declared to Gemini during an unattended scheduled run. */
    fun isToolAllowedInDeclarations(toolName: String): Boolean = !isDisallowedName(toolName)

    /** Evaluates whether a specific tool call is permitted during an unattended scheduled run. */
    @Suppress("UNUSED_PARAMETER")
    fun evaluateCall(
        exposedToolName: String,
        originalToolName: String?,
        arguments: JsonObject,
    ): ToolPolicyDecision {
        if (isDisallowedName(exposedToolName) || (originalToolName != null && isDisallowedName(originalToolName))) {
            return ToolPolicyDecision.Blocked(
                "Tool '$exposedToolName' is blocked during unattended scheduled execution; " +
                    "list it as a proposal in your reply so the user can confirm interactively.",
            )
        }

        return ToolPolicyDecision.Allowed
    }

    private fun isDisallowedName(toolName: String): Boolean =
        extractNames(toolName).any { candidate ->
            candidate in BLOCKED_EXACT_NAMES ||
                BLOCKED_PREFIXES.any { candidate.startsWith(it) } ||
                candidate.split(*SEGMENT_DELIMITERS).any { it in BLOCKED_DESTRUCTIVE_SEGMENTS }
        }

    private fun extractNames(toolName: String): List<String> {
        val normalized = toolName.trim().lowercase()
        if (normalized.isEmpty()) return emptyList()
        val names = mutableListOf(normalized)
        if (normalized.startsWith(MCP_PREFIX)) {
            val sepIndex = normalized.indexOf(MCP_SEPARATOR, startIndex = MCP_PREFIX.length)
            if (sepIndex > MCP_PREFIX.length) {
                val original = normalized.substring(sepIndex + MCP_SEPARATOR.length)
                if (original.isNotEmpty()) {
                    names.add(original)
                }
            }
        }
        return names
    }
}
