package luna.assistant.mcp

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.withCharset
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.util.UUID

private val magicLinkLogger = LoggerFactory.getLogger("luna.assistant.mcp.MagicLinkRoutes")

/**
 * Registers the `Magic Link Binding` web endpoints (`GET /bind/{token}`, `POST /bind/{token}`)
 * for collecting per-principal MCP server credentials out-of-band without leaking secrets into chat logs.
 */
fun Route.registerMagicLinkRoutes(
    repository: McpBindingRepository,
    urlValidator: McpUrlValidator,
    mcpClient: HttpMcpClient,
) {
    get("/bind/{token}") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val token = call.parameters["token"]?.trim().orEmpty()
        val principalId = repository.validateActiveToken(token)
        if (principalId == null) {
            call.respondHtml(HttpStatusCode.Gone, renderExpiredHtml())
            return@get
        }
        call.respondHtml(HttpStatusCode.OK, renderBindFormHtml(token = token))
    }

    post("/bind/{token}") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val token = call.parameters["token"]?.trim().orEmpty()
        val principalId = repository.validateActiveToken(token)
        if (principalId == null) {
            call.respondHtml(HttpStatusCode.Gone, renderExpiredHtml())
            return@post
        }

        val form = call.receiveParameters()
        val parsed =
            parseAndValidateSubmission(
                form = form,
                principalId = principalId,
                repository = repository,
                urlValidator = urlValidator,
            )

        if (parsed is SubmissionResult.Invalid) {
            call.respondHtml(
                HttpStatusCode.BadRequest,
                renderBindFormHtml(
                    token = token,
                    alias = parsed.alias,
                    endpointUrl = parsed.endpointUrl,
                    authType = parsed.authType,
                    errorMessage = parsed.reason,
                ),
            )
            return@post
        }

        val valid = parsed as SubmissionResult.Valid
        val probeId = "magic-link-probe-${UUID.randomUUID()}"
        val tempRecord =
            McpBindingRecord(
                summary =
                    McpBindingSummary(
                        id = probeId,
                        assistantUserId = principalId,
                        alias = valid.alias,
                        endpointUrl = valid.endpointUrl,
                        authType = valid.credentials.authType,
                        enabled = true,
                        createdAt = 0L,
                        updatedAt = 0L,
                    ),
                credentials = valid.credentials,
            )

        val discoveredTools =
            try {
                mcpClient.listTools(tempRecord)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                magicLinkLogger.warn(
                    "Magic link live tools/list check failed for alias='{}': {}",
                    valid.alias,
                    e.message,
                )
                call.respondHtml(
                    HttpStatusCode.BadGateway,
                    renderBindFormHtml(
                        token = token,
                        alias = valid.alias,
                        endpointUrl = valid.endpointUrl,
                        authType = valid.credentials.authType.wireName,
                        errorMessage = "Connectivity check (tools/list) failed: ${e.message ?: "unreachable"}",
                    ),
                )
                return@post
            } finally {
                mcpClient.evictToken(probeId)
            }

        val consumedPrincipal = repository.consumeToken(token)
        if (consumedPrincipal == null) {
            call.respondHtml(HttpStatusCode.Gone, renderExpiredHtml())
            return@post
        }

        val saved =
            repository.saveBinding(
                assistantUserId = consumedPrincipal,
                alias = valid.alias,
                endpointUrl = valid.endpointUrl,
                credentials = valid.credentials,
                enabled = true,
            )
        mcpClient.evictToken(saved.id)

        call.respondHtml(
            HttpStatusCode.OK,
            renderSuccessHtml(
                alias = valid.alias,
                endpointUrl = valid.endpointUrl,
                toolCount = discoveredTools.size,
            ),
        )
    }
}

private sealed interface SubmissionResult {
    data class Valid(
        val alias: String,
        val endpointUrl: String,
        val credentials: McpCredentials,
    ) : SubmissionResult

    data class Invalid(
        val reason: String,
        val alias: String,
        val endpointUrl: String,
        val authType: String,
    ) : SubmissionResult
}

private suspend fun parseAndValidateSubmission(
    form: Parameters,
    principalId: String,
    repository: McpBindingRepository,
    urlValidator: McpUrlValidator,
): SubmissionResult {
    val rawAlias = form["alias"]?.trim().orEmpty()
    val rawEndpointUrl = form["endpointUrl"]?.trim().orEmpty()
    val rawAuthType = form["authType"]?.trim().orEmpty()

    fun fail(reason: String): SubmissionResult.Invalid =
        SubmissionResult.Invalid(
            reason = reason,
            alias = rawAlias,
            endpointUrl = rawEndpointUrl,
            authType = rawAuthType.ifBlank { McpAuthType.OAUTH_CLIENT_CREDENTIALS.wireName },
        )

    val alias =
        runCatching { McpBindingRepository.validateAlias(rawAlias) }.getOrElse { e ->
            return fail(e.message ?: "Invalid alias")
        }

    val endpointUrl =
        when (val urlResult = urlValidator.validate(rawEndpointUrl)) {
            is McpUrlValidationResult.Valid -> urlResult.normalizedUrl
            is McpUrlValidationResult.Invalid -> return fail(urlResult.reason)
        }

    val authType =
        McpAuthType.fromWireName(rawAuthType)
            ?: return fail("Unsupported authentication type")

    val tokenUrl =
        form["tokenUrl"]?.trim()?.takeIf { it.isNotEmpty() }?.let { rawTokenUrl ->
            when (val res = urlValidator.validate(rawTokenUrl)) {
                is McpUrlValidationResult.Valid -> res.normalizedUrl
                is McpUrlValidationResult.Invalid -> return fail("Invalid token URL: ${res.reason}")
            }
        }

    val credentials =
        McpCredentials(
            authType = authType,
            bearerToken = form["bearerToken"]?.trim()?.takeIf { it.isNotEmpty() },
            clientId = form["clientId"]?.trim()?.takeIf { it.isNotEmpty() },
            clientSecret = form["clientSecret"]?.trim()?.takeIf { it.isNotEmpty() },
            tokenUrl = tokenUrl,
        )

    runCatching { credentials.validate() }.onFailure { e ->
        return fail(e.message ?: "Missing required credentials")
    }

    val existing = repository.getBinding(principalId, alias)
    if (existing == null && repository.listBindings(principalId).size >= repository.maxBindings) {
        return fail("Maximum of ${repository.maxBindings} MCP server bindings reached")
    }

    return SubmissionResult.Valid(alias = alias, endpointUrl = endpointUrl, credentials = credentials)
}

