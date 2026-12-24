package luna.assistant.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import luna.assistant.db.AssistantDatabase
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpAuthType
import luna.assistant.mcp.McpBindingRecord
import luna.assistant.mcp.McpBindingSummary
import luna.assistant.mcp.McpCredentials
import luna.assistant.mcp.McpDiscoveredTool
import luna.assistant.mcp.McpToolNamespace
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.AssistantMemoryToolHandler
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AssistantToolDispatcherTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `gmail_list_labels payload with system and custom labels is not truncated at 4000 chars`() =
        runTest {
            val systemLabels =
                listOf(
                    "CHAT",
                    "SENT",
                    "INBOX",
                    "IMPORTANT",
                    "TRASH",
                    "DRAFT",
                    "SPAM",
                    "CATEGORY_FORUMS",
                    "CATEGORY_UPDATES",
                    "CATEGORY_PERSONAL",
                    "CATEGORY_PROMOTIONS",
                    "CATEGORY_SOCIAL",
                    "YELLOW_STAR",
                    "ORANGE_STAR",
                    "RED_STAR",
                    "PURPLE_STAR",
                    "BLUE_STAR",
                    "GREEN_STAR",
                    "RED_CIRCLE",
                    "ORANGE_CIRCLE",
                    "YELLOW_CIRCLE",
                    "GREEN_CIRCLE",
                    "STARRED",
                    "UNREAD",
                )
            val customLabels = listOf("Label_1" to "工作", "Label_2" to "帳單", "Label_3" to "重要通知")
            val labelsPayload =
                buildJsonObject {
                    put("status", "ok")
                    put("count", systemLabels.size + customLabels.size)
                    putJsonArray("labels") {
                        systemLabels.forEach { id ->
                            add(
                                buildJsonObject {
                                    put("id", id)
                                    put("name", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n$id\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
                                    put("type", "system")
                                    put("message_count", 100)
                                    put("unread_count", 5)
                                },
                            )
                        }
                        customLabels.forEach { (id, name) ->
                            add(
                                buildJsonObject {
                                    put("id", id)
                                    put("name", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n$name\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
                                    put("type", "user")
                                    put("message_count", 12)
                                    put("unread_count", 1)
                                },
                            )
                        }
                    }
                }.toString()
            assertTrue(labelsPayload.length > 4_000, "Repro payload must exceed the legacy 4,000-char cap (got ${labelsPayload.length})")

            val resultPayload = invokeMcpTool(toolName = "gmail_list_labels", mcpText = labelsPayload)
            assertFalse(resultPayload["isError"]!!.jsonPrimitive.boolean, "gmail_list_labels must succeed")
            val text = resultPayload["text"]!!.jsonPrimitive.content
            val parsed = Json.parseToJsonElement(text).jsonObject
            val returnedIds = parsed["labels"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }

            assertEquals(systemLabels.size + customLabels.size, returnedIds.size, "All system and custom labels must survive dispatch")
            customLabels.forEach { (id, name) ->
                assertTrue(id in returnedIds, "Custom label '$name' ($id) must not be truncated away")
            }
            assertTrue(resultPayload["truncated"] == null, "Untruncated tool result must not set truncated flag")
        }

    @Test
    fun `oversized MCP tool output beyond max cap sets explicit truncation metadata`() =
        runTest {
            val oversizedText = "a".repeat(35_000)

            val resultPayload = invokeMcpTool(toolName = "gmail_get_thread", mcpText = oversizedText)

            assertFalse(resultPayload["isError"]!!.jsonPrimitive.boolean, "Oversized valid tool result must not be flagged as isError")
            val text = resultPayload["text"]!!.jsonPrimitive.content
            assertEquals(32_000, text.length, "Tool result exceeding cap must truncate to MAX_TOOL_RESULT_CHARS")
            assertTrue(resultPayload["truncated"]?.jsonPrimitive?.boolean == true, "Truncated MCP output must explicitly set truncated=true")
            assertEquals(35_000, resultPayload["originalLength"]?.jsonPrimitive?.int, "Truncated MCP output must report originalLength")
        }

    private suspend fun invokeMcpTool(
        toolName: String,
        mcpText: String,
    ) = AssistantDatabase.connect(dbPath = tempDir.resolve("dispatcher-${System.nanoTime()}.db").toString()).use { db ->
        val binding =
            McpBindingRecord(
                summary =
                    McpBindingSummary(
                        id = "b1",
                        assistantUserId = "u1",
                        alias = "luna",
                        endpointUrl = "https://mcp.internal/mcp",
                        authType = McpAuthType.BEARER,
                        enabled = true,
                        createdAt = 1L,
                        updatedAt = 1L,
                    ),
                credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
            )
        val rpcResponse =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put(
                    "result",
                    buildJsonObject {
                        putJsonArray("content") {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", mcpText)
                                },
                            )
                        }
                        put("isError", false)
                    },
                )
            }.toString()
        val mockEngine =
            MockEngine {
                respond(
                    content = rpcResponse,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        val httpMcpClient =
            HttpMcpClient(
                httpClient = HttpClient(mockEngine),
                urlValidator = McpUrlValidator(trustedHosts = listOf("mcp.internal")),
            )
        val memoryHandler =
            AssistantMemoryToolHandler(
                memoryStore = SqlitePersonalMemoryStore(db),
                conversationRepository = SqliteConversationRepository(db.sqlite),
            )
        val dispatcher = AssistantToolDispatcher(memoryHandler, httpMcpClient, scheduleToolHandler = null)
        val catalog =
            McpToolNamespace.buildCatalog(
                bindings = listOf(binding),
                toolsByAlias =
                    mapOf(
                        "luna" to
                            listOf(
                                McpDiscoveredTool(toolName, "desc", buildJsonObject { put("type", "object") }),
                            ),
                    ),
                allowedToolPrefixes = listOf("gmail_"),
            )
        val trace = mutableListOf<String>()
        val outcome =
            dispatcher.execute(
                principalId = "u1",
                mcpCatalog = catalog,
                call =
                    GeminiInteractionFunctionCall(
                        id = "call-1",
                        name = "mcp__luna__$toolName",
                        arguments = buildJsonObject {},
                    ),
                traceEntries = trace,
            )
        assertIs<ToolExecutionOutcome.Result>(outcome).payload.jsonObject
    }
}
