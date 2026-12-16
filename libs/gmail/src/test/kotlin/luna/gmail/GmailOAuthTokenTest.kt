package luna.gmail

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.test.assertFailsWith

class GmailOAuthTokenTest {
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

    private suspend fun seedBinding(
        ownerId: String,
        email: String = "user@example.com",
        accessTokenExpiresAtMs: Long = TEST_START_MS + 3600_000L,
        refreshToken: String = TEST_REFRESH_TOKEN,
    ) {
        repository.upsertBinding(
            GmailAccountBinding(
                ownerId = ownerId,
                email = email,
                encryptedAccessToken = tokenCipher.encrypt(TEST_ACCESS_TOKEN),
                accessTokenExpiresAtMs = accessTokenExpiresAtMs,
                encryptedRefreshToken = tokenCipher.encrypt(refreshToken),
                scope = "openid",
                createdAtMs = TEST_START_MS,
                updatedAtMs = TEST_START_MS,
            ),
        )
    }

    @Test
    fun `getValidAccessToken requires a binding`() =
        runTest {
            assertFailsWith<GmailAuthRequiredException>("an unbound owner must raise auth-required") {
                service().getValidAccessToken("owner-1")
            }
        }

    @Test
    fun `getValidAccessToken returns the cached token without calling Google`() =
        runTest {
            seedBinding("owner-1")

            val token = service().getValidAccessToken("owner-1")

            assertEquals(TEST_ACCESS_TOKEN, token, "cached access token must be returned decrypted")
            assertTrue(stub.requests.isEmpty(), "a valid cached token must not hit the network: ${stub.requests}")
        }

    @Test
    fun `getValidAccessToken refreshes when the token expires within sixty seconds`() =
        runTest {
            seedBinding("owner-1", accessTokenExpiresAtMs = TEST_START_MS + 60_000L)
            stub.tokenBody = """{"access_token":"ya29.refreshed-access","expires_in":3600,"token_type":"Bearer"}"""

            val token = service().getValidAccessToken("owner-1")

            assertEquals("ya29.refreshed-access", token, "a token expiring within 60s must be refreshed")
            val refreshRequest = stub.requestsTo("/token").single()
            val form = stub.formParams(refreshRequest)
            assertEquals("refresh_token", form["grant_type"], "refresh must use the refresh_token grant")
            assertEquals(TEST_REFRESH_TOKEN, form["refresh_token"], "refresh must send the stored refresh token")
            assertEquals("test-client-id", form["client_id"], "refresh must carry the client id")
            val updated = repository.findBinding("owner-1")
            assertNotNull(updated, "binding must still exist after refresh")
            assertEquals(
                "ya29.refreshed-access",
                tokenCipher.decrypt(updated!!.encryptedAccessToken!!),
                "the rotated access token must be persisted",
            )
        }

    @Test
    fun `getValidAccessToken keeps the cached token beyond the sixty second margin`() =
        runTest {
            seedBinding("owner-1", accessTokenExpiresAtMs = TEST_START_MS + 60_001L)

            val token = service().getValidAccessToken("owner-1")

            assertEquals(TEST_ACCESS_TOKEN, token, "a token with more than 60s left must stay cached")
            assertTrue(stub.requests.isEmpty(), "no refresh may happen beyond the margin: ${stub.requests}")
        }

    @Test
    fun `getValidAccessToken force refreshes even when the cached token is valid`() =
        runTest {
            seedBinding("owner-1")
            stub.tokenBody = """{"access_token":"ya29.forced-access","expires_in":3600,"token_type":"Bearer"}"""

            val token = service().getValidAccessToken("owner-1", forceRefresh = true)

            assertEquals("ya29.forced-access", token, "forceRefresh must bypass the cache")
            assertEquals(1, stub.requestsTo("/token").size, "forceRefresh must perform exactly one refresh")
        }

