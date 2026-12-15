package luna.assistant.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.SqlitePrincipalRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BuiltinMcpProvisionerTest {
    @TempDir
    lateinit var tempDir: Path

    private val masterKey = "0123456789abcdef0123456789abcdef"
    private val provisionSecret = "internal-provision-secret-0123456789abcdef"

    @Test
    fun `provisions isolated per-user binding once and respects subsequent remove or toggle`() =
        runTest {
            val provisionCalls = AtomicInteger(0)
            val seenUserIds = mutableListOf<String>()
            val mockEngine =
                MockEngine { req ->
                    assertEquals("http://mcp-server:8081/internal/clients/provision", req.url.toString())
                    assertEquals("Bearer $provisionSecret", req.headers[HttpHeaders.Authorization])
                    val bodyText = (req.body as TextContent).text
                    val userId =
                        Json
                            .parseToJsonElement(bodyText)
                            .jsonObject["userId"]!!
                            .jsonPrimitive.content
                    seenUserIds.add(userId)
                    val callNo = provisionCalls.incrementAndGet()
                    respond(
                        content = """{"client_id":"luna_ast_$callNo","client_secret":"sec_$callNo","user_id":"$userId","created":true}""",
                        status = HttpStatusCode.Created,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

            val dbPath = tempDir.resolve("provision-happy.db").toString()
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                val urlValidator = McpUrlValidator(trustedHosts = listOf("mcp-server"))
                val httpClient = HttpClient(mockEngine) { followRedirects = false }
                val httpMcpClient = HttpMcpClient(httpClient, urlValidator)
                val provisioner =
                    BuiltinMcpProvisioner(
                        endpointUrl = "http://mcp-server:8081/mcp",
                        alias = "luna",
                        provisionSecret = provisionSecret,
                        httpClient = httpClient,
                        urlValidator = urlValidator,
                        principalRepository = principalRepo,
                        mcpBindingRepository = mcpRepo,
                        httpMcpClient = httpMcpClient,
                    )

                val alice = principalRepo.resolveOrCreate("line", "U-alice", "Alice")
                assertFalse(alice.builtinMcpProvisioned, "New principal must start unprovisioned")
                assertTrue(provisioner.ensureProvisioned(alice, "line", "U-alice"), "First turn must auto-provision binding")
                assertEquals(1, provisionCalls.get())
                assertEquals(listOf("line:U-alice"), seenUserIds)

                val bindingA = mcpRepo.getBinding(alice.id, "luna")
                assertNotNull(bindingA)
                assertEquals("http://mcp-server:8081/mcp", bindingA.endpointUrl)
                assertEquals(McpAuthType.OAUTH_CLIENT_CREDENTIALS, bindingA.authType)
                assertEquals("luna_ast_1", bindingA.credentials.clientId)
                assertEquals("sec_1", bindingA.credentials.clientSecret)

                // Reloaded principal is marked provisioned; second call is a no-op
                val aliceReloaded = principalRepo.resolveOrCreate("line", "U-alice")
                assertTrue(aliceReloaded.builtinMcpProvisioned, "Provisioned flag must persist in SQLite")
                assertFalse(
                    provisioner.ensureProvisioned(aliceReloaded, "line", "U-alice"),
                    "Already-provisioned principal must skip HTTP",
                )
                assertEquals(1, provisionCalls.get())

                // If user removes the binding, it stays removed (never re-provisioned, even with a stale principal snapshot)
                assertTrue(mcpRepo.deleteBinding(alice.id, "luna"), "Deleting built-in binding must succeed")
                assertFalse(
                    provisioner.ensureProvisioned(alice, "line", "U-alice"),
                    "Removed built-in binding must never be silently re-provisioned even if caller holds a stale principal snapshot",
                )
                assertNull(mcpRepo.getBinding(alice.id, "luna"))
                assertEquals(1, provisionCalls.get())

                // Separate LINE user gets separate isolated credentials
                val bob = principalRepo.resolveOrCreate("line", "U-bob", "Bob")
                assertTrue(provisioner.ensureProvisioned(bob, "line", "U-bob"), "Distinct principal must receive its own binding")
                assertEquals(2, provisionCalls.get())
                assertEquals(listOf("line:U-alice", "line:U-bob"), seenUserIds)
                assertEquals("luna_ast_2", mcpRepo.getBinding(bob.id, "luna")?.credentials?.clientId)
            }
        }

    @Test
    fun `fails open on transient error and retries on next turn`() =
        runTest {
            val attempts = AtomicInteger(0)
            val mockEngine =
                MockEngine {
                    if (attempts.incrementAndGet() == 1) {
                        respond("temporarily unavailable", HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond(
                            content = """{"client_id":"luna_ast_retry","client_secret":"sec_retry","user_id":"line:U-retry","created":true}""",
                            status = HttpStatusCode.Created,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }

            val dbPath = tempDir.resolve("provision-retry.db").toString()
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                val urlValidator = McpUrlValidator(trustedHosts = listOf("mcp-server"))
                val httpClient = HttpClient(mockEngine) { followRedirects = false }
                val provisioner =
                    BuiltinMcpProvisioner(
                        endpointUrl = "http://mcp-server:8081/mcp",
                        alias = "luna",
                        provisionSecret = provisionSecret,
                        httpClient = httpClient,
                        urlValidator = urlValidator,
                        principalRepository = principalRepo,
                        mcpBindingRepository = mcpRepo,
                        httpMcpClient = HttpMcpClient(httpClient, urlValidator),
                    )

                val p1 = principalRepo.resolveOrCreate("line", "U-retry")
                assertFalse(provisioner.ensureProvisioned(p1, "line", "U-retry"), "Transient 503 must fail open")
                assertFalse(
                    principalRepo.resolveOrCreate("line", "U-retry").builtinMcpProvisioned,
                    "Transient failure must keep builtinMcpProvisioned=false so next turn retries",
                )
                assertNull(mcpRepo.getBinding(p1.id, "luna"))

                // Next turn succeeds automatically
                val p2 = principalRepo.resolveOrCreate("line", "U-retry")
                assertTrue(provisioner.ensureProvisioned(p2, "line", "U-retry"), "Retry after transient failure must succeed")
                assertTrue(
                    principalRepo.resolveOrCreate("line", "U-retry").builtinMcpProvisioned,
                    "Successful retry must persist builtinMcpProvisioned=true",
                )
                assertNotNull(mcpRepo.getBinding(p2.id, "luna"))
            }
        }

    @Test
    fun `rejects 3xx redirect and never overwrites pre-existing binding under built-in alias`() =
        runTest {
            val calls = AtomicInteger(0)
            val mockEngine =
                MockEngine {
                    calls.incrementAndGet()
                    respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data/"),
                    )
                }

            val dbPath = tempDir.resolve("provision-ssrf.db").toString()
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val mcpRepo = McpBindingRepository(db.sqlite, BindingSecretCipher(masterKey))
                val urlValidator = McpUrlValidator(trustedHosts = listOf("mcp-server"))
                val httpClient = HttpClient(mockEngine) { followRedirects = false }
                val provisioner =
                    BuiltinMcpProvisioner(
                        endpointUrl = "http://mcp-server:8081/mcp",
                        alias = "luna",
                        provisionSecret = provisionSecret,
                        httpClient = httpClient,
                        urlValidator = urlValidator,
                        principalRepository = principalRepo,
                        mcpBindingRepository = mcpRepo,
                        httpMcpClient = HttpMcpClient(httpClient, urlValidator),
                    )

                // Redirect must fail open without marking provisioned
                val pRedirect = principalRepo.resolveOrCreate("line", "U-redir")
                assertFalse(provisioner.ensureProvisioned(pRedirect, "line", "U-redir"), "3xx redirect must be rejected")
                assertEquals(1, calls.get())
                assertNull(mcpRepo.getBinding(pRedirect.id, "luna"))

                // Existing manual binding under same alias must be preserved without any HTTP call
                val pManual = principalRepo.resolveOrCreate("line", "U-manual")
                mcpRepo.saveBinding(
                    assistantUserId = pManual.id,
                    alias = "luna",
                    endpointUrl = "https://custom.example.com/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "user-tok"),
                )
                assertFalse(
                    provisioner.ensureProvisioned(pManual, "line", "U-manual"),
                    "Pre-existing binding must not trigger provisioning",
                )
                assertEquals(1, calls.get(), "Must not call provision endpoint when alias already bound")
                assertEquals("user-tok", mcpRepo.getBinding(pManual.id, "luna")?.credentials?.bearerToken)
                assertTrue(
                    principalRepo.resolveOrCreate("line", "U-manual").builtinMcpProvisioned,
                    "Pre-existing alias must mark builtinMcpProvisioned=true",
                )
            }
        }
}
