package luna.mcp.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import luna.gmail.GmailAuthRequiredException
import luna.gmail.GmailOAuthException
import luna.gmail.GmailOAuthService
import luna.gmail.GmailTransientException
import org.slf4j.LoggerFactory

private const val FALLBACK_LINK_MESSAGE =
    "This Gmail Authorization Link is no longer valid. Ask the assistant for a new one."
private const val GENERIC_FAILURE_MESSAGE =
    "Something went wrong on our side, so the mailbox was not connected. Please try again in a moment."

/**
 * Browser-facing OAuth 2.0 endpoints for [GmailPlugin], mounted through
 * [McpServerPlugin.registerRoutes].
 *
 * `GET /gmail/oauth/start` exchanges the single-use start token for a redirect to Google's consent
 * screen; `GET /gmail/oauth/callback` completes the code exchange and renders the result.
 *
 * Security posture: both endpoints send `Cache-Control: no-store` and `Pragma: no-cache` so no
 * intermediary retains a consent URL or a result page, and every rendered page HTML-escapes
 * untrusted values. Failure pages carry curated copy only — never the raw start token, the
 * authorization code, or a stack trace.
 */
class GmailOAuthRoutes(
    private val oauthService: GmailOAuthService,
) {
    private val logger = LoggerFactory.getLogger(GmailOAuthRoutes::class.java)

    fun register(route: Route) {
        route.get(START_PATH) { call.handleStart() }
        route.get(CALLBACK_PATH) { call.handleCallback() }
    }

    private suspend fun ApplicationCall.handleStart() {
        respondNoStore()
        val token = request.queryParameters[START_TOKEN_PARAM].orEmpty()
        if (token.isBlank()) {
            respondPage(
                status = HttpStatusCode.BadRequest,
                title = "Gmail authorization link is incomplete",
                body = "This link is missing its authorization token. Ask the assistant for a new Gmail Authorization Link.",
            )
            return
        }

        val redirectUrl =
            try {
                oauthService.resolveStartRedirect(token)
            } catch (exception: GmailOAuthException) {
                logger.warn("Gmail OAuth start rejected: {}", exception.message)
                respondLinkRejected(exception)
                return
            } catch (exception: GmailAuthRequiredException) {
                logger.warn("Gmail OAuth start rejected: {}", exception.message)
                respondLinkRejected(exception)
                return
            } catch (exception: Exception) {
                logger.error("Gmail OAuth start failed unexpectedly", exception)
                respondPage(
                    status = HttpStatusCode.InternalServerError,
                    title = "Gmail authorization is temporarily unavailable",
                    body = GENERIC_FAILURE_MESSAGE,
                )
                return
            }

        respondRedirect(redirectUrl, permanent = false)
    }

    private suspend fun ApplicationCall.handleCallback() {
        respondNoStore()

        val googleError = request.queryParameters[ERROR_PARAM].orEmpty()
        if (googleError.isNotBlank()) {
            logger.info("Gmail OAuth callback returned an error from Google: {}", googleError)
            respondPage(
                status = HttpStatusCode.BadRequest,
                title = "Gmail authorization was not completed",
                body = escapeHtml(describeGoogleError(googleError)),
            )
            return
        }

        val state = request.queryParameters[STATE_PARAM].orEmpty()
        val code = request.queryParameters[CODE_PARAM].orEmpty()
        if (state.isBlank() || code.isBlank()) {
            respondPage(
                status = HttpStatusCode.BadRequest,
                title = "Gmail authorization response is incomplete",
                body = "Google's response was missing the authorization state or code. Restart the flow from the link.",
            )
            return
        }

        val binding =
            try {
                oauthService.completeCallback(state, code)
            } catch (exception: GmailOAuthException) {
                logger.warn("Gmail OAuth callback rejected: {}", exception.message)
                respondPage(
                    status = HttpStatusCode.BadRequest,
                    title = "Gmail authorization link cannot be completed",
                    body = escapeHtml(exception.message.orEmpty().ifBlank { FALLBACK_LINK_MESSAGE }),
                )
                return
            } catch (exception: GmailTransientException) {
                logger.warn("Gmail OAuth callback hit a transient failure: {}", exception.message)
                respondPage(
                    status = HttpStatusCode.BadGateway,
                    title = "Gmail is temporarily unreachable",
                    body = "Google did not answer in time, so the mailbox was not connected. Try the link again shortly.",
                )
                return
            } catch (exception: Exception) {
                logger.error("Gmail OAuth callback failed unexpectedly", exception)
                respondPage(
                    status = HttpStatusCode.BadGateway,
                    title = "Gmail authorization could not be completed",
                    body = GENERIC_FAILURE_MESSAGE,
                )
                return
            }

        respondPage(
            status = HttpStatusCode.OK,
            title = "Gmail connected",
            body =
                "Your Gmail account <strong>${escapeHtml(binding.email)}</strong> is now connected to Luna. " +
                    "You can close this tab and go back to the chat.",
        )
    }

    private suspend fun ApplicationCall.respondLinkRejected(exception: RuntimeException) {
        respondPage(
            status = HttpStatusCode.BadRequest,
            title = "Gmail authorization link cannot be used",
            body = escapeHtml(exception.message.orEmpty().ifBlank { FALLBACK_LINK_MESSAGE }),
        )
    }

    private suspend fun ApplicationCall.respondNoStore() {
        response.headers.append(HttpHeaders.CacheControl, "no-store")
        response.headers.append(HttpHeaders.Pragma, "no-cache")
    }

    private suspend fun ApplicationCall.respondPage(
        status: HttpStatusCode,
        title: String,
        body: String,
    ) {
        respondText(
            text = renderHtmlPage(title, body),
            contentType = ContentType.Text.Html,
            status = status,
        )
    }

    private fun describeGoogleError(googleError: String): String =
        when (googleError) {
            "access_denied" -> {
                "You cancelled the authorization, so no Gmail mailbox was connected."
            }

            "invalid_request" -> {
                "Google rejected the authorization request. Ask the assistant for a new link."
            }

            "server_error" -> {
                "Google reported a temporary failure. Try the link again shortly."
            }

            "temporarily_unavailable" -> {
                "Google is temporarily unavailable. Try the link again shortly."
            }

            else -> {
                "Google returned '$googleError', so the mailbox was not connected. " +
                    "Ask the assistant for a new link."
            }
        }

    companion object {
        const val START_PATH = "/gmail/oauth/start"
        const val CALLBACK_PATH = "/gmail/oauth/callback"
        const val START_TOKEN_PARAM = "token"
        const val STATE_PARAM = "state"
        const val CODE_PARAM = "code"
        const val ERROR_PARAM = "error"
    }
}

private fun escapeHtml(value: String): String =
    value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#x27;")

private fun renderHtmlPage(
    title: String,
    body: String,
): String =
    """
    <!DOCTYPE html>
    <html lang="en">
    <head>
      <meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <meta name="robots" content="noindex, nofollow">
      <title>${escapeHtml(title)}</title>
      <style>
        :root { color-scheme: light dark; }
        body { margin: 0; min-height: 100vh; display: grid; place-items: center;
               font-family: system-ui, -apple-system, "Segoe UI", sans-serif; }
        main { max-width: 34rem; margin: 2rem; padding: 2rem; border-radius: 12px;
               border: 1px solid rgba(128, 128, 128, 0.35); line-height: 1.6; }
        h1 { margin: 0 0 0.75rem; font-size: 1.35rem; }
        p { margin: 0; }
      </style>
    </head>
    <body>
      <main>
        <h1>${escapeHtml(title)}</h1>
        <p>$body</p>
      </main>
    </body>
    </html>
    """.trimIndent()