private suspend fun RoutingCall.respondHtml(
    status: HttpStatusCode,
    html: String,
) {
    respondText(text = html, contentType = ContentType.Text.Html.withCharset(Charsets.UTF_8), status = status)
}

private fun escapeHtml(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

private fun renderExpiredHtml(): String =
    """
    <!DOCTYPE html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Link Expired</title></head>
    <body style="font-family:system-ui,sans-serif;max-width:520px;margin:40px auto;padding:0 16px;">
      <h2>Binding Link Invalid or Expired</h2>
      <p>This magic link has already been used or has expired. Please request a new link with <code>/mcp add</code>.</p>
    </body>
    </html>
    """.trimIndent()

private fun renderSuccessHtml(
    alias: String,
    endpointUrl: String,
    toolCount: Int,
): String =
    """
    <!DOCTYPE html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MCP Server Bound</title></head>
    <body style="font-family:system-ui,sans-serif;max-width:520px;margin:40px auto;padding:0 16px;">
      <h2>MCP Server Connected</h2>
      <p>Successfully verified and bound <strong>${escapeHtml(alias)}</strong> (<code>${escapeHtml(endpointUrl)}</code>).</p>
      <p>Discovered <strong>$toolCount</strong> tool(s). You can close this page and return to chat.</p>
    </body>
    </html>
    """.trimIndent()

private fun renderBindFormHtml(
    token: String,
    alias: String = "",
    endpointUrl: String = "",
    authType: String = McpAuthType.OAUTH_CLIENT_CREDENTIALS.wireName,
    errorMessage: String? = null,
): String {
    val oauthSelected = if (authType == McpAuthType.OAUTH_CLIENT_CREDENTIALS.wireName) "selected" else ""
    val bearerSelected = if (authType == McpAuthType.BEARER.wireName) "selected" else ""
    val errorBlock =
        if (!errorMessage.isNullOrBlank()) {
            """<div style="background:#fee2e2;color:#991b1b;padding:12px;border-radius:6px;margin-bottom:16px;">${escapeHtml(errorMessage)}</div>"""
        } else {
            ""
        }

    val escapedToken = escapeHtml(token)
    val escapedAlias = escapeHtml(alias)
    val escapedEndpoint = escapeHtml(endpointUrl)

    return """
        <!DOCTYPE html>
        <html lang="en">
        <head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Bind MCP Server</title></head>
        <body style="font-family:system-ui,sans-serif;max-width:540px;margin:32px auto;padding:0 16px;">
          <h2>Connect MCP Server</h2>
          $errorBlock
          <form method="post" action="/bind/$escapedToken" style="display:flex;flex-direction:column;gap:12px;">
            <label>Alias (lowercase a-z, 0-9, _, -)<br>
              <input name="alias" required pattern="[a-z0-9][a-z0-9_-]{0,31}" value="$escapedAlias" placeholder="luna" style="width:100%;padding:8px;">
            </label>
            <label>MCP Endpoint URL<br>
              <input name="endpointUrl" type="url" required value="$escapedEndpoint" placeholder="https://example.com/mcp" style="width:100%;padding:8px;">
            </label>
            <label>Authentication Type<br>
              <select name="authType" style="width:100%;padding:8px;">
                <option value="oauth_client_credentials" $oauthSelected>OAuth 2.0 (client_credentials)</option>
                <option value="bearer" $bearerSelected>Static Bearer Token</option>
              </select>
            </label>
            <label>OAuth Client ID (for OAuth)<br>
              <input name="clientId" autocomplete="off" style="width:100%;padding:8px;">
            </label>
            <label>OAuth Client Secret (for OAuth)<br>
              <input name="clientSecret" type="password" autocomplete="off" style="width:100%;padding:8px;">
            </label>
            <label>OAuth Token URL (optional, defaults to /oauth/token)<br>
              <input name="tokenUrl" type="url" autocomplete="off" style="width:100%;padding:8px;">
            </label>
            <label>Bearer Token (for Static Bearer)<br>
              <input name="bearerToken" type="password" autocomplete="off" style="width:100%;padding:8px;">
            </label>
            <button type="submit" style="padding:10px 16px;font-weight:600;cursor:pointer;">Verify &amp; Save Binding</button>
          </form>
        </body>
        </html>
        """.trimIndent()
}
