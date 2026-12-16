package luna.gmail

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.net.URLDecoder
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Test-support primitives shared by the Gmail OAuth service tests: a mutable clock, a stub Google
 * API engine, and config factories.
 */
internal const val TEST_START_MS = 1_700_000_000_000L

internal val TEST_JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")

internal const val TEST_ACCESS_TOKEN = "ya29.test-access-token-abc123"
internal const val TEST_REFRESH_TOKEN = "1//test-refresh-token-xyz789"

internal class TestClock(
    private var currentMs: Long = TEST_START_MS,
) : Clock() {
    fun advance(deltaMs: Long) {
        currentMs += deltaMs
    }

    fun now(): Long = currentMs

    override fun instant(): Instant = Instant.ofEpochMilli(currentMs)

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun millis(): Long = currentMs
}

internal fun testOAuthConfig(
    clientId: String = "test-client-id",
    publicBaseUrl: String = "https://luna.example.com",
) = GmailOAuthConfig(
    clientId = clientId,
    clientSecret = "test-client-secret",
    tokenEncryptionKey = "test-token-encryption-key",
    publicBaseUrl = publicBaseUrl,
)

/**
 * A stub Google API engine. Requests are recorded and answered from configurable status/body pairs
 * so tests can drive happy, error, and transient-failure paths without a network.
 */
internal class GoogleStub {
    val requests = mutableListOf<HttpRequestData>()
    var tokenStatus: HttpStatusCode = HttpStatusCode.OK
    var tokenBody: String =
        """
        {"access_token":"$TEST_ACCESS_TOKEN","expires_in":3600,"refresh_token":"$TEST_REFRESH_TOKEN","scope":"https://www.googleapis.com/auth/gmail.modify https://www.googleapis.com/auth/userinfo.email","token_type":"Bearer"}
        """.trimIndent()
    var userinfoStatus: HttpStatusCode = HttpStatusCode.OK
    var userinfoBody: String = """{"email":"user@example.com","verified_email":true}"""
    var profileStatus: HttpStatusCode = HttpStatusCode.OK
    var profileBody: String = """{"emailAddress":"profile@example.com","messagesTotal":1}"""
    var revokeStatus: HttpStatusCode = HttpStatusCode.OK

    /** When set, the revoke endpoint throws this exception instead of responding. */
    var revokeException: Exception? = null

    fun engine(): MockEngine =
        MockEngine { request ->
            requests += request
            when {
                request.method == HttpMethod.Post && request.url.encodedPath == "/token" -> {
                    respond(tokenBody, tokenStatus, TEST_JSON_HEADERS)
                }

                request.method == HttpMethod.Get && request.url.encodedPath == "/oauth2/v2/userinfo" -> {
                    respond(userinfoBody, userinfoStatus, TEST_JSON_HEADERS)
                }

                request.method == HttpMethod.Get && request.url.encodedPath == "/gmail/v1/users/me/profile" -> {
                    respond(profileBody, profileStatus, TEST_JSON_HEADERS)
                }

                request.method == HttpMethod.Post && request.url.encodedPath == "/revoke" -> {
                    revokeException?.let { throw it }
                    respond("", revokeStatus, TEST_JSON_HEADERS)
                }

                else -> {
                    respond("unexpected request ${request.method.value} ${request.url.encodedPath}", HttpStatusCode.NotFound, TEST_JSON_HEADERS)
                }
            }
        }

    fun requestsTo(path: String): List<HttpRequestData> = requests.filter { it.url.encodedPath == path }

    suspend fun formParams(request: HttpRequestData): Map<String, String> =
        request.body.toByteArray().decodeToString().split("&").associate { pair ->
            val (key, value) = pair.split("=", limit = 2)
            URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
        }
}

internal fun mockHttpClient(engine: MockEngine): HttpClient = HttpClient(engine)
