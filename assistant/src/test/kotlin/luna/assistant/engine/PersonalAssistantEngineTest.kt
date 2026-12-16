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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.assistant.config.AssistantConfig
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.SqlitePrincipalRepository
import luna.assistant.domain.InboundImage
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
import luna.gemini.AiTraceFailureCategory
import luna.gemini.GeminiEmbeddingClient
import luna.gemini.GeminiInteractionFunctionCall
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.GeminiUsageMetadata
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PersonalAssistantEngineTest {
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
            trustedMcpHosts = listOf("mcp.internal", "broken.internal"),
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
        val dbPath = tempDir.resolve("engine-${System.nanoTime()}.db").toString()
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
    fun `multimodal image turn sends base64 to LLM and persists only placeholder without raw bytes`() =
        runTest {
            val imageBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
            val expectedBase64 = Base64.getEncoder().encodeToString(imageBytes)
            val llm =
                FakeLlmPort { req, _, _ ->
                    val imageInput = req.input.firstOrNull { it.type == GeminiInteractionInput.TYPE_IMAGE }
                    assertNotNull(imageInput, "Image input must be forwarded to Gemini")
                    assertEquals(expectedBase64, imageInput.data, "Inline image must use base64 data")
                    assertEquals("image/jpeg", imageInput.mimeType, "Image MIME type must be preserved")
                    InteractionExecutionResult.Success(
                        interactionId = "int-1",
                        text = "這是一張咖啡收據，共 120 元。",
                        usageMetadata = GeminiUsageMetadata(promptTokenCount = 1234),
                    )
                }

            newHarness(llm).use { h ->
                val reply =
                    h.engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-img",
                            text = "",
                            images = listOf(InboundImage("image/jpeg", imageBytes, "receipt.jpg")),
                            receivedAtEpochMs = 1_000L,
                        ),
                    )

                assertFalse(reply.isError, "Image turn must succeed")
                assertEquals("這是一張咖啡收據，共 120 元。", reply.text)

                val principal = h.principalRepo.resolveOrCreate("line", "U-img")
                val history = h.conversationRepo.listHistory(principal.id, 10)
                assertEquals(2, history.size, "User and assistant turns must both be persisted")
                val userRecord = history.last()
                assertTrue(userRecord.hasImage, "User turn must record hasImage=true")
                assertEquals("[Image attached]", userRecord.content, "Image-only turn must store placeholder text")
                assertEquals(1234, userRecord.calibratedTokens, "User turn must store calibrated Gemini promptTokenCount")
                assertEquals(1, h.runtime.tokenCalibration.sampleCount, "TokenCalibration must record sample")
            }
        }

    @Test
    fun `executes memory and namespaced MCP tools while isolating principals`() =
        runTest {
            val llm =
                FakeLlmPort { req, maxTurns, executor ->
                    assertEquals(6, maxTurns, "maxTurns must match config.maxToolSteps")
                    val toolNames =
                        req.tools
                            .orEmpty()
                            .mapNotNull { it.name }
                            .toSet()
                    if (req.input.any { it.text?.contains("Alice") == true || it.text?.contains("記帳") == true }) {
                        assertTrue(toolNames.contains("mcp__ledger__ledger_add_entry"), "Principal A must see bound ledger tool")
                        assertTrue(toolNames.contains("memory_save"), "Principal must see built-in memory_save tool")

                        val memOutcome =
                            executor(
                                GeminiInteractionFunctionCall(
                                    id = "call-1",
                                    name = "memory_save",
                                    arguments =
                                        buildJsonObject {
                                            put("category", "preference")
                                            put("content", "Alice drinks oat milk")
                                        },
                                ),
                            )
                        assertTrue(memOutcome is ToolExecutionOutcome.Result, "memory_save must succeed")

                        val mcpOutcome =
                            executor(
                                GeminiInteractionFunctionCall(
                                    id = "call-2",
                                    name = "mcp__ledger__ledger_add_entry",
                                    arguments = buildJsonObject { put("amount", 150) },
                                ),
                            )
                        assertTrue(mcpOutcome is ToolExecutionOutcome.Result, "Bound MCP tool must succeed")

                        val crossOutcome =
                            executor(
                                GeminiInteractionFunctionCall(
                                    id = "call-3",
                                    name = "mcp__other__secret_tool",
                                    arguments = buildJsonObject {},
                                ),
                            )
                        assertTrue(
                            crossOutcome is ToolExecutionOutcome.Abort,
                            "Unregistered or cross-principal tool call must abort immediately",
                        )
                    }
                    InteractionExecutionResult.Success(interactionId = "int-2", text = "已為您記帳 150 元。")
                }

            newHarness(
                llmPort = llm,
                mcpHandler = { _, body ->
                    if (body.contains("tools/list")) {
                        HttpStatusCode.OK to
                            """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"ledger_add_entry","description":"Add expense"}]}}"""
                    } else {
                        HttpStatusCode.OK to
                            """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"recorded 150"}]}}"""
                    }
                },
            ).use { h ->
                val alice = h.principalRepo.resolveOrCreate("line", "U-alice", "Alice")
                h.mcpRepo.saveBinding(
                    assistantUserId = alice.id,
                    alias = "ledger",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "alice-tok"),
                )

                val aliceReply =
                    h.engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-alice",
                            displayName = "Alice",
                            text = "幫我記帳 150 元",
                            receivedAtEpochMs = 1_000L,
                        ),
                    )
                assertEquals("已為您記帳 150 元。", aliceReply.text)

                val aliceMemories = h.memoryStore.listMemories(alice.id)
                assertEquals(1, aliceMemories.size, "memory_save must persist fact for Alice")

                val aliceHistory = h.conversationRepo.listHistory(alice.id, 10)
                val assistantTurn = aliceHistory.first()
                assertNotNull(assistantTurn.toolTrace, "Assistant turn must record compact tool_trace")
                assertTrue(assistantTurn.toolTrace.length <= 500, "tool_trace must stay <= 500 chars")
                assertTrue(assistantTurn.toolTrace.contains("mcp__ledger__ledger_add_entry"), "tool_trace must include executed tool name")

                // Principal B has no bindings and must receive zero MCP tools
                h.engine.handleTurn(
                    InboundTurn(
                        channel = "line",
                        externalUserId = "U-bob",
                        displayName = "Bob",
                        text = "你好",
                        receivedAtEpochMs = 2_000L,
                    ),
                )
                val bobRequest = llm.requests.last()
                val bobTools = bobRequest.tools.orEmpty().mapNotNull { it.name }
                assertFalse(
                    bobTools.any { it.startsWith("mcp__") },
                    "Unbound Principal B must receive zero MCP tools",
                )
            }
        }

    @Test
    fun `system prompt switches ledger and gmail guidance per active tool families`() =
        runTest {
            val llm =
                FakeLlmPort { _, _, _ ->
                    InteractionExecutionResult.Success(interactionId = "int-family", text = "好的。")
                }
            var listedTools =
                """[{"name":"ledger_add_entry","description":"Record income or expense"},{"name":"gmail_search_messages","description":"Search Gmail messages"}]"""

            newHarness(
                llmPort = llm,
                mcpHandler = { _, body ->
                    if (body.contains("tools/list")) {
                        HttpStatusCode.OK to """{"jsonrpc":"2.0","id":1,"result":{"tools":$listedTools}}"""
                    } else {
                        HttpStatusCode.OK to """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"ok"}]}}"""
                    }
                },
            ).use { h ->
                val user = h.principalRepo.resolveOrCreate("line", "U-family", "Family")
                h.mcpRepo.saveBinding(
                    assistantUserId = user.id,
                    alias = "luna",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "family-tok"),
                )

                h.engine.handleTurn(
                    InboundTurn(
                        channel = "line",
                        externalUserId = "U-family",
                        displayName = "Family",
                        text = "幫我整理信件並記帳",
                        receivedAtEpochMs = 1_000L,
                    ),
                )
                val mixedInstruction =
                    llm.requests
                        .first()
                        .systemInstruction
                        .orEmpty()
                assertTrue(
                    mixedInstruction.contains("gmail_trash") && mixedInstruction.contains("UNTRUSTED_EMAIL_CONTENT"),
                    "System prompt must inject Gmail guardrails when gmail_ tools are active",
                )
                assertTrue(
                    mixedInstruction.contains("記帳"),
                    "System prompt must keep ledger instructions when ledger_ tools are active",
                )

                listedTools = """[{"name":"send_discord_message","description":"Send a Discord message"}]"""
                h.engine.handleTurn(
                    InboundTurn(
                        channel = "line",
                        externalUserId = "U-family",
                        displayName = "Family",
                        text = "你好",
                        receivedAtEpochMs = 2_000L,
                    ),
                )
                val filteredInstruction =
                    llm.requests
                        .last()
                        .systemInstruction
                        .orEmpty()
                assertFalse(
                    filteredInstruction.contains("Gmail"),
                    "System prompt must not claim Gmail support when no gmail_ tools survive the allowlist",
                )
                assertTrue(
                    filteredInstruction.contains("暫時無法使用"),
                    "System prompt must keep the friendly accounting fallback when no ledger_ tools are active",
                )
            }
        }

    @Test
    fun `degrades gracefully when one MCP binding or embedding fails`() =
        runTest {
            val failingEmbeddingClient =
                GeminiEmbeddingClient(
                    httpClient =
                        HttpClient(
                            MockEngine {
                                respond("embed down", HttpStatusCode.InternalServerError)
                            },
                        ),
                    apiKey = "embed-key",
                )
            val llm =
                FakeLlmPort { req, _, _ ->
                    val toolNames =
                        req.tools
                            .orEmpty()
                            .mapNotNull { it.name }
                            .toSet()
                    assertTrue(toolNames.contains("mcp__good__ledger_list_entries"), "Healthy MCP binding must still be exposed")
                    assertFalse(toolNames.any { it.startsWith("mcp__broken__") }, "Broken MCP binding must be skipped")
                    InteractionExecutionResult.Success(interactionId = "int-3", text = "一切正常。")
                }

            newHarness(
                llmPort = llm,
                mcpHandler = { url, _ ->
                    if (url.contains("broken.internal")) {
                        HttpStatusCode.BadGateway to "down"
                    } else {
                        HttpStatusCode.OK to
                            """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"ledger_list_entries","description":"List entries"}]}}"""
                    }
                },
                embeddingClient = failingEmbeddingClient,
            ).use { h ->
                val p = h.principalRepo.resolveOrCreate("line", "U-degrade")
                h.memoryStore.saveMemory(p.id, PersonalMemoryDraft("fact", "lives in Taipei", "user"))
                h.mcpRepo.saveBinding(
                    assistantUserId = p.id,
                    alias = "broken",
                    endpointUrl = "https://broken.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "b"),
                )
                h.mcpRepo.saveBinding(
                    assistantUserId = p.id,
                    alias = "good",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "g"),
                )

                val reply =
                    h.engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-degrade",
                            text = "Taipei 天氣如何",
                            receivedAtEpochMs = 1_000L,
                        ),
                    )
                assertFalse(reply.isError, "Engine must fail-open when embedding or one MCP binding fails")
                assertEquals("一切正常。", reply.text)
            }
        }

    @Test
    fun `returns safe error reply when Gemini fails`() =
        runTest {
            val llm =
                FakeLlmPort { _, _, _ ->
                    InteractionExecutionResult.Error.Timeout("Gemini timed out")
                }

            newHarness(llm).use { h ->
                val reply =
                    h.engine.handleTurn(
                        InboundTurn(
                            channel = "line",
                            externalUserId = "U-err",
                            text = "hello",
                            receivedAtEpochMs = 1_000L,
                        ),
                    )
                assertTrue(reply.isError, "Gemini error must return OutboundReply(isError = true)")
                assertTrue(reply.text.isNotBlank(), "Error reply must include safe user-facing message")
            }
        }

    @Test
    fun `concurrent turns for same principal serialize via PrincipalTurnLock`() =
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
                    InteractionExecutionResult.Success(interactionId = "int-seq", text = "ok")
                }

            newHarness(llm).use { h ->
                val turn1 =
                    async {
                        h.engine.handleTurn(
                            InboundTurn("line", "U-same", text = "first", receivedAtEpochMs = 1_000L),
                        )
                    }
                val turn2 =
                    async {
                        firstStarted.await()
                        h.engine.handleTurn(
                            InboundTurn("line", "U-same", text = "second", receivedAtEpochMs = 1_001L),
                        )
                    }
                awaitAll(turn1, turn2)
                assertEquals(1, maxConcurrent.get(), "Same-principal turns must never execute concurrently inside engine")
            }
        }

    @Test
    fun `pre-turn idle summarization folds stale turns before assembling context`() =
        runTest {
            val nowMs = 10_000_000L
            val staleAtMs = nowMs - RollingSummarizer.IDLE_SUMMARIZATION_MS - 60_000L
            val llm =
                FakeLlmPort { req, _, _ ->
                    assertTrue(
                        req.systemInstruction.orEmpty().contains("condensed summary"),
                        "Stale backlog must be folded into Rolling Context Summary before prompt assembly",
                    )
                    InteractionExecutionResult.Success(interactionId = "int-idle", text = "新話題你好！")
                }

            val dbPath = tempDir.resolve("idle-${System.nanoTime()}.db").toString()
            val config = testConfig(dbPath)
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                val httpMcpClient = HttpMcpClient(HttpClient(MockEngine { respond("ok") }), McpUrlValidator())
                val memoryStore = SqlitePersonalMemoryStore(db)
                val convRepo = SqliteConversationRepository(db.sqlite)
                val summarizer = RollingSummarizer(convRepo, SummaryGenerator { "condensed summary" })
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
                            llmPort = llm,
                            runtime = AssistantEngineRuntime(backgroundScope = bgScope, clockMs = { nowMs }),
                        )
                    val principal = principalRepo.resolveOrCreate("line", "U-idle")
                    repeat(7) { idx ->
                        convRepo.appendMessage(
                            principal.id,
                            ConversationTurnDraft("line", MessageRole.USER, "old turn $idx", sessionId = "s0", createdAt = staleAtMs + idx),
                        )
                    }

                    val reply = engine.handleTurn(InboundTurn("line", "U-idle", text = "hi again", receivedAtEpochMs = nowMs))
                    assertEquals("新話題你好！", reply.text)
                    assertNotNull(convRepo.getLatestSummary(principal.id), "Idle trigger must persist Rolling Context Summary")
                } finally {
                    bgScope.cancel()
                }
            }
        }
}
