package luna.mcp.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.mcp.data.McpClientRecord
import luna.mcp.data.McpClientRepository
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private val internalProvisionLogger = LoggerFactory.getLogger("luna.mcp.server.InternalClientProvisionRoute")

internal object InternalClientProvisionDefaults {
    const val ROUTE_PATH = "/internal/clients/provision"
    const val AUTO_CLIENT_NAME = "assistant-auto"
    const val CLIENT_ID_PREFIX = "luna_ast_"
    private const val CLIENT_ID_RANDOM_BYTES = 24
    private const val SECRET_RANDOM_BYTES = 32
    private const val SALT_RANDOM_BYTES = 16

    private val secureRandom = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    fun generateClientId(): String {
        val bytes = ByteArray(CLIENT_ID_RANDOM_BYTES)
        secureRandom.nextBytes(bytes)
        return CLIENT_ID_PREFIX + urlEncoder.encodeToString(bytes)
    }

    fun generateSecret(): String {
        val bytes = ByteArray(SECRET_RANDOM_BYTES)
        secureRandom.nextBytes(bytes)
        return urlEncoder.encodeToString(bytes)
    }

    fun generateSalt(): String {
        val bytes = ByteArray(SALT_RANDOM_BYTES)
        secureRandom.nextBytes(bytes)
        return urlEncoder.encodeToString(bytes)
    }

    fun matchesSecret(
        providedHeader: String?,
        expectedSecret: String,
    ): Boolean {
        if (providedHeader == null || !providedHeader.startsWith("Bearer ", ignoreCase = true)) {
            return false
        }
        val token = providedHeader.substring(7).trim()
        if (token.isEmpty()) return false
        return MessageDigest.isEqual(
            token.toByteArray(StandardCharsets.UTF_8),
            expectedSecret.toByteArray(StandardCharsets.UTF_8),
        )
    }
}

/**
 * Registers the internal service-to-service endpoint `POST /internal/clients/provision` used by
 * `Personal Assistant` to auto-provision isolated per-user OAuth 2.1 `client_credentials`.
 *
 * Disabled completely (returns 404) whenever [internalProvisionSecret] is blank.
 */
fun Route.registerInternalClientProvisionRoute(
    internalProvisionSecret: String,
    clientRepository: McpClientRepository?,
    oAuthProvider: McpOAuthProvider,
) {
    val normalizedSecret = internalProvisionSecret.trim()
    if (normalizedSecret.isEmpty()) return

    val provisionMutex = Mutex()
    val json = Json { ignoreUnknownKeys = true }

    post(InternalClientProvisionDefaults.ROUTE_PATH) {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.response.headers.append(HttpHeaders.Pragma, "no-cache")

        val authHeader = call.request.headers[HttpHeaders.Authorization]
        if (!InternalClientProvisionDefaults.matchesSecret(authHeader, normalizedSecret)) {
            val errorJson =
                buildJsonObject {
                    put("error", "unauthorized")
                    put("error_description", "Invalid or missing internal provision secret")
                }.toString()
            call.respondText(errorJson, ContentType.Application.Json, HttpStatusCode.Unauthorized)
            return@post
        }

        val repo = clientRepository ?: oAuthProvider.clientRepository
        if (repo == null) {
            val errorJson =
                buildJsonObject {
                    put("error", "service_unavailable")
                    put("error_description", "MCP client repository is not configured")
                }.toString()
            call.respondText(errorJson, ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
            return@post
        }

        val rawBody = runCatching { call.receiveText() }.getOrDefault("")
        val parsedObj =
            runCatching { json.parseToJsonElement(rawBody) as? JsonObject }.getOrNull()
                ?: run {
                    val errorJson =
                        buildJsonObject {
                            put("error", "invalid_request")
                            put("error_description", "Request body must be a JSON object")
                        }.toString()
                    call.respondText(errorJson, ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }

        val userId = (parsedObj["userId"] as? JsonPrimitive)?.content?.trim().orEmpty()
        if (userId.isEmpty() || userId.length > McpClientCli.MAX_USER_ID_LENGTH || userId.any { it.isISOControl() }) {
            val errorJson =
                buildJsonObject {
                    put("error", "invalid_request")
                    put(
                        "error_description",
                        "userId must be 1-${McpClientCli.MAX_USER_ID_LENGTH} printable characters",
                    )
                }.toString()
            call.respondText(errorJson, ContentType.Application.Json, HttpStatusCode.BadRequest)
            return@post
        }

        provisionMutex.withLock {
            val existing = repo.findByUserId(userId)
            val now = System.currentTimeMillis()
            if (existing == null) {
                val clientId = InternalClientProvisionDefaults.generateClientId()
                val secret = InternalClientProvisionDefaults.generateSecret()
                val salt = InternalClientProvisionDefaults.generateSalt()
                repo.createClient(
                    McpClientRecord(
                        clientId = clientId,
                        userId = userId,
                        clientName = InternalClientProvisionDefaults.AUTO_CLIENT_NAME,
                        secretHash = McpOAuthSecurity.hashSecret(secret, salt),
                        secretSalt = salt,
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
                internalProvisionLogger.info("Auto-provisioned MCP OAuth client for userId={} clientId={}", userId, clientId)
                val responseJson =
                    buildJsonObject {
                        put("client_id", clientId)
                        put("client_secret", secret)
                        put("user_id", userId)
                        put("created", true)
                    }.toString()
                call.respondText(responseJson, ContentType.Application.Json, HttpStatusCode.Created)
            } else if (existing.clientName == InternalClientProvisionDefaults.AUTO_CLIENT_NAME) {
                val secret = InternalClientProvisionDefaults.generateSecret()
                val salt = InternalClientProvisionDefaults.generateSalt()
                repo.updateSecret(
                    clientId = existing.clientId,
                    newHash = McpOAuthSecurity.hashSecret(secret, salt),
                    newSalt = salt,
                    updatedAt = now,
                )
                oAuthProvider.revokeClientTokens(existing.clientId)
                internalProvisionLogger.info(
                    "Rotated secret for auto-provisioned MCP OAuth client userId={} clientId={}",
                    userId,
                    existing.clientId,
                )
                val responseJson =
                    buildJsonObject {
                        put("client_id", existing.clientId)
                        put("client_secret", secret)
                        put("user_id", existing.userId)
                        put("created", false)
                    }.toString()
                call.respondText(responseJson, ContentType.Application.Json, HttpStatusCode.OK)
            } else {
                val errorJson =
                    buildJsonObject {
                        put("error", "conflict")
                        put("error_description", "A manually managed MCP client already exists for this user_id")
                    }.toString()
                call.respondText(errorJson, ContentType.Application.Json, HttpStatusCode.Conflict)
            }
        }
    }
}
