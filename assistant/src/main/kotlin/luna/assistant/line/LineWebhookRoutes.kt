package luna.assistant.line

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.toByteArray
import org.slf4j.LoggerFactory

private val lineWebhookLogger = LoggerFactory.getLogger("luna.assistant.line.LineWebhookRoutes")

private const val LINE_SIGNATURE_HEADER = "X-Line-Signature"

/**
 * Registers the LINE webhook endpoint (`POST /webhook/line`).
 *
 * The raw request body is verified against the `X-Line-Signature` HMAC header before any parsing;
 * invalid signatures are rejected with `401` and malformed payloads with `400`. Valid deliveries
 * answer `200` immediately and hand every event to the [LineEventDispatcher] for asynchronous
 * processing, so slow Gemini turns never hold the LINE connection open.
 */
fun Route.registerLineWebhookRoutes(
    signatureVerifier: LineSignatureVerifier,
    dispatcher: LineEventDispatcher,
) {
    post("/webhook/line") {
        val rawBody = call.receiveChannel().toByteArray()
        val signature = call.request.headers[LINE_SIGNATURE_HEADER]
        if (!signatureVerifier.isValid(rawBody, signature)) {
            lineWebhookLogger.warn("LINE webhook signature verification failed; rejecting request")
            call.respond(HttpStatusCode.Unauthorized)
            return@post
        }

        val payload = parsePayload(rawBody)
        if (payload == null) {
            lineWebhookLogger.warn("LINE webhook payload could not be parsed; rejecting request")
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }

        call.respond(HttpStatusCode.OK)
        payload.events.forEach { event -> dispatcher.dispatch(event) }
    }
}

private fun parsePayload(rawBody: ByteArray): LineWebhookPayload? =
    runCatching {
        LineWebhookJson.decodeFromString<LineWebhookPayload>(rawBody.toString(Charsets.UTF_8))
    }.onFailure { error ->
        lineWebhookLogger.warn("LINE webhook JSON parse error: {}", error.message)
    }.getOrNull()
