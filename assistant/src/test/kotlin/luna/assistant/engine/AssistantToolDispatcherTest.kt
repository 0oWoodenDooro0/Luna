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
import luna.assistant.schedule.AssistantScheduleToolHandler
import luna.assistant.schedule.ScheduleOwner
import luna.assistant.schedule.SchedulePromptRefinementResult
import luna.assistant.schedule.SchedulePromptRefiner
import luna.assistant.schedule.ScheduleToolCapability
import luna.assistant.schedule.SqliteScheduledPromptRepository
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

    @Test
    fun `buildScheduledTools filters disallowed MCP tools by resolved originalToolName when alias contains double underscore`() =
        runTest {
            withDispatcher { dispatcher ->
                val workBinding = sampleBinding(id = "b-work", alias = "my__work")
                val blockedAliasBinding = sampleBinding(id = "b-del", alias = "delete__box")
                val catalog =
                    McpToolNamespace.buildCatalog(
                        bindings = listOf(workBinding, blockedAliasBinding),
                        toolsByAlias =
                            mapOf(
                                "my__work" to
                                    listOf(
                                        discoveredTool("gmail_list_messages"),
                                        discoveredTool("gmail_archive"),
                                        discoveredTool("ledger_add_entry"),
                                        discoveredTool("gmail_trash"),
                                        discoveredTool("gmail_disconnect"),
                                        discoveredTool("memory_forget"),
                                        discoveredTool("schedule_create"),
                                        discoveredTool("ledger_delete_entry"),
                                    ),
                                "delete__box" to
                                    listOf(
                                        discoveredTool("gmail_search_messages"),
                                    ),
                            ),
                    )

                val scheduledNames = dispatcher.buildScheduledTools(catalog).mapNotNull { it.name }.toSet()

                assertTrue(
                    AssistantMemoryToolHandler.TOOL_MEMORY_SAVE in scheduledNames,
                    "Allowed built-in memory_save must be included in scheduled declarations",
                )
                assertTrue(
                    AssistantMemoryToolHandler.TOOL_MEMORY_SEARCH in scheduledNames,
                    "Allowed built-in memory_search must be included in scheduled declarations",
                )
                assertTrue(
                    AssistantMemoryToolHandler.TOOL_HISTORY_SEARCH in scheduledNames,
                    "Allowed built-in history_search must be included in scheduled declarations",
                )
                assertFalse(
                    AssistantMemoryToolHandler.TOOL_MEMORY_FORGET in scheduledNames,
                    "Disallowed built-in memory_forget must be excluded from scheduled declarations",
                )

                assertTrue(
                    "mcp__my__work__gmail_list_messages" in scheduledNames,
                    "Allowed __-aliased gmail_list_messages must be included in scheduled declarations",
                )
                assertTrue(
                    "mcp__my__work__gmail_archive" in scheduledNames,
                    "Allowed __-aliased gmail_archive must be included in scheduled declarations",
                )
                assertTrue(
                    "mcp__my__work__ledger_add_entry" in scheduledNames,
                    "Allowed __-aliased ledger_add_entry must be included in scheduled declarations",
                )

                val expectedExcluded =
                    listOf(
                        "mcp__my__work__gmail_trash",
                        "mcp__my__work__gmail_disconnect",
                        "mcp__my__work__memory_forget",
                        "mcp__my__work__schedule_create",
                        "mcp__my__work__ledger_delete_entry",
                        "mcp__delete__box__gmail_search_messages",
                    )
                for (name in expectedExcluded) {
                    assertFalse(
                        name in scheduledNames,
                        "Disallowed tool '$name' must be excluded from buildScheduledTools",
                    )
                }

                val blockedOnlyCatalog =
                    McpToolNamespace.buildCatalog(
                        bindings = listOf(workBinding),
                        toolsByAlias =
                            mapOf(
                                "my__work" to
                                    listOf(
                                        discoveredTool("gmail_trash"),
                                        discoveredTool("gmail_disconnect"),
                                    ),
                            ),
                    )
                val blockedOnlyScheduled =
                    dispatcher.buildScheduledTools(blockedOnlyCatalog).mapNotNull { it.name }.filter { it.startsWith("mcp__") }
                assertTrue(blockedOnlyScheduled.isEmpty(), "Catalog with only disallowed __-aliased Gmail tools must expose no MCP tools")
                assertFalse(
                    dispatcher.hasAllowedToolFamily(blockedOnlyCatalog, "gmail_", enforceUnattendedPolicy = true),
                    "hasAllowedToolFamily must stay aligned with buildScheduledTools for __-aliased disallowed tools",
                )

                val trace = mutableListOf<String>()
                val runtimeOutcome =
                    dispatcher.execute(
                        principalId = "u1",
                        mcpCatalog = blockedOnlyCatalog,
                        call =
                            GeminiInteractionFunctionCall(
                                id = "call-trash",
                                name = "mcp__my__work__gmail_trash",
                                arguments = buildJsonObject {},
                            ),
                        traceEntries = trace,
                        enforceUnattendedPolicy = true,
                    )
                val runtimePayload = assertIs<ToolExecutionOutcome.Result>(runtimeOutcome).payload.jsonObject
                assertTrue(
                    runtimePayload["blocked"]?.jsonPrimitive?.boolean == true,
                    "Runtime execute must also block __-aliased disallowed tool",
                )
            }
        }

    @Test
    fun `schedule_create passes refiner tool catalog filtered by resolved originalToolName for double underscore aliases`() =
        runTest {
            var capturedTools: List<ScheduleToolCapability> = emptyList()
            val refiner =
                SchedulePromptRefiner { request ->
                    capturedTools = request.availableTools
                    SchedulePromptRefinementResult.Compatible(refinedPrompt = request.prompt)
                }

            withDispatcher(promptRefiner = refiner) { dispatcher ->
                val workBinding = sampleBinding(id = "b-work", alias = "my__work")
                val catalog =
                    McpToolNamespace.buildCatalog(
                        bindings = listOf(workBinding),
                        toolsByAlias =
                            mapOf(
                                "my__work" to
                                    listOf(
                                        discoveredTool("gmail_list_messages"),
                                        discoveredTool("gmail_trash"),
                                        discoveredTool("gmail_disconnect"),
                                        discoveredTool("schedule_create"),
                                    ),
                            ),
                    )
                val trace = mutableListOf<String>()
                val outcome =
                    dispatcher.execute(
                        principalId = "u1",
                        mcpCatalog = catalog,
                        call =
                            GeminiInteractionFunctionCall(
                                id = "call-sched",
                                name = AssistantScheduleToolHandler.TOOL_SCHEDULE_CREATE,
                                arguments =
                                    buildJsonObject {
                                        put("title", "Daily inbox check")
                                        put("prompt", "Check unread Gmail messages")
                                        put("schedule_kind", "DAILY")
                                        put("time_of_day", "09:00")
                                    },
                            ),
                        traceEntries = trace,
                        scheduleOwner = ScheduleOwner(assistantUserId = "u1", channel = "line", externalUserId = "ext-1"),
                        enforceUnattendedPolicy = false,
                    )
                val payload = assertIs<ToolExecutionOutcome.Result>(outcome).payload.jsonObject
                assertTrue(payload["error"] == null, "schedule_create should succeed (got $payload)")

                val refinerToolNames = capturedTools.map { it.name }.toSet()
                assertTrue(
                    "mcp__my__work__gmail_list_messages" in refinerToolNames,
                    "Refiner catalog must include allowed __-aliased gmail_list_messages",
                )
                assertFalse(
                    "mcp__my__work__gmail_trash" in refinerToolNames,
                    "Refiner catalog must exclude __-aliased gmail_trash",
                )
                assertFalse(
                    "mcp__my__work__gmail_disconnect" in refinerToolNames,
                    "Refiner catalog must exclude __-aliased gmail_disconnect",
                )
                assertFalse(
                    "mcp__my__work__schedule_create" in refinerToolNames,
                    "Refiner catalog must exclude __-aliased schedule_create",
                )
                assertFalse(
                    AssistantMemoryToolHandler.TOOL_MEMORY_FORGET in refinerToolNames,
                    "Refiner catalog must exclude memory_forget",
                )
            }
        }

    private fun sampleBinding(
        id: String,
        alias: String,
    ): McpBindingRecord =
        McpBindingRecord(
            summary =
                McpBindingSummary(
                    id = id,
                    assistantUserId = "u1",
                    alias = alias,
                    endpointUrl = "https://mcp.internal/mcp",
                    authType = McpAuthType.BEARER,
                    enabled = true,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
        )

    private fun discoveredTool(name: String): McpDiscoveredTool =
        McpDiscoveredTool(name = name, description = "desc for $name", inputSchema = buildJsonObject { put("type", "object") })

    private suspend fun withDispatcher(
        promptRefiner: SchedulePromptRefiner? = null,
        block: suspend (AssistantToolDispatcher) -> Unit,
    ) {
        AssistantDatabase.connect(dbPath = tempDir.resolve("dispatcher-${System.nanoTime()}.db").toString()).use { db ->
            val httpMcpClient =
                HttpMcpClient(
                    httpClient = HttpClient(MockEngine { respond("", HttpStatusCode.OK) }),
                    urlValidator = McpUrlValidator(trustedHosts = listOf("mcp.internal")),
                )
            val memoryHandler =
                AssistantMemoryToolHandler(
                    memoryStore = SqlitePersonalMemoryStore(db),
                    conversationRepository = SqliteConversationRepository(db.sqlite),
                )
            val scheduleHandler =
                promptRefiner?.let { refiner ->
                    AssistantScheduleToolHandler(
                        repository = SqliteScheduledPromptRepository(sqlite = db.sqlite, clock = { 1_700_000_000_000L }),
                        clock = { 1_700_000_000_000L },
                        promptRefiner = refiner,
                    )
                }
            val dispatcher = AssistantToolDispatcher(memoryHandler, httpMcpClient, scheduleToolHandler = scheduleHandler)
            block(dispatcher)
        }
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
