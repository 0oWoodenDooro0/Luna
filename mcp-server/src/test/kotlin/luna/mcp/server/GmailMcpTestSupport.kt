package luna.mcp.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import luna.gmail.GmailAccountBinding
import luna.gmail.GmailApiClient
import luna.gmail.GmailAttachmentExtractor
import luna.gmail.GmailDatabase
import luna.gmail.GmailMessageParser
import luna.gmail.GmailOAuthConfig
import luna.gmail.GmailOAuthService
import luna.gmail.GmailRepository
import luna.gmail.GmailService
import luna.gmail.GmailTokenCipher
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Base path the stubbed [GmailApiClient] points at; mirrors the Gmail REST v1 shape. */
internal const val GMAIL_MCP_TEST_BASE_URL = "http://gmail.test/gmail/v1/users/me"
internal const val GMAIL_MCP_TEST_BASE_PATH = "/gmail/v1/users/me"
internal const val GMAIL_MCP_TEST_PUBLIC_BASE_URL = "https://luna.test"
internal const val GMAIL_MCP_TEST_TOKEN_ENCRYPTION_KEY = "test-token-encryption-key"
internal const val GMAIL_MCP_TEST_ACCESS_TOKEN = "ya29.test-access-token"
internal const val GMAIL_MCP_TEST_REFRESH_TOKEN = "1//test-refresh-token"
internal const val GMAIL_MCP_TEST_START_MS = 1_700_000_000_000L
internal const val GMAIL_MCP_TEST_OWNER = "user-1"

internal val GMAIL_MCP_TEST_JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")

