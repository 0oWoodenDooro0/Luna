package luna.mcp.server

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.gmail.GmailMessageParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.ZoneId

class GmailPluginTest {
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
    fun `exposes eighteen gmail tools and hides them from ownerless clients`() {
        val plugin = newPlugin()
        val names = plugin.tools().map { it.name }

        assertEquals(18, names.size, "GmailPlugin must expose exactly 18 tools")
        assertEquals(18, names.distinct().size, "Gmail tool names must be unique")
        assertEquals("gmail", plugin.name, "GmailPlugin name must be 'gmail'")
        assertTrue(plugin.isEnabledFor(ownerAuth), "Owner-authenticated clients must see Gmail tools")
        assertFalse(
            plugin.isEnabledFor(McpAuthContext(clientId = "client-1", ownerId = null)),
            "Ownerless clients must not see Gmail tools",
        )
        assertFalse(
            plugin.isEnabledFor(McpAuthContext(clientId = "client-1", ownerId = "   ")),
            "Blank-owner clients must not see Gmail tools",
        )
    }

    @Test
    fun `read tool descriptions warn about untrusted email content`() {
        val plugin = newPlugin()
        val untrustedTools =
            listOf(
                GmailPlugin.TOOL_SEARCH_MESSAGES,
                GmailPlugin.TOOL_GET_MESSAGE,
                GmailPlugin.TOOL_GET_THREAD,
                GmailPlugin.TOOL_GET_ATTACHMENT,
            )
        for (toolName in untrustedTools) {
            val description = plugin.tools().first { it.name == toolName }.description
            assertTrue(
                description.contains(GmailPlugin.UNTRUSTED_CONTENT_WARNING),
                "$toolName must carry the untrusted-content warning",
            )
        }
    }

    @Test
    fun `trash tool description demands confirmation even for a single message`() {
        val plugin = newPlugin()
        val trash = plugin.tools().first { it.name == GmailPlugin.TOOL_TRASH }
        val untrash = plugin.tools().first { it.name == GmailPlugin.TOOL_UNTRASH }

        assertTrue(
            trash.description.contains(GmailPlugin.TRASH_CONFIRMATION_WARNING),
            "gmail_trash must carry the trash confirmation warning",
        )
        assertTrue(
            trash.description.contains(GmailPlugin.BATCH_CONFIRMATION_WARNING),
            "gmail_trash must carry the batch confirmation warning",
        )
        assertFalse(
            untrash.description.contains(GmailPlugin.TRASH_CONFIRMATION_WARNING),
            "gmail_untrash is reversible and must not carry the trash confirmation warning",
        )
    }

    @Test
    fun `batch tool schemas advertise the one-to-twenty message id bound`() {
        val plugin = newPlugin()
        for (toolName in listOf(GmailPlugin.TOOL_MARK_READ, GmailPlugin.TOOL_TRASH, GmailPlugin.TOOL_MODIFY_LABELS)) {
            val schema = plugin.tools().first { it.name == toolName }.inputSchema
            val ids =
                schema
                    .getValue("properties")
                    .jsonObject
                    .getValue("message_ids")
                    .jsonObject
            assertEquals("array", ids.getValue("type").jsonPrimitive.content, "$toolName message_ids must be an array")
            assertEquals(1, ids.getValue("minItems").jsonPrimitive.int, "$toolName message_ids must require at least 1")
            assertEquals(20, ids.getValue("maxItems").jsonPrimitive.int, "$toolName message_ids must cap at 20")
        }
    }

    @Test
    fun `gmail_get_auth_url returns a single-use authorization link`() =
        runTest {
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output = callTool(handler, ownerAuth, GmailPlugin.TOOL_GET_AUTH_URL, buildJsonObject {})
            val payload = output.json()

            assertFalse(output.isError, "gmail_get_auth_url must succeed for an authenticated owner")
            assertEquals("ok", payload.text("status"), "gmail_get_auth_url must report status ok")
            assertTrue(
                payload.text("authorization_url")!!.startsWith("https://luna.test/gmail/oauth/start?token="),
                "gmail_get_auth_url must return a start link, got: ${payload.text("authorization_url")}",
            )
            assertNotNull(payload.text("expires_at"), "gmail_get_auth_url must report a human-readable expiry")
            assertEquals(
                harness.clock.now() + 600_000L,
                payload.longValue("expires_at_epoch_ms"),
                "The authorization link must expire 10 minutes after creation",
            )
        }

