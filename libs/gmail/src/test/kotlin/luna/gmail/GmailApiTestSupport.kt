package luna.gmail

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode

/** Base path the [GmailApiClient] tests point at; matches the Gmail REST v1 shape. */
internal const val GMAIL_API_TEST_BASE_URL = "http://gmail.test/gmail/v1/users/me"
internal const val GMAIL_API_TEST_BASE_PATH = "/gmail/v1/users/me"

/**
 * A stub Gmail REST API engine: requests are recorded and answered from configurable
 * status/body pairs per route so client and service tests can drive happy, error, and
 * retry paths without a network.
 */
internal class GmailApiStub {
    val requests = mutableListOf<HttpRequestData>()
    var messageListBody: String = """{"messages":[],"resultSizeEstimate":0}"""
    var messageListStatus: HttpStatusCode = HttpStatusCode.OK
    var messageBody: String = """{"id":"m1","threadId":"t1","labelIds":["INBOX"]}"""
    var messageStatus: HttpStatusCode = HttpStatusCode.OK
    var threadBody: String = """{"id":"t1","messages":[]}"""
    var threadStatus: HttpStatusCode = HttpStatusCode.OK
    var labelsBody: String = """{"labels":[]}"""
    var labelsStatus: HttpStatusCode = HttpStatusCode.OK
    var labelBody: String = """{"id":"Label_1","name":"Work","messagesTotal":3,"messagesUnread":1}"""
    var labelStatus: HttpStatusCode = HttpStatusCode.OK
    val labelResponsesById = mutableMapOf<String, Pair<HttpStatusCode, String>>()
    var attachmentBody: String = """{"size":3,"data":"aGV5"}"""
    var attachmentStatus: HttpStatusCode = HttpStatusCode.OK
    var batchModifyStatus: HttpStatusCode = HttpStatusCode.OK
    var trashStatus: HttpStatusCode = HttpStatusCode.OK
    var untrashStatus: HttpStatusCode = HttpStatusCode.OK
    var errorBody: String = """{"error":{"code":400,"message":"Invalid Value"}}"""

    /** When set, the first [failMessageGetCount] GET /messages/{id} calls return this status. */
    var failMessageGetWith: HttpStatusCode? = null
    var failMessageGetCount: Int = 1
    private var messageGetCalls = 0

