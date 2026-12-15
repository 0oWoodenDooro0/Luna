package luna.assistant.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.SqlitePrincipalRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MagicLinkRoutesTest {
    @TempDir
    lateinit var tempDir: Path

    private val cipher = BindingSecretCipher("0123456789abcdef0123456789abcdef")
    private val urlValidator =
        McpUrlValidator(
            trustedHosts = listOf("mcp-server"),
            dnsResolver = { host ->
                when (host.lowercase()) {
                    "mcp.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                    else -> listOf(InetAddress.getByName("127.0.0.1"))
                }
            },
        )

    @Test
    fun `GET bind returns 200 form with no-store for active token and 410 for invalid token`() =
        testApplication {
            val dbPath = tempDir.resolve("magic-get.db").toString()
            val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = null)
            try {
                val principal = SqlitePrincipalRepository(db.sqlite).resolveOrCreate("line", "U_GET_TEST")
                val repo = McpBindingRepository(db.sqlite, cipher)
                val token = repo.issueMagicLinkToken(principal.id)
                val mcpClient = HttpMcpClient(HttpClient(MockEngine { respond("") }), urlValidator)

                routing {
                    registerMagicLinkRoutes(repo, urlValidator, mcpClient)
                }

                val okResp = client.get("/bind/$token")
                assertEquals(HttpStatusCode.OK, okResp.status)
                assertEquals("no-store", okResp.headers[HttpHeaders.CacheControl])
                val html = okResp.bodyAsText()
                assertTrue(html.contains("oauth_client_credentials"), "Form should include OAuth option")
                assertTrue(html.contains("bearer"), "Form should include Bearer option")

                val invalidResp = client.get("/bind/nonexistent-token")
                assertEquals(HttpStatusCode.Gone, invalidResp.status)
            } finally {
                db.close()
            }
        }

    @Test
    fun `POST bind validates SSRF and live tools_list before consuming token or persisting`() =
        testApplication {
            val dbPath = tempDir.resolve("magic-post.db").toString()
            val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = null)
            try {
                val principal = SqlitePrincipalRepository(db.sqlite).resolveOrCreate("line", "U_POST_TEST")
                val repo = McpBindingRepository(db.sqlite, cipher)
                val token = repo.issueMagicLinkToken(principal.id)

                val shouldSucceed = AtomicBoolean(false)
                val mockEngine =
                    MockEngine { request ->
                        if (request.url.toString().endsWith("/oauth/token")) {
                            respond(
                                content = """{"access_token":"at-1","expires_in":3600}""",
                                status = HttpStatusCode.OK,
                                headers = io.ktor.http.headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else if (!shouldSucceed.get()) {
                            respond(content = "Bad Gateway", status = HttpStatusCode.BadGateway)
                        } else {
                            respond(
                                content =
                                    """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"t1","description":"d1","inputSchema":{"type":"object"}},{"name":"t2","description":"d2","inputSchema":{"type":"object"}}]}}""",
                                status = HttpStatusCode.OK,
                                headers = io.ktor.http.headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }
                val mcpClient = HttpMcpClient(HttpClient(mockEngine), urlValidator)

                routing {
                    registerMagicLinkRoutes(repo, urlValidator, mcpClient)
                }

                // 1. SSRF URL fails without consuming token
                val ssrfResp =
                    client.submitForm(
                        url = "/bind/$token",
                        formParameters =
                            parameters {
                                append("alias", "bad_ssrf")
                                append("endpointUrl", "http://169.254.169.254/latest/meta-data")
                                append("authType", "bearer")
                                append("bearerToken", "secret-val")
                            },
                    )
                assertEquals(HttpStatusCode.BadRequest, ssrfResp.status)
                assertNotNull(repo.validateActiveToken(token), "SSRF failure must not consume token")
                assertTrue(repo.listBindings(principal.id).isEmpty(), "SSRF failure must not persist binding")

                // 2. Live tools/list failure keeps token active and does not persist
                val liveFailResp =
                    client.submitForm(
                        url = "/bind/$token",
                        formParameters =
                            parameters {
                                append("alias", "luna")
                                append("endpointUrl", "http://mcp-server:8081/mcp")
                                append("authType", "oauth_client_credentials")
                                append("clientId", "cid-1")
                                append("clientSecret", "super-secret-xyz")
                            },
                    )
                assertEquals(HttpStatusCode.BadGateway, liveFailResp.status)
                assertNotNull(repo.validateActiveToken(token), "Live tools/list failure must not consume token")
                assertTrue(repo.listBindings(principal.id).isEmpty(), "Live tools/list failure must not persist binding")

                // 3. Valid live tools/list consumes token, persists encrypted binding, and hides secrets
                shouldSucceed.set(true)
                val successResp =
                    client.submitForm(
                        url = "/bind/$token",
                        formParameters =
                            parameters {
                                append("alias", "luna")
                                append("endpointUrl", "http://mcp-server:8081/mcp")
                                append("authType", "oauth_client_credentials")
                                append("clientId", "cid-1")
                                append("clientSecret", "super-secret-xyz")
                            },
                    )
                assertEquals(HttpStatusCode.OK, successResp.status)
                assertEquals("no-store", successResp.headers[HttpHeaders.CacheControl])
                val successHtml = successResp.bodyAsText()
                assertTrue(successHtml.contains("luna"), "Success HTML must include alias")
                assertTrue(successHtml.contains("2"), "Success HTML must include discovered tool count")
                assertFalse(successHtml.contains("super-secret-xyz"), "Success HTML must never render secrets")

                assertNull(repo.validateActiveToken(token), "Successful bind must consume magic link token")
                val saved = repo.getBinding(principal.id, "luna")
                assertNotNull(saved, "Binding must be persisted after successful bind")
                assertEquals("super-secret-xyz", saved.credentials.clientSecret)

                // 4. Reusing consumed token returns 410
                val reuseResp = client.get("/bind/$token")
                assertEquals(HttpStatusCode.Gone, reuseResp.status)
            } finally {
                db.close()
            }
        }
}
