package luna.assistant.engine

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
import kotlinx.serialization.json.buildJsonObject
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
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.MemoryExtractor
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.assistant.memory.SummaryGenerator
import luna.gemini.GeminiEmbeddingClient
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

/**
 * Focused tests for the commandless consumer UX and the allowlisted built-in MCP tool scope:
 * every message flows through the LLM pipeline and is persisted, and only allowlisted
 * (`ledger_`/`gmail_`) MCP tools are declared to Gemini while excluded tools abort on execution.
 */
class PersonalAssistantCommandlessToolScopeTest {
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
        val runtime: AssistantEngineRuntime,
        val bgScope: CoroutineScope,
        val engine: PersonalAssistantEngine,
    ) : AutoCloseable {
        override fun close() {
            bgScope.cancel()
            db.close()
        }
    }

    private fun newHarness(
        llmPort: AssistantLlmPort,
        mcpHandler: (String, String) -> Pair<HttpStatusCode, String> = { _, _ ->
            HttpStatusCode.OK to """{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}"""
        },
        embeddingClient: GeminiEmbeddingClient? = null,
    ): Harness {
        val dbPath = tempDir.resolve("scope-${System.nanoTime()}.db").toString()
        val config = testConfig(dbPath)
        val db = AssistantDatabase.connect(dbPath = dbPath)
        val principalRepo = SqlitePrincipalRepository(db.sqlite)
        val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
        val mockEngine =
            MockEngine { request ->
                val url = request.url.toString()
                val body = (request.body as? TextContent)?.text.orEmpty()
                val (status, respBody) = mcpHandler(url, body)
                respond(
                    content = respBody,
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        val httpMcpClient =
            HttpMcpClient(
                httpClient = HttpClient(mockEngine),
                urlValidator = McpUrlValidator(trustedHosts = config.trustedMcpHosts),
            )
        val memoryStore = SqlitePersonalMemoryStore(db)
        val conversationRepo = SqliteConversationRepository(db.sqlite)
        val summarizer = RollingSummarizer(conversationRepo, SummaryGenerator { "condensed summary" })
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val distiller =
            MemoryDistiller(
                conversationRepository = conversationRepo,
                memoryStore = memoryStore,
                extractor = MemoryExtractor { emptyList() },
                debounceMs = 60_000L,
                scope = bgScope,
            )
        val runtime = AssistantEngineRuntime(backgroundScope = bgScope)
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
                        embeddingClient = embeddingClient,
                    ),
                llmPort = llmPort,
                runtime = runtime,
            )
        return Harness(db, principalRepo, mcpRepo, memoryStore, conversationRepo, runtime, bgScope, engine)
    }

    @Test
    fun `slash-style messages flow through the normal LLM turn pipeline and persist in history`() =
        runTest {
            val llm =
                FakeLlmPort { req, _, _ ->
                    val promptText = req.input.firstNotNullOf { it.text }
                    assertTrue(
                        promptText.contains("/help") || promptText.contains("/mcp add"),
                        "Slash-style messages must reach Gemini as ordinary natural-language text",
                    )
                    InteractionExecutionResult.Success(interactionId = "int-cmd", text = "我可以幫您記帳與查詢帳目。")
                }

            newHarness(llm).use { h ->
                val firstReply =
                    h.engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-cmd",
                            displayName = "Alice",
                            text = "/help",
                            receivedAtEpochMs = 1_000L,
                        ),
                    )
                assertFalse(firstReply.isError, "Slash-style message must be handled as normal conversation")
                assertEquals("我可以幫您記帳與查詢帳目。", firstReply.text)

                val secondReply =
                    h.engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-cmd",
                            displayName = "Alice",
                            text = "/mcp add",
                            receivedAtEpochMs = 2_000L,
                        ),
                    )
                assertFalse(secondReply.isError, "Slash-style message must be handled as normal conversation")
                assertEquals(2, llm.requests.size, "Every slash-style message must invoke the LLM exactly once")

                val prompts = llm.requests.map { req -> req.input.firstNotNullOf { it.text } }
                assertTrue(
                    prompts.any { it.contains("/help") },
                    "/help must reach Gemini as ordinary natural-language text",
                )
                assertTrue(
                    prompts.any { it.contains("/mcp add") },
                    "/mcp add must reach Gemini as ordinary natural-language text",
                )

                val principal = h.principalRepo.resolveOrCreate("line", "U-cmd")
                val history = h.conversationRepo.listHistory(principal.id, 10)
                assertEquals(4, history.size, "Both user and assistant turns must be persisted for each message")
                assertTrue(
                    history.any { it.content == "/help" },
                    "Slash-style user text must be persisted verbatim in conversation history",
                )
                assertTrue(
                    history.any { it.content == "/mcp add" },
                    "Slash-style user text must be persisted verbatim in conversation history",
                )
            }
        }

    @Test
    fun `exposes only allowlisted ledger tools to Gemini and aborts execution of excluded tools`() =
        runTest {
            val llm =
                FakeLlmPort { req, _, executor ->
                    val toolNames =
                        req.tools
                            .orEmpty()
                            .mapNotNull { it.name }
                            .toSet()
                    assertEquals(
                        setOf(
                            "memory_save",
                            "memory_search",
                            "memory_forget",
                            "history_search",
                            "mcp__luna__ledger_add_entry",
                        ),
                        toolNames,
                        "Only allowlisted ledger_/gmail_-prefixed MCP tools plus built-in memory tools may be declared",
                    )

                    val discordOutcome =
                        executor(
                            GeminiInteractionFunctionCall(
                                id = "call-excluded-1",
                                name = "mcp__luna__send_discord_message",
                                arguments = buildJsonObject { put("message", "hi") },
                            ),
                        )
                    assertTrue(
                        discordOutcome is ToolExecutionOutcome.Abort,
                        "Executing a filtered-out MCP tool must abort immediately",
                    )

                    val portfolioOutcome =
                        executor(
                            GeminiInteractionFunctionCall(
                                id = "call-excluded-2",
                                name = "mcp__luna__portfolio_record_trade",
                                arguments = buildJsonObject { put("symbol", "2330") },
                            ),
                        )
                    assertTrue(
                        portfolioOutcome is ToolExecutionOutcome.Abort,
                        "Executing a filtered-out MCP tool must abort immediately",
                    )

                    InteractionExecutionResult.Success(interactionId = "int-filter", text = "已為您記帳。")
                }

            newHarness(
                llmPort = llm,
                mcpHandler = { _, body ->
                    if (body.contains("tools/list")) {
                        HttpStatusCode.OK to
                            """{"jsonrpc":"2.0","id":1,"result":{"tools":[
                                {"name":"ledger_add_entry","description":"Record income or expense"},
                                {"name":"send_discord_message","description":"Send a Discord message"},
                                {"name":"list_targets","description":"List webhook targets"},
                                {"name":"portfolio_record_trade","description":"Record a trade"}
                            ]}}"""
                    } else {
                        HttpStatusCode.OK to
                            """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"recorded"}]}}"""
                    }
                },
            ).use { h ->
                val p = h.principalRepo.resolveOrCreate("line", "U-filter", "Filter")
                h.mcpRepo.saveBinding(
                    assistantUserId = p.id,
                    alias = "luna",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "filter-tok"),
                )

                val reply =
                    h.engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-filter",
                            displayName = "Filter",
                            text = "幫我記帳 100 元午餐",
                            receivedAtEpochMs = 1_000L,
                        ),
                    )
                assertFalse(reply.isError, "Turn with allowlisted ledger tools must succeed")
                assertEquals("已為您記帳。", reply.text)
            }
        }
}
