package luna.gmail

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertFailsWith

class GmailOAuthFlowTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var sqlite: SqliteRuntime
    private lateinit var repository: GmailRepository
    private lateinit var tokenCipher: GmailTokenCipher
    private lateinit var clock: TestClock
    private lateinit var stub: GoogleStub

    @BeforeEach
    fun setUp() {
        sqlite = GmailDatabase.connect(tempDir.resolve("gmail.db").toString())
        repository = GmailRepository(sqlite)
        tokenCipher = GmailTokenCipher("test-token-encryption-key")
        clock = TestClock()
        stub = GoogleStub()
    }

    @AfterEach
    fun tearDown() {
        sqlite.close()
    }

    private fun service(): GmailOAuthService =
        GmailOAuthService(
            repository = repository,
            tokenCipher = tokenCipher,
            config = testOAuthConfig(),
            httpClient = mockHttpClient(stub.engine()),
            clock = clock,
        )

    private suspend fun createLinkAndResolve(service: GmailOAuthService): Pair<String, String> {
        val link = service.createAuthorizationLink("owner-1")
        val startToken =
            requireNotNull(Url(link.url).parameters["token"], { "authorization link must carry a start token: ${link.url}" })
        val authorizeUrl = service.resolveStartRedirect(startToken)
        return startToken to authorizeUrl
    }

    @Test
    fun `createAuthorizationLink returns a start URL with a ten minute expiry`() =
        runTest {
            val link = service().createAuthorizationLink("owner-1")

            assertTrue(
                link.url.contains("/gmail/oauth/start?token="),
                "link must point at the Luna start endpoint with a token: ${link.url}",
            )
            assertEquals(
                TEST_START_MS + 10 * 60 * 1000L,
                link.expiresAtMs,
                "link must expire exactly ten minutes after creation",
            )
            assertTrue(link.url.startsWith("https://luna.example.com/gmail/oauth/start"), "link must use the configured public base URL: ${link.url}")
        }

    @Test
    fun `resolveStartRedirect builds the Google authorize URL with PKCE S256 and CSRF state`() =
        runTest {
            val service = service()
            val (_, authorizeUrl) = createLinkAndResolve(service)
            val url = Url(authorizeUrl)

            assertTrue(
                authorizeUrl.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"),
                "resolve must redirect to the Google authorize endpoint: $authorizeUrl",
            )
            assertEquals("code", url.parameters["response_type"], "authorize URL must request an authorization code")
            assertEquals("test-client-id", url.parameters["client_id"], "authorize URL must carry the configured client id")
            assertEquals(
                "https://luna.example.com/gmail/oauth/callback",
                url.parameters["redirect_uri"],
                "redirect_uri must match the configured callback",
            )
            assertEquals("offline", url.parameters["access_type"], "authorize URL must request offline access for a refresh token")
            assertEquals("consent", url.parameters["prompt"], "authorize URL must force consent so Google issues a refresh token")
            val scope = requireNotNull(url.parameters["scope"], { "authorize URL must carry scopes" })
            assertTrue(
                scope.contains("https://www.googleapis.com/auth/gmail.modify"),
                "scope must include gmail.modify per ADR-0040: $scope",
            )
            assertTrue(scope.contains("https://www.googleapis.com/auth/userinfo.email"), "scope must include userinfo.email: $scope")
            assertFalse(
                scope.contains("mail.google.com"),
                "scope must never request full mail.google.com access: $scope",
            )
            assertEquals("S256", url.parameters["code_challenge_method"], "PKCE method must be S256")
            assertNotNull(url.parameters["code_challenge"], "PKCE challenge must be present")
            assertNotNull(url.parameters["state"], "CSRF state must be present")
        }

    @Test
    fun `resolveStartRedirect rejects unknown expired and consumed tokens`() =
        runTest {
            val service = service()

            assertFailsWith<GmailOAuthException>("unknown start token must be rejected") {
                service.resolveStartRedirect("not-a-real-token")
            }

            val link = service.createAuthorizationLink("owner-1")
            val startToken = Url(link.url).parameters["token"]!!
            clock.advance(10 * 60 * 1000L + 1)
            assertFailsWith<GmailOAuthException>("expired start token must be rejected") {
                service.resolveStartRedirect(startToken)
            }

            val freshLink = service.createAuthorizationLink("owner-1")
            val freshToken = Url(freshLink.url).parameters["token"]!!
            val authorizeUrl = service.resolveStartRedirect(freshToken)
            val state = Url(authorizeUrl).parameters["state"]!!
            service.completeCallback(state, "auth-code-1")
            assertFailsWith<GmailOAuthException>("consumed start token must be rejected") {
                service.resolveStartRedirect(freshToken)
            }
        }

    @Test
    fun `completeCallback exchanges the code and persists an encrypted binding`() =
        runTest {
            val service = service()
            val (_, authorizeUrl) = createLinkAndResolve(service)
            val state = Url(authorizeUrl).parameters["state"]!!

            val binding = service.completeCallback(state, "auth-code-123")

            assertEquals("owner-1", binding.ownerId, "binding must belong to the state's owner")
            assertEquals("user@example.com", binding.email, "binding must carry the email resolved from userinfo")

            val tokenRequest = stub.requestsTo("/token").single()
            val form = stub.formParams(tokenRequest)
            assertEquals("authorization_code", form["grant_type"], "token exchange must use the authorization_code grant")
            assertEquals("auth-code-123", form["code"], "token exchange must forward the authorization code")
            assertEquals("test-client-id", form["client_id"], "token exchange must carry the client id")
            assertEquals("test-client-secret", form["client_secret"], "token exchange must carry the client secret")
            assertEquals(
                "https://luna.example.com/gmail/oauth/callback",
                form["redirect_uri"],
                "token exchange redirect_uri must match the authorize redirect_uri",
            )

            val challenge =
                requireNotNull(Url(authorizeUrl).parameters["code_challenge"], { "authorize URL must carry a PKCE challenge" })
            val verifier =
                requireNotNull(form["code_verifier"], { "token exchange must send the PKCE code_verifier" })
            val expectedChallenge =
                Base64
                    .getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
            assertEquals(
                expectedChallenge,
                challenge,
                "code_challenge must equal the S256 digest of the code_verifier sent at exchange",
            )

            val status = service.getAccountStatus("owner-1")
            assertTrue(status.bound, "binding must be visible through the account status after a successful callback")
            assertEquals("user@example.com", status.email, "account status must report the bound email")

            val accessToken = service.getValidAccessToken("owner-1")
            assertEquals(TEST_ACCESS_TOKEN, accessToken, "access token must round-trip through encryption")

            var rawAccessToken: String? = null
            sqlite.read {
                exec("SELECT encrypted_access_token FROM gmail_accounts WHERE owner_id = 'owner-1';") { rs ->
                    if (rs.next()) rawAccessToken = rs.getString(1)
                }
            }
            assertNotNull(rawAccessToken, "binding row must exist in gmail_accounts")
            assertTrue(
                rawAccessToken!!.startsWith("v1:"),
                "access token must be stored as v1 ciphertext, not plaintext: $rawAccessToken",
            )
            assertFalse(
                rawAccessToken!!.contains(TEST_ACCESS_TOKEN),
                "raw database must never contain the plaintext access token",
            )
        }

    @Test
    fun `completeCallback rejects replayed expired and unknown states`() =
        runTest {
            val service = service()
            val (_, authorizeUrl) = createLinkAndResolve(service)
            val state = Url(authorizeUrl).parameters["state"]!!
            service.completeCallback(state, "auth-code-1")
            val tokenRequestsAfterFirst = stub.requestsTo("/token").size

            assertFailsWith<GmailOAuthException>("replayed state must be rejected") {
                service.completeCallback(state, "auth-code-2")
            }
            assertEquals(
                tokenRequestsAfterFirst,
                stub.requestsTo("/token").size,
                "replayed state must not reach the token endpoint again",
            )

            val expiredLink = service.createAuthorizationLink("owner-1")
            val expiredToken = Url(expiredLink.url).parameters["token"]!!
            val expiredAuthorizeUrl = service.resolveStartRedirect(expiredToken)
            val expiredState = Url(expiredAuthorizeUrl).parameters["state"]!!
            clock.advance(10 * 60 * 1000L + 1)
            assertFailsWith<GmailOAuthException>("expired state must be rejected") {
                service.completeCallback(expiredState, "auth-code-3")
            }

            assertFailsWith<GmailOAuthException>("unknown state must be rejected") {
                service.completeCallback("totally-unknown-state", "auth-code-4")
            }

            assertFailsWith<GmailValidationException>("blank state must be rejected") {
                service.completeCallback("  ", "auth-code-5")
            }
            assertFailsWith<GmailValidationException>("blank code must be rejected") {
                service.completeCallback("any-state", " ")
            }
        }

    @Test
    fun `completeCallback surfaces transient and invalid grant token failures`() =
        runTest {
            stub.tokenStatus = HttpStatusCode.InternalServerError
            val service500 = service()
            val link500 = service500.createAuthorizationLink("owner-1")
            val token500 = Url(link500.url).parameters["token"]!!
            val authorizeUrl500 = service500.resolveStartRedirect(token500)
            val state500 = Url(authorizeUrl500).parameters["state"]!!
            assertFailsWith<GmailTransientException>("HTTP 500 must surface as a transient failure") {
                service500.completeCallback(state500, "auth-code-1")
            }

            stub.tokenStatus = HttpStatusCode.TooManyRequests
            val service429 = service()
            val link429 = service429.createAuthorizationLink("owner-1")
            val token429 = Url(link429.url).parameters["token"]!!
            val authorizeUrl429 = service429.resolveStartRedirect(token429)
            val state429 = Url(authorizeUrl429).parameters["state"]!!
            assertFailsWith<GmailTransientException>("HTTP 429 must surface as a transient failure") {
                service429.completeCallback(state429, "auth-code-2")
            }

            stub.tokenStatus = HttpStatusCode.BadRequest
            stub.tokenBody = """{"error":"invalid_grant","error_description":"Bad request"}"""
            val service400 = service()
            val link400 = service400.createAuthorizationLink("owner-1")
            val token400 = Url(link400.url).parameters["token"]!!
            val authorizeUrl400 = service400.resolveStartRedirect(token400)
            val state400 = Url(authorizeUrl400).parameters["state"]!!
            assertFailsWith<GmailOAuthException>("invalid_grant must surface as an OAuth failure") {
                service400.completeCallback(state400, "auth-code-3")
            }

            stub.tokenStatus = HttpStatusCode.OK
            stub.tokenBody = """{"token_type":"Bearer"}"""
            val serviceNoToken = service()
            val linkNoToken = serviceNoToken.createAuthorizationLink("owner-1")
            val tokenNoToken = Url(linkNoToken.url).parameters["token"]!!
            val authorizeUrlNoToken = serviceNoToken.resolveStartRedirect(tokenNoToken)
            val stateNoToken = Url(authorizeUrlNoToken).parameters["state"]!!
            assertFailsWith<GmailOAuthException>("a token response without an access token must fail") {
                serviceNoToken.completeCallback(stateNoToken, "auth-code-4")
            }
        }

    @Test
    fun `completeCallback falls back to the Gmail profile when userinfo fails`() =
        runTest {
            stub.userinfoStatus = HttpStatusCode.Forbidden
            val service = service()
            val (_, authorizeUrl) = createLinkAndResolve(service)
            val state = Url(authorizeUrl).parameters["state"]!!

            val (binding, warnEvents) = captureOAuthServiceLogs { service.completeCallback(state, "auth-code-1") }

            assertEquals("profile@example.com", binding.email, "binding must fall back to the Gmail profile email when userinfo fails")
            val profileRequests = stub.requestsTo("/gmail/v1/users/me/profile")
            assertEquals(1, profileRequests.size, "profile fallback must hit the /profile endpoint exactly once")
            assertTrue(
                warnEvents.any { it.level == Level.WARN && it.formattedMessage.contains("status=DEGRADED") },
                "userinfo failure must log a status=DEGRADED warning, got: ${warnEvents.map { it.formattedMessage }}",
            )
        }

    @Test
    fun `completeCallback logs a DEGRADED warning carrying the cause when userinfo parsing fails`() =
        runTest {
            stub.userinfoBody = """{"email": }"""
            val service = service()
            val (_, authorizeUrl) = createLinkAndResolve(service)
            val state = Url(authorizeUrl).parameters["state"]!!

            val (binding, warnEvents) = captureOAuthServiceLogs { service.completeCallback(state, "auth-code-1") }

            assertEquals("profile@example.com", binding.email, "fallback must still resolve the profile email when userinfo parsing fails")
            assertTrue(
                warnEvents.any {
                    it.level == Level.WARN &&
                        it.formattedMessage.contains("status=DEGRADED") &&
                        it.throwableProxy != null
                },
                "userinfo failure must log a status=DEGRADED warning carrying the exception cause, got: ${warnEvents.map { it.formattedMessage }}",
            )
        }

    @Test
    fun `completeCallback fails when neither email endpoint resolves an address`() =
        runTest {
            stub.userinfoStatus = HttpStatusCode.Forbidden
            stub.profileStatus = HttpStatusCode.Forbidden
            val service = service()
            val (_, authorizeUrl) = createLinkAndResolve(service)
            val state = Url(authorizeUrl).parameters["state"]!!

            val (outcome, warnEvents) =
                captureOAuthServiceLogs {
                    runCatching { service.completeCallback(state, "auth-code-1") }
                }

            assertTrue(outcome.isFailure, "callback must fail when no email can be resolved")
            assertTrue(
                outcome.exceptionOrNull() is GmailOAuthException,
                "callback must fail with a GmailOAuthException, got: ${outcome.exceptionOrNull()}",
            )
            assertTrue(
                warnEvents.any { it.level == Level.WARN && it.formattedMessage.contains("status=DEGRADED") },
                "total email resolution failure must log a status=DEGRADED warning, got: ${warnEvents.map { it.formattedMessage }}",
            )
        }

    private suspend fun <T> captureOAuthServiceLogs(block: suspend () -> T): Pair<T, List<ILoggingEvent>> {
        val logger = LoggerFactory.getLogger(GmailOAuthService::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        try {
            return block() to appender.list.toList()
        } finally {
            logger.detachAppender(appender)
        }
    }
}
