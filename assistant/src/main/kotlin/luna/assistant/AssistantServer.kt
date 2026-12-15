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
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpBindingRepository
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.mcp.registerMagicLinkRoutes

/**
 * Configures the HTTP surface for the standalone Personal Assistant service:
 * - `GET /health` liveness probe
 * - `GET/POST /bind/{token}` out-of-band `Magic Link Binding` web flow
 * - `POST /webhook/line` LINE Messaging API webhook endpoint
 */
fun Application.assistantServerModule(
    mcpBindingRepository: McpBindingRepository,
    mcpUrlValidator: McpUrlValidator,
    httpMcpClient: HttpMcpClient,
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
        registerMagicLinkRoutes(
            repository = mcpBindingRepository,
            urlValidator = mcpUrlValidator,
            mcpClient = httpMcpClient,
        )
        registerLineWebhookRoutes(
            signatureVerifier = lineSignatureVerifier,
            dispatcher = lineEventDispatcher,
        )
    }
}