/** Mutable clock so expiry and TTL assertions are deterministic. */
internal class GmailMcpTestClock(
    private var currentMs: Long = GMAIL_MCP_TEST_START_MS,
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

/**
 * Stub Google OAuth engine: answers the token, userinfo, profile, and revoke endpoints from
 * configurable status/body pairs so the full binding flow runs without a network.
 */
internal class GmailMcpGoogleStub {
    val requests = mutableListOf<HttpRequestData>()
    var tokenStatus: HttpStatusCode = HttpStatusCode.OK
    var tokenBody: String =
        """{"access_token":"$GMAIL_MCP_TEST_ACCESS_TOKEN","expires_in":3600,"refresh_token":"$GMAIL_MCP_TEST_REFRESH_TOKEN","scope":"https://www.googleapis.com/auth/gmail.modify https://www.googleapis.com/auth/userinfo.email","token_type":"Bearer"}"""
    var userinfoStatus: HttpStatusCode = HttpStatusCode.OK
    var userinfoBody: String = """{"email":"bound@example.com","verified_email":true}"""
    var profileStatus: HttpStatusCode = HttpStatusCode.OK
    var profileBody: String = """{"emailAddress":"bound@example.com","messagesTotal":3}"""
    var revokeStatus: HttpStatusCode = HttpStatusCode.OK

    fun engine(): MockEngine =
        MockEngine { request ->
            requests += request
            val path = request.url.encodedPath
            when {
                request.method == HttpMethod.Post && path == "/token" -> {
                    respond(tokenBody, tokenStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                request.method == HttpMethod.Get && path == "/oauth2/v2/userinfo" -> {
                    respond(userinfoBody, userinfoStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                request.method == HttpMethod.Get && path == "$GMAIL_MCP_TEST_BASE_PATH/profile" -> {
                    respond(profileBody, profileStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                request.method == HttpMethod.Post && path == "/revoke" -> {
                    respond("", revokeStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                else -> {
                    respond(
                        "unexpected request ${request.method.value} $path",
                        HttpStatusCode.NotFound,
                        GMAIL_MCP_TEST_JSON_HEADERS,
                    )
                }
            }
        }
}

/** Stub Gmail REST engine covering search, message, thread, label, attachment, and mutate routes. */
internal class GmailMcpApiStub {
    val requests = mutableListOf<HttpRequestData>()
    var messageListBody: String = """{"messages":[],"resultSizeEstimate":0}"""
    var messageListStatus: HttpStatusCode = HttpStatusCode.OK
    var messageBody: String = GMAIL_MCP_TEST_MESSAGE_BODY
    var messageStatus: HttpStatusCode = HttpStatusCode.OK
    var threadBody: String = """{"id":"t1","messages":[]}"""
    var threadStatus: HttpStatusCode = HttpStatusCode.OK
    var labelsBody: String = """{"labels":[]}"""
    var labelsStatus: HttpStatusCode = HttpStatusCode.OK
    var labelBody: String = """{"id":"Label_1","name":"Work","messagesTotal":3,"messagesUnread":1}"""
    var labelStatus: HttpStatusCode = HttpStatusCode.OK
    var attachmentBody: String = """{"size":3,"data":"aGV5"}"""
    var attachmentStatus: HttpStatusCode = HttpStatusCode.OK
    var batchModifyStatus: HttpStatusCode = HttpStatusCode.OK
    var trashStatus: HttpStatusCode = HttpStatusCode.OK
    var untrashStatus: HttpStatusCode = HttpStatusCode.OK
    var errorBody: String = """{"error":{"code":400,"message":"Invalid Value"}}"""

    fun engine(): MockEngine =
        MockEngine { request ->
            requests += request
            val path = request.url.encodedPath
            val method = request.method
            val base = GMAIL_MCP_TEST_BASE_PATH
            when {
                method == HttpMethod.Get && path == "$base/messages" -> {
                    respond(bodyFor(messageListStatus, messageListBody), messageListStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path.matches(Regex("$base/messages/[^/]+/attachments/[^/]+")) -> {
                    respond(bodyFor(attachmentStatus, attachmentBody), attachmentStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Post && path.matches(Regex("$base/messages/[^/]+/trash")) -> {
                    respond(bodyFor(trashStatus, ""), trashStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Post && path.matches(Regex("$base/messages/[^/]+/untrash")) -> {
                    respond(bodyFor(untrashStatus, ""), untrashStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Post && path == "$base/messages/batchModify" -> {
                    respond(bodyFor(batchModifyStatus, ""), batchModifyStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path.matches(Regex("$base/messages/[^/]+")) -> {
                    respond(bodyFor(messageStatus, messageBody), messageStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path.matches(Regex("$base/threads/[^/]+")) -> {
                    respond(bodyFor(threadStatus, threadBody), threadStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path == "$base/labels" -> {
                    respond(bodyFor(labelsStatus, labelsBody), labelsStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Post && path == "$base/labels" -> {
                    respond(bodyFor(labelStatus, labelBody), labelStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path.matches(Regex("$base/labels/[^/]+")) -> {
                    respond(bodyFor(labelStatus, labelBody), labelStatus, GMAIL_MCP_TEST_JSON_HEADERS)
                }

                else -> {
                    respond(
                        "unexpected request ${request.method.value} $path",
                        HttpStatusCode.NotFound,
                        GMAIL_MCP_TEST_JSON_HEADERS,
                    )
                }
            }
        }

    /** Non-OK statuses carry the error envelope, matching real Gmail REST behaviour. */
    private fun bodyFor(
        status: HttpStatusCode,
        body: String,
    ): String = if (status == HttpStatusCode.OK) body else errorBody
}

/** One metadata-hydrated message with a plain-text body and a text attachment part. */
internal const val GMAIL_MCP_TEST_MESSAGE_BODY =
    """{"id":"m1","threadId":"t1","labelIds":["INBOX","UNREAD"],"snippet":"Hello there","internalDate":"1700000000000",""" +
        """"payload":{"mimeType":"multipart/mixed","headers":[{"name":"From","value":"alice@example.com"},""" +
        """{"name":"To","value":"bob@example.com"},{"name":"Subject","value":"Quarterly report"},""" +
        """{"name":"Date","value":"Mon, 2 Nov 2026 09:00:00 +0800"}],""" +
        """"parts":[{"partId":"0","mimeType":"text/plain","body":{"data":"SGVsbG8gV29ybGQ=","size":11}},""" +
        """{"partId":"1","mimeType":"text/plain","filename":"note.txt","body":{"attachmentId":"att1","size":3,"data":"aGV5"}}]}}"""

/**
 * Full Gmail MCP harness: isolated Gmail store, stubbed Google OAuth engine, stubbed Gmail REST
 * engine, and the composed [GmailService] plus [GmailOAuthService] the plugin consumes.
 */
internal class GmailMcpHarness(
    tempDir: Path,
) {
    val sqlite = GmailDatabase.connect(tempDir.resolve("gmail.db").toString())
    val repository = GmailRepository(sqlite)
    val tokenCipher = GmailTokenCipher(GMAIL_MCP_TEST_TOKEN_ENCRYPTION_KEY)
    val clock = GmailMcpTestClock()
    val googleStub = GmailMcpGoogleStub()
    val apiStub = GmailMcpApiStub()
    val messageParser = GmailMessageParser()

    val oauthService =
        GmailOAuthService(
            repository = repository,
            tokenCipher = tokenCipher,
            config =
                GmailOAuthConfig(
                    clientId = "test-client-id",
                    clientSecret = "test-client-secret",
                    tokenEncryptionKey = GMAIL_MCP_TEST_TOKEN_ENCRYPTION_KEY,
                    publicBaseUrl = GMAIL_MCP_TEST_PUBLIC_BASE_URL,
                ),
            httpClient = HttpClient(googleStub.engine()),
            clock = clock,
        )

    val service =
        GmailService(
            oauthService = oauthService,
            apiClient = GmailApiClient(apiBaseUrl = GMAIL_MCP_TEST_BASE_URL, httpClient = HttpClient(apiStub.engine())),
            messageParser = messageParser,
            attachmentExtractor = GmailAttachmentExtractor(),
        )

    /** Seeds a decrypted-at-rest binding so token acquisition succeeds without a live OAuth flow. */
    suspend fun seedBinding(
        ownerId: String = GMAIL_MCP_TEST_OWNER,
        accessToken: String = GMAIL_MCP_TEST_ACCESS_TOKEN,
    ) {
        repository.upsertBinding(
            GmailAccountBinding(
                ownerId = ownerId,
                email = "bound@example.com",
                encryptedRefreshToken = tokenCipher.encrypt(GMAIL_MCP_TEST_REFRESH_TOKEN),
                encryptedAccessToken = tokenCipher.encrypt(accessToken),
                accessTokenExpiresAtMs = clock.now() + 3_600_000L,
                scope = "https://www.googleapis.com/auth/gmail.modify",
                createdAtMs = clock.now(),
                updatedAtMs = clock.now(),
            ),
        )
    }

    fun close() {
        sqlite.close()
    }
}
