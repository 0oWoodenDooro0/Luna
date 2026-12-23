package luna.assistant.schedule

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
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
                "memory_forget",
                "delete_note",
                "remove_item",
                "gmail_trash",
                "gmail_disconnect",
                "mcp__luna__schedule_create",
                "mcp__luna__memory_forget",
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
    fun `allows read tools memory_save ledger writes gmail_create_label and single-message gmail triage in declarations`() {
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

        val forgetCall =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = "memory_forget",
                originalToolName = null,
                arguments = buildJsonObject { put("memory_id", "m-1") },
            )
        assertTrue(forgetCall is ToolPolicyDecision.Blocked, "memory_forget must be blocked in unattended runs")
    }

    @Test
    fun `evaluateCall blocks gmail write tools when messageIds or message_ids has more than one id or is malformed`() {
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
        val batchCamel =
            buildJsonObject {
                put(
                    "messageIds",
                    buildJsonArray {
                        add(JsonPrimitive("m1"))
                        add(JsonPrimitive("m2"))
                    },
                )
            }
        val batchSnake =
            buildJsonObject {
                put(
                    "message_ids",
                    buildJsonArray {
                        add(JsonPrimitive("m1"))
                        add(JsonPrimitive("m2"))
                    },
                )
            }
        val malformed =
            buildJsonObject {
                put("messageIds", "m1,m2")
            }

        for (tool in gmailWriteTools) {
            val exposed = "mcp__gmail__$tool"
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool, batchCamel) is ToolPolicyDecision.Blocked,
                "$tool with 2 messageIds must be blocked",
            )
            assertTrue(
                UnattendedToolPolicy.evaluateCall(exposed, tool, batchSnake) is ToolPolicyDecision.Blocked,
                "$tool with 2 message_ids must be blocked",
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
                                add(JsonPrimitive("1"))
                                add(JsonPrimitive("2"))
                            },
                        )
                    },
            )
        assertTrue(
            blockedWithNestedUnderscores is ToolPolicyDecision.Blocked,
            "Batch mutation must be blocked via originalToolName even when alias contains double underscores",
        )
    }
}
