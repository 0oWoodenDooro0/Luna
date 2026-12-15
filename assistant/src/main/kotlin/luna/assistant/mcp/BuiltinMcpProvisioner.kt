package luna.assistant.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import luna.assistant.db.AssistantJson
import luna.assistant.domain.AssistantPrincipal
import luna.assistant.domain.PrincipalRepository
import org.slf4j.LoggerFactory
import java.net.URI

/**
 * Automatically provisions an isolated per-user OAuth 2.1 [McpBindingRecord] against the co-deployed
 * Luna `Decoupled MCP Server` (`POST /internal/clients/provision`) on a principal's first turn.
 *
 * Runs fail-open: transient network/server failures log `WARN status=DEGRADED` and leave
 * `builtinMcpProvisioned = false` so the next turn retries cleanly, while once provisioned (or if the
 * user already owns a binding under [alias]), `builtinMcpProvisioned` is marked `true` so the
 * auto-provisioning step never repeats and any existing binding state under [alias] is respected.
 */
class BuiltinMcpProvisioner(
    private val endpointUrl: String,
    private val alias: String,
    private val provisionSecret: String,
    private val httpClient: HttpClient,
    private val urlValidator: McpUrlValidator,
    private val principalRepository: PrincipalRepository,
    private val mcpBindingRepository: McpBindingRepository,
    private val httpMcpClient: HttpMcpClient,
) {
    /**
     * Ensures [principal] has been provisioned once for the built-in Luna MCP server.
     * Returns `true` if a new encrypted binding was created and persisted during this call.
     */
    suspend fun ensureProvisioned(
        principal: AssistantPrincipal,
        channel: String,
        externalUserId: String,
    ): Boolean {
        val latestPrincipal = principalRepository.findPrincipal(principal.id) ?: principal
        if (latestPrincipal.builtinMcpProvisioned) return false
        if (endpointUrl.isBlank() || provisionSecret.isBlank()) return false

        val normalizedEndpoint =
            runCatching { urlValidator.requireValid(endpointUrl) }.getOrElse { err ->
                logger.warn(
                    "status=DEGRADED built-in MCP endpoint failed validation for principal={}: {}",
                    principal.id,
                    err.message,
                )
                return false
            }

        if (mcpBindingRepository.getBinding(principal.id, alias) != null) {
            principalRepository.markBuiltinMcpProvisioned(principal.id)
            return false
        }

        val provisionUrl =
            runCatching { urlValidator.requireValid(deriveProvisionUrl(normalizedEndpoint)) }.getOrElse { err ->
                logger.warn(
                    "status=DEGRADED built-in MCP provision URL failed validation for principal={}: {}",
                    principal.id,
                    err.message,
                )
                return false
            }

        val mcpOwnerId = "${channel.trim()}:${externalUserId.trim()}"
        val payload = buildJsonObject { put("userId", mcpOwnerId) }.toString()

        val response =
            try {
                httpClient.post(provisionUrl) {
                    header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    contentType(ContentType.Application.Json)
                    setBody(payload)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.warn(
                    "status=DEGRADED built-in MCP auto-provision HTTP request failed for principal={}: {}",
                    principal.id,
                    e.message,
                )
                return false
            }

        if (response.status.value in 300..399) {
            logger.warn(
                "status=DEGRADED built-in MCP auto-provision rejected unexpected redirect HTTP {} for principal={}",
                response.status.value,
                principal.id,
            )
            return false
        }

        if (response.status == HttpStatusCode.Conflict) {
            logger.warn(
                "status=DEGRADED built-in MCP auto-provision skipped for principal={} (HTTP 409: manual client exists for '{}')",
                principal.id,
                mcpOwnerId,
            )
            principalRepository.markBuiltinMcpProvisioned(principal.id)
            return false
        }

        if (response.status.value !in 200..299) {
            logger.warn(
                "status=DEGRADED built-in MCP auto-provision failed with HTTP {} for principal={}",
                response.status.value,
                principal.id,
            )
            return false
        }

        val parsed =
            runCatching { AssistantJson.codec.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrElse { err ->
                logger.warn(
                    "status=DEGRADED built-in MCP auto-provision returned invalid JSON for principal={}: {}",
                    principal.id,
                    err.message,
                )
                return false
            }

        val clientId = parsed.nonBlankString("client_id")
        val clientSecret = parsed.nonBlankString("client_secret")
        if (clientId == null || clientSecret == null) {
            logger.warn(
                "status=DEGRADED built-in MCP auto-provision response missing client credentials for principal={}",
                principal.id,
            )
            return false
        }

        return try {
            val saved =
                mcpBindingRepository.saveBinding(
                    assistantUserId = principal.id,
                    alias = alias,
                    endpointUrl = normalizedEndpoint,
                    credentials =
                        McpCredentials(
                            authType = McpAuthType.OAUTH_CLIENT_CREDENTIALS,
                            clientId = clientId,
                            clientSecret = clientSecret,
                        ),
                    enabled = true,
                )
            httpMcpClient.evictToken(saved.id)
            principalRepository.markBuiltinMcpProvisioned(principal.id)
            logger.info(
                "Auto-provisioned built-in MCP binding alias='{}' for principal={} owner='{}'",
                alias,
                principal.id,
                mcpOwnerId,
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: MaxMcpBindingsExceededException) {
            logger.warn(
                "status=DEGRADED built-in MCP auto-provision skipped for principal={}: {}",
                principal.id,
                e.message,
            )
            false
        } catch (e: Throwable) {
            logger.warn(
                "status=DEGRADED failed to persist auto-provisioned built-in MCP binding for principal={}: {}",
                principal.id,
                e.message,
            )
            false
        }
    }

    private fun JsonObject.nonBlankString(key: String): String? = (this[key] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val PROVISION_PATH = "/internal/clients/provision"
        private val logger = LoggerFactory.getLogger(BuiltinMcpProvisioner::class.java)

        /** Derives the sibling `/internal/clients/provision` URL from an MCP [endpointUrl] origin. */
        fun deriveProvisionUrl(endpointUrl: String): String {
            val uri = URI(endpointUrl.trim())
            val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("Missing URL scheme")
            val authority =
                uri.rawAuthority?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Missing URL authority")
            return "$scheme://$authority$PROVISION_PATH"
        }
    }
}
