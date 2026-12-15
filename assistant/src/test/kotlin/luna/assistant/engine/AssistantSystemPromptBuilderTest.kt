package luna.assistant.engine

import org.junit.jupiter.api.Test
import java.time.ZoneId
import kotlin.test.assertTrue

class AssistantSystemPromptBuilderTest {
    @Test
    fun `build includes timezone date time memory tools and destructive confirmation rule`() {
        val builder =
            AssistantSystemPromptBuilder(
                timezone = ZoneId.of("Asia/Taipei"),
                clockMs = { 1_700_000_000_000L }, // 2023-11-15T06:13:20+08:00
            )

        val prompt = builder.build(displayName = "Alice")

        assertTrue(prompt.contains("2023-11-15"), "Prompt must include local date in configured timezone")
        assertTrue(prompt.contains("Asia/Taipei"), "Prompt must include configured ZoneId")
        assertTrue(prompt.contains("Alice"), "Prompt must include user display name when provided")
        assertTrue(prompt.contains("memory_save"), "Prompt must document memory_save tool")
        assertTrue(prompt.contains("memory_search"), "Prompt must document memory_search tool")
        assertTrue(prompt.contains("memory_forget"), "Prompt must document memory_forget tool")
        assertTrue(prompt.contains("history_search"), "Prompt must document history_search tool")
        assertTrue(
            prompt.contains("delete_") && prompt.contains("remove_"),
            "Prompt must explicitly mention destructive tool prefixes delete_* and remove_*",
        )
        assertTrue(
            prompt.contains("確認"),
            "Prompt must instruct assistant to obtain user confirmation before destructive MCP tools",
        )
    }

    @Test
    fun `build omits user name section when displayName is blank`() {
        val builder =
            AssistantSystemPromptBuilder(
                timezone = ZoneId.of("UTC"),
                clockMs = { 1_700_000_000_000L },
            )

        val prompt = builder.build(displayName = "   ")

        assertTrue(prompt.contains("UTC"), "Prompt must include UTC timezone")
        assertTrue(prompt.contains("繁體中文"), "Prompt must instruct Traditional Chinese responses")
    }

    @Test
    fun `build explains conversation_history and current_user_message framing and guides unbound users to mcp add`() {
        val builder =
            AssistantSystemPromptBuilder(
                timezone = ZoneId.of("Asia/Taipei"),
                clockMs = { 1_700_000_000_000L },
            )

        val unboundPrompt = builder.build(displayName = "Alice", hasMcpTools = false)
        assertTrue(
            unboundPrompt.contains("<conversation_history>") && unboundPrompt.contains("<current_user_message>"),
            "Prompt must explain history vs current user message tags",
        )
        assertTrue(
            unboundPrompt.contains("/mcp add"),
            "Prompt for unbound principal must mention /mcp add guidance",
        )

        val boundPrompt = builder.build(displayName = "Alice", hasMcpTools = true)
        assertTrue(
            boundPrompt.contains("<conversation_history>") && boundPrompt.contains("<current_user_message>"),
            "Prompt for bound principal must also explain history vs current user message tags",
        )
    }
}
