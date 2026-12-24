package luna.assistant.schedule

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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
 * - Permits reversible Gmail organization mutations (`gmail_mark_read`, `gmail_mark_unread`,
 *   `gmail_archive`, `gmail_unarchive`, `gmail_star`, `gmail_unstar`, `gmail_modify_labels`,
 *   `gmail_untrash`) up to [MAX_UNATTENDED_GMAIL_BATCH_SIZE] (20, aligned with `GmailPlugin`'s
 *   `MAX_BATCH_MESSAGE_IDS`) per call, while blocking oversized (`> 20`) or malformed non-array
 *   `messageIds` / `message_ids` payloads.
 * - Permits read tools, `memory_save`, `ledger_add_entry`, `ledger_update_entry`, and
 *   `gmail_create_label`.
 */
object UnattendedToolPolicy {
    private const val MCP_PREFIX = "mcp__"
    private const val MCP_SEPARATOR = "__"
    const val MAX_UNATTENDED_GMAIL_BATCH_SIZE = 20

    private val BLOCKED_PREFIXES = listOf("schedule_")
    private val BLOCKED_DESTRUCTIVE_SEGMENTS = setOf("delete", "remove")
    private val BLOCKED_EXACT_NAMES = setOf("memory_forget", "gmail_trash", "gmail_disconnect")
    private val SEGMENT_DELIMITERS = charArrayOf('_', '-', '.')
    private val GMAIL_MUTATION_TOOLS =
        setOf(
            "gmail_mark_read",
            "gmail_mark_unread",
            "gmail_archive",
            "gmail_unarchive",
            "gmail_star",
            "gmail_unstar",
            "gmail_modify_labels",
            "gmail_untrash",
        )
    private val MESSAGE_ID_ARRAY_KEYS = listOf("messageIds", "message_ids")

    /** Returns `true` if [toolName] may be declared to Gemini during an unattended scheduled run. */
    fun isToolAllowedInDeclarations(toolName: String): Boolean = !isDisallowedName(toolName)

    /** Evaluates whether a specific tool call is permitted during an unattended scheduled run. */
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

        val candidates = candidateNames(exposedToolName, originalToolName)
        if (candidates.any { it in GMAIL_MUTATION_TOOLS }) {
            for (key in MESSAGE_ID_ARRAY_KEYS) {
                val value = arguments[key] ?: continue
                when (value) {
                    is JsonNull -> {
                        continue
                    }

                    is JsonArray -> {
                        if (value.size > MAX_UNATTENDED_GMAIL_BATCH_SIZE) {
                            return ToolPolicyDecision.Blocked(
                                "Batch Gmail mutation '$exposedToolName' with ${value.size} messages exceeds the " +
                                    "unattended scheduled cap (max $MAX_UNATTENDED_GMAIL_BATCH_SIZE per call); " +
                                    "split into smaller batches or list the remaining proposals for user confirmation.",
                            )
                        }
                    }

                    else -> {
                        return ToolPolicyDecision.Blocked(
                            "Tool '$exposedToolName' has a malformed '$key' argument during unattended " +
                                "scheduled execution; expected a JSON array of at most $MAX_UNATTENDED_GMAIL_BATCH_SIZE ids.",
                        )
                    }
                }
            }
        }

        return ToolPolicyDecision.Allowed
    }

    private fun isDisallowedName(toolName: String): Boolean =
        extractNames(toolName).any { candidate ->
            candidate in BLOCKED_EXACT_NAMES ||
                BLOCKED_PREFIXES.any { candidate.startsWith(it) } ||
                candidate.split(*SEGMENT_DELIMITERS).any { it in BLOCKED_DESTRUCTIVE_SEGMENTS }
        }

    private fun candidateNames(
        exposedToolName: String,
        originalToolName: String?,
    ): Set<String> =
        buildSet {
            addAll(extractNames(exposedToolName))
            if (originalToolName != null) {
                addAll(extractNames(originalToolName))
            }
        }

    internal fun extractNames(toolName: String): List<String> {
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
