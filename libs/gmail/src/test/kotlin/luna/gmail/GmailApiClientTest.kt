package luna.gmail

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertFailsWith

class GmailApiClientTest {
    private val stub = GmailApiStub()
    private val client =
        GmailApiClient(
            apiBaseUrl = GMAIL_API_TEST_BASE_URL,
            httpClient = mockHttpClient(stub.engine()),
        )

    @Test
    fun listMessagesQueriesMessagesEndpointAndHydratesMetadata() =
        runTest {
            stub.messageListBody =
                """{"messages":[{"id":"m1","threadId":"t1"},{"id":"m2","threadId":"t1"}],"nextPageToken":"page-2"}"""
            stub.messageBody =
                """{"id":"m1","threadId":"t1","labelIds":["INBOX"],"snippet":"hi","payload":{"headers":[{"name":"From","value":"a@b.c"}]}}"""

            val page = client.listMessages(TEST_ACCESS_TOKEN, query = "from:alice", maxResults = 7, pageToken = "tok-9", labelIds = listOf("INBOX"))

            val listRequest = stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages").first()
            assertEquals("from:alice", listRequest.url.parameters["q"], "search query must be passed through")
            assertEquals("7", listRequest.url.parameters["maxResults"], "maxResults must be passed through")
            assertEquals("tok-9", listRequest.url.parameters["pageToken"], "pageToken must be passed through")
            assertEquals(listOf("INBOX"), listRequest.url.parameters.getAll("labelIds"), "labelIds must be passed through")
            assertEquals("Bearer $TEST_ACCESS_TOKEN", listRequest.headers[HttpHeaders.Authorization], "access token must be sent as bearer")
            assertEquals(2, page.messages.size, "both message refs must be hydrated")
            assertEquals("page-2", page.nextPageToken, "nextPageToken must be surfaced")
            val hydration = stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1").first()
            assertEquals("metadata", hydration.url.parameters["format"], "hydration must request metadata format")
            assertEquals(
                listOf("From", "To", "Subject", "Date"),
                hydration.url.parameters.getAll("metadataHeaders"),
                "hydration must request the four display headers",
            )
        }

    @Test
    fun getMessageRequestsFullFormatWithBearerToken() =
        runTest {
            client.getMessage(TEST_ACCESS_TOKEN, "m1")

            val request = stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1").first()
            assertEquals("full", request.url.parameters["format"], "getMessage must request full format")
            assertEquals("Bearer $TEST_ACCESS_TOKEN", request.headers[HttpHeaders.Authorization], "access token must be sent as bearer")
        }

    @Test
    fun getThreadRequestsThreadWithFullFormat() =
        runTest {
            stub.threadBody = """{"id":"t1","messages":[{"id":"m1"}]}"""

            val thread = client.getThread(TEST_ACCESS_TOKEN, "t1")

            assertEquals("t1", thread.id, "thread id must parse")
            val request = stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/threads/t1").first()
            assertEquals("full", request.url.parameters["format"], "getThread must request full format")
        }

