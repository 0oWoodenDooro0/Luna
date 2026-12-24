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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.config.AssistantConfig
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.AssistantJson
import luna.assistant.db.SqlitePrincipalRepository
import luna.assistant.domain.ChannelAdapter
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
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
import luna.assistant.schedule.NotifyMode
import luna.assistant.schedule.PipelineChoiceDecision
import luna.assistant.schedule.PipelineDecisionPort
import luna.assistant.schedule.PipelineNoulDecision
import luna.assistant.schedule.PipelineStep
import luna.assistant.schedule.ScheduleContent
import luna.assistant.schedule.ScheduleExecutionMode
import luna.assistant.schedule.ScheduleOwner
import luna.assistant.schedule.ScheduleRule
import luna.assistant.schedule.ScheduleSpec
import luna.assistant.schedule.ScheduleState
import luna.assistant.schedule.ScheduleTimestamps
import luna.assistant.schedule.ScheduledPipeline
import luna.assistant.schedule.ScheduledPipelineExecutor
import luna.assistant.schedule.ScheduledPrompt
import luna.assistant.schedule.ScheduledPromptDraft
import luna.assistant.schedule.ScheduledPromptRunner
import luna.assistant.schedule.ScheduledPromptStatus
import luna.assistant.schedule.SqliteScheduledPromptRepository
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ScheduledPipelineEngineIntegrationTest {
    @TempDir
    lateinit var tempDir: Path

    private val masterKey = "0123456789abcdef0123456789abcdef"
    private val taipeiZone = ZoneId.of("Asia/Taipei")
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-24T01:00:00Z"), taipeiZone)

    private class FakeDecisionPort(
        private val choiceId: String = "Label_1",
        private val confidence: Double = 0.9,
    ) : PipelineDecisionPort {
        override suspend fun evaluateNoul(
            inputText: String,
            instruction: String,
        ): PipelineNoulDecision = PipelineNoulDecision.Success(0.9)

        override suspend fun evaluateChoice(
            inputText: String,
            instruction: String,
            criteria: Map<String, String>,
        ): PipelineChoiceDecision = PipelineChoiceDecision.Success(choiceId, confidence)
    }

    private fun rpcResponse(payload: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put(
                "result",
                buildJsonObject {
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", payload.toString())
                                },
                            )
                        },
                    )
                },
            )
        }.toString()

    private class Harness(
        val db: AssistantDatabase,
        val principalRepo: SqlitePrincipalRepository,
        val mcpRepo: McpBindingRepository,
        val conversationRepo: SqliteConversationRepository,
        val scheduleRepo: SqliteScheduledPromptRepository,
        val bgScope: CoroutineScope,
        val engine: PersonalAssistantEngine,
        val llmCalls: MutableList<String>,
    ) : AutoCloseable {
        override fun close() {
            bgScope.cancel()
            db.close()
        }
    }

    private fun newHarness(
        emptyMessages: Boolean = false,
        includePipelineExecutor: Boolean = true,
    ): Harness {
        val dbPath = tempDir.resolve("pipe-eng-${System.nanoTime()}.db").toString()
        val config =
            AssistantConfig(
                dbPath = dbPath,
                masterKey = masterKey,
                lineChannelSecret = "sec",
                lineChannelAccessToken = "tok",
                geminiApiKey = "gem-key",
                trustedMcpHosts = listOf("mcp.internal"),
            )
        val db = AssistantDatabase.connect(dbPath)
        val principalRepo = SqlitePrincipalRepository(db.sqlite)
        val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
        val mockEngine =
            MockEngine { request ->
                val body = (request.body as TextContent).text
                val rpc = AssistantJson.codec.parseToJsonElement(body).jsonObject
                val method = rpc["method"]?.jsonPrimitive?.content.orEmpty()
                val content =
                    if (method == "tools/list") {
                        """
                        {"jsonrpc":"2.0","id":1,"result":{"tools":[
                          {"name":"gmail_list_labels","description":"list"},
                          {"name":"gmail_search_messages","description":"search"},
                          {"name":"gmail_modify_labels","description":"modify"}
                        ]}}
                        """.trimIndent()
                    } else {
                        val params = rpc["params"]?.jsonObject ?: buildJsonObject {}
                        val toolName = params["name"]?.jsonPrimitive?.content.orEmpty()
                        val args = params["arguments"]?.jsonObject ?: buildJsonObject {}
                        val payload =
                            when (toolName) {
                                "gmail_list_labels" -> {
                                    buildJsonObject {
                                        put("status", "ok")
                                        put(
                                            "labels",
                                            buildJsonArray {
                                                add(
                                                    buildJsonObject {
                                                        put("id", "Label_1")
                                                        put("name", "<<<UNTRUSTED_EMAIL_CONTENT>>>\nReceipts\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
                                                        put("type", "user")
                                                    },
                                                )
                                            },
                                        )
                                    }
                                }

                                "gmail_search_messages" -> {
                                    val msgs =
                                        if (emptyMessages) {
                                            emptyList()
                                        } else {
                                            listOf(
                                                buildJsonObject {
                                                    put("id", "m1")
                                                    put("thread_id", "t1")
                                                    put("label_ids", buildJsonArray { add(JsonPrimitive("INBOX")) })
                                                    put("from", "<<<UNTRUSTED_EMAIL_CONTENT>>>\nshop@example.com\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
                                                    put("subject", "<<<UNTRUSTED_EMAIL_CONTENT>>>\nYour Receipt\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
                                                    put("date", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n2026-12-20\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
                                                    put("snippet", "<<<UNTRUSTED_EMAIL_CONTENT>>>\nTotal $100\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
                                                },
                                            )
                                        }
                                    buildJsonObject {
                                        put("status", "ok")
                                        put("messages", JsonArray(msgs))
                                    }
                                }

                                else -> {
                                    buildJsonObject {
                                        put("status", "ok")
                                        put("message_ids", args["message_ids"] ?: JsonArray(emptyList()))
                                        put("added_label_ids", args["add_label_ids"] ?: JsonArray(emptyList()))
                                        put("removed_label_ids", args["remove_label_ids"] ?: JsonArray(emptyList()))
                                    }
                                }
                            }
                        rpcResponse(payload)
                    }
                respond(
                    content = content,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        val httpMcpClient = HttpMcpClient(HttpClient(mockEngine), McpUrlValidator(config.trustedMcpHosts))
        val memoryStore = SqlitePersonalMemoryStore(db)
        val conversationRepo = SqliteConversationRepository(db.sqlite)
        val clockMs = { fixedClock.instant().toEpochMilli() }
        val scheduleRepo = SqliteScheduledPromptRepository(db.sqlite, clock = clockMs)
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val distiller =
            MemoryDistiller(
                conversationRepository = conversationRepo,
                memoryStore = memoryStore,
                extractor = MemoryExtractor { emptyList() },
                debounceMs = 60_000L,
                scope = bgScope,
            )
        val llmCalls = mutableListOf<String>()
        val llmPort =
            object : AssistantLlmPort {
                override suspend fun interactWithTools(
                    request: GeminiInteractionRequest,
                    maxTurns: Int,
                    toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
                ): InteractionExecutionResult {
                    llmCalls.add(request.model)
                    return InteractionExecutionResult.Success("unused", "should not run LLM loop for pipeline")
                }
            }
        val pipelineExecutor =
            if (includePipelineExecutor) {
                ScheduledPipelineExecutor(httpMcpClient, FakeDecisionPort(), fixedClock)
            } else {
                null
            }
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
                        rollingSummarizer = RollingSummarizer(conversationRepo, SummaryGenerator { "sum" }),
                        memoryDistiller = distiller,
                    ),
                llmPort = llmPort,
                runtime = AssistantEngineRuntime(backgroundScope = bgScope, clockMs = clockMs),
                pipelineExecutor = pipelineExecutor,
            )
        return Harness(db, principalRepo, mcpRepo, conversationRepo, scheduleRepo, bgScope, engine, llmCalls)
    }

    private fun samplePipeline(): ScheduledPipeline =
        ScheduledPipeline(
            steps =
                listOf(
                    PipelineStep.GmailFetchLabels(),
                    PipelineStep.GmailFetchMessages(beforeDays = 1),
                    PipelineStep.DecisionChoiceLabel(threshold = 0.75),
                    PipelineStep.GmailApplyLabels(archive = true),
                ),
        )

    @Test
    fun `dispatches PIPELINE mode bypassing LLM loop and persists delivered summary into assistant_messages`() =
        runTest {
            newHarness().use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice", "Alice")
                h.mcpRepo.saveBinding(
                    assistantUserId = alice.id,
                    alias = "luna",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
                )
                val prompt =
                    h.scheduleRepo.create(
                        ScheduledPromptDraft(
                            owner = ScheduleOwner(alice.id, "line", "U-alice"),
                            content =
                                ScheduleContent(
                                    title = "每日發票整理",
                                    prompt = "自動分類發票",
                                    notifyMode = NotifyMode.ALWAYS,
                                    executionMode = ScheduleExecutionMode.PIPELINE,
                                    pipeline = samplePipeline(),
                                ),
                            rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), taipeiZone),
                        ),
                    )

                val outcome = assertIs<ScheduledPromptRunOutcome.Delivered>(h.engine.handleScheduledPrompt(prompt))
                assertTrue(outcome.replyText.contains("每日發票整理"), "Summary must include schedule title")
                assertTrue(outcome.replyText.contains("Receipts：1 封"), "Summary must include applied label count")
                assertEquals(0, h.llmCalls.size, "PIPELINE mode must not enter the interactive LLM tool loop")

                val history = h.conversationRepo.listHistory(alice.id, 10)
                assertEquals(2, history.size, "Delivered pipeline summary must persist user and assistant turns")
                assertEquals(outcome.replyText, history[0].content)
                assertEquals("pipeline:ok", history[0].toolTrace)
                assertEquals("[排程任務：每日發票整理] 自動分類發票", history[1].content)
            }
        }

    @Test
    fun `handles corrupt null pipeline and missing executor without persisting messages`() =
        runTest {
            newHarness().use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice")
                val corrupt =
                    ScheduledPrompt(
                        id = "corrupt-sched-1",
                        owner = ScheduleOwner(alice.id, "line", "U-alice"),
                        content =
                            ScheduleContent(
                                title = "損毀排程",
                                prompt = "分類",
                                executionMode = ScheduleExecutionMode.PIPELINE,
                                pipeline = null,
                            ),
                        rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), taipeiZone),
                        state = ScheduleState(ScheduledPromptStatus.ACTIVE, nextRunAtMs = 1_000L),
                        timestamps = ScheduleTimestamps(1_000L, 1_000L),
                    )
                val fail = assertIs<ScheduledPromptRunOutcome.Failed>(h.engine.handleScheduledPrompt(corrupt))
                assertTrue(fail.reason.contains("損毀"), "Corrupt null pipeline must report corruption error")
                assertEquals(0, h.conversationRepo.listHistory(alice.id, 10).size)
            }

            newHarness(includePipelineExecutor = false).use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice")
                val valid =
                    h.scheduleRepo.create(
                        ScheduledPromptDraft(
                            owner = ScheduleOwner(alice.id, "line", "U-alice"),
                            content =
                                ScheduleContent(
                                    title = "未啟用管線",
                                    prompt = "分類",
                                    executionMode = ScheduleExecutionMode.PIPELINE,
                                    pipeline = samplePipeline(),
                                ),
                            rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), taipeiZone),
                        ),
                    )
                val fail = assertIs<ScheduledPromptRunOutcome.Failed>(h.engine.handleScheduledPrompt(valid))
                assertTrue(fail.reason.contains("尚未啟用"), "Missing executor must explain pipeline executor is unavailable")
                assertEquals(0, h.conversationRepo.listHistory(alice.id, 10).size)
            }
        }

    @Test
    fun `CONDITIONAL silent skip avoids persistence and works with ScheduledPromptRunner triggerNow`() =
        runTest {
            newHarness(emptyMessages = true).use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice")
                h.mcpRepo.saveBinding(
                    assistantUserId = alice.id,
                    alias = "luna",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
                )
                val prompt =
                    h.scheduleRepo.create(
                        ScheduledPromptDraft(
                            owner = ScheduleOwner(alice.id, "line", "U-alice"),
                            content =
                                ScheduleContent(
                                    title = "空信箱測試",
                                    prompt = "整理信件",
                                    notifyMode = NotifyMode.CONDITIONAL,
                                    executionMode = ScheduleExecutionMode.PIPELINE,
                                    pipeline = samplePipeline(),
                                ),
                            rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), taipeiZone),
                        ),
                    )

                val directSkip = h.engine.handleScheduledPrompt(prompt)
                assertIs<ScheduledPromptRunOutcome.SilentSkip>(directSkip)
                assertEquals(0, h.conversationRepo.listHistory(alice.id, 10).size, "SilentSkip must not persist messages")

                val pushed = mutableListOf<OutboundReply>()
                val pushedSignal = CompletableDeferred<Unit>()
                val adapter =
                    object : ChannelAdapter {
                        override val channelName: String = "line"

                        override suspend fun sendReply(
                            turn: InboundTurn,
                            reply: OutboundReply,
                        ) = Unit

                        override suspend fun sendPush(
                            externalUserId: String,
                            reply: OutboundReply,
                        ) {
                            pushed.add(reply)
                            pushedSignal.complete(Unit)
                        }
                    }
                val runnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val runner =
                        ScheduledPromptRunner(
                            repository = h.scheduleRepo,
                            executor = h.engine,
                            channelAdapters = mapOf("line" to adapter),
                            scope = runnerScope,
                            clockMs = { fixedClock.instant().toEpochMilli() },
                        )
                    assertTrue(runner.triggerNow(prompt), "triggerNow must accept the pipeline schedule")
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) {
                            pushedSignal.await()
                        }
                    }
                } finally {
                    runnerScope.cancel()
                }
                assertEquals(1, pushed.size, "Manual triggerNow on SilentSkip must push manual completion notice")
                assertTrue(
                    pushed.single().text.contains("已手動執行完成"),
                    "Manual completion push must state manual run finished",
                )
            }
        }
}
