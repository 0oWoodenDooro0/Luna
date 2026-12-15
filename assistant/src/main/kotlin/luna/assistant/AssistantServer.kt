package luna.assistant

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.assistant.line.LineEventDispatcher
import luna.assistant.line.LineSignatureVerifier
import luna.assistant.line.registerLineWebhookRoutes

/**
 * Configures the HTTP surface for the standalone Personal Assistant service:
 * - `GET /health` liveness probe
 * - `POST /webhook/line` LINE Messaging API webhook endpoint
 *
 * All user-facing interaction is conversational: there are no slash commands and no
 * `Magic Link Binding` web routes, so unknown paths such as `/bind/{token}` return 404.
 */
fun Application.assistantServerModule(
    lineSignatureVerifier: LineSignatureVerifier,
    lineEventDispatcher: LineEventDispatcher,
) {
    routing {
        get("/health") {
            val body =
                buildJsonObject {
                    put("status", "ok")
                    put("service", "assistant")
                }.toString()
            call.respondText(body, ContentType.Application.Json, HttpStatusCode.OK)
        }
        registerLineWebhookRoutes(
            signatureVerifier = lineSignatureVerifier,
            dispatcher = lineEventDispatcher,
        )
    }
}