    @Test
    fun listLabelsHydratesOnlyLabelsWithoutCounts() =
        runTest {
            stub.labelsBody =
                """{"labels":[{"id":"INBOX","name":"INBOX","messagesTotal":5,"messagesUnread":2},{"id":"Label_1","name":"Work"}]}"""
            stub.labelBody = """{"id":"Label_1","name":"Work","messagesTotal":3,"messagesUnread":1}"""

            val labels = client.listLabels(TEST_ACCESS_TOKEN)

            assertEquals(2, labels.size, "all labels must be returned")
            val inbox = labels.first { it.id == "INBOX" }
            assertEquals(5L, inbox.messagesTotal, "existing counts must be kept without hydration")
            assertEquals(0, stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/labels/INBOX").size, "labels with counts must not be hydrated")
            val work = labels.first { it.id == "Label_1" }
            assertEquals(3L, work.messagesTotal, "missing counts must be hydrated from label detail")
            assertEquals(1, stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/labels/Label_1").size, "missing counts trigger exactly one hydration")
        }

    @Test
    fun listLabelsBoundsHydrationCalls() =
        runTest {
            val manyLabels = (1..25).joinToString(",") { """{"id":"Label_$it","name":"L$it"}""" }
            stub.labelsBody = """{"labels":[$manyLabels]}"""

            client.listLabels(TEST_ACCESS_TOKEN)

            val hydrationRequests = stub.requests.filter { it.url.encodedPath.startsWith("$GMAIL_API_TEST_BASE_PATH/labels/Label_") }
            assertTrue(hydrationRequests.size <= 20, "label hydration must be bounded, saw ${hydrationRequests.size}")
        }

    @Test
    fun getAttachmentReturnsSizeAndData() =
        runTest {
            stub.attachmentBody = """{"size":11,"data":"SGVsbG8gYXR0"}"""

            val attachment = client.getAttachment(TEST_ACCESS_TOKEN, "m1", "a1")

            assertEquals(11L, attachment.size, "attachment size must parse")
            assertEquals("SGVsbG8gYXR0", attachment.data, "attachment data must parse")
            assertEquals(1, stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1/attachments/a1").size, "attachment route must be hit")
        }

    @Test
    fun getAttachmentRejectsOversizedResponseBeforeJsonDecoding() =
        runTest {
            val oversized = "x".repeat(7 * 1024 * 1024 + 1024)
            val engine = MockEngine { respond(oversized, HttpStatusCode.OK, TEST_JSON_HEADERS) }
            val oversizedClient = GmailApiClient(apiBaseUrl = GMAIL_API_TEST_BASE_URL, httpClient = mockHttpClient(engine))

            assertFailsWith<GmailAttachmentTooLargeException>("oversized attachment response must be rejected before decoding") {
                oversizedClient.getAttachment(TEST_ACCESS_TOKEN, "m1", "a1")
            }
        }

    @Test
    fun unauthorizedMapsToGmailUnauthorizedException() =
        runTest {
            stub.messageStatus = HttpStatusCode.Unauthorized

            assertFailsWith<GmailUnauthorizedException>("401 must map to unauthorized") { client.getMessage(TEST_ACCESS_TOKEN, "m1") }
        }

    @Test
    fun notFoundMapsToGmailNotFoundException() =
        runTest {
            stub.messageStatus = HttpStatusCode.NotFound

            val exception = assertFailsWith<GmailNotFoundException>("404 must map to not-found") { client.getMessage(TEST_ACCESS_TOKEN, "m1") }
            assertTrue(exception.message!!.contains("Invalid Value"), "error body message must be surfaced")
        }

    @Test
    fun rateLimitAndServerErrorsMapToGmailTransientException() =
        runTest {
            stub.messageStatus = HttpStatusCode.TooManyRequests
            assertFailsWith<GmailTransientException>("429 must map to transient") { client.getMessage(TEST_ACCESS_TOKEN, "m1") }

            stub.messageStatus = HttpStatusCode.ServiceUnavailable
            assertFailsWith<GmailTransientException>("5xx must map to transient") { client.getMessage(TEST_ACCESS_TOKEN, "m1") }
        }

    @Test
    fun badRequestAndForbiddenMapToGmailApiException() =
        runTest {
            stub.messageStatus = HttpStatusCode.BadRequest
            assertFailsWith<GmailApiException>("400 must map to api exception") { client.getMessage(TEST_ACCESS_TOKEN, "m1") }

            stub.messageStatus = HttpStatusCode.Forbidden
            assertFailsWith<GmailApiException>("403 must map to api exception") { client.getMessage(TEST_ACCESS_TOKEN, "m1") }
        }

    @Test
    fun networkFailureMapsToGmailTransientException() =
        runTest {
            val failingEngine = MockEngine { throw IOException("connection reset") }
            val failingClient = GmailApiClient(apiBaseUrl = GMAIL_API_TEST_BASE_URL, httpClient = mockHttpClient(failingEngine))

            assertFailsWith<GmailTransientException>("network failure must map to transient") { failingClient.getMessage(TEST_ACCESS_TOKEN, "m1") }
        }

    @Test
    fun batchModifyMessagesPostsIdsAndLabelChanges() =
        runTest {
            client.batchModifyMessages(TEST_ACCESS_TOKEN, listOf("m1", "m2"), addLabelIds = listOf("STARRED"), removeLabelIds = listOf("UNREAD"))

            val request = stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/batchModify").first()
            val body = Json.decodeFromString(GmailBatchModifyRequestDto.serializer(), stub.bodyText(request))
            assertEquals(listOf("m1", "m2"), body.ids, "ids must be posted")
            assertEquals(listOf("STARRED"), body.addLabelIds, "addLabelIds must be posted")
            assertEquals(listOf("UNREAD"), body.removeLabelIds, "removeLabelIds must be posted")
        }

    @Test
    fun createLabelPostsLabelName() =
        runTest {
            client.createLabel(TEST_ACCESS_TOKEN, "Work")

            val request = stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/labels").first()
            val body = Json.decodeFromString(GmailLabelCreateRequestDto.serializer(), stub.bodyText(request))
            assertEquals("Work", body.name, "label name must be posted")
        }

    @Test
    fun trashAndUntrashPostToTheRightEndpoints() =
        runTest {
            client.trashMessage(TEST_ACCESS_TOKEN, "m1")
            client.untrashMessage(TEST_ACCESS_TOKEN, "m1")

            assertEquals(1, stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1/trash").size, "trash route must be hit")
            assertEquals(1, stub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1/untrash").size, "untrash route must be hit")
        }

    @Test
    fun sendDraftAndPermanentDeleteRoutesAreNeverCalled() =
        runTest {
            stub.messageStatus = HttpStatusCode.OK

            client.getMessage(TEST_ACCESS_TOKEN, "m1")
            client.batchModifyMessages(TEST_ACCESS_TOKEN, listOf("m1"), listOf("INBOX"), emptyList())
            client.trashMessage(TEST_ACCESS_TOKEN, "m1")

            val forbiddenPaths =
                stub.requests
                    .map { it.url.encodedPath }
                    .filter { path ->
                        path.contains("/send") || path.contains("/drafts") || path.contains("/delete") ||
                            path.contains("/settings") || path.contains("/filters")
                    }
            assertTrue(forbiddenPaths.isEmpty(), "client must never call send/draft/delete/settings/filters routes, saw $forbiddenPaths")
        }

    @Test
    fun unparseableSuccessResponseMapsToGmailApiException() =
        runTest {
            val engine = MockEngine { respond("not json at all", HttpStatusCode.OK, TEST_JSON_HEADERS) }
            val brokenClient = GmailApiClient(apiBaseUrl = GMAIL_API_TEST_BASE_URL, httpClient = mockHttpClient(engine))

            val exception =
                assertFailsWith<GmailApiException>("unparseable success body must map to api exception") { brokenClient.getMessage(TEST_ACCESS_TOKEN, "m1") }
            assertNotNull(exception.message, "parse failure must carry a diagnostic message")
        }
}
