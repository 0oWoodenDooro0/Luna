package luna.assistant.schedule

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
import kotlinx.serialization.json.jsonArray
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
import luna.assistant.engine.AssistantEngineRuntime
import luna.assistant.engine.AssistantLlmPort
import luna.assistant.engine.AssistantMemoryServices
import luna.assistant.engine.PersonalAssistantEngine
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
import luna.gemini.DEFAULT_DECISION_MODEL
import luna.gemini.GeminiDecisionApiClient
import luna.gemini.GeminiHttpClientFactory
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduledPipelineEndToEndTest {
    @TempDir
    lateinit var tempDir: Path

    private val taipei: ZoneId = ZoneId.of("Asia/Taipei")
    private val masterKey = "0123456789abcdef0123456789abcdef"
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-24T01:00:00Z"), taipei)
    private val clockMs = { fixedClock.instant().toEpochMilli() }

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

    private fun labelObj(
        id: String,
        name: String,
        type: String = "user",
    ): JsonObject =
        buildJsonObject {
            put("id", id)
            put("name", name)
            put("type", type)
        }

    private fun messageObj(
        id: String,
        subject: String,
    ): JsonObject =
        buildJsonObject {
            put("id", id)
            put("thread_id", "thread-$id")
            put("label_ids", buildJsonArray { add(JsonPrimitive("INBOX")) })
            put("from", "<<<UNTRUSTED_EMAIL_CONTENT>>>\nsender@example.com\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("subject", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n$subject\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("date", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n2026-12-22\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("snippet", "<<<UNTRUSTED_EMAIL_CONTENT>>>\nSnippet for $subject\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
        }

    private fun gmailTools(): List<ScheduleToolCapability> =
        listOf(
            ScheduleToolCapability("mcp__luna__gmail_list_labels", "List Gmail labels"),
            ScheduleToolCapability("mcp__luna__gmail_search_messages", "Search Gmail messages"),
            ScheduleToolCapability("mcp__luna__gmail_modify_labels", "Modify labels on messages"),
        )

    private fun fourBlockPipelineJson(): String =
        """
        {
          "compatible": true,
          "execution_mode": "PIPELINE",
          "refined_prompt": "每日自動將收件匣昨天以前的郵件分類到現有標籤並封存",
          "warnings": ["每次批次最多處理 20 封"],
          "pipeline": {
            "version": 1,
            "steps": [
              {"type": "gmail_fetch_labels"},
              {"type": "gmail_fetch_messages", "before_days": 1, "only_inbox": true, "exclude_user_labeled": true, "max_messages": 200},
              {"type": "decision_choice_label", "threshold": 0.75},
              {"type": "gmail_apply_labels", "archive": true, "mark_read": false}
            ]
          }
        }
        """.trimIndent()

    @Test
    fun `full loop from schedule_create compile to SQLite to schedule_list to schedule_run_now push and transcript`() =
        runTest {
            val dbPath = tempDir.resolve("e2e-pipeline-${System.nanoTime()}.db").toString()
            val config =
                AssistantConfig(
                    dbPath = dbPath,
                    masterKey = masterKey,
                    lineChannelSecret = "sec",
                    lineChannelAccessToken = "tok",
                    geminiApiKey = "gem-key",
                    trustedMcpHosts = listOf("mcp.internal"),
                )
            val userLabels = (1..24).map { labelObj("Label_$it", "標籤$it") }
            val allLabels = listOf(labelObj("INBOX", "INBOX", "system")) + userLabels
            val page1 = (1..15).map { messageObj("m$it", "發票 #$it") }
            val page2 = (16..25).map { messageObj("m$it", if (it == 25) "不明信件" else "發票 #$it") }
            val modifyBatches = mutableListOf<Int>()

            val mockMcp =
                MockEngine { request ->
                    val body = (request.body as TextContent).text
                    val rpc = AssistantJson.codec.parseToJsonElement(body).jsonObject
                    val method = rpc["method"]?.jsonPrimitive?.content.orEmpty()
                    val responseBody =
                        if (method == "tools/list") {
                            """
                            {"jsonrpc":"2.0","id":1,"result":{"tools":[
                              {"name":"gmail_list_labels","description":"List labels"},
                              {"name":"gmail_search_messages","description":"Search messages"},
                              {"name":"gmail_modify_labels","description":"Modify labels"}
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
                                            put("labels", JsonArray(allLabels))
                                        }
                                    }

                                    "gmail_search_messages" -> {
                                        val pageToken = args["page_token"]?.jsonPrimitive?.content
                                        if (pageToken == null) {
                                            buildJsonObject {
                                                put("status", "ok")
                                                put("messages", JsonArray(page1))
                                                put("next_page_token", "page-2")
                                            }
                                        } else {
                                            buildJsonObject {
                                                put("status", "ok")
                                                put("messages", JsonArray(page2))
                                            }
                                        }
                                    }

                                    else -> {
                                        val ids = args["message_ids"]?.jsonArray ?: JsonArray(emptyList())
                                        modifyBatches += ids.size
                                        buildJsonObject {
                                            put("status", "ok")
                                            put("message_ids", ids)
                                            put("added_label_ids", args["add_label_ids"] ?: JsonArray(emptyList()))
                                            put("removed_label_ids", args["remove_label_ids"] ?: JsonArray(emptyList()))
                                        }
                                    }
                                }
                            rpcResponse(payload)
                        }
                    respond(
                        content = responseBody,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

            val decisionModelsSeen = mutableListOf<String>()
            val mockDecisionEngine =
                MockEngine { request ->
                    val bodyText = (request.body as TextContent).text
                    val reqJson = AssistantJson.codec.parseToJsonElement(bodyText).jsonObject
                    decisionModelsSeen += reqJson["model"]?.jsonPrimitive?.content.orEmpty()
                    val isUncertain = bodyText.contains("不明信件")
                    val answer =
                        if (isUncertain) {
                            """{"answers":{"choice":{"type":"choice","choice":"Label_1","confidence":0.42}}}"""
                        } else {
                            """{"answers":{"choice":{"type":"choice","choice":"Label_1","confidence":0.93}}}"""
                        }
                    respond(
                        content = answer,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val decisionHttpClient = GeminiHttpClientFactory.create(mockDecisionEngine, installContentNegotiation = false)
            val decisionApiClient = GeminiDecisionApiClient(httpClient = decisionHttpClient)
            val decisionPort =
                GeminiPipelineDecisionPort(
                    apiClient = decisionApiClient,
                    apiKey = config.geminiApiKey,
                    model = config.decisionModel,
                )

            val mockRefinerEngine =
                MockEngine {
                    val payload =
                        buildJsonObject {
                            put("id", "int-compile")
                            put("status", "completed")
                            put("output_text", fourBlockPipelineJson())
                        }.toString()
                    respond(
                        content = payload,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val refinerHttpClient = GeminiHttpClientFactory.create(mockRefinerEngine)
            val refiner =
                GeminiSchedulePromptRefiner(
                    client = luna.gemini.GeminiInteractionClient(refinerHttpClient),
                    baseUrl = "https://generativelanguage.googleapis.com",
                    apiKey = config.geminiApiKey,
                    model = config.geminiModel,
                )

            val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            AssistantDatabase.connect(dbPath).use { db ->
                try {
                    val principalRepo = SqlitePrincipalRepository(db.sqlite)
                    val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                    val alice = principalRepo.resolveOrCreate("line", "U-alice", "Alice")
                    mcpRepo.saveBinding(
                        assistantUserId = alice.id,
                        alias = "luna",
                        endpointUrl = "https://mcp.internal/mcp",
                        credentials = McpCredentials(McpAuthType.BEARER, bearerToken = "tok"),
                    )
                    val owner = ScheduleOwner(alice.id, "line", "U-alice")
                    val convRepo = SqliteConversationRepository(db.sqlite)
                    val memoryStore = SqlitePersonalMemoryStore(db)
                    val scheduleRepo = SqliteScheduledPromptRepository(db.sqlite, clock = clockMs)
                    val httpMcpClient = HttpMcpClient(HttpClient(mockMcp), McpUrlValidator(config.trustedMcpHosts))
                    val pipelineExecutor = ScheduledPipelineExecutor(httpMcpClient = httpMcpClient, decisionPort = decisionPort, clock = fixedClock)
                    val runnerRef = AtomicReference<ScheduledPromptTrigger?>(null)
                    val scheduleHandler =
                        AssistantScheduleToolHandler(
                            repository = scheduleRepo,
                            defaultTimezone = taipei,
                            clock = clockMs,
                            manualTrigger = { runnerRef.get()?.triggerNow(it) == true },
                            promptRefiner = refiner,
                        )
                    val llmPort =
                        object : AssistantLlmPort {
                            override suspend fun interactWithTools(
                                request: GeminiInteractionRequest,
                                maxTurns: Int,
                                toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
                            ): InteractionExecutionResult = error("PIPELINE execution must never enter the LLM tool loop")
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
                                    conversationRepository = convRepo,
                                    rollingSummarizer = RollingSummarizer(convRepo, SummaryGenerator { "sum" }),
                                    memoryDistiller = MemoryDistiller(convRepo, memoryStore, MemoryExtractor { emptyList() }, 60_000L, bgScope),
                                ),
                            llmPort = llmPort,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope, clockMs = clockMs),
                            scheduleToolHandler = scheduleHandler,
                            pipelineExecutor = pipelineExecutor,
                        )

                    val pushedReplies = mutableListOf<OutboundReply>()
                    val pushedDone = CompletableDeferred<Unit>()
                    val lineAdapter =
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
                                assertEquals("U-alice", externalUserId)
                                pushedReplies.add(reply)
                                pushedDone.complete(Unit)
                            }
                        }
                    val runner =
                        ScheduledPromptRunner(
                            repository = scheduleRepo,
                            executor = engine,
                            channelAdapters = mapOf("line" to lineAdapter),
                            scope = bgScope,
                            clockMs = clockMs,
                        )
                    runnerRef.set(runner)

                    // 1. schedule_create compiles and persists PIPELINE
                    val created =
                        assertIs<ScheduleToolResult.Success>(
                            scheduleHandler.execute(
                                toolName = "schedule_create",
                                arguments =
                                    buildJsonObject {
                                        put("title", "每日信箱分類")
                                        put("prompt", "每天把收件匣昨天以前的信分類到現有標籤並封存")
                                        put("schedule_kind", "DAILY")
                                        put("time_of_day", "08:00")
                                    },
                                owner = owner,
                                availableTools = gmailTools(),
                            ),
                        )
                    val scheduleId = created.payload["id"]!!.jsonPrimitive.content
                    assertEquals("PIPELINE", created.payload["execution_mode"]?.jsonPrimitive?.content)
                    assertNotNull(created.payload["pipeline_summary"]?.jsonPrimitive?.content)

                    // 2. schedule_list returns execution_mode = PIPELINE and pipeline_summary
                    val listed =
                        assertIs<ScheduleToolResult.Success>(
                            scheduleHandler.execute("schedule_list", buildJsonObject {}, owner),
                        )
                    val entry =
                        listed.payload["schedules"]!!
                            .jsonArray
                            .single()
                            .jsonObject
                    assertEquals("PIPELINE", entry["execution_mode"]?.jsonPrimitive?.content)
                    assertTrue(
                        entry["pipeline_summary"]!!.jsonPrimitive.content.contains("單選分類郵件"),
                        "schedule_list pipeline_summary must describe the choice-label step",
                    )

                    // 3. schedule_run_now triggers runner -> engine -> executor -> sendPush + assistant_messages
                    val runNow =
                        assertIs<ScheduleToolResult.Success>(
                            scheduleHandler.execute(
                                "schedule_run_now",
                                buildJsonObject { put("schedule_id", scheduleId) },
                                owner,
                            ),
                        )
                    assertEquals("true", runNow.payload["queued"]?.jsonPrimitive?.content)

                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) {
                            pushedDone.await()
                        }
                    }

                    val pushText = pushedReplies.single().text
                    assertTrue(pushText.contains("每日信箱分類"), "Summary must include schedule title")
                    assertTrue(pushText.contains("掃描郵件：25 封"), "Summary must report 25 scanned messages")
                    assertTrue(pushText.contains("已處理：24 封"), "Summary must report 24 classified messages")
                    assertTrue(pushText.contains("標籤1：24 封"), "Summary must report per-label count")
                    assertTrue(pushText.contains("不明信件"), "Summary must report low-confidence skipped email")
                    assertEquals(listOf(20, 4), modifyBatches, "24 classified emails must chunk into 20 + 4 batches")
                    assertTrue(decisionModelsSeen.all { it == DEFAULT_DECISION_MODEL }, "Must invoke gemini-decision-2")

                    val history = convRepo.listHistory(alice.id, 10)
                    assertEquals(2, history.size, "Visible pipeline push must persist user and assistant turns")
                    assertEquals(pushText, history[0].content)
                } finally {
                    bgScope.cancel()
                    decisionHttpClient.close()
                    refinerHttpClient.close()
                }
            }
        }

    @Test
    fun `schedule_update switches cleanly between PIPELINE and PROMPT and preserves mode on non-prompt updates`() =
        runTest {
            val dbPath = tempDir.resolve("e2e-switch-${System.nanoTime()}.db").toString()
            AssistantDatabase.connect(dbPath).use { db ->
                val repo = SqliteScheduledPromptRepository(db.sqlite, clock = clockMs)
                val owner = ScheduleOwner("alice", "line", "U-alice")
                val samplePipeline =
                    ScheduledPipeline(
                        steps =
                            listOf(
                                PipelineStep.GmailFetchLabels(),
                                PipelineStep.GmailFetchMessages(beforeDays = 1),
                                PipelineStep.DecisionChoiceLabel(threshold = 0.75),
                                PipelineStep.GmailApplyLabels(archive = true),
                            ),
                    )
                var nextRefinement: SchedulePromptRefinementResult =
                    SchedulePromptRefinementResult.Compatible(
                        refinedPrompt = "自動分類郵件",
                        executionMode = ScheduleExecutionMode.PIPELINE,
                        pipeline = samplePipeline,
                    )
                val handler =
                    AssistantScheduleToolHandler(
                        repository = repo,
                        defaultTimezone = taipei,
                        clock = clockMs,
                        promptRefiner = { nextRefinement },
                    )

                // Create as PIPELINE
                val created =
                    assertIs<ScheduleToolResult.Success>(
                        handler.execute(
                            "schedule_create",
                            buildJsonObject {
                                put("title", "整理信件")
                                put("prompt", "每天分類信件")
                                put("schedule_kind", "DAILY")
                                put("time_of_day", "08:00")
                            },
                            owner,
                        ),
                    )
                val scheduleId = created.payload["id"]!!.jsonPrimitive.content
                assertEquals(ScheduleExecutionMode.PIPELINE, repo.findById("alice", scheduleId)!!.content.executionMode)
                assertNotNull(repo.findById("alice", scheduleId)!!.content.pipeline)

                // Non-prompt update (pause) must preserve PIPELINE + pipeline_json
                handler.execute(
                    "schedule_update",
                    buildJsonObject {
                        put("schedule_id", scheduleId)
                        put("status", "PAUSED")
                    },
                    owner,
                )
                val afterPause = repo.findById("alice", scheduleId)!!
                assertEquals(ScheduleExecutionMode.PIPELINE, afterPause.content.executionMode)
                assertNotNull(afterPause.content.pipeline)

                // Prompt update switching PIPELINE -> PROMPT clears pipeline_json
                nextRefinement =
                    SchedulePromptRefinementResult.Compatible(
                        refinedPrompt = "每天早上提醒我喝水",
                        executionMode = ScheduleExecutionMode.PROMPT,
                        pipeline = null,
                    )
                val toPrompt =
                    assertIs<ScheduleToolResult.Success>(
                        handler.execute(
                            "schedule_update",
                            buildJsonObject {
                                put("schedule_id", scheduleId)
                                put("prompt", "改成提醒我喝水")
                            },
                            owner,
                        ),
                    )
                assertEquals("PROMPT", toPrompt.payload["execution_mode"]?.jsonPrimitive?.content)
                assertNull(toPrompt.payload["pipeline_summary"])
                val storedPrompt = repo.findById("alice", scheduleId)!!
                assertEquals(ScheduleExecutionMode.PROMPT, storedPrompt.content.executionMode)
                assertNull(storedPrompt.content.pipeline)

                // Prompt update switching PROMPT -> PIPELINE persists new pipeline
                nextRefinement =
                    SchedulePromptRefinementResult.Compatible(
                        refinedPrompt = "改回分類封存",
                        executionMode = ScheduleExecutionMode.PIPELINE,
                        pipeline = samplePipeline,
                    )
                val toPipeline =
                    assertIs<ScheduleToolResult.Success>(
                        handler.execute(
                            "schedule_update",
                            buildJsonObject {
                                put("schedule_id", scheduleId)
                                put("prompt", "改回每天自動分類信件")
                            },
                            owner,
                        ),
                    )
                assertEquals("PIPELINE", toPipeline.payload["execution_mode"]?.jsonPrimitive?.content)
                assertNotNull(toPipeline.payload["pipeline_summary"])
                val storedPipeline = repo.findById("alice", scheduleId)!!
                assertEquals(ScheduleExecutionMode.PIPELINE, storedPipeline.content.executionMode)
                assertNotNull(storedPipeline.content.pipeline)

                // Degraded guard: refiner returns PIPELINE with null pipeline -> falls back to PROMPT cleanly
                nextRefinement =
                    SchedulePromptRefinementResult.Compatible(
                        refinedPrompt = "分類信件（管線遺失）",
                        executionMode = ScheduleExecutionMode.PIPELINE,
                        pipeline = null,
                    )
                val degradedSwitch =
                    assertIs<ScheduleToolResult.Success>(
                        handler.execute(
                            "schedule_update",
                            buildJsonObject {
                                put("schedule_id", scheduleId)
                                put("prompt", "測試異常管線")
                            },
                            owner,
                        ),
                    )
                assertEquals("PROMPT", degradedSwitch.payload["execution_mode"]?.jsonPrimitive?.content)
                assertNull(repo.findById("alice", scheduleId)!!.content.pipeline)
            }
        }
}
