package luna.assistant.engine

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import luna.assistant.config.AssistantConfig
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.SqlitePrincipalRepository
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
import luna.assistant.schedule.ScheduledPromptStatus
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.assertTrue

/**
 * Verifies structured INFO lifecycle logging emitted by [PersonalAssistantEngine] for scheduled
 * prompt executions across PROMPT and PIPELINE modes, including privacy guarantees that prompt
 * bodies and reply text never leak into logs.
 */
class PersonalAssistantLifecycleLoggingTest {
    @TempDir
    lateinit var tempDir: Path

    private val secretPromptBody = "SECRET-EMAIL-BODY-4b8e2a"
    private val secretReplyBody = "SECRET-REPLY-BODY-c31f9d"

    private fun testConfig(dbPath: String): AssistantConfig =
        AssistantConfig(
            dbPath = dbPath,
            masterKey = "0123456789abcdef0123456789abcdef",
            lineChannelSecret = "line-secret",
            lineChannelAccessToken = "line-token",
            geminiApiKey = "gemini-key",
            trustedMcpHosts = listOf("mcp.internal"),
        )

    private class FakeLlmPort(
        private val behavior: suspend (
            GeminiInteractionRequest,
            Int,
            suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
        ) -> InteractionExecutionResult,
    ) : AssistantLlmPort {
        override suspend fun interactWithTools(
            request: GeminiInteractionRequest,
            maxTurns: Int,
            toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
        ): InteractionExecutionResult = behavior(request, maxTurns, toolExecutor)
    }

    private class StubDecisionPort : PipelineDecisionPort {
        override suspend fun evaluateNoul(
            inputText: String,
            instruction: String,
        ): PipelineNoulDecision = PipelineNoulDecision.Success(0.9)

        override suspend fun evaluateChoice(
            inputText: String,
            instruction: String,
            criteria: Map<String, String>,
        ): PipelineChoiceDecision = PipelineChoiceDecision.Success("other", 0.9)
    }

    private class Harness(
        val db: AssistantDatabase,
        val principalRepo: SqlitePrincipalRepository,
        val mcpRepo: McpBindingRepository,
        val engine: PersonalAssistantEngine,
        val scope: CoroutineScope,
    ) : AutoCloseable {
        override fun close() {
            scope.cancel()
            db.close()
        }
    }

    private fun newHarness(
        llmPort: AssistantLlmPort,
        toolNames: List<String> = emptyList(),
        callPayloads: Map<String, String> = emptyMap(),
        pipelineExecutor: ((HttpMcpClient) -> ScheduledPipelineExecutor)? = null,
    ): Harness {
        val dbPath = tempDir.resolve("lifecycle-${System.nanoTime()}.db").toString()
        val config = testConfig(dbPath)
        val db = AssistantDatabase.connect(dbPath = dbPath)
        val principalRepo = SqlitePrincipalRepository(db.sqlite)
        val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(config.masterKey))
        val toolsJson =
            toolNames.joinToString(",") { name ->
                """{"name":"$name","description":"stub $name"}"""
            }
        val httpMcpClient =
            HttpMcpClient(
                httpClient =
                    HttpClient(
                        MockEngine { request ->
                            val body = (request.body as? TextContent)?.text.orEmpty()
                            val payload =
                                if (body.contains("tools/list")) {
                                    """{"jsonrpc":"2.0","id":1,"result":{"tools":[$toolsJson]}}"""
                                } else {
                                    val params = Json.parseToJsonElement(body).jsonObject["params"]?.jsonObject
                                    val toolName =
                                        params
                                            ?.get("name")
                                            ?.jsonPrimitive
                                            ?.content
                                            .orEmpty()
                                    val text = callPayloads[toolName] ?: """{"status":"ok","result":"mcp-ok"}"""
                                    """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":${escapeJson(text)}}]}}"""
                                }
                            respond(
                                content = payload,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        },
                    ),
                urlValidator = McpUrlValidator(trustedHosts = config.trustedMcpHosts),
            )
        val memoryStore = SqlitePersonalMemoryStore(db)
        val conversationRepo = SqliteConversationRepository(db.sqlite)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val summarizer = RollingSummarizer(conversationRepo, SummaryGenerator { "rolling summary" })
        val distiller =
            MemoryDistiller(
                conversationRepository = conversationRepo,
                memoryStore = memoryStore,
                extractor = MemoryExtractor { emptyList() },
                debounceMs = 60_000L,
                scope = scope,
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
                runtime = AssistantEngineRuntime(backgroundScope = scope, clockMs = { 10_000_000L }),
                pipelineExecutor = pipelineExecutor?.invoke(httpMcpClient),
            )
        return Harness(db, principalRepo, mcpRepo, engine, scope)
    }

