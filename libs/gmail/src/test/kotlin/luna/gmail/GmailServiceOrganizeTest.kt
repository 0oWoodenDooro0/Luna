package luna.gmail

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertFailsWith

class GmailServiceOrganizeTest {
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
    fun markReadRemovesUnreadViaBatchModify() =
        runTest {
            harness.seedBinding()

            val result = harness.service.markRead("owner-1", listOf("m1", "m2"))

            assertEquals(listOf("m1", "m2"), result.messageIds, "result must echo the validated ids")
            assertEquals(emptyList<String>(), result.addedLabelIds, "markRead adds nothing")
            assertEquals(listOf("UNREAD"), result.removedLabelIds, "markRead removes UNREAD")
            val body = batchModifyBody()
            assertEquals(listOf("m1", "m2"), body.ids, "ids must be posted")
            assertEquals(listOf("UNREAD"), body.removeLabelIds, "UNREAD must be removed")
        }

    @Test
    fun markUnreadAddsUnread() =
        runTest {
            harness.seedBinding()

            harness.service.markUnread("owner-1", listOf("m1"))

            val body = batchModifyBody()
            assertEquals(listOf("UNREAD"), body.addLabelIds, "markUnread adds UNREAD")
            assertEquals(emptyList<String>(), body.removeLabelIds, "markUnread removes nothing")
        }

