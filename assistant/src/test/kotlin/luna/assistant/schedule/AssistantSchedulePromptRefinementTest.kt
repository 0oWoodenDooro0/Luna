package luna.assistant.schedule

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.config.AssistantConfig
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.SqlitePrincipalRepository
import luna.assistant.domain.InboundTurn
import luna.assistant.engine.AssistantEngineRuntime
import luna.assistant.engine.AssistantLlmPort
import luna.assistant.engine.AssistantMemoryServices
import luna.assistant.engine.PersonalAssistantEngine
import luna.assistant.engine.ScheduledPromptRunOutcome
import luna.assistant.mcp.BindingSecretCipher
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpAuthType
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.mcp.McpCredentials
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.MemoryExtractor
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.assistant.memory.SummaryGenerator
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssistantSchedulePromptRefinementTest {
    @TempDir
    lateinit var tempDir: Path

    private val taipei: ZoneId = ZoneId.of("Asia/Taipei")
    private val masterKey = "0123456789abcdef0123456789abcdef"
    private val alice = ScheduleOwner("alice", "line", "U-alice")
    private val nowMs: Long = ZonedDateTime.of(2026, 12, 24, 9, 0, 0, 0, taipei).toInstant().toEpochMilli()

    private fun newDb(): AssistantDatabase = AssistantDatabase.connect(dbPath = tempDir.resolve("refine-${System.nanoTime()}.db").toString())

    @Test
    fun `schedule_create refines compatible prompt, persists polished text, and returns warnings and original_prompt`() =
        runTest {
            newDb().use { db ->
                val repo = SqliteScheduledPromptRepository(db.sqlite, clock = { nowMs })
                var capturedRequest: SchedulePromptRefinementRequest? = null
                val refiner =
                    SchedulePromptRefiner { req ->
                        capturedRequest = req
                        SchedulePromptRefinementResult.Compatible(
                            refinedPrompt = "1. 搜尋昨天以前收件匣信件。\n2. 依現有標籤分類並批次封存（每次最多 20 封）。",
                            warnings = listOf("單次批次處理上限為 20 封"),
                        )
                    }
                val handler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = { nowMs },
                        promptRefiner = refiner,
                    )
                val tools =
                    listOf(
                        ScheduleToolCapability("mcp__luna__gmail_search_messages", "Search Gmail"),
                        ScheduleToolCapability("mcp__luna__gmail_archive", "Archive Gmail"),
                    )

                val result =
                    handler.execute(
                        toolName = "schedule_create",
                        arguments =
                            buildJsonObject {
                                put("title", "每日收件匣整理")
                                put("prompt", "幫我把昨天的信都分類封存")
                                put("schedule_kind", "DAILY")
                                put("time_of_day", "08:00")
                            },
                        owner = alice,
                        availableTools = tools,
                    )

                assertTrue(result is ScheduleToolResult.Success, "Compatible refinement must persist schedule, got $result")
                assertEquals(tools, capturedRequest?.availableTools, "Refiner must receive the principal's unattended tools")
                assertEquals(
                    "1. 搜尋昨天以前收件匣信件。\n2. 依現有標籤分類並批次封存（每次最多 20 封）。",
                    result.payload["prompt"]?.jsonPrimitive?.content,
                )
                assertEquals(true, result.payload["refined"]?.jsonPrimitive?.booleanOrNull)
                assertEquals("幫我把昨天的信都分類封存", result.payload["original_prompt"]?.jsonPrimitive?.content)
                assertEquals(
                    listOf("單次批次處理上限為 20 封"),
                    (result.payload["warnings"] as JsonArray).map { it.jsonPrimitive.content },
                )

                val stored = repo.listByPrincipal(alice.assistantUserId)
                assertEquals(1, stored.size)
                assertEquals(
                    "1. 搜尋昨天以前收件匣信件。\n2. 依現有標籤分類並批次封存（每次最多 20 封）。",
                    stored.first().content.prompt,
                    "Repository must store the refined prompt",
                )
            }
        }

    @Test
    fun `schedule_create rejects incompatible prompt without saving and surfaces reasons and suggestion`() =
        runTest {
            newDb().use { db ->
                val repo = SqliteScheduledPromptRepository(db.sqlite, clock = { nowMs })
                val refiner =
                    SchedulePromptRefiner {
                        SchedulePromptRefinementResult.Incompatible(
                            reasons = listOf("系統不支援自動寄信", "無人值守排程禁止將郵件移至垃圾桶"),
                            suggestedPrompt = "改為整理廣告信並封存，同時列出建議刪除清單",
                        )
                    }
                val handler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = { nowMs },
                        promptRefiner = refiner,
                    )

                val result =
                    handler.execute(
                        toolName = "schedule_create",
                        arguments =
                            buildJsonObject {
                                put("title", "自動回信刪信")
                                put("prompt", "幫我回信給客戶並把廣告丟垃圾桶")
                                put("schedule_kind", "DAILY")
                                put("time_of_day", "09:00")
                            },
                        owner = alice,
                    )

                assertTrue(result is ScheduleToolResult.Failure, "Incompatible prompt must be rejected")
                assertTrue(result.message.contains("系統不支援自動寄信"), "Failure must include first reason")
                assertTrue(result.message.contains("移至垃圾桶"), "Failure must include second reason")
                assertTrue(result.message.contains("建議調整"), "Failure must include suggested prompt")
                assertTrue(repo.listByPrincipal(alice.assistantUserId).isEmpty(), "Rejected schedule must not be saved")
            }
        }

    @Test
    fun `schedule_create fails open when refiner degrades or throws and rethrows CancellationException`() =
        runTest {
            newDb().use { db ->
                val repo = SqliteScheduledPromptRepository(db.sqlite, clock = { nowMs })
                val degradedHandler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = { nowMs },
                        promptRefiner = { SchedulePromptRefinementResult.Degraded("gemini timeout") },
                    )
                val degradedRes =
                    degradedHandler.execute(
                        toolName = "schedule_create",
                        arguments =
                            buildJsonObject {
                                put("title", "喝水提醒")
                                put("prompt", "提醒我喝水")
                                put("schedule_kind", "DAILY")
                                put("time_of_day", "10:00")
                            },
                        owner = alice,
                    )
                assertTrue(degradedRes is ScheduleToolResult.Success, "Degraded refiner must fail open")
                assertEquals("提醒我喝水", degradedRes.payload["prompt"]?.jsonPrimitive?.content)
                assertEquals(false, degradedRes.payload["refined"]?.jsonPrimitive?.booleanOrNull)
                assertTrue(
                    degradedRes.payload["refinement_warning"]
                        ?.jsonPrimitive
                        ?.content
                        .orEmpty()
                        .isNotBlank(),
                    "Degraded refiner must surface a non-blank refinement_warning",
                )

                val throwingHandler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = { nowMs },
                        promptRefiner = { error("unexpected crash") },
                    )
                val threwRes =
                    throwingHandler.execute(
                        toolName = "schedule_create",
                        arguments =
                            buildJsonObject {
                                put("title", "伸展提醒")
                                put("prompt", "提醒我伸展")
                                put("schedule_kind", "DAILY")
                                put("time_of_day", "11:00")
                            },
                        owner = alice,
                    )
                assertTrue(threwRes is ScheduleToolResult.Success, "Unexpected refiner error must fail open")
                assertEquals(false, threwRes.payload["refined"]?.jsonPrimitive?.booleanOrNull)

                val blankCompatibleHandler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = { nowMs },
                        promptRefiner = { SchedulePromptRefinementResult.Compatible("   ") },
                    )
                val blankCompatibleRes =
                    blankCompatibleHandler.execute(
                        toolName = "schedule_create",
                        arguments =
                            buildJsonObject {
                                put("title", "空白回退測試")
                                put("prompt", "提醒我休息")
                                put("schedule_kind", "DAILY")
                                put("time_of_day", "11:30")
                            },
                        owner = alice,
                    )
                assertTrue(blankCompatibleRes is ScheduleToolResult.Success, "Blank refinedPrompt must fail open")
                assertEquals("提醒我休息", blankCompatibleRes.payload["prompt"]?.jsonPrimitive?.content)
                assertEquals(false, blankCompatibleRes.payload["refined"]?.jsonPrimitive?.booleanOrNull)
                assertTrue(
                    blankCompatibleRes.payload["refinement_warning"]
                        ?.jsonPrimitive
                        ?.content
                        .orEmpty()
                        .isNotBlank(),
                    "Blank refinedPrompt fallback must surface a non-blank refinement_warning",
                )

                val cancellingHandler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = { nowMs },
                        promptRefiner = { throw CancellationException("cancelled") },
                    )
                assertThrows<CancellationException> {
                    cancellingHandler.execute(
                        toolName = "schedule_create",
                        arguments =
                            buildJsonObject {
                                put("title", "取消測試")
                                put("prompt", "測試")
                                put("schedule_kind", "DAILY")
                                put("time_of_day", "12:00")
                            },
                        owner = alice,
                    )
                }
            }
        }

    @Test
    fun `schedule_update refines only when prompt changes and skips refiner on timing or status edits`() =
        runTest {
            newDb().use { db ->
                val repo = SqliteScheduledPromptRepository(db.sqlite, clock = { nowMs })
                val refinerCalls = AtomicInteger(0)
                var nextResult: SchedulePromptRefinementResult =
                    SchedulePromptRefinementResult.Compatible("潤飾後初始內容")
                val handler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = { nowMs },
                        promptRefiner = {
                            refinerCalls.incrementAndGet()
                            nextResult
                        },
                    )

                val created =
                    handler.execute(
                        "schedule_create",
                        buildJsonObject {
                            put("title", "每日整理")
                            put("prompt", "原始內容")
                            put("schedule_kind", "DAILY")
                            put("time_of_day", "08:00")
                        },
                        alice,
                    ) as ScheduleToolResult.Success
                val scheduleId = created.payload["id"]!!.jsonPrimitive.content
                assertEquals(1, refinerCalls.get())

                // Pause edit (no prompt) must skip refiner
                val paused =
                    handler.execute(
                        "schedule_update",
                        buildJsonObject {
                            put("schedule_id", scheduleId)
                            put("status", "PAUSED")
                        },
                        alice,
                    ) as ScheduleToolResult.Success
                assertEquals(1, refinerCalls.get(), "Status-only update must not call refiner")
                assertNull(paused.payload["refined"], "Unrefined update must not claim refined")

                // Incompatible prompt edit must be rejected without mutating DB
                nextResult = SchedulePromptRefinementResult.Incompatible(listOf("不支援自動寄信"))
                val rejected =
                    handler.execute(
                        "schedule_update",
                        buildJsonObject {
                            put("schedule_id", scheduleId)
                            put("prompt", "每天幫我自動寄信")
                        },
                        alice,
                    )
                assertTrue(rejected is ScheduleToolResult.Failure, "Incompatible prompt update must fail")
                assertEquals(2, refinerCalls.get())
                assertEquals("潤飾後初始內容", repo.findById(alice.assistantUserId, scheduleId)?.content?.prompt)

                // Compatible prompt edit must save refined prompt
                nextResult = SchedulePromptRefinementResult.Compatible("潤飾後新內容", listOf("最多處理 20 封"))
                val updated =
                    handler.execute(
                        "schedule_update",
                        buildJsonObject {
                            put("schedule_id", scheduleId)
                            put("prompt", "更新收件匣整理規則")
                        },
                        alice,
                    ) as ScheduleToolResult.Success
                assertEquals(3, refinerCalls.get())
                assertEquals("潤飾後新內容", updated.payload["prompt"]?.jsonPrimitive?.content)
                assertEquals(true, updated.payload["refined"]?.jsonPrimitive?.booleanOrNull)
            }
        }

    @Test
    fun `engine forwards only unattended-allowed tools to schedule refiner and allows 5-email unattended Gmail batch triage`() =
        runTest {
            val dbPath = tempDir.resolve("e2e-${System.nanoTime()}.db").toString()
            val config =
                AssistantConfig(
                    dbPath = dbPath,
                    masterKey = masterKey,
                    lineChannelSecret = "line-secret",
                    lineChannelAccessToken = "line-token",
                    geminiApiKey = "gemini-key",
                    trustedMcpHosts = listOf("mcp.internal"),
                )
            val mcpToolsJson =
                """[
                    {"name":"gmail_search_messages","description":"Search Gmail messages"},
                    {"name":"gmail_list_labels","description":"List Gmail labels"},
                    {"name":"gmail_modify_labels","description":"Modify labels on messages"},
                    {"name":"gmail_archive","description":"Archive messages"},
                    {"name":"gmail_trash","description":"Trash messages"},
                    {"name":"gmail_disconnect","description":"Disconnect Gmail"},
                    {"name":"ledger_add_entry","description":"Add ledger entry"},
                    {"name":"ledger_delete_entry","description":"Delete ledger entry"}
                ]"""
            val mcpCalls = mutableListOf<String>()
            val mockMcp =
                MockEngine { request ->
                    val body = (request.body as? TextContent)?.text.orEmpty()
                    if (body.contains("tools/list")) {
                        respond(
                            content = """{"jsonrpc":"2.0","id":1,"result":{"tools":$mcpToolsJson}}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        mcpCalls += body
                        respond(
                            content = """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"{\"status\":\"ok\"}"}]}}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
            var capturedTools: List<ScheduleToolCapability> = emptyList()
            val refiner =
                SchedulePromptRefiner { req ->
                    capturedTools = req.availableTools
                    SchedulePromptRefinementResult.Compatible(
                        refinedPrompt = "步驟1：搜尋早於今日收件匣信件；步驟2：套用標籤並批次封存（每次最多 20 封）。",
                    )
                }

            var isScheduledCall = false
            val llmPort =
                object : AssistantLlmPort {
                    override suspend fun interactWithTools(
                        request: GeminiInteractionRequest,
                        maxTurns: Int,
                        toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
                    ): InteractionExecutionResult {
                        if (!isScheduledCall) {
                            val createOut =
                                toolExecutor(
                                    GeminiInteractionFunctionCall(
                                        id = "c1",
                                        name = "schedule_create",
                                        arguments =
                                            buildJsonObject {
                                                put("title", "每日收件匣信件自動整理與封存")
                                                put("prompt", "每天早上8點整理昨天以前的信並封存")
                                                put("schedule_kind", "DAILY")
                                                put("time_of_day", "08:00")
                                            },
                                    ),
                                )
                            assertTrue(createOut is ToolExecutionOutcome.Result, "schedule_create must return a tool result")
                            return InteractionExecutionResult.Success("int-create", "已建立並潤飾排程")
                        }
                        // Unattended scheduled execution: 5-email batch label + archive must succeed!
                        val fiveIds = buildJsonArray { (1..5).forEach { add(JsonPrimitive("msg-$it")) } }
                        val labelOut =
                            toolExecutor(
                                GeminiInteractionFunctionCall(
                                    id = "s1",
                                    name = "mcp__luna__gmail_modify_labels",
                                    arguments =
                                        buildJsonObject {
                                            put("message_ids", fiveIds)
                                            put("add_label_ids", buildJsonArray { add(JsonPrimitive("Label_1")) })
                                        },
                                ),
                            )
                        val archiveOut =
                            toolExecutor(
                                GeminiInteractionFunctionCall(
                                    id = "s2",
                                    name = "mcp__luna__gmail_archive",
                                    arguments = buildJsonObject { put("message_ids", fiveIds) },
                                ),
                            )
                        val oversizedOut =
                            toolExecutor(
                                GeminiInteractionFunctionCall(
                                    id = "s3",
                                    name = "mcp__luna__gmail_archive",
                                    arguments =
                                        buildJsonObject {
                                            put("message_ids", buildJsonArray { (1..21).forEach { add(JsonPrimitive("msg-$it")) } })
                                        },
                                ),
                            )
                        assertFalse(
                            (labelOut as ToolExecutionOutcome.Result).payload.let {
                                (it as JsonObject)["blocked"]?.jsonPrimitive?.booleanOrNull == true
                            },
                            "5-email gmail_modify_labels batch must not be blocked",
                        )
                        assertFalse(
                            (archiveOut as ToolExecutionOutcome.Result).payload.let {
                                (it as JsonObject)["blocked"]?.jsonPrimitive?.booleanOrNull == true
                            },
                            "5-email gmail_archive batch must not be blocked",
                        )
                        assertTrue(
                            (oversizedOut as ToolExecutionOutcome.Result).payload.let {
                                (it as JsonObject)["blocked"]?.jsonPrimitive?.booleanOrNull == true
                            },
                            "21-email gmail_archive batch must be blocked",
                        )
                        return InteractionExecutionResult.Success("int-sched", "已完成 5 封信件標籤與封存")
                    }
                }

            val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                try {
                    val principalRepo = SqlitePrincipalRepository(db.sqlite)
                    val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                    val principal = principalRepo.resolveOrCreate("line", "U-alice", "Alice")
                    mcpRepo.saveBinding(
                        assistantUserId = principal.id,
                        alias = "luna",
                        endpointUrl = "https://mcp.internal/mcp",
                        credentials = McpCredentials(McpAuthType.BEARER, bearerToken = "tok"),
                    )
                    val memoryStore = SqlitePersonalMemoryStore(db)
                    val convRepo = SqliteConversationRepository(db.sqlite)
                    val scheduleRepo = SqliteScheduledPromptRepository(db.sqlite, clock = { nowMs })
                    val scheduleHandler =
                        AssistantScheduleToolHandler(
                            repository = scheduleRepo,
                            defaultTimezone = taipei,
                            clock = { nowMs },
                            promptRefiner = refiner,
                        )
                    val engine =
                        PersonalAssistantEngine(
                            config = config,
                            principalRepository = principalRepo,
                            mcpBindingRepository = mcpRepo,
                            httpMcpClient = HttpMcpClient(HttpClient(mockMcp), McpUrlValidator(config.trustedMcpHosts)),
                            memoryServices =
                                AssistantMemoryServices(
                                    memoryStore = memoryStore,
                                    conversationRepository = convRepo,
                                    rollingSummarizer = RollingSummarizer(convRepo, SummaryGenerator { "summary" }),
                                    memoryDistiller = MemoryDistiller(convRepo, memoryStore, MemoryExtractor { emptyList() }, 60_000L, bgScope),
                                ),
                            llmPort = llmPort,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope, clockMs = { nowMs }),
                            scheduleToolHandler = scheduleHandler,
                        )

                    val reply = engine.handleTurn(InboundTurn("line", "U-alice", "Alice", "每天8點整理信箱", receivedAtEpochMs = nowMs))
                    assertFalse(reply.isError, "Interactive schedule_create turn must succeed")

                    val forwardedNames = capturedTools.map { it.name }.toSet()
                    assertTrue("mcp__luna__gmail_archive" in forwardedNames, "Reversible gmail_archive must be in refiner tool list")
                    assertTrue("mcp__luna__gmail_modify_labels" in forwardedNames, "Reversible gmail_modify_labels must be in refiner tool list")
                    assertTrue("mcp__luna__ledger_add_entry" in forwardedNames, "ledger_add_entry must be in refiner tool list")
                    assertFalse("mcp__luna__gmail_trash" in forwardedNames, "Blocked gmail_trash must be excluded from refiner tool list")
                    assertFalse("mcp__luna__gmail_disconnect" in forwardedNames, "Blocked gmail_disconnect must be excluded")
                    assertFalse("mcp__luna__ledger_delete_entry" in forwardedNames, "Blocked ledger_delete_entry must be excluded")
                    assertFalse("memory_forget" in forwardedNames, "Blocked memory_forget must be excluded")
                    assertFalse(forwardedNames.any { it.startsWith("schedule_") }, "schedule_* tools must be excluded")

                    val savedPrompt = scheduleRepo.listByPrincipal(principal.id).single()
                    assertTrue(savedPrompt.content.prompt.contains("最多 20 封"), "Saved schedule must contain refined prompt")

                    isScheduledCall = true
                    val outcome = engine.handleScheduledPrompt(savedPrompt)
                    assertTrue(outcome is ScheduledPromptRunOutcome.Delivered, "Scheduled run must deliver reply")
                    assertEquals(2, mcpCalls.size, "Both 5-message modify_labels and archive calls must reach MCP; 21-message call blocked")
                } finally {
                    bgScope.cancel()
                }
            }
        }
}