    private fun escapeJson(raw: String): String =
        buildString {
            append('"')
            raw.forEach { ch ->
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    else -> append(ch)
                }
            }
            append('"')
        }

    private fun samplePrompt(
        assistantUserId: String,
        executionMode: ScheduleExecutionMode = ScheduleExecutionMode.PROMPT,
        notifyMode: NotifyMode = NotifyMode.ALWAYS,
        pipeline: ScheduledPipeline? = null,
    ) = ScheduledPrompt(
        id = "sched-life-1",
        owner = ScheduleOwner(assistantUserId, "line", "U-life"),
        content =
            ScheduleContent(
                title = "生命週日誌排程",
                prompt = secretPromptBody,
                notifyMode = notifyMode,
                executionMode = executionMode,
                pipeline = pipeline,
            ),
        rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), ZoneId.of("Asia/Taipei")),
        state = ScheduleState(ScheduledPromptStatus.ACTIVE, nextRunAtMs = 10_000_000L),
        timestamps = ScheduleTimestamps(createdAtMs = 1L, updatedAtMs = 1L),
    )

    private suspend fun captureEngineLogs(block: suspend (List<ILoggingEvent>) -> Unit) {
        val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
        val logger = loggerContext.getLogger(PersonalAssistantEngine::class.java)
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        val originalLevel = logger.level
        logger.level = Level.INFO
        logger.addAppender(appender)
        try {
            block(appender.list)
        } finally {
            logger.detachAppender(appender)
            logger.level = originalLevel
            appender.stop()
        }
    }

    private fun lifecycleMessages(events: List<ILoggingEvent>): List<String> =
        events
            .filter { it.level == Level.INFO }
            .map { it.formattedMessage.orEmpty() }
            .filter { it.contains("Scheduled prompt executed") }

    private fun assertNoSecrets(events: List<ILoggingEvent>) {
        val leaks =
            events.filter { event ->
                val message = event.formattedMessage.orEmpty()
                message.contains(secretPromptBody) || message.contains(secretReplyBody)
            }
        assertTrue(leaks.isEmpty(), "Engine lifecycle logs must never contain secrets: ${leaks.firstOrNull()?.formattedMessage}")
    }

    private suspend fun Harness.seedPrincipal(): String {
        val principal = principalRepo.resolveOrCreate("line", "U-life")
        mcpRepo.saveBinding(
            assistantUserId = principal.id,
            alias = "luna",
            endpointUrl = "https://mcp.internal/mcp",
            credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
        )
        return principal.id
    }

    @Test
    fun `PROMPT mode delivered run logs outcome DELIVERED with tool trace and duration`() {
        runTest {
            val llm =
                FakeLlmPort { _, _, executor ->
                    val outcome = executor(GeminiInteractionFunctionCall("c1", "mcp__luna__ledger_add_entry", buildJsonObject {}))
                    assertTrue(outcome is ToolExecutionOutcome.Result, "Stub ledger tool call must produce a Result")
                    InteractionExecutionResult.Success("int-life-1", "已完成帳單檢查。")
                }

            newHarness(llm, toolNames = listOf("ledger_add_entry")).use { harness ->
                val principalId = harness.seedPrincipal()

                captureEngineLogs { events ->
                    val outcome = harness.engine.handleScheduledPrompt(samplePrompt(principalId))
                    assertTrue(outcome is ScheduledPromptRunOutcome.Delivered, "Valid reply must return Delivered")

                    val message = lifecycleMessages(events).single()
                    assertTrue(message.contains("scheduleId=sched-life-1"), "Must log scheduleId: $message")
                    assertTrue(message.contains("mode=PROMPT"), "Must log PROMPT mode: $message")
                    assertTrue(message.contains("outcome=DELIVERED"), "Must log DELIVERED outcome: $message")
                    assertTrue(message.contains("toolTrace=") && message.contains("ledger_add_entry:ok"), "Must log tool trace: $message")
                    assertTrue(message.contains("durationMs="), "Must log durationMs: $message")
                    assertNoSecrets(events)
                }
            }
        }
    }

    @Test
    fun `PROMPT mode conditional silent skip logs outcome SILENT_SKIP with invoked tool trace`() {
        runTest {
            val llm =
                FakeLlmPort { _, _, executor ->
                    executor(GeminiInteractionFunctionCall("c2", "mcp__luna__ledger_add_entry", buildJsonObject {}))
                    InteractionExecutionResult.Success(
                        "int-life-2",
                        "  ${AssistantSystemPromptBuilder.SILENT_SKIP_SENTINEL} ",
                    )
                }

            newHarness(llm, toolNames = listOf("ledger_add_entry")).use { harness ->
                val principalId = harness.seedPrincipal()

                captureEngineLogs { events ->
                    val outcome =
                        harness.engine.handleScheduledPrompt(
                            samplePrompt(principalId, notifyMode = NotifyMode.CONDITIONAL),
                        )
                    assertTrue(outcome is ScheduledPromptRunOutcome.SilentSkip, "Exact sentinel under CONDITIONAL must skip silently")

                    val message = lifecycleMessages(events).single()
                    assertTrue(message.contains("mode=PROMPT"), "Must log PROMPT mode: $message")
                    assertTrue(message.contains("outcome=SILENT_SKIP"), "Must log SILENT_SKIP outcome: $message")
                    assertTrue(message.contains("ledger_add_entry:ok"), "Tool trace must include the invoked tool: $message")
                    assertTrue(message.contains("durationMs="), "Must log durationMs: $message")
                    assertNoSecrets(events)
                }
            }
        }
    }

    @Test
    fun `PIPELINE mode run logs terminal outcome and pipeline tool trace`() {
        runTest {
            val llm = FakeLlmPort { _, _, _ -> InteractionExecutionResult.Success("int-unused", "unused") }

            newHarness(
                llm,
                toolNames = listOf("gmail_list_labels"),
                callPayloads = mapOf("gmail_list_labels" to """{"labels":[]}"""),
                pipelineExecutor = { client ->
                    ScheduledPipelineExecutor(httpMcpClient = client, decisionPort = StubDecisionPort())
                },
            ).use { harness ->
                val principalId = harness.seedPrincipal()

                captureEngineLogs { events ->
                    val outcome =
                        harness.engine.handleScheduledPrompt(
                            samplePrompt(
                                principalId,
                                executionMode = ScheduleExecutionMode.PIPELINE,
                                pipeline = ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchLabels())),
                            ),
                        )
                    assertTrue(
                        outcome is ScheduledPromptRunOutcome.Delivered || outcome is ScheduledPromptRunOutcome.SilentSkip,
                        "Empty-label pipeline under ALWAYS must finish terminally, got: $outcome",
                    )

                    val message = lifecycleMessages(events).single()
                    assertTrue(message.contains("mode=PIPELINE"), "Must log PIPELINE mode: $message")
                    assertTrue(
                        message.contains("outcome=DELIVERED") || message.contains("outcome=SILENT_SKIP"),
                        "Must log a terminal outcome: $message",
                    )
                    assertTrue(
                        message.contains("toolTrace=pipeline(gmail_fetch_labels)"),
                        "Must log bounded pipeline trace: $message",
                    )
                    assertTrue(message.contains("durationMs="), "Must log durationMs: $message")
                    assertNoSecrets(events)
                }
            }
        }
    }
}