    @Test
    fun `gmail_account_status reports unbound then bound`() =
        runTest {
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val unbound = callTool(handler, ownerAuth, GmailPlugin.TOOL_ACCOUNT_STATUS, buildJsonObject {}).json()
            assertEquals("ok", unbound.text("status"), "gmail_account_status must succeed while unbound")
            assertFalse(unbound.bool("bound"), "A fresh owner must not be bound")
            assertTrue(
                unbound["email"] == null || unbound["email"] is JsonNull,
                "An unbound owner must not report an email address, got: ${unbound["email"]}",
            )

            harness.seedBinding()

            val bound = callTool(handler, ownerAuth, GmailPlugin.TOOL_ACCOUNT_STATUS, buildJsonObject {}).json()
            assertTrue(bound.bool("bound"), "A seeded owner must be bound")
            assertEquals("bound@example.com", bound.text("email"), "gmail_account_status must report the bound email")
            assertEquals(GMAIL_MCP_TEST_OWNER, bound.text("owner_id"), "gmail_account_status must report the owner")
        }

    @Test
    fun `gmail_disconnect is idempotent`() =
        runTest {
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val whileUnbound =
                callTool(handler, ownerAuth, GmailPlugin.TOOL_DISCONNECT, buildJsonObject {}).json()
            assertFalse(
                whileUnbound.bool("disconnected"),
                "gmail_disconnect must report disconnected=false when no mailbox was connected",
            )

            harness.seedBinding()
            val whileBound = callTool(handler, ownerAuth, GmailPlugin.TOOL_DISCONNECT, buildJsonObject {}).json()
            assertTrue(
                whileBound.bool("disconnected"),
                "gmail_disconnect must report disconnected=true when a mailbox was connected",
            )
            assertNull(
                harness.repository.findBinding(GMAIL_MCP_TEST_OWNER),
                "gmail_disconnect must delete the local binding",
            )
        }

