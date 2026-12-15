package luna.assistant.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import luna.assistant.db.AssistantDatabase
import luna.assistant.mcp.BindingSecretCipher
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpAuthType
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.mcp.McpCredentials
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.ConversationTurnDraft
import luna.assistant.memory.MessageRole
import luna.assistant.memory.PersonalMemoryDraft
import luna.assistant.memory.RollingSummarizer
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import luna.assistant.memory.SummaryGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssistantCommandRouterTest {
    @TempDir
    lateinit var tempDir: Path

    private val masterKey = "0123456789abcdef0123456789abcdef"

    private class Harness(
        val db: AssistantDatabase,
        val mcpRepo: McpBindingRepository,
        val memoryStore: SqlitePersonalMemoryStore,
        val conversationRepo: SqliteConversationRepository,
        val router: AssistantCommandRouter,
        val rotatedPrincipals: MutableList<String>,
    )

    private suspend fun newHarness(
        publicBaseUrl: String = "https://assistant.example.com",
        mcpToolsJson: String =
            """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"add_expense","description":"Add"},""" +
                """{"name":"list_expenses","description":"List"}]}}""",
        mcpFail: Boolean = false,
        summaryResponse: String? = "summary of earlier turns",
    ): Harness {
        val db = AssistantDatabase.connect(dbPath = tempDir.resolve("cmd-${System.nanoTime()}.db").toString())
        val cipher = BindingSecretCipher(masterKey)
        val mcpRepo = McpBindingRepository(db.sqlite, cipher)
        val mockEngine =
            MockEngine {
                if (mcpFail) {
                    respond("upstream down", HttpStatusCode.BadGateway)
                } else {
                    respond(
                        content = mcpToolsJson,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            }
        val httpMcpClient =
            HttpMcpClient(
                httpClient = HttpClient(mockEngine),
                urlValidator = McpUrlValidator(trustedHosts = listOf("mcp.internal")),
            )
        val memoryStore = SqlitePersonalMemoryStore(db)
        val conversationRepo = SqliteConversationRepository(db.sqlite)
        val summarizer = RollingSummarizer(conversationRepo, SummaryGenerator { summaryResponse })
        val rotated = mutableListOf<String>()
        val router =
            AssistantCommandRouter(
                publicBaseUrl = publicBaseUrl,
                mcpBindingRepository = mcpRepo,
                httpMcpClient = httpMcpClient,
                memoryStore = memoryStore,
                conversationRepository = conversationRepo,
                rollingSummarizer = summarizer,
                onNewSession = { principalId ->
                    rotated.add(principalId)
                    "session-new-${rotated.size}"
                },
            )
        return Harness(db, mcpRepo, memoryStore, conversationRepo, router, rotated)
    }

    @Test
    fun `help and unknown commands return polite guidance`() =
        runTest {
            val h = newHarness()
            h.db.use {
                val help = h.router.route("p-1", "/help")
                assertFalse(help.isError, "/help must not be an error")
                assertTrue(help.text.contains("/mcp add") && help.text.contains("/memory list"), "/help must list core commands")

                val unknown = h.router.route("p-1", "/nonexistent foo")
                assertFalse(unknown.isError, "Unknown command should return polite hint rather than hard error")
                assertTrue(unknown.text.contains("/help"), "Unknown command must point user to /help")
            }
        }

    @Test
    fun `mcp add issues magic link when publicBaseUrl configured and warns when blank`() =
        runTest {
            val configured = newHarness(publicBaseUrl = "https://assistant.example.com")
            configured.db.use {
                val addReply = configured.router.route("p-1", "/mcp add")
                assertFalse(addReply.isError, "/mcp add must succeed when publicBaseUrl is set")
                assertTrue(addReply.text.contains("https://assistant.example.com/bind/"), "/mcp add must return full bind URL")

                val token =
                    addReply.text
                        .substringAfter("/bind/")
                        .lineSequence()
                        .first()
                        .trim()
                val owner = configured.mcpRepo.validateActiveToken(token)
                assertEquals("p-1", owner, "Issued magic link token must belong to the requesting principal")

                val bindAliasReply = configured.router.route("p-1", "/mcp bind")
                assertTrue(bindAliasReply.text.contains("https://assistant.example.com/bind/"), "/mcp bind alias must also issue bind URL")
            }

            val unconfigured = newHarness(publicBaseUrl = "")
            unconfigured.db.use {
                val reply = unconfigured.router.route("p-1", "/mcp add")
                assertTrue(reply.isError, "Blank publicBaseUrl must report operator setup notice as error")
                assertFalse(reply.text.contains("/bind/"), "Blank publicBaseUrl must not emit a broken /bind/ URL")
            }
        }

    @Test
    fun `mcp list toggle test remove manage only owning principal bindings without leaking secrets`() =
        runTest {
            val h = newHarness()
            h.db.use {
                val secretToken = "super-secret-bearer-token-12345"
                h.mcpRepo.saveBinding(
                    assistantUserId = "p-1",
                    alias = "ledger",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = secretToken),
                )
                h.mcpRepo.saveBinding(
                    assistantUserId = "p-2",
                    alias = "other-srv",
                    endpointUrl = "https://mcp.internal/other",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "other-secret"),
                )

                val listReply = h.router.route("p-1", "/mcp list")
                assertTrue(listReply.text.contains("ledger"), "/mcp list must show p-1 binding")
                assertFalse(listReply.text.contains("other-srv"), "/mcp list must never show p-2 binding")
                assertFalse(listReply.text.contains(secretToken), "/mcp list must never expose secret credentials")

                val testReply = h.router.route("p-1", "/mcp test ledger")
                assertFalse(testReply.isError, "/mcp test must succeed for valid binding")
                assertTrue(testReply.text.contains("add_expense") && testReply.text.contains("2"), "/mcp test must report discovered tool count and names")

                val toggleOff = h.router.route("p-1", "/mcp toggle ledger")
                assertTrue(toggleOff.text.contains("停用") || toggleOff.text.contains("disabled"), "/mcp toggle must disable active binding")
                assertFalse(h.mcpRepo.getBinding("p-1", "ledger")!!.enabled, "Binding must be disabled in repo")

                val crossToggle = h.router.route("p-1", "/mcp toggle other-srv")
                assertTrue(crossToggle.isError, "Principal p-1 must not be able to toggle p-2 binding")

                val removeReply = h.router.route("p-1", "/mcp remove ledger")
                assertFalse(removeReply.isError, "/mcp remove must succeed for owning principal")
                assertNull(h.mcpRepo.getBinding("p-1", "ledger"), "Removed binding must be deleted from repo")
            }
        }

    @Test
    fun `mcp test reports error gracefully when server fails`() =
        runTest {
            val h = newHarness(mcpFail = true)
            h.db.use {
                h.mcpRepo.saveBinding(
                    assistantUserId = "p-1",
                    alias = "ledger",
                    endpointUrl = "https://mcp.internal/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
                )
                val reply = h.router.route("p-1", "/mcp test ledger")
                assertTrue(reply.isError, "/mcp test must report error when upstream MCP fails")
                assertTrue(reply.text.contains("502") || reply.text.contains("失敗"), "/mcp test error must include failure detail")
            }
        }

    @Test
    fun `memory list and memory forget respect principal isolation`() =
        runTest {
            val h = newHarness()
            h.db.use {
                val m1 = h.memoryStore.saveMemory("p-1", PersonalMemoryDraft("preference", "likes oolong tea", "user"))
                h.memoryStore.saveMemory("p-2", PersonalMemoryDraft("preference", "likes coffee", "user"))

                val listReply = h.router.route("p-1", "/memory list")
                assertTrue(listReply.text.contains("oolong tea"), "/memory list must show p-1 memory")
                assertFalse(listReply.text.contains("coffee"), "/memory list must not leak p-2 memory")

                val crossForget = h.router.route("p-1", "/memory forget coffee")
                assertTrue(crossForget.isError || crossForget.text.contains("找不到"), "p-1 must not forget p-2 memory")
                assertEquals(1, h.memoryStore.listMemories("p-2").size, "p-2 memory must remain untouched")

                val forgetById = h.router.route("p-1", "/memory forget ${m1.id}")
                assertFalse(forgetById.isError, "/memory forget by exact ID must succeed")
                assertTrue(h.memoryStore.listMemories("p-1").isEmpty(), "Forgotten memory must be soft-deleted")
            }
        }

    @Test
    fun `history supports recent count limit and keyword search`() =
        runTest {
            val h = newHarness()
            h.db.use {
                h.conversationRepo.appendMessage("p-1", ConversationTurnDraft("line", MessageRole.USER, "hello world", sessionId = "s1", createdAt = 1000L))
                h.conversationRepo.appendMessage("p-1", ConversationTurnDraft("line", MessageRole.ASSISTANT, "hi there", sessionId = "s1", createdAt = 2000L))
                h.conversationRepo.appendMessage(
                    "p-1",
                    ConversationTurnDraft("line", MessageRole.USER, "buy matcha latte", sessionId = "s1", createdAt = 3000L),
                )
                h.conversationRepo.appendMessage("p-2", ConversationTurnDraft("line", MessageRole.USER, "p2 secret chat", sessionId = "s2", createdAt = 4000L))

                val recent = h.router.route("p-1", "/history 2")
                assertTrue(recent.text.contains("matcha latte") && recent.text.contains("hi there"), "/history 2 must return 2 most recent turns")
                assertFalse(recent.text.contains("hello world"), "/history 2 must respect count=2")
                assertFalse(recent.text.contains("p2 secret chat"), "/history must never leak other principals")

                val search = h.router.route("p-1", "/history matcha")
                assertTrue(search.text.contains("matcha latte"), "/history keyword must return matching turn")
                assertFalse(search.text.contains("hi there"), "/history keyword must filter non-matching turns")
            }
        }

    @Test
    fun `new forces rolling summary compression and rotates session`() =
        runTest {
            val h = newHarness(summaryResponse = "Discussed lunch plans.")
            h.db.use {
                h.conversationRepo.appendMessage("p-1", ConversationTurnDraft("line", MessageRole.USER, "let's eat ramen", sessionId = "s1", createdAt = 1000L))
                h.conversationRepo.appendMessage(
                    "p-1",
                    ConversationTurnDraft("line", MessageRole.ASSISTANT, "sounds good", sessionId = "s1", createdAt = 2000L),
                )

                val reply = h.router.route("p-1", "/new")
                assertFalse(reply.isError, "/new must succeed")
                assertEquals(listOf("p-1"), h.rotatedPrincipals, "/new must rotate sessionId for principal")
                assertTrue(h.conversationRepo.getRecentUncompressed("p-1", 20).isEmpty(), "/new must compress all uncompressed turns")
                val latestSummary = h.conversationRepo.getLatestSummary("p-1")
                assertNotNull(latestSummary, "/new must persist a new Rolling Context Summary")
                assertEquals("Discussed lunch plans.", latestSummary.summaryText)
            }
        }
}