    @Test
    fun `getValidAccessToken maps invalid grant to auth required without touching stored tokens`() =
        runTest {
            seedBinding("owner-1", accessTokenExpiresAtMs = TEST_START_MS + 1000L)
            stub.tokenStatus = HttpStatusCode.BadRequest
            stub.tokenBody = """{"error":"invalid_grant","error_description":"Expired refresh token"}"""

            assertFailsWith<GmailAuthRequiredException>("invalid_grant must map to auth-required") {
                service().getValidAccessToken("owner-1")
            }

            val binding = repository.findBinding("owner-1")
            assertNotNull(binding, "failed refresh must not delete the binding")
            assertEquals(
                TEST_ACCESS_TOKEN,
                tokenCipher.decrypt(binding!!.encryptedAccessToken!!),
                "failed refresh must not overwrite stored tokens",
            )
        }

    @Test
    fun `getValidAccessToken propagates transient refresh failures without caching them`() =
        runTest {
            seedBinding("owner-1", accessTokenExpiresAtMs = TEST_START_MS + 1000L)

            stub.tokenStatus = HttpStatusCode.TooManyRequests
            assertFailsWith<GmailTransientException>("HTTP 429 must surface as transient") {
                service().getValidAccessToken("owner-1")
            }

            stub.tokenStatus = HttpStatusCode.ServiceUnavailable
            assertFailsWith<GmailTransientException>("HTTP 503 must surface as transient") {
                service().getValidAccessToken("owner-1")
            }

            stub.tokenStatus = HttpStatusCode.OK
            stub.tokenBody = """{"access_token":"ya29.after-transient","expires_in":3600,"token_type":"Bearer"}"""
            val token = service().getValidAccessToken("owner-1")
            assertEquals(
                "ya29.after-transient",
                token,
                "a transient failure must not poison the next refresh attempt",
            )
        }

    @Test
    fun `refresh without a new refresh token keeps the existing one`() =
        runTest {
            seedBinding("owner-1", accessTokenExpiresAtMs = TEST_START_MS + 1000L)
            stub.tokenBody = """{"access_token":"ya29.no-rotation","expires_in":3600,"token_type":"Bearer"}"""

            val token = service().getValidAccessToken("owner-1")

            assertEquals("ya29.no-rotation", token, "refresh must succeed without a rotated refresh token")
            val binding = repository.findBinding("owner-1")
            assertNotNull(binding, "binding must still exist after refresh")
            assertEquals(
                TEST_REFRESH_TOKEN,
                tokenCipher.decrypt(binding!!.encryptedRefreshToken!!),
                "the existing refresh token must be kept when Google does not rotate it",
            )
        }

    @Test
    fun `getValidAccessToken maps an undecryptable refresh token to auth required`() =
        runTest {
            repository.upsertBinding(
                GmailAccountBinding(
                    ownerId = "owner-1",
                    email = "user@example.com",
                    encryptedAccessToken = tokenCipher.encrypt(TEST_ACCESS_TOKEN),
                    accessTokenExpiresAtMs = TEST_START_MS + 1000L,
                    encryptedRefreshToken = "corrupt-ciphertext-not-a-v1-payload",
                    scope = "openid",
                    createdAtMs = TEST_START_MS,
                    updatedAtMs = TEST_START_MS,
                ),
            )

            assertFailsWith<GmailAuthRequiredException>("a corrupt refresh token must map to auth-required") {
                service().getValidAccessToken("owner-1")
            }
        }

    @Test
    fun `getAccountStatus reports bound and unbound state`() =
        runTest {
            val service = service()
            val unbound = service.getAccountStatus("owner-1")
            assertFalse(unbound.bound, "an owner without a binding must report unbound")
            assertNull(unbound.email, "an unbound owner must not report an email")
            assertNull(unbound.accessTokenExpiresAtMs, "an unbound owner must not report a token expiry")

            seedBinding("owner-1", accessTokenExpiresAtMs = TEST_START_MS + 3600_000L)
            val bound = service.getAccountStatus("owner-1")
            assertTrue(bound.bound, "a seeded owner must report bound")
            assertEquals("user@example.com", bound.email, "status must report the bound email")
            assertEquals(
                TEST_START_MS + 3600_000L,
                bound.accessTokenExpiresAtMs,
                "status must report the token expiry",
            )
            assertEquals(TEST_START_MS, bound.boundAtMs, "status must report the binding time")
        }

