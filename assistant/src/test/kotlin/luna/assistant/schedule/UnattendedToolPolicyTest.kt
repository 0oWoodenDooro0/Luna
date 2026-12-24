package luna.assistant.schedule

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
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
            val exposedOnly = UnattendedToolPolicy.evaluateCall(exposed, null, buildJsonObject {})
            assertTrue(
                exposedOnly is ToolPolicyDecision.Blocked,
                "Exposed destructive tool '$exposed' must be blocked during unattended runs",
            )
            val withOriginal = UnattendedToolPolicy.evaluateCall(exposed, original, buildJsonObject {})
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
                UnattendedToolPolicy.evaluateCall(tool, null, buildJsonObject {}) is ToolPolicyDecision.Blocked,
                "Raw destructive tool '$tool' must be blocked by evaluateCall without originalToolName",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposedName, null, buildJsonObject {}) is ToolPolicyDecision.Blocked,
                "Exposed destructive tool '$exposedName' must be blocked by evaluateCall without originalToolName",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposedName, tool, buildJsonObject {}) is ToolPolicyDecision.Blocked,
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
                arguments = buildJsonObject {},
            )
        assertTrue(byExposed is ToolPolicyDecision.Blocked, "Exposed gmail_trash must be blocked")

        val byOriginal =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__weird__alias_tool",
                originalToolName = "delete_record",
                arguments = buildJsonObject {},
            )
        assertTrue(byOriginal is ToolPolicyDecision.Blocked, "Original delete_record must be blocked even behind different alias")

        val scheduleCall =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "schedule_create",
                originalToolName = null,
                arguments = buildJsonObject {},
            )
        assertTrue(scheduleCall is ToolPolicyDecision.Blocked, "schedule_create must be blocked in unattended runs")

        val runNowCall =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "schedule_run_now",
                originalToolName = null,
                arguments = buildJsonObject { put("schedule_id", "s-1") },
            )
        assertTrue(runNowCall is ToolPolicyDecision.Blocked, "schedule_run_now must be blocked in unattended runs")

        val forgetCall =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "memory_forget",
                originalToolName = null,
                arguments = buildJsonObject { put("memory_id", "m-1") },
            )
        assertTrue(forgetCall is ToolPolicyDecision.Blocked, "memory_forget must be blocked in unattended runs")
    }

    @Test
    fun `evaluateCall allows reversible gmail write batches up to 20 ids and blocks batches over 20 or malformed args`() {
        val gmailWriteTools =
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
        val batchFiveSnake =
            buildJsonObject {
                put("message_ids", buildJsonArray { (1..5).forEach { add(JsonPrimitive("m$it")) } })
            }
        val batchTwentyCamel =
            buildJsonObject {
                put("messageIds", buildJsonArray { (1..20).forEach { add(JsonPrimitive("m$it")) } })
            }
        val oversizedCamel =
            buildJsonObject {
                put("messageIds", buildJsonArray { (1..21).forEach { add(JsonPrimitive("m$it")) } })
            }
        val oversizedSnake =
            buildJsonObject {
                put("message_ids", buildJsonArray { (1..21).forEach { add(JsonPrimitive("m$it")) } })
            }
        val malformed =
            buildJsonObject {
                put("messageIds", "m1,m2")
            }

        for (tool in gmailWriteTools) {
            val exposed = "mcp__gmail__$tool"
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool, batchFiveSnake) is ToolPolicyDecision.Allowed,
                "$tool with 5 message_ids must be allowed in unattended reversible triage",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool, batchTwentyCamel) is ToolPolicyDecision.Allowed,
                "$tool with 20 messageIds (boundary cap) must be allowed",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool, oversizedCamel) is ToolPolicyDecision.Blocked,
                "$tool with 21 messageIds must be blocked",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool, oversizedSnake) is ToolPolicyDecision.Blocked,
                "$tool with 21 message_ids must be blocked",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool, malformed) is ToolPolicyDecision.Blocked,
                "$tool with malformed non-array messageIds must be blocked conservatively",
            )
        }
    }

    @Test
    fun `evaluateCall allows single-message zero-message and non-mutation calls`() {
        val singleCamel =
            buildJsonObject {
                put("messageIds", buildJsonArray { add(JsonPrimitive("m1")) })
            }
        val singleSnake =
            buildJsonObject {
                put("message_ids", buildJsonArray { add(JsonPrimitive("m1")) })
            }
        val emptyList =
            buildJsonObject {
                put("messageIds", buildJsonArray {})
            }
        val nullIds =
            buildJsonObject {
                put("messageIds", JsonNull)
            }

        assertTrue(
            UnattendedToolPolicy.evaluateCall("mcp__gmail__gmail_mark_read", "gmail_mark_read", singleCamel) is ToolPolicyDecision.Allowed,
            "Single messageIds gmail_mark_read must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall("mcp__gmail__gmail_archive", "gmail_archive", singleSnake) is ToolPolicyDecision.Allowed,
            "Single message_ids gmail_archive must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall("mcp__gmail__gmail_star", "gmail_star", emptyList) is ToolPolicyDecision.Allowed,
            "Empty messageIds gmail_star must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall("mcp__gmail__gmail_unstar", "gmail_unstar", nullIds) is ToolPolicyDecision.Allowed,
            "Null messageIds gmail_unstar must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall("mcp__gmail__gmail_search_messages", "gmail_search_messages", buildJsonObject {}) is ToolPolicyDecision.Allowed,
            "Read tool gmail_search_messages must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall(
                "mcp__ledger__ledger_add_entry",
                "ledger_add_entry",
                buildJsonObject { put("amount", 100) },
            ) is ToolPolicyDecision.Allowed,
            "ledger_add_entry must be allowed",
        )
        assertTrue(
            UnattendedToolPolicy.evaluateCall("memory_save", null, buildJsonObject { put("content", "fact") }) is ToolPolicyDecision.Allowed,
            "memory_save must be allowed",
        )
    }

    @Test
    fun `evaluateCall handles combined alias containing double underscore using originalToolName and case-insensitive checks`() {
        val blockedCase =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__g__Gmail_Trash",
                originalToolName = null,
                arguments = buildJsonObject {},
            )
        assertTrue(blockedCase is ToolPolicyDecision.Blocked, "Case-variant Gmail_Trash must be blocked")

        val blockedWithNestedUnderscores =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "mcp__a__b__gmail_modify_labels",
                originalToolName = "gmail_modify_labels",
                arguments =
                    buildJsonObject {
                        put(
                            "messageIds",
                            buildJsonArray {
                                (1..21).forEach { add(JsonPrimitive("$it")) }
                            },
                        )
                    },
            )
        assertTrue(
            blockedWithNestedUnderscores is ToolPolicyDecision.Blocked,
            "Oversized batch mutation (>20) must be blocked via originalToolName even when alias contains double underscores",
        )
    }

    @Test
    fun `exhaustive policy matrix enforces guardrail across all built-in MCP and local tools and argument shapes`() {
        val allRealTools =
            listOf(
                // Local memory tools
                ToolMatrixEntry("memory_save", null, blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("memory_search", null, blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("history_search", null, blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("memory_forget", null, blockedAlways = true, isGmailMutation = false),
                // Local schedule tools (all blocked in unattended runs)
                ToolMatrixEntry("schedule_create", null, blockedAlways = true, isGmailMutation = false),
                ToolMatrixEntry("schedule_list", null, blockedAlways = true, isGmailMutation = false),
                ToolMatrixEntry("schedule_update", null, blockedAlways = true, isGmailMutation = false),
                ToolMatrixEntry("schedule_delete", null, blockedAlways = true, isGmailMutation = false),
                ToolMatrixEntry("schedule_run_now", null, blockedAlways = true, isGmailMutation = false),
                // Real LedgerPlugin tools
                ToolMatrixEntry("mcp__luna__ledger_add_entry", "ledger_add_entry", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__ledger_list_entries", "ledger_list_entries", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__ledger_get_summary", "ledger_get_summary", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__ledger_update_entry", "ledger_update_entry", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__ledger_list_categories", "ledger_list_categories", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__ledger_delete_entry", "ledger_delete_entry", blockedAlways = true, isGmailMutation = false),
                // Real PortfolioPlugin destructive tool
                ToolMatrixEntry("mcp__luna__portfolio_delete_trade", "portfolio_delete_trade", blockedAlways = true, isGmailMutation = false),
                // Real GmailPlugin tools
                ToolMatrixEntry("mcp__luna__gmail_get_auth_url", "gmail_get_auth_url", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_account_status", "gmail_account_status", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_disconnect", "gmail_disconnect", blockedAlways = true, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_search_messages", "gmail_search_messages", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_get_message", "gmail_get_message", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_get_thread", "gmail_get_thread", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_list_labels", "gmail_list_labels", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_get_attachment", "gmail_get_attachment", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_create_label", "gmail_create_label", blockedAlways = false, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_trash", "gmail_trash", blockedAlways = true, isGmailMutation = false),
                ToolMatrixEntry("mcp__luna__gmail_mark_read", "gmail_mark_read", blockedAlways = false, isGmailMutation = true),
                ToolMatrixEntry("mcp__luna__gmail_mark_unread", "gmail_mark_unread", blockedAlways = false, isGmailMutation = true),
                ToolMatrixEntry("mcp__luna__gmail_archive", "gmail_archive", blockedAlways = false, isGmailMutation = true),
                ToolMatrixEntry("mcp__luna__gmail_unarchive", "gmail_unarchive", blockedAlways = false, isGmailMutation = true),
                ToolMatrixEntry("mcp__luna__gmail_star", "gmail_star", blockedAlways = false, isGmailMutation = true),
                ToolMatrixEntry("mcp__luna__gmail_unstar", "gmail_unstar", blockedAlways = false, isGmailMutation = true),
                ToolMatrixEntry("mcp__luna__gmail_modify_labels", "gmail_modify_labels", blockedAlways = false, isGmailMutation = true),
                ToolMatrixEntry("mcp__luna__gmail_untrash", "gmail_untrash", blockedAlways = false, isGmailMutation = true),
            )

        val payloadShapes =
            listOf(
                Triple("empty", buildJsonObject {}, false),
                Triple("null_ids", buildJsonObject { put("messageIds", JsonNull) }, false),
                Triple("zero_ids", buildJsonObject { put("messageIds", buildJsonArray {}) }, false),
                Triple("one_id", buildJsonObject { put("messageIds", buildJsonArray { add(JsonPrimitive("m1")) }) }, false),
                Triple(
                    "twenty_ids",
                    buildJsonObject {
                        put("messageIds", buildJsonArray { (1..20).forEach { add(JsonPrimitive("m$it")) } })
                    },
                    false,
                ),
                Triple(
                    "twenty_one_ids",
                    buildJsonObject {
                        put("messageIds", buildJsonArray { (1..21).forEach { add(JsonPrimitive("m$it")) } })
                    },
                    true,
                ),
                Triple(
                    "twenty_one_snake_ids",
                    buildJsonObject {
                        put("message_ids", buildJsonArray { (1..21).forEach { add(JsonPrimitive("m$it")) } })
                    },
                    true,
                ),
                Triple("malformed_ids", buildJsonObject { put("messageIds", "m1") }, true),
            )

        for (entry in allRealTools) {
            val declAllowed = UnattendedToolPolicy.isToolAllowedInDeclarations(entry.exposed)
            assertTrue(
                declAllowed == !entry.blockedAlways,
                "Declaration policy mismatch for ${entry.exposed}: expected allowed=${!entry.blockedAlways}",
            )
            for ((shapeName, args, isBatchOrMalformed) in payloadShapes) {
                val decision = UnattendedToolPolicy.evaluateCall(entry.exposed, entry.original, args)
                val expectBlocked = entry.blockedAlways || (entry.isGmailMutation && isBatchOrMalformed)
                assertTrue(
                    (decision is ToolPolicyDecision.Blocked) == expectBlocked,
                    "Policy mismatch for ${entry.exposed} with shape=$shapeName: expected blocked=$expectBlocked, got $decision",
                )
                if (!declAllowed) {
                    assertTrue(
                        decision is ToolPolicyDecision.Blocked,
                        "Monotonicity invariant violated: disallowed declaration ${entry.exposed} must never be Allowed on evaluateCall",
                    )
                }
            }
        }
    }

    @Test
    fun `guardrail descriptors stay consistent with actual policy enforcement`() {
        // Descriptor surface must reflect the real guardrail vocabulary.
        assertTrue(
            UnattendedToolPolicy.allBlockedPatterns.containsAll(
                listOf("delete_*", "remove_*", "memory_forget", "gmail_trash", "gmail_disconnect", "schedule_*"),
            ),
            "allBlockedPatterns must cover destructive segments, blocked exact names and schedule prefix, got ${UnattendedToolPolicy.allBlockedPatterns}",
        )
        assertTrue(
            UnattendedToolPolicy.reversibleGmailTriageTools.containsAll(
                listOf("gmail_create_label", "gmail_mark_read", "gmail_archive", "gmail_untrash"),
            ),
            "reversibleGmailTriageTools must cover reversible mutation tools plus gmail_create_label, got ${UnattendedToolPolicy.reversibleGmailTriageTools}",
        )

        // Every reversible tool must actually be allowed in declarations and single-message calls.
        for (tool in UnattendedToolPolicy.reversibleGmailTriageTools) {
            assertTrue(
                UnattendedToolPolicy.isToolAllowedInDeclarations(tool),
                "Reversible tool '$tool' listed for unattended triage must be allowed in declarations",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(tool, null, buildJsonObject {}) is ToolPolicyDecision.Allowed,
                "Reversible tool '$tool' must be allowed by evaluateCall",
            )
        }

        // Every blocked pattern (wildcard resolved to a concrete name) must actually be blocked.
        for (pattern in UnattendedToolPolicy.allBlockedPatterns) {
            val concreteName = pattern.replace("*", "sample")
            assertFalse(
                UnattendedToolPolicy.isToolAllowedInDeclarations(concreteName),
                "Declaration '$concreteName' derived from blocked pattern '$pattern' must be blocked",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(concreteName, null, buildJsonObject {}) is ToolPolicyDecision.Blocked,
                "Tool '$concreteName' derived from blocked pattern '$pattern' must be blocked by evaluateCall",
            )
        }
    }

    @Test
    fun `formatCodeList wraps items in backticks joining with separator and lastSeparator before final item`() {
        assertEquals("", UnattendedToolPolicy.formatCodeList(emptyList()), "Empty list must format as empty string")
        assertEquals(
            "`only`",
            UnattendedToolPolicy.formatCodeList(listOf("only")),
            "Single item must be a lone backticked entry without separators",
        )
        assertEquals(
            "`a`, `b`",
            UnattendedToolPolicy.formatCodeList(listOf("a", "b")),
            "Two items must use the default ', ' separator before both",
        )
        assertEquals(
            "`a`, `b`, `c`",
            UnattendedToolPolicy.formatCodeList(listOf("a", "b", "c")),
            "Three items must join every boundary with the default separator",
        )
        assertEquals(
            "`delete_*`、`remove_*`",
            UnattendedToolPolicy.formatCodeList(listOf("delete_*", "remove_*"), separator = "、"),
            "Custom separator must replace the default between all items",
        )
        assertEquals(
            "`a`, `b`, and `c`",
            UnattendedToolPolicy.formatCodeList(listOf("a", "b", "c"), lastSeparator = ", and "),
            "Custom lastSeparator must appear only before the final item",
        )
        assertEquals(
            "`a`、`b`、`c`、`d`",
            UnattendedToolPolicy.formatCodeList(listOf("a", "b", "c", "d"), separator = "、", lastSeparator = "、"),
            "Custom separator and lastSeparator may coincide",
        )
    }

    private data class ToolMatrixEntry(
        val exposed: String,
        val original: String?,
        val blockedAlways: Boolean,
        val isGmailMutation: Boolean,
    )
}
