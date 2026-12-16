package luna.gmail

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import kotlin.test.assertFailsWith

class GmailServiceReadTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var harness: GmailServiceHarness

    @BeforeEach
    fun setUp() {
        harness = GmailServiceHarness(tempDir)
    }

    @AfterEach
    fun tearDown() {
        harness.close()
    }

    @Test
    fun searchMessagesClampsMaxResultsIntoOneToFifty() =
        runTest {
            harness.seedBinding()
            val service = harness.service

            service.searchMessages("owner-1", maxResults = 0)
            service.searchMessages("owner-1", maxResults = 100)
            service.searchMessages("owner-1")

            val listRequests = harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages")
            assertEquals("1", listRequests[0].url.parameters["maxResults"], "maxResults=0 must clamp to 1")
            assertEquals("50", listRequests[1].url.parameters["maxResults"], "maxResults=100 must clamp to 50")
            assertEquals("10", listRequests[2].url.parameters["maxResults"], "default maxResults must be 10")
        }

    @Test
    fun searchMessagesReturnsSummariesWithHeaders() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageListBody = """{"messages":[{"id":"m1","threadId":"t1"}],"nextPageToken":"page-2"}"""
            harness.apiStub.messageBody =
                """{"id":"m1","threadId":"t1","labelIds":["INBOX"],"snippet":"hi there",""" +
                """"payload":{"headers":[{"name":"From","value":"alice@example.com"},{"name":"To","value":"me@example.com"},{"name":"Subject","value":"Hello"},{"name":"Date","value":"Mon, 1 Jan 2024"}]}}"""

            val results = harness.service.searchMessages("owner-1", query = "from:alice")

            assertEquals(1, results.messages.size, "one hydrated summary expected")
            assertEquals("page-2", results.nextPageToken, "nextPageToken must surface")
            val summary = results.messages.first()
            assertEquals("alice@example.com", summary.from, "From must hydrate")
            assertEquals("me@example.com", summary.to, "To must hydrate")
            assertEquals("Hello", summary.subject, "Subject must hydrate")
            assertEquals("Mon, 1 Jan 2024", summary.date, "Date must hydrate")
            assertEquals("hi there", summary.snippet, "snippet must hydrate")
        }

    @Test
    fun getMessageReturnsParsedDetailWithUntrustedFormattedText() =
        runTest {
            harness.seedBinding()
            val body = b64("Hello from the sender")
            harness.apiStub.messageBody =
                """{"id":"m1","threadId":"t1","labelIds":["INBOX"],"snippet":"Hello","internalDate":"1700000000000",""" +
                """"payload":{"mimeType":"multipart/mixed","headers":[{"name":"From","value":"alice@example.com"},{"name":"Subject","value":"Report"}],""" +
                """"parts":[{"mimeType":"text/plain","body":{"data":"$body","size":21}},{"mimeType":"application/pdf","filename":"doc.pdf","body":{"attachmentId":"att-1","size":2048}}]}}"""

            val detail = harness.service.getMessage("owner-1", "m1")

            assertEquals("Hello from the sender", detail.bodyText, "body must parse from base64url payload")
            assertEquals("alice@example.com", detail.from, "From header must parse")
            assertEquals("Report", detail.subject, "Subject header must parse")
            assertEquals(1_700_000_000_000L, detail.internalDateMs, "internalDate must parse")
            assertEquals(listOf(GmailAttachmentMetadata("att-1", "doc.pdf", "application/pdf", 2048L)), detail.attachments, "attachment metadata must collect")
            assertTrue(detail.formattedText.contains(UNTRUSTED_EMAIL_CONTENT_OPEN), "formatted text must open untrusted region")
            assertTrue(detail.formattedText.contains("Hello from the sender"), "formatted text must contain the body")
        }

    @Test
    fun getMessagePropagatesNotFound() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageStatus = HttpStatusCode.NotFound

            assertFailsWith<GmailNotFoundException>("missing message must raise not-found") {
                harness.service.getMessage("owner-1", "missing")
            }
        }

    @Test
    fun readOperationsRejectPathTraversalStyleResourceIds() =
        runTest {
            harness.seedBinding()

            assertFailsWith<GmailValidationException>("getMessage must reject ids containing dots") {
                harness.service.getMessage("owner-1", "msg..id")
            }
            assertTrue(harness.apiStub.requests.isEmpty(), "path-unsafe resource ids must never reach the Gmail API")
        }

    @Test
    fun getThreadReturnsCombinedCappedText() =
        runTest {
            harness.seedBinding()
            val first = b64("First message body")
            val second = b64("Second message body")
            harness.apiStub.threadBody =
                """{"id":"t1","messages":[{"id":"m1","payload":{"mimeType":"text/plain","body":{"data":"$first","size":18}}},{"id":"m2","payload":{"mimeType":"text/plain","body":{"data":"$second","size":19}}}]}"""

            val thread = harness.service.getThread("owner-1", "t1")

            assertEquals(2, thread.messages.size, "both thread messages must parse")
            assertFalse(thread.truncated, "short thread must not truncate")
            assertTrue(thread.combinedText.contains("First message body"), "combined text must contain first message")
            assertTrue(thread.combinedText.contains("Second message body"), "combined text must contain second message")
        }

    @Test
    fun listLabelsMapsCounts() =
        runTest {
            harness.seedBinding()
            harness.apiStub.labelsBody =
                """{"labels":[{"id":"INBOX","name":"INBOX","messagesTotal":5,"messagesUnread":2},{"id":"Label_9","name":"Projects","messagesTotal":0,"messagesUnread":0}]}"""

            val labels = harness.service.listLabels("owner-1")

            assertEquals(2, labels.size, "all labels must map")
            val inbox = labels.first { it.id == "INBOX" }
            assertEquals(5L, inbox.messageCount, "messageCount must map from messagesTotal")
            assertEquals(2L, inbox.unreadCount, "unreadCount must map from messagesUnread")
        }

    @Test
    fun getAttachmentExtractsTextEndToEnd() =
        runTest {
            harness.seedBinding()
            val attData = b64("Hello att")
            harness.apiStub.messageBody =
                """{"id":"m1","payload":{"mimeType":"multipart/mixed","parts":[{"mimeType":"text/plain","filename":"note.txt","body":{"attachmentId":"att-1","size":9}}]}}"""
            harness.apiStub.attachmentBody = """{"size":9,"data":"$attData"}"""

            val extraction = harness.service.getAttachment("owner-1", "m1", "att-1")

            assertTrue(extraction.supported, "text attachment must be supported")
            assertEquals("Hello att", extraction.text, "attachment text must extract end to end")
            val messageGetIndex = harness.apiStub.requests.indexOfFirst { it.url.encodedPath.endsWith("/messages/m1") }
            val attachmentGetIndex = harness.apiStub.requests.indexOfFirst { it.url.encodedPath.endsWith("/attachments/att-1") }
            assertTrue(messageGetIndex in 0 until attachmentGetIndex, "message metadata must be fetched before the attachment download")
        }

    @Test
    fun getAttachmentRejectsWhenMetadataSizeExceeds5MbWithoutDownloading() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageBody =
                """{"id":"m1","payload":{"mimeType":"multipart/mixed","parts":[{"mimeType":"application/pdf","filename":"big.pdf","body":{"attachmentId":"att-1","size":5242881}}]}}"""

            assertFailsWith<GmailAttachmentTooLargeException>("oversized metadata must be rejected") {
                harness.service.getAttachment("owner-1", "m1", "att-1")
            }
            val attachmentRequests = harness.apiStub.requests.filter { it.url.encodedPath.contains("/attachments/") }
            assertTrue(attachmentRequests.isEmpty(), "oversized attachment must never be downloaded")
        }

    @Test
    fun unsupportedBinaryAttachmentIsNotDownloaded() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageBody =
                """{"id":"m1","payload":{"mimeType":"multipart/mixed","parts":[{"mimeType":"application/zip","filename":"archive.zip","body":{"attachmentId":"att-zip","size":1024}}]}}"""

            val extraction = harness.service.getAttachment("owner-1", "m1", "att-zip")

            assertFalse(extraction.supported, "unsupported binary attachment must report supported=false")
            assertEquals("att-zip", extraction.attachmentId, "unsupported result must identify the attachment")
            val attachmentRequests = harness.apiStub.requests.filter { it.url.encodedPath.contains("/attachments/") }
            assertTrue(attachmentRequests.isEmpty(), "unsupported binary attachment must never be downloaded or decoded")
        }

    @Test
    fun getAttachmentRejectsUnknownAttachmentId() =
        runTest {
            harness.seedBinding()
            harness.apiStub.messageBody = """{"id":"m1","payload":{"mimeType":"text/plain","body":{"data":"aGU=","size":2}}}"""

            assertFailsWith<GmailNotFoundException>("unknown attachment id must raise not-found") {
                harness.service.getAttachment("owner-1", "m1", "att-missing")
            }
        }

    @Test
    fun getAttachmentRejectsWhenDecodedBytesExceed5Mb() =
        runTest {
            harness.seedBinding()
            val oversizedBytes = ByteArray(MAX_ATTACHMENT_BYTES + 1) { 'q'.code.toByte() }
            val oversizedData = Base64.getUrlEncoder().withoutPadding().encodeToString(oversizedBytes)
            harness.apiStub.messageBody =
                """{"id":"m1","payload":{"mimeType":"multipart/mixed","parts":[{"mimeType":"text/plain","filename":"big.txt","body":{"attachmentId":"att-1","size":10}}]}}"""
            harness.apiStub.attachmentBody = """{"size":10,"data":"$oversizedData"}"""

            assertFailsWith<GmailAttachmentTooLargeException>("oversized decoded payload must be rejected") {
                harness.service.getAttachment("owner-1", "m1", "att-1")
            }
        }

    @Test
    fun unboundOwnerRaisesAuthRequiredException() =
        runTest {
            assertFailsWith<GmailAuthRequiredException>("unbound owner must raise auth-required") {
                harness.service.listLabels("nobody")
            }
            assertTrue(harness.apiStub.requests.isEmpty(), "no request should reach the API for an unbound owner")
        }

    private fun b64(value: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
}