    @Test
    fun `disconnect revokes the refresh token and deletes the binding`() =
        runTest {
            seedBinding("owner-1")

            service().disconnect("owner-1")

            val revokeRequest = stub.requestsTo("/revoke").single()
            val form = stub.formParams(revokeRequest)
            assertEquals(
                TEST_REFRESH_TOKEN,
                form["token"],
                "revoke must be called with the decrypted refresh token",
            )
            assertFalse(
                service().getAccountStatus("owner-1").bound,
                "the binding must be deleted after disconnect",
            )
        }

    @Test
    fun `disconnect still deletes the binding and warns DEGRADED when revocation fails`() =
        runTest {
            seedBinding("owner-1")
            stub.revokeStatus = HttpStatusCode.InternalServerError

            val logger = LoggerFactory.getLogger(GmailOAuthService::class.java) as ch.qos.logback.classic.Logger
            val appender = ListAppender<ILoggingEvent>()
            appender.start()
            logger.addAppender(appender)
            try {
                service().disconnect("owner-1")
            } finally {
                logger.detachAppender(appender)
            }

            assertFalse(
                service().getAccountStatus("owner-1").bound,
                "the binding must be deleted even when revocation degrades",
            )
            val degradedLogged =
                appender.list.any { it.level == Level.WARN && it.formattedMessage.contains("status=DEGRADED") }
            assertTrue(
                degradedLogged,
                "disconnect must log a status=DEGRADED warning when revocation fails",
            )
        }

    @Test
    fun `disconnect logs a DEGRADED warning carrying the cause when the revoke endpoint throws`() =
        runTest {
            seedBinding("owner-1")
            stub.revokeException = IllegalStateException("revoke endpoint exploded")

            val logger = LoggerFactory.getLogger(GmailOAuthService::class.java) as ch.qos.logback.classic.Logger
            val appender = ListAppender<ILoggingEvent>()
            appender.start()
            logger.addAppender(appender)
            try {
                service().disconnect("owner-1")
            } finally {
                logger.detachAppender(appender)
            }

            assertFalse(
                service().getAccountStatus("owner-1").bound,
                "the binding must be deleted even when the revoke call throws",
            )
            assertTrue(
                appender.list.any {
                    it.level == Level.WARN &&
                        it.formattedMessage.contains("status=DEGRADED") &&
                        it.throwableProxy?.message?.contains("revoke endpoint exploded") == true
                },
                "revocation exception must be logged as a status=DEGRADED warning carrying the cause, got: ${appender.list.map { it.formattedMessage }}",
            )
        }

    @Test
    fun `disconnect is a no-op for an unbound owner`() =
        runTest {
            service().disconnect("owner-1")

            assertTrue(
                stub.requests.isEmpty(),
                "disconnect must not call Google for an unbound owner: ${stub.requests}",
            )
        }

    @Test
    fun `concurrent token requests refresh exactly once per owner`() =
        runTest {
            seedBinding("owner-1", accessTokenExpiresAtMs = TEST_START_MS + 1000L)
            stub.tokenBody = """{"access_token":"ya29.concurrent","expires_in":3600,"token_type":"Bearer"}"""

            val service = service()
            val tokens =
                coroutineScope {
                    (1..8)
                        .map {
                            async {
                                service.getValidAccessToken("owner-1")
                            }
                        }.awaitAll()
                }

            assertTrue(
                tokens.all { it == "ya29.concurrent" },
                "every concurrent caller must receive the refreshed token: $tokens",
            )
            assertEquals(
                1,
                stub.requestsTo("/token").size,
                "concurrent refreshes must be serialized per owner: exactly one token request",
            )
        }

    @Test
    fun `owners are isolated from each other`() =
        runTest {
            seedBinding("owner-1", email = "one@example.com")
            seedBinding("owner-2", email = "two@example.com", refreshToken = "1//refresh-two")

            val service = service()
            assertEquals("one@example.com", service.getAccountStatus("owner-1").email, "owner-1 must see its own binding")
            assertEquals("two@example.com", service.getAccountStatus("owner-2").email, "owner-2 must see its own binding")

            service.disconnect("owner-1")

            assertFalse(service.getAccountStatus("owner-1").bound, "owner-1 must be disconnected")
            assertTrue(
                service.getAccountStatus("owner-2").bound,
                "disconnecting one owner must not affect another owner",
            )
        }
}
