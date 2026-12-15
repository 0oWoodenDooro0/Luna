package luna.assistant.line

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Test
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LineWebhookRoutesTest {
    private val channelSecret = "wh-route-secret"
    private val verifier = LineSignatureVerifier(channelSecret)

    private class RecordingDispatcher : LineEventDispatcher {
        val events = mutableListOf<LineWebhookEvent>()

        override fun dispatch(event: LineWebhookEvent) {
            events.add(event)
        }
    }

    private fun sign(body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(channelSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(body.toByteArray(Charsets.UTF_8)))
    }

    private val validPayload =
        """{"destination":"Udest","events":[{"type":"message","replyToken":"rt1","timestamp":1700000000000,"source":{"type":"user","userId":"U1"},"message":{"id":"m1","type":"text","text":"hi"}}]}"""

    @Test
    fun `valid signature and payload return 200 and forward every event`() =
        testApplication {
            val dispatcher = RecordingDispatcher()
            routing { registerLineWebhookRoutes(verifier, dispatcher) }

            val response =
                client.post("/webhook/line") {
                    header("X-Line-Signature", sign(validPayload))
                    setBody(validPayload)
                }

            assertEquals(HttpStatusCode.OK, response.status, "Valid webhook delivery must be acknowledged with 200")
            assertEquals(1, dispatcher.events.size, "Every event must be forwarded to the dispatcher")
            val event = dispatcher.events[0]
            assertEquals("message", event.type, "Event type must be parsed")
            assertEquals("rt1", event.replyToken, "Reply token must be parsed")
            assertEquals(1_700_000_000_000L, event.timestamp, "Timestamp must be parsed")
            assertEquals("user", event.source?.type, "Source type must be parsed")
            assertEquals("U1", event.source?.userId, "Source user id must be parsed")
            assertEquals("m1", event.message?.id, "Message id must be parsed")
            assertEquals("text", event.message?.type, "Message type must be parsed")
            assertEquals("hi", event.message?.text, "Message text must be parsed")
        }

    @Test
    fun `invalid missing and blank signatures are rejected with 401`() =
        testApplication {
            val dispatcher = RecordingDispatcher()
            routing { registerLineWebhookRoutes(verifier, dispatcher) }

            val mismatched =
                client.post("/webhook/line") {
                    header("X-Line-Signature", sign(validPayload + "tampered"))
                    setBody(validPayload)
                }
            assertEquals(HttpStatusCode.Unauthorized, mismatched.status, "Signature mismatch must be rejected with 401")

            val missing = client.post("/webhook/line") { setBody(validPayload) }
            assertEquals(HttpStatusCode.Unauthorized, missing.status, "Missing signature header must be rejected with 401")

            val blank =
                client.post("/webhook/line") {
                    header("X-Line-Signature", "   ")
                    setBody(validPayload)
                }
            assertEquals(HttpStatusCode.Unauthorized, blank.status, "Blank signature must be rejected with 401")

            val malformed =
                client.post("/webhook/line") {
                    header("X-Line-Signature", "not*base64!!")
                    setBody(validPayload)
                }
            assertEquals(HttpStatusCode.Unauthorized, malformed.status, "Malformed Base64 signature must be rejected with 401")

            assertTrue(dispatcher.events.isEmpty(), "Rejected deliveries must not dispatch any events")
        }

    @Test
    fun `valid signature with malformed json returns 400`() =
        testApplication {
            val dispatcher = RecordingDispatcher()
            routing { registerLineWebhookRoutes(verifier, dispatcher) }

            val payload = """{"events": [oops"""
            val response =
                client.post("/webhook/line") {
                    header("X-Line-Signature", sign(payload))
                    setBody(payload)
                }

            assertEquals(HttpStatusCode.BadRequest, response.status, "Malformed JSON must be rejected with 400")
            assertTrue(dispatcher.events.isEmpty(), "Unparseable payloads must not dispatch events")
        }

    @Test
    fun `payload without events is acknowledged without dispatching`() =
        testApplication {
            val dispatcher = RecordingDispatcher()
            routing { registerLineWebhookRoutes(verifier, dispatcher) }

            val payload = """{"events":[]}"""
            val response =
                client.post("/webhook/line") {
                    header("X-Line-Signature", sign(payload))
                    setBody(payload)
                }

            assertEquals(HttpStatusCode.OK, response.status, "Empty event lists must still be acknowledged with 200")
            assertTrue(dispatcher.events.isEmpty(), "No events means nothing to dispatch")
        }

    @Test
    fun `multiple events are all forwarded in order`() =
        testApplication {
            val dispatcher = RecordingDispatcher()
            routing { registerLineWebhookRoutes(verifier, dispatcher) }

            val payload =
                """{"events":[{"type":"message","replyToken":"rt1","timestamp":1,"source":{"type":"user","userId":"U1"},"message":{"id":"m1","type":"text","text":"a"}},{"type":"follow","timestamp":2},{"type":"message","replyToken":"rt2","timestamp":3,"source":{"type":"user","userId":"U1"},"message":{"id":"m2","type":"image"}}]}"""
            val response =
                client.post("/webhook/line") {
                    header("X-Line-Signature", sign(payload))
                    setBody(payload)
                }

            assertEquals(HttpStatusCode.OK, response.status, "Multi-event deliveries must be acknowledged with 200")
            assertEquals(3, dispatcher.events.size, "Every event in the payload must be forwarded")
            assertEquals(listOf("message", "follow", "message"), dispatcher.events.map { it.type }, "Events must keep payload order")
        }

    @Test
    fun `unknown event fields are ignored during parsing`() =
        testApplication {
            val dispatcher = RecordingDispatcher()
            routing { registerLineWebhookRoutes(verifier, dispatcher) }

            val payload =
                """{"destination":"Udest","events":[{"type":"message","webhookEventId":"evt-1","deliveryContext":{"isRedelivered":false},"replyToken":"rt1","timestamp":5,"source":{"type":"user","userId":"U1"},"message":{"id":"m1","type":"text","text":"hi","quoteToken":null}}]}"""
            val response =
                client.post("/webhook/line") {
                    header("X-Line-Signature", sign(payload))
                    setBody(payload)
                }

            assertEquals(HttpStatusCode.OK, response.status, "Unknown LINE fields must not break parsing")
            assertEquals(1, dispatcher.events.size, "The event must still be dispatched")
            assertEquals("hi", dispatcher.events[0].message?.text, "Known fields must parse alongside unknown ones")
        }
}
