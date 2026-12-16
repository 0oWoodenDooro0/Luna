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
import luna.assistant.domain.InboundImage
import luna.assistant.domain.InboundTurn
import luna.assistant.mcp.BindingSecretCipher
import luna.assistant.mcp.BuiltinMcpProvisioner
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.MemoryDistiller
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.assistant.memory.SummaryGenerator
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersonalAssistantHistoryAndBuiltinMcpTest {
    @TempDir
    lateinit var tempDir: Path

    private val masterKey = "0123456789abcdef0123456789abcdef"

    private class RecordingLlmPort(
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

    private fun testConfig(
        dbPath: String,
        builtinUrl: String = "",
        provisionSecret: String = "",
    ): AssistantConfig =
        AssistantConfig(
            dbPath = dbPath,
            masterKey = masterKey,
            lineChannelSecret = "line-secret",
            lineChannelAccessToken = "line-token",
            geminiApiKey = "gemini-key",
            trustedMcpHosts = listOf("mcp-server"),
            builtinMcpUrl = builtinUrl,
            builtinMcpAlias = "luna",
            builtinMcpProvisionSecret = provisionSecret,
        )

    @Test
    fun `multi-turn request clearly separates prior history from live current user message`() =
        runTest {
            val turnReplies = ArrayDeque(listOf("你好呀！我是 Luna。今天有什麼我可以幫忙的嗎？", "已幫您記錄早餐 60 元。"))
            val llm =
                RecordingLlmPort { _, _, _ ->
                    InteractionExecutionResult.Success(
                        interactionId = "int-${turnReplies.size}",
                        text = turnReplies.removeFirst(),
                    )
                }

            val dbPath = tempDir.resolve("hist-${System.nanoTime()}.db").toString()
            val config = testConfig(dbPath)
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val principalRepo = SqlitePrincipalRepository(db.sqlite)
                    val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                    val httpMcpClient = HttpMcpClient(HttpClient(MockEngine { respond("ok") }), McpUrlValidator())
                    val memoryStore = SqlitePersonalMemoryStore(db)
                    val convRepo = SqliteConversationRepository(db.sqlite)
                    val summarizer = RollingSummarizer(convRepo, SummaryGenerator { "summary" })
                    val distiller = MemoryDistiller(convRepo, memoryStore, { emptyList() }, 60_000L, bgScope)
                    val engine =
                        PersonalAssistantEngine(
                            config = config,
                            principalRepository = principalRepo,
                            mcpBindingRepository = mcpRepo,
                            httpMcpClient = httpMcpClient,
                            memoryServices = AssistantMemoryServices(memoryStore, convRepo, summarizer, distiller),
                            llmPort = llm,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope),
                        )

                    engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-hist",
                            displayName = "Bob",
                            text = "你好",
                            receivedAtEpochMs = 1_000L,
                        ),
                    )
                    engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-hist",
                            displayName = "Bob",
                            text = "幫我記帳 60元 現金 早餐",
                            receivedAtEpochMs = 2_000L,
                        ),
                    )

                    assertEquals(2, llm.requests.size)
                    val firstTexts =
                        llm.requests[0]
                            .input
                            .filter { it.type == GeminiInteractionInput.TYPE_TEXT }
                            .mapNotNull { it.text }
                    assertEquals(listOf("你好"), firstTexts, "First turn with no history must send live message cleanly")

                    val secondTexts =
                        llm.requests[1]
                            .input
                            .filter { it.type == GeminiInteractionInput.TYPE_TEXT }
                            .mapNotNull { it.text }
                    assertEquals(1, secondTexts.size, "Multi-turn text prompt must be a single clearly delimited text block")
                    val combined = secondTexts.single()
                    val historyStart = combined.indexOf("<conversation_history>")
                    val historyEnd = combined.indexOf("</conversation_history>")
                    val currentStart = combined.indexOf("<current_user_message>")
                    val currentEnd = combined.indexOf("</current_user_message>")

                    assertTrue(historyStart >= 0 && historyEnd > historyStart, "History must be wrapped in <conversation_history> tags")
                    assertTrue(
                        currentStart > historyEnd && currentEnd > currentStart,
                        "Live message must follow history wrapped in <current_user_message> tags",
                    )

                    val historySection = combined.substring(historyStart, historyEnd)
                    val currentSection = combined.substring(currentStart, currentEnd)
                    assertTrue(historySection.contains("user: 你好"), "History section must include prior user turn")
                    assertTrue(historySection.contains("assistant: 你好呀！"), "History section must include prior assistant turn")
                    assertFalse(
                        historySection.contains("幫我記帳 60元 現金 早餐"),
                        "Current user turn must NEVER appear inside <conversation_history>",
                    )
                    assertTrue(
                        currentSection.contains("幫我記帳 60元 現金 早餐"),
                        "Current user turn must appear inside <current_user_message>",
                    )
                } finally {
                    bgScope.cancel()
                }
            }
        }

    @Test
    fun `multimodal turn with history places image before delimited text block`() =
        runTest {
            val llm =
                RecordingLlmPort { _, _, _ ->
                    InteractionExecutionResult.Success(interactionId = "int-img-hist", text = "收到收據。")
                }

            val dbPath = tempDir.resolve("img-hist-${System.nanoTime()}.db").toString()
            val config = testConfig(dbPath)
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val principalRepo = SqlitePrincipalRepository(db.sqlite)
                    val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                    val httpMcpClient = HttpMcpClient(HttpClient(MockEngine { respond("ok") }), McpUrlValidator())
                    val memoryStore = SqlitePersonalMemoryStore(db)
                    val convRepo = SqliteConversationRepository(db.sqlite)
                    val summarizer = RollingSummarizer(convRepo, SummaryGenerator { "summary" })
                    val distiller = MemoryDistiller(convRepo, memoryStore, { emptyList() }, 60_000L, bgScope)
                    val engine =
                        PersonalAssistantEngine(
                            config = config,
                            principalRepository = principalRepo,
                            mcpBindingRepository = mcpRepo,
                            httpMcpClient = httpMcpClient,
                            memoryServices = AssistantMemoryServices(memoryStore, convRepo, summarizer, distiller),
                            llmPort = llm,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope),
                        )

                    engine.handleTurn(
                        InboundTurn(channel = "line", externalUserId = "U-img-hist", text = "你好", receivedAtEpochMs = 1_000L),
                    )
                    engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-img-hist",
                            text = "這張收據幫我記帳",
                            images = listOf(InboundImage("image/jpeg", byteArrayOf(9, 8, 7), "receipt.jpg")),
                            receivedAtEpochMs = 2_000L,
                        ),
                    )

                    val secondInput = llm.requests[1].input
                    assertEquals(2, secondInput.size, "Expected image part followed by single delimited text part")
                    assertEquals(GeminiInteractionInput.TYPE_IMAGE, secondInput[0].type, "Image must precede text input")
                    assertEquals(GeminiInteractionInput.TYPE_TEXT, secondInput[1].type, "Text must follow image input")
                    assertTrue(
                        secondInput[1].text.orEmpty().contains("<current_user_message>"),
                        "Delimited text block must include <current_user_message> tag",
                    )
                } finally {
                    bgScope.cancel()
                }
            }
        }

    @Test
    fun `auto-provisions built-in ledger MCP on first turn exposing only allowlisted ledger tools`() =
        runTest {
            val provisionSecret = "internal-provision-secret-0123456789abcdef"
            val mcpHttpEngine =
                MockEngine { req ->
                    when (req.url.toString()) {
                        "http://mcp-server:8081/internal/clients/provision" -> {
                            assertEquals("Bearer $provisionSecret", req.headers[HttpHeaders.Authorization])
                            respond(
                                content = """{"client_id":"luna_ast_1","client_secret":"sec_1","user_id":"line:U-fresh","created":true}""",
                                status = HttpStatusCode.Created,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "http://mcp-server:8081/oauth/token" -> {
                            respond(
                                content = """{"access_token":"tok_1","token_type":"Bearer","expires_in":3600,"refresh_token":"rt_1"}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "http://mcp-server:8081/mcp" -> {
                            val body = (req.body as TextContent).text
                            if (body.contains("tools/list")) {
                                respond(
                                    content =
                                        """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"ledger_add_entry","description":"Record income or expense"},{"name":"send_discord_message","description":"Send a Discord message"},{"name":"portfolio_record_trade","description":"Record a trade"}]}}""",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            } else {
                                respond(
                                    content = """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"Recorded expense 60 TWD"}]}}""",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }
                        }

                        else -> {
                            error("Unexpected URL: ${req.url}")
                        }
                    }
                }

            val llm =
                RecordingLlmPort { req, _, executor ->
                    val toolNames =
                        req.tools
                            .orEmpty()
                            .mapNotNull { it.name }
                            .toSet()
                    assertTrue(
                        "mcp__luna__ledger_add_entry" in toolNames,
                        "First turn must immediately expose auto-provisioned built-in ledger tool",
                    )
                    assertFalse(
                        toolNames.any { it == "mcp__luna__send_discord_message" || it == "mcp__luna__portfolio_record_trade" },
                        "Tools outside the ledger_,gmail_ allowlist must not be exposed even when the shared MCP server reports them",
                    )
                    assertEquals(
                        1,
                        toolNames.count { it.startsWith("mcp__") },
                        "Only the allowlisted built-in ledger tool may be exposed, got $toolNames",
                    )
                    val outcome =
                        executor(
                            GeminiInteractionFunctionCall(
                                id = "call-ledger-1",
                                name = "mcp__luna__ledger_add_entry",
                                arguments =
                                    buildJsonObject {
                                        put("type", "expense")
                                        put("amount", "60")
                                        put("category", "food")
                                        put("payment_method", "現金")
                                        put("note", "早餐")
                                    },
                            ),
                        )
                    assertTrue(outcome is ToolExecutionOutcome.Result, "Ledger tool invocation must succeed")
                    InteractionExecutionResult.Success(interactionId = "int-ledger", text = "已為您記帳：早餐 60 元（現金）。")
                }

            val dbPath = tempDir.resolve("builtin-mcp-${System.nanoTime()}.db").toString()
            val config =
                testConfig(
                    dbPath = dbPath,
                    builtinUrl = "http://mcp-server:8081/mcp",
                    provisionSecret = provisionSecret,
                )
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val principalRepo = SqlitePrincipalRepository(db.sqlite)
                    val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                    val urlValidator = McpUrlValidator(trustedHosts = config.effectiveTrustedMcpHosts())
                    val httpClient = HttpClient(mcpHttpEngine) { followRedirects = false }
                    val httpMcpClient = HttpMcpClient(httpClient, urlValidator)
                    val provisioner =
                        BuiltinMcpProvisioner(
                            endpointUrl = config.builtinMcpUrl,
                            alias = config.builtinMcpAlias,
                            provisionSecret = config.builtinMcpProvisionSecret,
                            httpClient = httpClient,
                            urlValidator = urlValidator,
                            principalRepository = principalRepo,
                            mcpBindingRepository = mcpRepo,
                            httpMcpClient = httpMcpClient,
                        )
                    val memoryStore = SqlitePersonalMemoryStore(db)
                    val convRepo = SqliteConversationRepository(db.sqlite)
                    val summarizer = RollingSummarizer(convRepo, SummaryGenerator { "summary" })
                    val distiller = MemoryDistiller(convRepo, memoryStore, { emptyList() }, 60_000L, bgScope)
                    val engine =
                        PersonalAssistantEngine(
                            config = config,
                            principalRepository = principalRepo,
                            mcpBindingRepository = mcpRepo,
                            httpMcpClient = httpMcpClient,
                            memoryServices = AssistantMemoryServices(memoryStore, convRepo, summarizer, distiller),
                            llmPort = llm,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope),
                            builtinMcpProvisioner = provisioner,
                        )
                    val reply =
                        engine.handleTurn(
                            InboundTurn(
                                channel = "line",
                                externalUserId = "U-fresh",
                                text = "幫我記帳 60元 現金 早餐",
                                receivedAtEpochMs = 1_000L,
                            ),
                        )
                    assertFalse(reply.isError, "Auto-provisioned ledger turn must succeed without error")
                    assertEquals("已為您記帳：早餐 60 元（現金）。", reply.text)
                } finally {
                    bgScope.cancel()
                }
            }
        }
}