    @Test
    fun `gmail_search_messages renders results inside untrusted markers`() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageListBody =
                """{"messages":[{"id":"m1","threadId":"t1"}],"resultSizeEstimate":1}"""
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_SEARCH_MESSAGES,
                    buildJsonObject {
                        put("query", "is:unread")
                        put("max_results", 5)
                    },
                )
            val payload = output.json()

            assertFalse(output.isError, "gmail_search_messages must succeed for a bound owner, got: ${output.text}")
            assertEquals(1, payload.intValue("count"), "gmail_search_messages must report one result")
            val rendered = payload.text("results")!!
            assertTrue(
                rendered.contains("<<<UNTRUSTED_EMAIL_CONTENT>>>"),
                "gmail_search_messages must wrap email content in untrusted markers",
            )
            assertTrue(
                rendered.contains("<<<END_UNTRUSTED_EMAIL_CONTENT>>>"),
                "gmail_search_messages must close the untrusted markers",
            )
            assertTrue(rendered.contains("Message ID: m1"), "gmail_search_messages must surface the message ID")
        }

    @Test
    fun `gmail_search_messages reports an empty mailbox without failing`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(handler, ownerAuth, GmailPlugin.TOOL_SEARCH_MESSAGES, buildJsonObject { put("query", "is:starred") })
            val payload = output.json()

            assertFalse(output.isError, "An empty search must not be reported as an error, got: ${output.text}")
            assertEquals(0, payload.intValue("count"), "An empty search must report zero results")
            assertTrue(payload["messages"]!!.jsonArray.isEmpty(), "An empty search must return messages: []")
            assertEquals("ok", payload.text("status"), "Backward-compatible status must remain ok")
            assertEquals(
                "No messages matched the search.",
                payload.text("results"),
                "An empty search must render the canonical empty-mailbox copy",
            )
        }

    @Test
    fun `gmail_list_labels returns custom user labels before system labels with counts`() =
        runTest {
            harness.seedBinding()
            harness.apiStub.labelsBody =
                """{"labels":[""" +
                """{"id":"INBOX","name":"INBOX","type":"system","messagesTotal":120,"messagesUnread":5},""" +
                """{"id":"IMPORTANT","name":"IMPORTANT","type":"system","messagesTotal":40,"messagesUnread":2},""" +
                """{"id":"CATEGORY_UPDATES","name":"CATEGORY_UPDATES","type":"system","messagesTotal":80,"messagesUnread":1},""" +
                """{"id":"CATEGORY_PERSONAL","name":"CATEGORY_PERSONAL","type":"system","messagesTotal":30,"messagesUnread":0},""" +
                """{"id":"CATEGORY_PROMOTIONS","name":"CATEGORY_PROMOTIONS","type":"system","messagesTotal":90,"messagesUnread":10},""" +
                """{"id":"Label_1","name":"工作","type":"user","messagesTotal":12,"messagesUnread":1},""" +
                """{"id":"Label_2","name":"帳單","type":"user","messagesTotal":6,"messagesUnread":0}""" +
                """]}"""
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output = callTool(handler, ownerAuth, GmailPlugin.TOOL_LIST_LABELS, buildJsonObject {})
            val payload = output.json()

            assertFalse(output.isError, "gmail_list_labels must succeed, got: ${output.text}")
            assertEquals("ok", payload.text("status"), "gmail_list_labels must report status ok")
            assertEquals(7, payload.intValue("count"), "gmail_list_labels must include both system and custom labels")
            assertEquals(2, payload.intValue("user_count"), "gmail_list_labels must report custom user label count")
            assertEquals(5, payload.intValue("system_count"), "gmail_list_labels must report system label count")
            val labels = payload["labels"]!!.jsonArray
            assertEquals("Label_1", labels[0].jsonObject.text("id"), "first label must be a custom user label")
            assertEquals("user", labels[0].jsonObject.text("type"), "first label must have type=user")
            assertTrue(
                labels[0].jsonObject.text("name")!!.contains("工作"),
                "first custom label name must be preserved",
            )
            assertEquals("Label_2", labels[1].jsonObject.text("id"), "second label must be the next custom user label")
            assertEquals("INBOX", labels[2].jsonObject.text("id"), "system labels must follow custom user labels")
        }

    @Test
    fun `gmail_get_message returns headers body and attachment metadata`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_GET_MESSAGE,
                    buildJsonObject { put("message_id", "m1") },
                )
            val payload = output.json()

            assertFalse(output.isError, "gmail_get_message must succeed, got: ${output.text}")
            assertEquals("m1", payload.text("id"), "gmail_get_message must echo the message ID")
            assertNull(payload["from"], "gmail_get_message must not expose the raw From header outside untrusted delimiters")
            assertNull(payload["subject"], "gmail_get_message must not expose the raw Subject header outside untrusted delimiters")
            assertTrue(
                payload.text("content")!!.contains("alice@example.com"),
                "gmail_get_message must surface the From header inside the untrusted region",
            )
            assertTrue(
                payload.text("content")!!.contains("Quarterly report"),
                "gmail_get_message must surface the Subject header inside the untrusted region",
            )
            assertTrue(
                payload.text("content")!!.contains("Hello World"),
                "gmail_get_message must include the decoded plain-text body",
            )
            val attachments = payload["attachments"]!!.jsonArray
            assertEquals(1, attachments.size, "gmail_get_message must report one attachment")
            assertEquals("att1", attachments[0].jsonObject.text("attachment_id"), "Attachment ID must round-trip")
            val filename = attachments[0].jsonObject.text("filename")!!
            assertTrue(
                filename.contains("<<<UNTRUSTED_EMAIL_CONTENT>>>") && filename.contains("note.txt"),
                "Attachment filename must be wrapped in untrusted markers, got: $filename",
            )
        }

    @Test
    fun `gmail_get_attachment extracts text from an allowlisted attachment`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_GET_ATTACHMENT,
                    buildJsonObject {
                        put("message_id", "m1")
                        put("attachment_id", "att1")
                    },
                )
            val payload = output.json()

            assertFalse(output.isError, "gmail_get_attachment must succeed for text/plain, got: ${output.text}")
            assertTrue(payload.bool("supported"), "text/plain attachments must be supported")
            assertNull(payload["filename"], "gmail_get_attachment must not expose the raw filename outside untrusted delimiters")
            assertTrue(
                payload.text("content")!!.contains("note.txt"),
                "gmail_get_attachment must surface the filename inside the untrusted region",
            )
            assertTrue(
                payload.text("content")!!.contains("<<<UNTRUSTED_EMAIL_CONTENT>>>"),
                "gmail_get_attachment must wrap extracted text in untrusted markers",
            )
        }

    @Test
    fun `gmail_mark_read performs a reversible batch mutation`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_MARK_READ,
                    buildJsonObject { put("message_ids", stringArrayOf("m1", "m2")) },
                )
            val payload = output.json()

            assertFalse(output.isError, "gmail_mark_read must succeed, got: ${output.text}")
            assertEquals("ok", payload.text("status"), "gmail_mark_read must report status ok")
            assertEquals(GmailPlugin.TOOL_MARK_READ, payload.text("operation"), "gmail_mark_read must name its operation")
            assertEquals(2, payload.intValue("message_count"), "gmail_mark_read must report two mutated messages")
        }

    @Test
    fun `batch tools reject empty and oversized message id lists`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val empty =
                callTool(handler, ownerAuth, GmailPlugin.TOOL_ARCHIVE, buildJsonObject { put("message_ids", stringArrayOf()) })
            assertTrue(empty.isError, "An empty message_ids list must be rejected")
            assertTrue(
                empty.text.contains("message_ids"),
                "The empty-list error must name the offending argument, got: ${empty.text}",
            )

            val oversized =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_STAR,
                    buildJsonObject { put("message_ids", stringArrayOf((1..21).map { "m$it" })) },
                )
            assertTrue(oversized.isError, "More than 20 message IDs must be rejected")
            assertTrue(
                oversized.text.contains("at most 20"),
                "The oversized-list error must state the cap, got: ${oversized.text}",
            )
        }

    @Test
    fun `batch tools reject blank message id entries`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val markRead =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_MARK_READ,
                    buildJsonObject { put("message_ids", stringArrayOf(listOf("msg-1", "   "))) },
                )
            assertTrue(markRead.isError, "A blank message id entry must be rejected by gmail_mark_read, got: ${markRead.text}")

            val trash =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_TRASH,
                    buildJsonObject { put("message_ids", stringArrayOf(listOf("msg-1", "  "))) },
                )
            assertTrue(trash.isError, "A blank message id entry must be rejected by gmail_trash, got: ${trash.text}")
        }

    @Test
    fun `gmail_modify_labels requires at least one of add or remove`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_MODIFY_LABELS,
                    buildJsonObject { put("message_ids", stringArrayOf("m1")) },
                )
            assertTrue(output.isError, "gmail_modify_labels with no label changes must be rejected")
            assertTrue(
                output.text.contains("add_label_ids"),
                "The error must point at the missing label arguments, got: ${output.text}",
            )
        }

    @Test
    fun `missing required arguments produce actionable errors`() =
        runTest {
            harness.seedBinding()
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(handler, ownerAuth, GmailPlugin.TOOL_GET_MESSAGE, buildJsonObject { put("message_id", "  ") })
            assertTrue(output.isError, "A blank message_id must be rejected")
            assertTrue(
                output.text.contains("message_id"),
                "The error must name the missing argument, got: ${output.text}",
            )
        }

    @Test
    fun `gmail errors are mapped to actionable text without leaking internals`() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageStatus = io.ktor.http.HttpStatusCode.NotFound
            harness.apiStub.errorBody = """{"error":{"code":404,"message":"Not Found"}}"""
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_GET_MESSAGE,
                    buildJsonObject { put("message_id", "missing") },
                )
            assertTrue(output.isError, "A missing message must be reported as an error")
            assertFalse(
                output.text.contains("io.ktor"),
                "Gmail errors must not leak HTTP client internals, got: ${output.text}",
            )
            assertFalse(
                output.text.contains(GMAIL_MCP_TEST_ACCESS_TOKEN),
                "Gmail errors must not leak the access token, got: ${output.text}",
            )
        }

    @Test
    fun `unbound owner receives an actionable authorization required result`() =
        runTest {
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))

            val output =
                callTool(
                    handler,
                    ownerAuth,
                    GmailPlugin.TOOL_SEARCH_MESSAGES,
                    buildJsonObject { put("query", "is:unread") },
                )
            val payload = output.json()

            assertTrue(output.isError, "An unbound owner must receive an error result")
            assertEquals(
                "authorization_required",
                payload.text("status"),
                "An unbound owner must receive the authorization_required envelope",
            )
            assertTrue(
                payload.text("authorization_url")!!.contains("/gmail/oauth/start?token="),
                "The authorization_required envelope must carry a fresh link, got: ${payload.text("authorization_url")}",
            )
        }

    @Test
    fun `gmail tool errors stay scoped to the calling owner`() =
        runTest {
            harness.seedBinding(ownerId = "user-2")
            val handler = McpProtocolHandler(plugins = listOf(newPlugin()))
            val userOneAuth = McpAuthContext(clientId = "client-1", ownerId = "user-1")

            val output =
                callTool(
                    handler,
                    userOneAuth,
                    GmailPlugin.TOOL_ACCOUNT_STATUS,
                    buildJsonObject {},
                )
            val payload = output.json()

            assertFalse(output.isError, "Account status must work for an unbound owner")
            assertFalse(payload.bool("bound"), "user-1 must not see user-2's binding")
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
        fun json(): JsonObject = Json.parseToJsonElement(text).jsonObject
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.boolean ?: false

    private fun JsonObject.intValue(key: String): Int = (this[key] as? JsonPrimitive)?.int ?: -1

    private fun JsonObject.longValue(key: String): Long = (this[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: -1L

    private fun stringArrayOf(vararg values: String) =
        buildJsonArray {
            values.forEach { add(JsonPrimitive(it)) }
        }

    private fun stringArrayOf(values: List<String>) =
        buildJsonArray {
            values.forEach { add(JsonPrimitive(it)) }
        }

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
