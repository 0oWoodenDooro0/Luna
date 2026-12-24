package luna.mcp.server

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.gmail.GmailMessageParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.ZoneId

/**
 * Covers the structured `"messages"` array added to the gmail_search_messages result envelope
 * (#413): every element mirrors the search summary, carrying structural ids and attacker-controlled
 * fields only inside Untrusted Email Content delimiters.
 */
class GmailStructuredMessagesTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var harness: GmailMcpHarness
    private val taipeiZone = ZoneId.of("Asia/Taipei")
    private val ownerAuth = McpAuthContext(clientId = "client-1", ownerId = GMAIL_MCP_TEST_OWNER)

    @BeforeEach
    fun setUp() {
        harness = GmailMcpHarness(tempDir)
    }

    @AfterEach
    fun tearDown() {
        harness.close()
    }

    @Test
    fun `gmail_search_messages exposes a structured messages array with wrapped untrusted fields`() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageListBody = """{"messages":[{"id":"m1","threadId":"t1"}],"resultSizeEstimate":1}"""
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_SEARCH_MESSAGES,
                    buildJsonObject { put("query", "is:unread") },
                )
            val payload = output.json()

            assertFalse(output.isError, "gmail_search_messages must succeed, got: ${output.text}")
            val messages = payload["messages"]!!.jsonArray
            assertEquals(1, messages.size, "gmail_search_messages must expose one structured message")
            val message = messages[0].jsonObject
            assertEquals("m1", message.text("id"), "Structured message must carry its structural id")
            assertEquals("t1", message.text("thread_id"), "Structured message must carry its thread id")
            assertEquals(
                listOf("INBOX", "UNREAD"),
                message["label_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
                "Structured message must carry its label IDs",
            )
            assertTrue(
                message.text("from")!!.contains("<<<UNTRUSTED_EMAIL_CONTENT>>>") &&
                    message.text("from")!!.contains("alice@example.com"),
                "from must be wrapped untrusted content, got: ${message.text("from")}",
            )
            assertTrue(message.text("subject")!!.contains("Quarterly report"), "subject must be surfaced")
            assertNotNull(message["to"], "to must be present when provided")
            assertNotNull(message["date"], "date must be present when provided")
            assertNotNull(message["snippet"], "snippet must be present when provided")
        }

    @Test
    fun `gmail_search_messages omits null summary fields as null in the structured array`() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageListBody = """{"messages":[{"id":"m1","threadId":"t1"}],"resultSizeEstimate":1}"""
            // A bare list ref hydrates from the default message body, which carries every header; use an
            // explicit hydration body without optional headers to exercise the null path.
            harness.apiStub.messageBody =
                """{"id":"m1","threadId":"t1","labelIds":["INBOX"],"snippet":null,"payload":{"headers":[]}}"""
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_SEARCH_MESSAGES,
                    buildJsonObject { put("query", "is:unread") },
                )
            val message = output.json()["messages"]!!.jsonArray[0].jsonObject

            assertTrue(message["from"] == null || message["from"]?.jsonPrimitive?.contentOrNull == null, "null from must not leak")
            assertTrue(message["to"] == null || message["to"]?.jsonPrimitive?.contentOrNull == null, "null to must not leak")
            assertTrue(message["subject"] == null || message["subject"]?.jsonPrimitive?.contentOrNull == null, "null subject must not leak")
        }

    private fun newPlugin(): GmailPlugin =
        GmailPlugin(
            gmailService = harness.service,
            gmailOAuthService = harness.oauthService,
            messageParser = GmailMessageParser(),
            timezone = taipeiZone,
        )

    private data class ToolCallOutput(
        val text: String,
        val isError: Boolean,
    ) {
        fun json(): JsonObject =
            kotlinx.serialization.json.Json
                .parseToJsonElement(text)
                .jsonObject
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private suspend fun callTool(
        handler: McpProtocolHandler,
        auth: McpAuthContext,
        toolName: String,
        arguments: JsonObject,
    ): ToolCallOutput {
        val requestBody =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 99)
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", toolName)
                        put("arguments", arguments)
                    },
                )
            }.toString()
        val raw = handler.handle(requestBody, auth)!!
        val result = Json.parseToJsonElement(raw).jsonObject["result"]!!.jsonObject
        val text =
            result["content"]!!
                .jsonArray
                .first()
                .jsonObject["text"]!!
                .jsonPrimitive.content
        val isError = result["isError"]?.jsonPrimitive?.boolean ?: false
        return ToolCallOutput(text = text, isError = isError)
    }
}
