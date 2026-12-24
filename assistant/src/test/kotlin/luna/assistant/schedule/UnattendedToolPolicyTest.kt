package luna.assistant.schedule

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UnattendedToolPolicyTest {
    @Test
    fun `blocks schedule memory_forget destructive prefixes gmail_trash and gmail_disconnect in declarations`() {
        val blockedNames =
            listOf(
                "schedule_create",
                "schedule_list",
                "schedule_update",
                "schedule_delete",
                "schedule_run_now",
                "memory_forget",
                "delete_note",
                "remove_item",
                "gmail_trash",
                "gmail_disconnect",
                "mcp__luna__schedule_create",
                "mcp__luna__memory_forget",
                "mcp__luna__ledger_delete_entry",
                "mcp__luna__portfolio_delete_trade",
                "ledger_delete_entry",
                "portfolio_delete_trade",
                "mcp__luna__gmail_remove_label",
                "mcp__ledger__delete_entry",
                "mcp__ledger__remove_category",
                "mcp__gmail__gmail_trash",
                "mcp__gmail__gmail_disconnect",
            )
        for (name in blockedNames) {
            assertFalse(
                UnattendedToolPolicy.isToolAllowedInDeclarations(name),
                "Declaration '$name' must be blocked during unattended scheduled runs",
            )
        }
    }

    @Test
    fun `evaluateCall blocks real built-in destructive MCP tools like ledger_delete_entry and portfolio_delete_trade`() {
        val realDestructiveTools =
            listOf(
                "mcp__luna__ledger_delete_entry" to "ledger_delete_entry",
                "mcp__luna__portfolio_delete_trade" to "portfolio_delete_trade",
                "mcp__luna__gmail_trash" to "gmail_trash",
                "mcp__luna__gmail_disconnect" to "gmail_disconnect",
                "mcp__luna__custom_remove_item" to "custom_remove_item",
            )
        for ((exposed, original) in realDestructiveTools) {
            val exposedOnly = UnattendedToolPolicy.evaluateCall(exposed, null)
            assertTrue(
                exposedOnly is ToolPolicyDecision.Blocked,
                "Exposed destructive tool '$exposed' must be blocked during unattended runs",
            )
            val withOriginal = UnattendedToolPolicy.evaluateCall(exposed, original)
            assertTrue(
                withOriginal is ToolPolicyDecision.Blocked,
                "Destructive tool '$exposed' (original '$original') must be blocked during unattended runs",
            )
        }
    }

    @Test
    fun `cross module check discovers destructive MCP tools from server sources and blocks every one`() {
        val mcpRoot =
            File("mcp-server/src/main/kotlin").takeIf { it.isDirectory }
                ?: File("../mcp-server/src/main/kotlin").takeIf { it.isDirectory }
        assertNotNull(
            mcpRoot,
            "mcp-server/src/main/kotlin must be locatable from the assistant test working directory",
        )

        val toolConstRegex =
            Regex("""\b(?:const\s+)?val\s+(TOOL_[A-Z0-9_]+)\s*(?::\s*String\s*)?=\s*"([^"]+)"""")
        val commentRegex = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")
        val destructiveVerbs = setOf("delete", "remove", "trash", "disconnect", "drop", "purge")
        val segmentRegex = Regex("""(?<=[a-z0-9])(?=[A-Z])|[_.-]""")
        // Keep in sync with Rule 25 (checkUnattendedDestructiveMcpTools) allowlistedDestructiveTools if ever populated.
        val allowlistedDestructiveTools: Map<String, String> = emptyMap()
        val discoveredDestructiveTools =
            buildSet {
                mcpRoot
                    .walkTopDown()
                    .filter { it.extension == "kt" }
                    .forEach { file ->
                        val uncommented = commentRegex.replace(file.readText(), "")
                        toolConstRegex.findAll(uncommented).forEach { match ->
                            val toolValue = match.groupValues[2]
                            val segments = segmentRegex.split(toolValue).map { it.lowercase() }
                            if (segments.any { it in destructiveVerbs }) add(toolValue)
                        }
                    }
            }

        assertTrue(
            discoveredDestructiveTools.containsAll(
                setOf("ledger_delete_entry", "portfolio_delete_trade", "gmail_trash", "gmail_disconnect"),
            ),
            "Discovered destructive tools must include ledger_delete_entry, portfolio_delete_trade, gmail_trash and gmail_disconnect, got $discoveredDestructiveTools",
        )
        assertFalse(
            "gmail_untrash" in discoveredDestructiveTools,
            "gmail_untrash restores messages and must not be treated as destructive (whole-segment matching)",
        )

        for (tool in discoveredDestructiveTools - allowlistedDestructiveTools.keys) {
            val exposedName = "mcp__luna__$tool"
            assertFalse(
                UnattendedToolPolicy.isToolAllowedInDeclarations(tool),
                "Declaration '$tool' discovered from mcp-server sources must be blocked in unattended runs",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(tool, null) is ToolPolicyDecision.Blocked,
                "Raw destructive tool '$tool' must be blocked by evaluateCall without originalToolName",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposedName, null) is ToolPolicyDecision.Blocked,
                "Exposed destructive tool '$exposedName' must be blocked by evaluateCall without originalToolName",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposedName, tool) is ToolPolicyDecision.Blocked,
                "Exposed destructive tool '$exposedName' with original '$tool' must be blocked by evaluateCall",
            )
        }
    }

    @Test
    fun `allows read tools memory_save ledger writes gmail_create_label and reversible gmail triage in declarations`() {
        val allowedNames =
            listOf(
                "memory_search",
                "memory_save",
                "history_search",
                "mcp__ledger__ledger_list_entries",
                "mcp__ledger__ledger_get_summary",
                "mcp__ledger__ledger_list_categories",
                "mcp__ledger__ledger_add_entry",
                "mcp__ledger__ledger_update_entry",
                "mcp__gmail__gmail_search_messages",
                "mcp__gmail__gmail_get_message",
                "mcp__gmail__gmail_get_thread",
                "mcp__gmail__gmail_list_labels",
                "mcp__gmail__gmail_get_attachment",
                "mcp__gmail__gmail_account_status",
                "mcp__gmail__gmail_get_auth_url",
                "mcp__gmail__gmail_create_label",
                "mcp__gmail__gmail_mark_read",
                "mcp__gmail__gmail_mark_unread",
                "mcp__gmail__gmail_archive",
                "mcp__gmail__gmail_unarchive",
                "mcp__gmail__gmail_star",
                "mcp__gmail__gmail_unstar",
                "mcp__gmail__gmail_modify_labels",
                "mcp__gmail__gmail_untrash",
            )
        for (name in allowedNames) {
            assertTrue(
                UnattendedToolPolicy.isToolAllowedInDeclarations(name),
                "Declaration '$name' must be allowed during unattended scheduled runs",
            )
        }
    }

    @Test
    fun `evaluateCall blocks disallowed tools via either exposed or original name`() {
        val byExposed =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__luna__gmail_trash",
                originalToolName = null,
            )
        assertTrue(byExposed is ToolPolicyDecision.Blocked, "Exposed gmail_trash must be blocked")

        val byOriginal =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__weird__alias_tool",
                originalToolName = "delete_record",
            )
        assertTrue(byOriginal is ToolPolicyDecision.Blocked, "Original delete_record must be blocked even behind different alias")

        val scheduleCall =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "schedule_create",
                originalToolName = null,
            )
        assertTrue(scheduleCall is ToolPolicyDecision.Blocked, "schedule_create must be blocked in unattended runs")

        val runNowCall =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "schedule_run_now",
                originalToolName = null,
            )
        assertTrue(runNowCall is ToolPolicyDecision.Blocked, "schedule_run_now must be blocked in unattended runs")

        val forgetCall =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "memory_forget",
                originalToolName = null,
            )
        assertTrue(forgetCall is ToolPolicyDecision.Blocked, "memory_forget must be blocked in unattended runs")
    }

    @Test
    fun `evaluateCall allows reversible gmail triage tools reads ledger writes and memory_save`() {
        val gmailTriageTools =
            listOf(
                "gmail_mark_read",
                "gmail_mark_unread",
                "gmail_archive",
                "gmail_unarchive",
                "gmail_star",
                "gmail_unstar",
                "gmail_modify_labels",
                "gmail_untrash",
            )
        for (tool in gmailTriageTools) {
            val exposed = "mcp__gmail__$tool"
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool) is ToolPolicyDecision.Allowed,
                "Reversible Gmail tool '$tool' must be allowed in unattended runs",
            )
        }

        assertTrue(
            UnattendedToolPolicy.evaluateCall("mcp__gmail__gmail_search_messages", "gmail_search_messages") is ToolPolicyDecision.Allowed,
            "Read tool gmail_search_messages must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall("mcp__ledger__ledger_add_entry", "ledger_add_entry") is ToolPolicyDecision.Allowed,
            "ledger_add_entry must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall("memory_save", null) is ToolPolicyDecision.Allowed,
            "memory_save must be allowed",
        )
    }

    @Test
    fun `evaluateCall handles combined alias containing double underscore using originalToolName and case-insensitive checks`() {
        val blockedCase =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__g__Gmail_Trash",
                originalToolName = null,
            )
        assertTrue(blockedCase is ToolPolicyDecision.Blocked, "Case-variant Gmail_Trash must be blocked")

        val blockedDestructiveWithNestedUnderscores =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__a__b__gmail_trash",
                originalToolName = "gmail_trash",
            )
        assertTrue(
            blockedDestructiveWithNestedUnderscores is ToolPolicyDecision.Blocked,
            "Destructive tool must be blocked via originalToolName even when alias contains double underscores",
        )

        val allowedTriageWithNestedUnderscores =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__a__b__gmail_modify_labels",
                originalToolName = "gmail_modify_labels",
            )
        assertTrue(
            allowedTriageWithNestedUnderscores is ToolPolicyDecision.Allowed,
            "Reversible triage tool must be allowed even when alias contains double underscores",
        )
    }

    @Test
    fun `exhaustive policy matrix enforces guardrail and declaration parity across all built-in MCP and local tools`() {
        val allRealTools =
            listOf(
                // Local memory tools
                ToolMatrixEntry("memory_save", null, blocked = false),
                ToolMatrixEntry("memory_search", null, blocked = false),
                ToolMatrixEntry("history_search", null, blocked = false),
                ToolMatrixEntry("memory_forget", null, blocked = true),
                // Local schedule tools (all blocked in unattended runs)
                ToolMatrixEntry("schedule_create", null, blocked = true),
                ToolMatrixEntry("schedule_list", null, blocked = true),
                ToolMatrixEntry("schedule_update", null, blocked = true),
                ToolMatrixEntry("schedule_delete", null, blocked = true),
                ToolMatrixEntry("schedule_run_now", null, blocked = true),
                // Real LedgerPlugin tools
                ToolMatrixEntry("mcp__luna__ledger_add_entry", "ledger_add_entry", blocked = false),
                ToolMatrixEntry("mcp__luna__ledger_list_entries", "ledger_list_entries", blocked = false),
                ToolMatrixEntry("mcp__luna__ledger_get_summary", "ledger_get_summary", blocked = false),
                ToolMatrixEntry("mcp__luna__ledger_update_entry", "ledger_update_entry", blocked = false),
                ToolMatrixEntry("mcp__luna__ledger_list_categories", "ledger_list_categories", blocked = false),
                ToolMatrixEntry("mcp__luna__ledger_delete_entry", "ledger_delete_entry", blocked = true),
                // Real PortfolioPlugin destructive tool
                ToolMatrixEntry("mcp__luna__portfolio_delete_trade", "portfolio_delete_trade", blocked = true),
                // Real GmailPlugin tools
                ToolMatrixEntry("mcp__luna__gmail_get_auth_url", "gmail_get_auth_url", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_account_status", "gmail_account_status", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_disconnect", "gmail_disconnect", blocked = true),
                ToolMatrixEntry("mcp__luna__gmail_search_messages", "gmail_search_messages", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_get_message", "gmail_get_message", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_get_thread", "gmail_get_thread", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_list_labels", "gmail_list_labels", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_get_attachment", "gmail_get_attachment", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_create_label", "gmail_create_label", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_trash", "gmail_trash", blocked = true),
                ToolMatrixEntry("mcp__luna__gmail_mark_read", "gmail_mark_read", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_mark_unread", "gmail_mark_unread", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_archive", "gmail_archive", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_unarchive", "gmail_unarchive", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_star", "gmail_star", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_unstar", "gmail_unstar", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_modify_labels", "gmail_modify_labels", blocked = false),
                ToolMatrixEntry("mcp__luna__gmail_untrash", "gmail_untrash", blocked = false),
            )

        for (entry in allRealTools) {
            val declAllowed = UnattendedToolPolicy.isToolAllowedInDeclarations(entry.exposed)
            assertTrue(
                declAllowed == !entry.blocked,
                "Declaration policy mismatch for ${entry.exposed}: expected allowed=${!entry.blocked}",
            )
            val decision = UnattendedToolPolicy.evaluateCall(entry.exposed, entry.original)
            assertTrue(
                (decision is ToolPolicyDecision.Blocked) == entry.blocked,
                "Policy mismatch for ${entry.exposed}: expected blocked=${entry.blocked}, got $decision",
            )
            assertTrue(
                (decision is ToolPolicyDecision.Allowed) == declAllowed,
                "Declaration/execution parity invariant violated for ${entry.exposed}",
            )
        }
    }

    private data class ToolMatrixEntry(
        val exposed: String,
        val original: String?,
        val blocked: Boolean,
    )
}