    fun engine(): MockEngine =
        MockEngine { request ->
            requests += request
            val path = request.url.encodedPath
            val method = request.method
            val base = GMAIL_API_TEST_BASE_PATH
            when {
                method == HttpMethod.Get && path == "$base/messages" -> {
                    respond(bodyFor(messageListStatus, messageListBody), messageListStatus, TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path.matches(Regex("$base/messages/[^/]+")) -> {
                    messageGetCalls += 1
                    val forced = failMessageGetWith
                    if (forced != null && messageGetCalls <= failMessageGetCount) {
                        respond(errorBody, forced, TEST_JSON_HEADERS)
                    } else {
                        respond(bodyFor(messageStatus, messageBody), messageStatus, TEST_JSON_HEADERS)
                    }
                }

                method == HttpMethod.Get && path.matches(Regex("$base/messages/[^/]+/attachments/[^/]+")) -> {
                    respond(bodyFor(attachmentStatus, attachmentBody), attachmentStatus, TEST_JSON_HEADERS)
                }

                method == HttpMethod.Post && path == "$base/messages/batchModify" -> {
                    respond(bodyFor(batchModifyStatus, ""), batchModifyStatus, TEST_JSON_HEADERS)
                }

                method == HttpMethod.Post && path.matches(Regex("$base/messages/[^/]+/trash")) -> {
                    respond(bodyFor(trashStatus, ""), trashStatus, TEST_JSON_HEADERS)
                }

                method == HttpMethod.Post && path.matches(Regex("$base/messages/[^/]+/untrash")) -> {
                    respond(bodyFor(untrashStatus, ""), untrashStatus, TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path.matches(Regex("$base/threads/[^/]+")) -> {
                    respond(bodyFor(threadStatus, threadBody), threadStatus, TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path == "$base/labels" -> {
                    respond(bodyFor(labelsStatus, labelsBody), labelsStatus, TEST_JSON_HEADERS)
                }

                method == HttpMethod.Get && path.matches(Regex("$base/labels/[^/]+")) -> {
                    val labelId = path.substringAfterLast("/")
                    val override = labelResponsesById[labelId]
                    if (override != null) {
                        respond(bodyFor(override.first, override.second), override.first, TEST_JSON_HEADERS)
                    } else {
                        respond(bodyFor(labelStatus, labelBody), labelStatus, TEST_JSON_HEADERS)
                    }
                }

                method == HttpMethod.Post && path == "$base/labels" -> {
                    respond(bodyFor(labelStatus, labelBody), labelStatus, TEST_JSON_HEADERS)
                }

                else -> {
                    respond(
                        "unexpected request ${request.method.value} $path",
                        HttpStatusCode.NotFound,
                        TEST_JSON_HEADERS,
                    )
                }
            }
        }

    fun requestsTo(path: String): List<HttpRequestData> = requests.filter { it.url.encodedPath == path }

    /** Non-OK statuses carry the error envelope, matching real Gmail REST behaviour. */
    private fun bodyFor(
        status: HttpStatusCode,
        body: String,
    ): String = if (status == HttpStatusCode.OK) body else errorBody

    suspend fun bodyText(request: HttpRequestData): String = request.body.toByteArray().decodeToString()
}

/** Seeds a decrypted-at-rest binding so [GmailOAuthService] token acquisition succeeds in tests. */
internal suspend fun seedGmailBinding(
    repository: GmailRepository,
    tokenCipher: GmailTokenCipher,
    clock: TestClock,
    ownerId: String = "owner-1",
    accessToken: String = TEST_ACCESS_TOKEN,
) {
    repository.upsertBinding(
        GmailAccountBinding(
            ownerId = ownerId,
            email = "bound@example.com",
            encryptedRefreshToken = tokenCipher.encrypt(TEST_REFRESH_TOKEN),
            encryptedAccessToken = tokenCipher.encrypt(accessToken),
            accessTokenExpiresAtMs = clock.now() + 3_600_000L,
            scope = "https://www.googleapis.com/auth/gmail.modify",
            createdAtMs = clock.now(),
            updatedAtMs = clock.now(),
        ),
    )
}

/**
 * Full service harness: isolated Gmail Store, stubbed Google OAuth engine, stubbed Gmail REST
 * engine, and the composed [GmailService] under test.
 */
internal class GmailServiceHarness(
    tempDir: java.nio.file.Path,
) {
    val sqlite = GmailDatabase.connect(tempDir.resolve("gmail.db").toString())
    val repository = GmailRepository(sqlite)
    val tokenCipher = GmailTokenCipher("test-token-encryption-key")
    val clock = TestClock()
    val googleStub = GoogleStub()
    val apiStub = GmailApiStub()
    val service =
        GmailService(
            oauthService =
                GmailOAuthService(
                    repository = repository,
                    tokenCipher = tokenCipher,
                    config = testOAuthConfig(),
                    httpClient = mockHttpClient(googleStub.engine()),
                    clock = clock,
                ),
            apiClient =
                GmailApiClient(
                    apiBaseUrl = GMAIL_API_TEST_BASE_URL,
                    httpClient = mockHttpClient(apiStub.engine()),
                ),
            messageParser = GmailMessageParser(),
            attachmentExtractor = GmailAttachmentExtractor(),
        )

    suspend fun seedBinding(
        ownerId: String = "owner-1",
        accessToken: String = TEST_ACCESS_TOKEN,
    ) {
        seedGmailBinding(repository, tokenCipher, clock, ownerId, accessToken)
    }

    fun close() {
        sqlite.close()
    }
}
