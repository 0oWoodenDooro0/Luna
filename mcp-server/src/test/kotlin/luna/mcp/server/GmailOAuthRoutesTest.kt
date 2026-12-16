package luna.mcp.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLQueryComponent
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import luna.gmail.GmailOAuthService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class GmailOAuthRoutesTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var harness: GmailMcpHarness
    private lateinit var oauthService: GmailOAuthService

    @BeforeEach
    fun setUp() {
        harness = GmailMcpHarness(tempDir)
        oauthService = harness.oauthService
    }

    @AfterEach
    fun tearDown() {
        harness.close()
    }

    @Test
    fun `start with a blank token returns 400 and never echoes a token`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val response = client.get("${GmailOAuthRoutes.START_PATH}?token=")

            assertEquals(HttpStatusCode.BadRequest, response.status, "A blank start token must be rejected")
            val body = response.bodyAsText()
            assertTrue(
                body.contains("missing its authorization token"),
                "The blank-token page must explain what is wrong, got: $body",
            )
            assertEquals(
                "no-store",
                response.headers[HttpHeaders.CacheControl],
                "The start route must send Cache-Control: no-store",
            )
            assertEquals(
                "no-cache",
                response.headers[HttpHeaders.Pragma],
                "The start route must send Pragma: no-cache",
            )
        }

    @Test
    fun `start with an unknown token returns 400 without leaking the token`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val secretToken = "super-secret-start-token-value"
            val response = client.get("${GmailOAuthRoutes.START_PATH}?token=${secretToken.encodeURLQueryComponent()}")
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.BadRequest, response.status, "An unknown start token must be rejected")
            assertFalse(
                body.contains(secretToken),
                "The rejection page must never echo the raw start token, got: $body",
            )
            assertTrue(
                body.contains("request a new one"),
                "The rejection page must carry curated copy, got: $body",
            )
        }

    @Test
    fun `start with a valid token redirects to the Google consent screen`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val link = oauthService.createAuthorizationLink(GMAIL_MCP_TEST_OWNER)
            val token = link.url.substringAfter("token=")
            val response = noRedirectClient().get("${GmailOAuthRoutes.START_PATH}?token=${token.encodeURLQueryComponent()}")

            assertEquals(HttpStatusCode.Found, response.status, "A valid start token must redirect, got: ${response.status}")
            val location = response.headers[HttpHeaders.Location]
            assertNotNull(location, "The redirect must carry a Location header")
            assertTrue(
                location!!.startsWith("https://accounts.google.com/o/oauth2/v2/auth"),
                "The redirect must target Google's consent endpoint, got: $location",
            )
            assertTrue(location.contains("state="), "The consent redirect must carry an OAuth state, got: $location")
            assertTrue(
                location.contains("code_challenge="),
                "The consent redirect must carry a PKCE challenge, got: $location",
            )
        }

    @Test
    fun `a start token is rejected once its authorization has completed`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val link = oauthService.createAuthorizationLink(GMAIL_MCP_TEST_OWNER)
            val token = link.url.substringAfter("token=")
            val startUrl = "${GmailOAuthRoutes.START_PATH}?token=${token.encodeURLQueryComponent()}"

            val first = noRedirectClient().get(startUrl)
            val state = first.headers[HttpHeaders.Location]!!.substringAfter("state=").substringBefore("&")
            val callback = client.get("${GmailOAuthRoutes.CALLBACK_PATH}?state=${state.encodeURLQueryComponent()}&code=test-code")
            val replay = noRedirectClient().get(startUrl)

            assertEquals(HttpStatusCode.Found, first.status, "The first use of a start token must redirect")
            assertEquals(HttpStatusCode.OK, callback.status, "The callback must complete the authorization")
            assertEquals(
                HttpStatusCode.BadRequest,
                replay.status,
                "A start token whose authorization already completed must be rejected",
            )
            assertTrue(
                replay.bodyAsText().contains("already used"),
                "The replay page must say the link was already used, got: ${replay.bodyAsText()}",
            )
        }

    @Test
    fun `callback with a Google error returns curated copy`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val response = client.get("${GmailOAuthRoutes.CALLBACK_PATH}?error=access_denied")
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.BadRequest, response.status, "A Google-reported error must be rejected")
            assertTrue(
                body.contains("You cancelled the authorization"),
                "access_denied must map to curated copy, got: $body",
            )
            assertEquals(
                "no-store",
                response.headers[HttpHeaders.CacheControl],
                "The callback route must send Cache-Control: no-store",
            )
        }

    @Test
    fun `callback escapes hostile Google error codes`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val hostile = "\"><img src=x onerror=alert(1)>"
            val response = client.get("${GmailOAuthRoutes.CALLBACK_PATH}?error=${hostile.encodeURLQueryComponent()}")
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.BadRequest, response.status, "An unknown Google error must be rejected")
            assertFalse(body.contains("<img"), "The error page must not contain raw markup, got: $body")
            assertTrue(body.contains("&lt;img"), "The error page must escape markup, got: $body")
        }

    @Test
    fun `callback with a missing state or code returns 400`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val noState = client.get("${GmailOAuthRoutes.CALLBACK_PATH}?code=abc")
            val noCode = client.get("${GmailOAuthRoutes.CALLBACK_PATH}?state=abc")

            assertEquals(HttpStatusCode.BadRequest, noState.status, "A callback without state must be rejected")
            assertEquals(HttpStatusCode.BadRequest, noCode.status, "A callback without code must be rejected")
            assertTrue(
                noState.bodyAsText().contains("missing the authorization state or code"),
                "The incomplete-callback page must explain what is missing",
            )
        }

    @Test
    fun `callback completes the binding and renders the connected email`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val link = oauthService.createAuthorizationLink(GMAIL_MCP_TEST_OWNER)
            val token = link.url.substringAfter("token=")
            val start = noRedirectClient().get("${GmailOAuthRoutes.START_PATH}?token=${token.encodeURLQueryComponent()}")
            val state = start.headers[HttpHeaders.Location]!!.substringAfter("state=").substringBefore("&")

            val callback = client.get("${GmailOAuthRoutes.CALLBACK_PATH}?state=${state.encodeURLQueryComponent()}&code=test-code")
            val body = callback.bodyAsText()

            assertEquals(HttpStatusCode.OK, callback.status, "A valid callback must succeed, got: $body")
            assertTrue(
                body.contains("bound@example.com"),
                "The success page must report the connected email, got: $body",
            )
            assertNotNull(
                harness.repository.findBinding(GMAIL_MCP_TEST_OWNER),
                "A completed callback must persist the owner binding",
            )
        }

    @Test
    fun `callback escapes the connected email address`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            harness.googleStub.userinfoBody = """{"email":"<script>alert(1)</script>"}"""
            val link = oauthService.createAuthorizationLink(GMAIL_MCP_TEST_OWNER)
            val token = link.url.substringAfter("token=")
            val start = noRedirectClient().get("${GmailOAuthRoutes.START_PATH}?token=${token.encodeURLQueryComponent()}")
            val state = start.headers[HttpHeaders.Location]!!.substringAfter("state=").substringBefore("&")

            val callback = client.get("${GmailOAuthRoutes.CALLBACK_PATH}?state=${state.encodeURLQueryComponent()}&code=test-code")
            val body = callback.bodyAsText()

            assertEquals(HttpStatusCode.OK, callback.status, "A valid callback must succeed, got: $body")
            assertFalse(body.contains("<script>"), "The success page must not contain raw script tags, got: $body")
            assertTrue(body.contains("&lt;script&gt;"), "The success page must escape the email, got: $body")
        }

    @Test
    fun `callback with a replayed state returns 400`() =
        testApplication {
            application {
                routing { GmailOAuthRoutes(oauthService).register(this) }
            }
            val link = oauthService.createAuthorizationLink(GMAIL_MCP_TEST_OWNER)
            val token = link.url.substringAfter("token=")
            val start = noRedirectClient().get("${GmailOAuthRoutes.START_PATH}?token=${token.encodeURLQueryComponent()}")
            val state = start.headers[HttpHeaders.Location]!!.substringAfter("state=").substringBefore("&")
            val url = "${GmailOAuthRoutes.CALLBACK_PATH}?state=${state.encodeURLQueryComponent()}&code=test-code"

            val first = client.get(url)
            val replay = client.get(url)

            assertEquals(HttpStatusCode.OK, first.status, "The first callback must succeed")
            assertEquals(
                HttpStatusCode.BadRequest,
                replay.status,
                "Replaying a consumed OAuth state must be rejected",
            )
        }

    /** A client that does not chase the 302 to Google's consent screen. */
    private fun ApplicationTestBuilder.noRedirectClient(): HttpClient =
        createClient {
            followRedirects = false
        }
}
