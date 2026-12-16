package luna.assistant.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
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
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.MessageRole
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.assistant.memory.SummaryGenerator
import luna.gemini.GeminiHttpClientFactory
import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersonalAssistantToolStepLimitTest {
    @TempDir
    lateinit var tempDir: Path

    private val masterKey = "0123456789abcdef0123456789abcdef"

    private fun testConfig(
        dbPath: String,
        maxToolSteps: Int = AssistantConfig.DEFAULT_MAX_TOOL_STEPS,
    ): AssistantConfig =
        AssistantConfig(
            dbPath = dbPath,
            masterKey = masterKey,
            lineChannelSecret = "line-secret",
            lineChannelAccessToken = "line-token",
            geminiApiKey = "gemini-key",
            maxToolSteps = maxToolSteps,
            trustedMcpHosts = listOf("mcp.internal"),
        )

    @Test
    fun `returns step-limit reply when Gemini fails with MaxTurnsExceeded`() =
        runTest {
            val dbPath = tempDir.resolve("max-turns.db").toString()
            val llmPort =
                object : AssistantLlmPort {
                    override suspend fun interactWithTools(
                        request: GeminiInteractionRequest,
                        maxTurns: Int,
                        toolExecutor: suspend (GeminiInteractionFunctionCall) -> ToolExecutionOutcome,
                    ): InteractionExecutionResult =
                        InteractionExecutionResult.Error.MaxTurnsExceeded(
                            maxTurns = maxTurns,
                            message = "Gemini interaction exceeded maxTurns ($maxTurns) after graceful wrap-up",
                        )
                }

            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                val httpMcpClient = HttpMcpClient(HttpClient(MockEngine { respond("ok") }), McpUrlValidator())
                val memoryStore = SqlitePersonalMemoryStore(db)
                val convRepo = SqliteConversationRepository(db.sqlite)
                val summarizer = RollingSummarizer(convRepo, SummaryGenerator { "summary" })
                val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val distiller = MemoryDistiller(convRepo, memoryStore, { emptyList() }, 60_000L, bgScope)
                    val engine =
                        PersonalAssistantEngine(
                            config = testConfig(dbPath),
                            principalRepository = principalRepo,
                            mcpBindingRepository = mcpRepo,
                            httpMcpClient = httpMcpClient,
                            memoryServices = AssistantMemoryServices(memoryStore, convRepo, summarizer, distiller),
                            llmPort = llmPort,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope),
                        )

                    val reply =
                        engine.handleTurn(
                            InboundTurn(
                                channel = "line",
                                externalUserId = "U-max-turns",
                                text = "根據我今天以前的gmail inbox記帳",
                                receivedAtEpochMs = 1_000L,
                            ),
                        )

                    assertTrue(reply.isError, "MaxTurnsExceeded must return OutboundReply(isError = true)")
                    assertEquals(
                        "抱歉，工具執行步驟過多，請縮小問題範圍後再試。",
                        reply.text,
                        "MaxTurnsExceeded must surface the dedicated step-limit copy rather than generic error copy",
                    )
                } finally {
                    bgScope.cancel()
                }
            }
        }

    @Test
    fun `real GeminiAssistantLlmPort wraps up multi-step Gmail triage and persists progress when maxToolSteps is reached`() =
        runTest {
            var geminiStep = 0
            val mockGemini =
                HttpClient(
                    MockEngine {
                        geminiStep++
                        val responseJson =
                            when (geminiStep) {
                                1 -> {
                                    """{"id":"int-1","status":"completed","steps":[""" +
                                        """{"type":"function_call","call_id":"c-1","name":"mcp__luna__gmail_search_messages",""" +
                                        """"arguments":{"query":"before:2026/12/17"}}]}"""
                                }

                                2 -> {
                                    """{"id":"int-2","status":"completed","steps":[""" +
                                        """{"type":"function_call","call_id":"c-2","name":"mcp__luna__gmail_get_message",""" +
                                        """"arguments":{"message_id":"msg-1"}}]}"""
                                }

                                3 -> {
                                    """{"id":"int-3","status":"completed","steps":[""" +
                                        """{"type":"function_call","call_id":"c-3","name":"mcp__luna__gmail_get_message",""" +
                                        """"arguments":{"message_id":"msg-2"}}]}"""
                                }

                                else -> {
                                    """{"id":"int-4","status":"completed","output_text":"已完成搜尋並檢查第 1 封信，尚有其餘郵件待處理，請回覆「繼續」。"}"""
                                }
                            }
                        respond(
                            content = responseJson,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                ) {
                    install(ContentNegotiation) { json(GeminiHttpClientFactory.json) }
                }

            var mcpCallCount = 0
            val mcpHttp =
                HttpClient(
                    MockEngine { request ->
                        val body = (request.body as? TextContent)?.text.orEmpty()
                        val jsonResp =
                            if (body.contains("\"tools/list\"")) {
                                """{"jsonrpc":"2.0","id":1,"result":{"tools":[""" +
                                    """{"name":"gmail_search_messages","description":"Search Gmail","inputSchema":{"type":"object"}},""" +
                                    """{"name":"gmail_get_message","description":"Read Gmail","inputSchema":{"type":"object"}}]}}"""
                            } else {
                                mcpCallCount++
                                """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"{\"status\":\"ok\"}"}],"isError":false}}"""
                            }
                        respond(
                            content = jsonResp,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )

            val dbPath = tempDir.resolve("wrapup-repro.db").toString()
            val config = testConfig(dbPath, maxToolSteps = 2)
            val llmPort = GeminiAssistantLlmPort(GeminiInteractionClient(mockGemini), apiKey = "gemini-key")

            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                val httpMcpClient = HttpMcpClient(mcpHttp, McpUrlValidator(trustedHosts = setOf("mcp.internal")))
                val memoryStore = SqlitePersonalMemoryStore(db)
                val convRepo = SqliteConversationRepository(db.sqlite)
                val summarizer = RollingSummarizer(convRepo, SummaryGenerator { "summary" })
                val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val distiller = MemoryDistiller(convRepo, memoryStore, { emptyList() }, 60_000L, bgScope)
                    val engine =
                        PersonalAssistantEngine(
                            config = config,
                            principalRepository = principalRepo,
                            mcpBindingRepository = mcpRepo,
                            httpMcpClient = httpMcpClient,
                            memoryServices = AssistantMemoryServices(memoryStore, convRepo, summarizer, distiller),
                            llmPort = llmPort,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope),
                        )
                    val principal = principalRepo.resolveOrCreate("line", "U-gmail-wrapup")
                    mcpRepo.saveBinding(
                        assistantUserId = principal.id,
                        alias = "luna",
                        endpointUrl = "https://mcp.internal/mcp",
                        credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
                    )

                    val reply =
                        engine.handleTurn(
                            InboundTurn(
                                channel = "line",
                                externalUserId = "U-gmail-wrapup",
                                text = "根據我今天以前的gmail inbox如果有任何需要記帳的就記帳然後加上標籤 Payment/Ledger",
                                receivedAtEpochMs = 1_000L,
                            ),
                        )

                    assertFalse(reply.isError, "Graceful wrap-up must deliver progress summary instead of error reply")
                    assertTrue(reply.text.contains("繼續"), "Reply must carry model's progress summary: ${reply.text}")
                    assertEquals(2, mcpCallCount, "Must execute exactly maxToolSteps=2 MCP calls before wrapping up")
                    val persisted = convRepo.getRecentUncompressed(principal.id, 10)
                    assertEquals(2, persisted.size, "Graceful wrap-up must persist both user and assistant messages for continuity")
                    val assistantMsg = persisted.first { it.role == MessageRole.ASSISTANT }
                    assertEquals(
                        "mcp__luna__gmail_search_messages:ok, mcp__luna__gmail_get_message:ok",
                        assistantMsg.toolTrace,
                        "Persisted assistant message must record executed toolTrace so retries do not duplicate work",
                    )
                } finally {
                    bgScope.cancel()
                    mockGemini.close()
                    mcpHttp.close()
                }
            }
        }
}
