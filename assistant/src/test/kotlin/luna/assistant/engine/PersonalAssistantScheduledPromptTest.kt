package luna.assistant.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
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
import luna.assistant.mcp.BindingSecretCipher
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpAuthType
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.mcp.McpCredentials
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.ConversationTurnDraft
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.MemoryExtractor
import luna.assistant.memory.MessageRole
import luna.assistant.memory.PersonalMemoryDraft
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.assistant.memory.SummaryGenerator
import luna.assistant.schedule.AssistantScheduleToolHandler
import luna.assistant.schedule.NotifyMode
import luna.assistant.schedule.ScheduleContent
import luna.assistant.schedule.ScheduleOwner
import luna.assistant.schedule.ScheduleRule
import luna.assistant.schedule.ScheduleSpec
import luna.assistant.schedule.ScheduleState
import luna.assistant.schedule.ScheduleTimestamps
import luna.assistant.schedule.ScheduledPrompt
import luna.assistant.schedule.ScheduledPromptDraft
import luna.assistant.schedule.ScheduledPromptStatus
import luna.assistant.schedule.ScheduledPromptTrigger
import luna.assistant.schedule.SqliteScheduledPromptRepository
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionRequest
import luna.gemini.GeminiUsageMetadata
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PersonalAssistantScheduledPromptTest {
    @TempDir
    lateinit var tempDir: Path

    private val masterKey = "0123456789abcdef0123456789abcdef"

    private fun testConfig(dbPath: String): AssistantConfig =
        AssistantConfig(
            dbPath = dbPath,
            masterKey = masterKey,
            lineChannelSecret = "line-secret",
            lineChannelAccessToken = "line-token",
            geminiApiKey = "gemini-key",
            trustedMcpHosts = listOf("mcp.internal"),
        )

    private class FakeLlmPort(
        private val handler: suspend (
            GeminiInteractionRequest,
            Int,
            suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
        ) -> InteractionExecutionResult,
    ) : AssistantLlmPort {
        val requests = mutableListOf<GeminiInteractionRequest>()

        override suspend fun interactWithTools(
            request: GeminiInteractionRequest,
            maxTurns: Int,
            toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
        ): InteractionExecutionResult {
            requests.add(request)
            return handler(request, maxTurns, toolExecutor)
        }
    }

    private class Harness(
        val db: AssistantDatabase,
        val principalRepo: SqlitePrincipalRepository,
        val mcpRepo: McpBindingRepository,
        val memoryStore: SqlitePersonalMemoryStore,
        val conversationRepo: SqliteConversationRepository,
        val scheduleRepo: SqliteScheduledPromptRepository,
        val bgScope: CoroutineScope,
        val engine: PersonalAssistantEngine,
        val mcpCalls: MutableList<String>,
    ) : AutoCloseable {
        override fun close() {
            bgScope.cancel()
            db.close()
        }
    }

    private fun newHarness(
        llmPort: AssistantLlmPort,
        clockMs: () -> Long = { 10_000_000L },
        manualTrigger: ScheduledPromptTrigger? = null,
        mcpToolsJson: String = "[]",
    ): Harness {
        val dbPath = tempDir.resolve("sched-${System.nanoTime()}.db").toString()
        val config = testConfig(dbPath)
        val db = AssistantDatabase.connect(dbPath = dbPath)
        val principalRepo = SqlitePrincipalRepository(db.sqlite)
        val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
        val mcpCalls = mutableListOf<String>()
        val mockEngine =
            MockEngine { request ->
                val body = (request.body as? TextContent)?.text.orEmpty()
                if (body.contains("tools/list")) {
                    respond(
                        content = """{"jsonrpc":"2.0","id":1,"result":{"tools":$mcpToolsJson}}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                } else {
                    mcpCalls.add(body)
                    respond(
                        content = """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"mcp-ok"}]}}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            }
        val httpMcpClient =
            HttpMcpClient(
                httpClient = HttpClient(mockEngine),
                urlValidator = McpUrlValidator(trustedHosts = config.trustedMcpHosts),
            )
        val memoryStore = SqlitePersonalMemoryStore(db)
        val conversationRepo = SqliteConversationRepository(db.sqlite)
        val scheduleRepo = SqliteScheduledPromptRepository(db.sqlite, clock = clockMs)
        val scheduleToolHandler =
            AssistantScheduleToolHandler(
                repository = scheduleRepo,
                defaultTimezone = ZoneId.of("Asia/Taipei"),
                clock = clockMs,
                manualTrigger = manualTrigger,
            )
        val summarizer = RollingSummarizer(conversationRepo, SummaryGenerator { "rolling summary" })
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val distiller =
            MemoryDistiller(
                conversationRepository = conversationRepo,
                memoryStore = memoryStore,
                extractor = MemoryExtractor { emptyList() },
                debounceMs = 60_000L,
                scope = bgScope,
            )
        val engine =
            PersonalAssistantEngine(
                config = config,
                principalRepository = principalRepo,
                mcpBindingRepository = mcpRepo,
                httpMcpClient = httpMcpClient,
                memoryServices =
                    AssistantMemoryServices(
                        memoryStore = memoryStore,
                        conversationRepository = conversationRepo,
                        rollingSummarizer = summarizer,
                        memoryDistiller = distiller,
                    ),
                llmPort = llmPort,
                runtime = AssistantEngineRuntime(backgroundScope = bgScope, clockMs = clockMs),
                scheduleToolHandler = scheduleToolHandler,
            )
        return Harness(db, principalRepo, mcpRepo, memoryStore, conversationRepo, scheduleRepo, bgScope, engine, mcpCalls)
    }

    private fun samplePrompt(
        assistantUserId: String,
        title: String = "每日帳單檢查",
        prompt: String = "檢查新帳單並記錄支出",
        notifyMode: NotifyMode = NotifyMode.ALWAYS,
        channel: String = "line",
        externalUserId: String = "U-alice",
    ): ScheduledPrompt =
        ScheduledPrompt(
            id = "sched-1",
            owner = ScheduleOwner(assistantUserId, channel, externalUserId),
            content = ScheduleContent(title, prompt, notifyMode),
            rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), ZoneId.of("Asia/Taipei")),
            state = ScheduleState(ScheduledPromptStatus.ACTIVE, nextRunAtMs = 10_000_000L),
            timestamps = ScheduleTimestamps(createdAtMs = 1_000L, updatedAtMs = 1_000L),
        )

    @Test
    fun `interactive handleTurn exposes schedule tools injects guidance and dispatches calls scoped to owner`() =
        runTest {
            val llm =
                FakeLlmPort { req, _, executor ->
                    val toolNames =
                        req.tools
                            .orEmpty()
                            .mapNotNull { it.name }
                            .toSet()
                    assertTrue(toolNames.contains("schedule_create"), "Interactive turn must expose schedule_create")
                    assertTrue(toolNames.contains("schedule_list"), "Interactive turn must expose schedule_list")
                    assertTrue(toolNames.contains("schedule_update"), "Interactive turn must expose schedule_update")
                    assertTrue(toolNames.contains("schedule_delete"), "Interactive turn must expose schedule_delete")
                    assertTrue(
                        req.systemInstruction.orEmpty().contains("schedule_create"),
                        "Interactive system prompt must include schedule tool instructions",
                    )

                    val okOutcome =
                        executor(
                            GeminiInteractionFunctionCall(
                                id = "c1",
                                name = "schedule_create",
                                arguments =
                                    buildJsonObject {
                                        put("title", "早安提醒")
                                        put("prompt", "整理今日待辦")
                                        put("schedule_kind", "DAILY")
                                        put("time_of_day", "08:30")
                                        put("notify_mode", "CONDITIONAL")
                                    },
                            ),
                        )
                    assertTrue(okOutcome is ToolExecutionOutcome.Result, "schedule_create must return Result")
                    val errOutcome =
                        executor(
                            GeminiInteractionFunctionCall(
                                id = "c2",
                                name = "schedule_create",
                                arguments = buildJsonObject { put("title", "") },
                            ),
                        )
                    assertTrue(errOutcome is ToolExecutionOutcome.Result, "Invalid schedule_create must fail open as Result")

                    InteractionExecutionResult.Success("int-s1", "已幫您建立每天 08:30 的早安提醒。")
                }

            newHarness(llm).use { h ->
                val reply =
                    h.engine.handleTurn(
                        InboundTurn("line", "U-alice", "Alice", "每天早上8點半提醒我整理今日待辦", receivedAtEpochMs = 10_000_000L),
                    )
                assertFalse(reply.isError, "Interactive schedule turn must succeed")
                val principal = h.principalRepo.resolveOrCreate("line", "U-alice")
                val created = h.scheduleRepo.listByPrincipal(principal.id)
                assertEquals(1, created.size, "Schedule must be persisted for principal")
                assertEquals("line", created.first().owner.channel)
                assertEquals("U-alice", created.first().owner.externalUserId)
                assertEquals(NotifyMode.CONDITIONAL, created.first().content.notifyMode)

                val assistantRecord = h.conversationRepo.listHistory(principal.id, 10).first()
                assertNotNull(assistantRecord.toolTrace, "Assistant turn must record toolTrace")
                assertTrue(assistantRecord.toolTrace.contains("schedule_create:ok"), "Trace must record schedule_create:ok")
                assertTrue(assistantRecord.toolTrace.contains("schedule_create:err"), "Trace must record schedule_create:err")
            }
        }

    @Test
    fun `handleScheduledPrompt filters declarations enforces runtime guardrails and persists Delivered runs`() =
        runTest {
            val nowMs = 10_000_000L
            val staleAtMs = nowMs - RollingSummarizer.IDLE_SUMMARIZATION_MS - 60_000L
            val toolsJson =
                """[
                    {"name":"ledger_add_entry","description":"Add ledger entry"},
                    {"name":"gmail_mark_read","description":"Mark read"},
                    {"name":"gmail_archive","description":"Reversibly archive messages. Before calling with more than one message ID, ask the user to confirm the exact list of messages."},
                    {"name":"gmail_trash","description":"Trash message"},
                    {"name":"gmail_disconnect","description":"Disconnect gmail"},
                    {"name":"delete_category","description":"Delete category"}
                ]"""
            val llm =
                FakeLlmPort { req, maxTurns, executor ->
                    assertEquals(15, maxTurns, "Scheduled execution must reuse config.maxToolSteps")
                    val system = req.systemInstruction.orEmpty()
                    assertTrue(system.contains("每日帳單檢查"), "System prompt must include schedule title")
                    assertTrue(system.contains("rolling summary"), "Idle summarization must run before scheduled prompt")
                    assertTrue(system.contains("Gmail 帳單預設歸類為生活支出"), "Personal Memory must be included in scheduled context")

                    val userInput =
                        req.input
                            .last()
                            .text
                            .orEmpty()
                    assertTrue(
                        userInput.contains("[排程任務：每日帳單檢查] 檢查 Gmail 帳單並記錄支出"),
                        "Scheduled input must carry tagged synthetic user turn",
                    )

                    val toolNames =
                        req.tools
                            .orEmpty()
                            .mapNotNull { it.name }
                            .toSet()
                    assertTrue(toolNames.contains("memory_save"), "memory_save must remain available")
                    assertTrue(toolNames.contains("mcp__luna__ledger_add_entry"), "ledger_add_entry must remain available")
                    assertTrue(toolNames.contains("mcp__luna__gmail_mark_read"), "gmail_mark_read must remain available")
                    assertTrue(toolNames.contains("mcp__luna__gmail_archive"), "gmail_archive must remain available")
                    assertFalse(toolNames.any { it.startsWith("schedule_") }, "schedule_* tools must never be exposed")
                    assertFalse(toolNames.contains("memory_forget"), "memory_forget must be filtered out")
                    assertFalse(toolNames.contains("mcp__luna__gmail_trash"), "gmail_trash must be filtered out")
                    assertFalse(toolNames.contains("mcp__luna__gmail_disconnect"), "gmail_disconnect must be filtered out")
                    assertFalse(toolNames.contains("mcp__luna__delete_category"), "delete_* must be filtered out")

                    // Runtime enforcement even if the model hallucinates or calls a blocked tool directly
                    val blockedTrash =
                        executor(GeminiInteractionFunctionCall("b1", "mcp__luna__gmail_trash", buildJsonObject {}))
                    assertBlockedResult(blockedTrash, "gmail_trash must be blocked at runtime")

                    val blockedForget =
                        executor(GeminiInteractionFunctionCall("b2", "memory_forget", buildJsonObject { put("memory_id", "m1") }))
                    assertBlockedResult(blockedForget, "memory_forget must be blocked at runtime")

                    val blockedSchedule =
                        executor(GeminiInteractionFunctionCall("b3", "schedule_create", buildJsonObject {}))
                    assertBlockedResult(blockedSchedule, "schedule_create must be blocked at runtime")

                    val allowedBatch =
                        executor(
                            GeminiInteractionFunctionCall(
                                "a1",
                                "mcp__luna__gmail_archive",
                                buildJsonObject {
                                    put(
                                        "message_ids",
                                        buildJsonArray {
                                            add(JsonPrimitive("m1"))
                                            add(JsonPrimitive("m2"))
                                        },
                                    )
                                },
                            ),
                        )
                    assertTrue(allowedBatch is ToolExecutionOutcome.Result, "Batch gmail_archive (>1 id) must execute unattended")
                    assertFalse(
                        (allowedBatch.payload as JsonObject)["blocked"]?.jsonPrimitive?.booleanOrNull == true,
                        "Batch gmail_archive must not be blocked during unattended runs",
                    )

                    val allowedSingle =
                        executor(
                            GeminiInteractionFunctionCall(
                                "a2",
                                "mcp__luna__gmail_mark_read",
                                buildJsonObject {
                                    put("messageIds", buildJsonArray { add(JsonPrimitive("m1")) })
                                },
                            ),
                        )
                    assertTrue(allowedSingle is ToolExecutionOutcome.Result, "Single-message gmail_mark_read must execute")

                    InteractionExecutionResult.Success(
                        interactionId = "int-run",
                        text = "已完成帳單檢查，並提案刪除舊標籤待您確認。",
                        usageMetadata = GeminiUsageMetadata(promptTokenCount = 456),
                    )
                }

            newHarness(llm, clockMs = { nowMs }, mcpToolsJson = toolsJson).use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice", "Alice")
                h.memoryStore.saveMemory(alice.id, PersonalMemoryDraft("preference", "Gmail 帳單預設歸類為生活支出", "user"))
                h.mcpRepo.saveBinding(
                    assistantUserId = alice.id,
                    alias = "luna",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
                )
                repeat(7) { idx ->
                    h.conversationRepo.appendMessage(
                        alice.id,
                        ConversationTurnDraft("line", MessageRole.USER, "old message $idx", sessionId = "s0", createdAt = staleAtMs + idx),
                    )
                }

                val outcome =
                    h.engine.handleScheduledPrompt(
                        samplePrompt(alice.id, prompt = "檢查 Gmail 帳單並記錄支出"),
                    )
                assertTrue(outcome is ScheduledPromptRunOutcome.Delivered, "Valid reply must return Delivered")
                assertEquals("已完成帳單檢查，並提案刪除舊標籤待您確認。", outcome.replyText)
                assertEquals(2, h.mcpCalls.size, "Both batch and single-message reversible Gmail calls should hit the server")

                val history = h.conversationRepo.listHistory(alice.id, 2)
                assertEquals(2, history.size, "Delivered scheduled run must persist user and assistant turns")
                val assistantTurn = history.first()
                val userTurn = history.last()
                assertEquals("[排程任務：每日帳單檢查] 檢查 Gmail 帳單並記錄支出", userTurn.content)
                assertEquals(456, userTurn.calibratedTokens)
                assertNotNull(assistantTurn.toolTrace, "Assistant turn must persist toolTrace")
                assertTrue(assistantTurn.toolTrace.contains("blocked"), "Trace must note blocked attempts")
            }
        }

    @Test
    fun `honors SILENT_SKIP only when notifyMode is CONDITIONAL and skips persistence`() =
        runTest {
            var modelText = "  [[SILENT_SKIP]] \n"
            val llm = FakeLlmPort { _, _, _ -> InteractionExecutionResult.Success("int-ss", modelText) }

            newHarness(llm).use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice")

                val conditionalSkip =
                    h.engine.handleScheduledPrompt(samplePrompt(alice.id, notifyMode = NotifyMode.CONDITIONAL))
                assertTrue(
                    conditionalSkip is ScheduledPromptRunOutcome.SilentSkip,
                    "CONDITIONAL run with exact [[SILENT_SKIP]] must return SilentSkip",
                )
                assertEquals(0, h.conversationRepo.listHistory(alice.id, 10).size, "SilentSkip must not persist messages")

                val alwaysRejectsSentinel =
                    h.engine.handleScheduledPrompt(samplePrompt(alice.id, notifyMode = NotifyMode.ALWAYS))
                assertTrue(
                    alwaysRejectsSentinel is ScheduledPromptRunOutcome.Failed,
                    "ALWAYS run returning literal [[SILENT_SKIP]] must fail instead of pushing raw sentinel",
                )
                assertEquals(0, h.conversationRepo.listHistory(alice.id, 10).size, "Failed ALWAYS sentinel run must not persist")

                modelText = "目前無新帳單 [[SILENT_SKIP]]"
                val partialDelivered =
                    h.engine.handleScheduledPrompt(samplePrompt(alice.id, notifyMode = NotifyMode.CONDITIONAL))
                assertTrue(
                    partialDelivered is ScheduledPromptRunOutcome.Delivered,
                    "Non-exact text containing [[SILENT_SKIP]] must be delivered normally",
                )
                assertEquals(2, h.conversationRepo.listHistory(alice.id, 10).size, "Delivered partial text must persist")
            }
        }

    @Test
    fun `fails cleanly without persisting for missing principal blank text MaxTurnsExceeded Error and FunctionCall`() =
        runTest {
            var nextResult: InteractionExecutionResult = InteractionExecutionResult.Success("i1", "   ")
            val llm = FakeLlmPort { _, _, _ -> nextResult }

            newHarness(llm).use { h ->
                val missingOutcome = h.engine.handleScheduledPrompt(samplePrompt("missing-principal"))
                assertTrue(missingOutcome is ScheduledPromptRunOutcome.Failed, "Missing principal must fail")
                assertEquals(0, llm.requests.size, "Missing principal must not invoke Gemini")

                val alice = h.principalRepo.resolveOrCreate("line", "U-alice")

                val failureResults =
                    listOf(
                        InteractionExecutionResult.Success("i-blank", "   "),
                        InteractionExecutionResult.Error.MaxTurnsExceeded(15, "too many turns"),
                        InteractionExecutionResult.Error.Timeout("timed out"),
                        InteractionExecutionResult.FunctionCall("i-fc", emptyList()),
                    )
                for (result in failureResults) {
                    nextResult = result
                    val outcome = h.engine.handleScheduledPrompt(samplePrompt(alice.id))
                    assertTrue(
                        outcome is ScheduledPromptRunOutcome.Failed,
                        "Result $result must produce ScheduledPromptRunOutcome.Failed",
                    )
                }
                assertEquals(0, h.conversationRepo.listHistory(alice.id, 10).size, "Failed scheduled runs must never persist")
            }
        }

    @Test
    fun `schedule_run_now queues the owned schedule interactively and stays blocked unattended`() =
        runTest {
            var scheduleId: String? = null
            val triggered = mutableListOf<ScheduledPrompt>()
            val outcomes = mutableListOf<ToolExecutionOutcome>()
            val llm =
                FakeLlmPort {
                    _,
                    _,
                    executor,
                    ->
                    outcomes +=
                        executor(
                            GeminiInteractionFunctionCall(
                                "rn1",
                                "schedule_run_now",
                                buildJsonObject { put("schedule_id", scheduleId.orEmpty()) },
                            ),
                        )
                    InteractionExecutionResult.Success("int-rn", "已立即執行")
                }

            newHarness(
                llm,
                manualTrigger =
                    ScheduledPromptTrigger {
                        triggered += it
                        true
                    },
            ).use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice")
                val created =
                    h.scheduleRepo.create(
                        ScheduledPromptDraft(
                            owner = ScheduleOwner(alice.id, "line", "U-alice"),
                            content = ScheduleContent("帳單檢查", "檢查新帳單"),
                            rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), ZoneId.of("Asia/Taipei")),
                        ),
                    )
                scheduleId = created.id

                h.engine.handleTurn(
                    InboundTurn("line", "U-alice", text = "立即執行帳單檢查", receivedAtEpochMs = 10_000_000L),
                )
                h.engine.handleScheduledPrompt(samplePrompt(alice.id))

                val interactive = outcomes[0]
                assertTrue(interactive is ToolExecutionOutcome.Result, "Interactive schedule_run_now must produce a tool result")
                val interactivePayload = interactive.payload as JsonObject
                assertEquals(true, interactivePayload["queued"]?.jsonPrimitive?.booleanOrNull, "Interactive schedule_run_now must report queued")
                assertEquals(created.id, interactivePayload["schedule_id"]?.jsonPrimitive?.content, "Interactive result must name the schedule")
                assertBlockedResult(outcomes[1], "Unattended schedule_run_now must be blocked")
                assertEquals(listOf(created.id), triggered.map { it.id }, "Only the interactive run may reach the manual trigger")
            }
        }

    @Test
    fun `handleScheduledPrompt serializes against live handleTurn via PrincipalTurnLock`() =
        runTest {
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val firstStarted = CompletableDeferred<Unit>()
            val llm =
                FakeLlmPort { _, _, _ ->
                    val cur = inFlight.incrementAndGet()
                    maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                    firstStarted.complete(Unit)
                    delay(25)
                    inFlight.decrementAndGet()
                    InteractionExecutionResult.Success("int-lock", "ok")
                }

            newHarness(llm).use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice")
                val scheduled = async { h.engine.handleScheduledPrompt(samplePrompt(alice.id)) }
                val interactive =
                    async {
                        firstStarted.await()
                        h.engine.handleTurn(InboundTurn("line", "U-alice", text = "hi", receivedAtEpochMs = 10_000_001L))
                    }
                awaitAll(scheduled, interactive)
                assertEquals(1, maxConcurrent.get(), "Scheduled and live turns for same principal must serialize")
            }
        }

    private fun assertBlockedResult(
        outcome: ToolExecutionOutcome,
        message: String,
    ) {
        assertTrue(outcome is ToolExecutionOutcome.Result, "$message (expected Result payload, got $outcome)")
        val obj: JsonObject = outcome.payload as JsonObject
        assertEquals(true, obj["isError"]?.jsonPrimitive?.booleanOrNull, "$message (isError must be true)")
        assertEquals(true, obj["blocked"]?.jsonPrimitive?.booleanOrNull, "$message (blocked must be true)")
        assertTrue(
            obj["error"]
                ?.jsonPrimitive
                ?.content
                .orEmpty()
                .isNotBlank(),
            "$message (error reason must be non-blank)",
        )
    }
}