    @Test
    fun archiveRemovesInboxAndUnarchiveAddsItBack() =
        runTest {
            harness.seedBinding()

            harness.service.archive("owner-1", listOf("m1"))
            harness.service.unarchive("owner-1", listOf("m1"))

            val bodies =
                harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/batchModify").map { request ->
                    Json.decodeFromString(GmailBatchModifyRequestDto.serializer(), harness.apiStub.bodyText(request))
                }
            assertEquals(listOf("INBOX"), bodies[0].removeLabelIds, "archive removes INBOX")
            assertEquals(listOf("INBOX"), bodies[1].addLabelIds, "unarchive adds INBOX")
        }

    @Test
    fun starAddsStarredAndUnstarRemovesIt() =
        runTest {
            harness.seedBinding()

            harness.service.star("owner-1", listOf("m1"))
            harness.service.unstar("owner-1", listOf("m1"))

            val bodies =
                harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/batchModify").map { request ->
                    Json.decodeFromString(GmailBatchModifyRequestDto.serializer(), harness.apiStub.bodyText(request))
                }
            assertEquals(listOf("STARRED"), bodies[0].addLabelIds, "star adds STARRED")
            assertEquals(listOf("STARRED"), bodies[1].removeLabelIds, "unstar removes STARRED")
        }

    @Test
    fun modifyLabelsRequiresAtLeastOneChange() =
        runTest {
            harness.seedBinding()

            assertFailsWith<GmailValidationException>("empty label change must be rejected") {
                harness.service.modifyLabels("owner-1", listOf("m1"), emptyList(), emptyList())
            }
            assertTrue(harness.apiStub.requests.isEmpty(), "rejected call must not reach the API")
        }

    @Test
    fun modifyLabelsValidatesLabelIdsAndPostsBothDirections() =
        runTest {
            harness.seedBinding()

            assertFailsWith<GmailValidationException>("blank label id must be rejected") {
                harness.service.modifyLabels("owner-1", listOf("m1"), listOf("  "), emptyList())
            }

            harness.service.modifyLabels("owner-1", listOf("m1"), listOf("Label_5"), listOf("UNREAD"))
            val body = batchModifyBody()
            assertEquals(listOf("Label_5"), body.addLabelIds, "add direction must post")
            assertEquals(listOf("UNREAD"), body.removeLabelIds, "remove direction must post")
        }

    @Test
    fun createLabelTrimsNameAndRejectsBlank() =
        runTest {
            harness.seedBinding()

            assertFailsWith<GmailValidationException>("blank label name must be rejected") {
                harness.service.createLabel("owner-1", "   ")
            }

            harness.service.createLabel("owner-1", "  Work  ")
            val request = harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/labels").first()
            val body = Json.decodeFromString(GmailLabelCreateRequestDto.serializer(), harness.apiStub.bodyText(request))
            assertEquals("Work", body.name, "label name must be trimmed")
        }

    @Test
    fun trashIteratesValidatedIds() =
        runTest {
            harness.seedBinding()

            val result = harness.service.trash("owner-1", listOf("m1", "m2"))

            assertEquals(listOf("m1", "m2"), result.messageIds, "result must echo ids")
            assertEquals(1, harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1/trash").size, "first id trashed")
            assertEquals(1, harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m2/trash").size, "second id trashed")
        }

    @Test
    fun untrashIteratesValidatedIds() =
        runTest {
            harness.seedBinding()

            harness.service.untrash("owner-1", listOf("m1"))

            assertEquals(1, harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1/untrash").size, "untrash route must be hit")
        }

    @Test
    fun batchValidationRejectsEmptyListBlankIdAndOverTwenty() =
        runTest {
            harness.seedBinding()
            val service = harness.service

            assertFailsWith<GmailValidationException>("empty id list must be rejected") {
                service.trash("owner-1", emptyList())
            }
            assertFailsWith<GmailValidationException>("blank id must be rejected") {
                service.trash("owner-1", listOf("m1", "  "))
            }
            assertFailsWith<GmailValidationException>("21 distinct ids must be rejected") {
                service.trash("owner-1", (1..21).map { "m$it" })
            }
            assertTrue(harness.apiStub.requests.isEmpty(), "rejected batches must not reach the API")
        }

    @Test
    fun batchValidationRejectsUrlUnsafeMessageIds() =
        runTest {
            harness.seedBinding()
            val service = harness.service
            val unsafeIds = listOf("send#", "../delete", "id?foo=1", "id/bar", "id with space", "msg..id")

            unsafeIds.forEach { unsafe ->
                assertFailsWith<GmailValidationException>("trash must reject url-unsafe id '$unsafe'") {
                    service.trash("owner-1", listOf(unsafe))
                }
                assertFailsWith<GmailValidationException>("untrash must reject url-unsafe id '$unsafe'") {
                    service.untrash("owner-1", listOf(unsafe))
                }
                assertFailsWith<GmailValidationException>("markRead must reject url-unsafe id '$unsafe'") {
                    service.markRead("owner-1", listOf(unsafe))
                }
            }
            assertTrue(harness.apiStub.requests.isEmpty(), "url-unsafe ids must never reach the Gmail API")
        }

    @Test
    fun batchValidationDeduplicatesIds() =
        runTest {
            harness.seedBinding()

            val result = harness.service.markRead("owner-1", listOf("m1", "m1", "m2"))

            assertEquals(listOf("m1", "m2"), result.messageIds, "duplicate ids must be normalized away")
            val body = batchModifyBody()
            assertEquals(listOf("m1", "m2"), body.ids, "batchModify must receive distinct ids")
        }

    @Test
    fun transparent401RefreshRetriesOnceWithRefreshedToken() =
        runTest {
            harness.seedBinding()
            harness.apiStub.failMessageGetWith = HttpStatusCode.Unauthorized
            harness.apiStub.failMessageGetCount = 1
            harness.googleStub.tokenBody =
                """{"access_token":"ya29.refreshed-token","expires_in":3600,"token_type":"Bearer"}"""

            val detail = harness.service.getMessage("owner-1", "m1")

            assertEquals("m1", detail.id, "retry must succeed after transparent refresh")
            val messageRequests = harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1")
            assertEquals(2, messageRequests.size, "exactly two message fetches expected")
            assertEquals("Bearer $TEST_ACCESS_TOKEN", messageRequests[0].headers[HttpHeaders.Authorization], "first attempt uses the stored token")
            assertEquals("Bearer ya29.refreshed-token", messageRequests[1].headers[HttpHeaders.Authorization], "retry must use the refreshed token")
            assertEquals(1, harness.googleStub.requestsTo("/token").size, "token endpoint must be hit exactly once")
        }

    @Test
    fun retry401OnlyOnceWhenStillUnauthorized() =
        runTest {
            harness.seedBinding()
            harness.apiStub.failMessageGetWith = HttpStatusCode.Unauthorized
            harness.apiStub.failMessageGetCount = 2
            harness.googleStub.tokenBody =
                """{"access_token":"ya29.refreshed-token","expires_in":3600,"token_type":"Bearer"}"""

            assertFailsWith<GmailUnauthorizedException>("persistent 401 must surface after one retry") {
                harness.service.getMessage("owner-1", "m1")
            }
            val messageRequests = harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/m1")
            assertEquals(2, messageRequests.size, "retry must happen exactly once, not in a loop")
            assertEquals(1, harness.googleStub.requestsTo("/token").size, "refresh must happen at most once")
        }

    private suspend fun batchModifyBody(): GmailBatchModifyRequestDto {
        val request = harness.apiStub.requestsTo("$GMAIL_API_TEST_BASE_PATH/messages/batchModify").first()
        return Json.decodeFromString(GmailBatchModifyRequestDto.serializer(), harness.apiStub.bodyText(request))
    }
}
