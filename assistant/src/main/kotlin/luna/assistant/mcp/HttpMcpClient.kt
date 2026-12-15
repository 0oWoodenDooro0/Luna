package luna.assistant.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.db.AssistantJson
import org.slf4j.LoggerFactory
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/** Exception raised when an HTTP MCP JSON-RPC or OAuth token request fails. */
class McpClientException(
    val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Stateless HTTP JSON-RPC 2.0 MCP client supporting static Bearer tokens and OAuth 2.0
 * `client_credentials` + `refresh_token` rotation with bounded in-memory token caching.
 */
class HttpMcpClient(
    private val httpClient: HttpClient,
    private val urlValidator: McpUrlValidator,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(HttpMcpClient::class.java)
    private val requestIds = AtomicLong(1L)
    private val cacheMutex = Mutex()
    private val tokenCache =
        object : LinkedHashMap<TokenCacheKey, CachedOAuthToken>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TokenCacheKey, CachedOAuthToken>?): Boolean = size > MAX_CACHED_TOKENS
        }

    /** Discovers available tools on the MCP server configured by [binding] via `tools/list`. */
    suspend fun listTools(binding: McpBindingRecord): List<McpDiscoveredTool> {
        val resultObj = executeJsonRpc(binding, method = "tools/list", params = buildJsonObject {})
        val toolsArray = resultObj["tools"] as? JsonArray ?: return emptyList()
        return toolsArray.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val name =
                obj["name"]
                    ?.jsonPrimitive
                    ?.content
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val description = obj["description"]?.jsonPrimitive?.content?.trim() ?: ""
            val inputSchema = obj["inputSchema"] as? JsonObject ?: buildJsonObject { put("type", "object") }
            McpDiscoveredTool(name = name, description = description, inputSchema = inputSchema)
        }
    }

    /** Invokes [toolName] with [arguments] on the MCP server configured by [binding] via `tools/call`. */
    suspend fun callTool(
        binding: McpBindingRecord,
        toolName: String,
        arguments: JsonObject,
    ): McpToolCallResult {
        val params =
            buildJsonObject {
                put("name", toolName)
                put("arguments", arguments)
            }
        val resultObj = executeJsonRpc(binding, method = "tools/call", params = params)
        val isError = (resultObj["isError"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        val text = extractToolResultText(resultObj)
        return McpToolCallResult(text = text, isError = isError)
    }

    private suspend fun executeJsonRpc(
        binding: McpBindingRecord,
        method: String,
        params: JsonObject,
    ): JsonObject {
        val endpointUrl = urlValidator.requireValid(binding.endpointUrl)
        val payload =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", requestIds.getAndIncrement())
                put("method", method)
                put("params", params)
            }.toString()

        var token = resolveAccessToken(binding)
        var response = postJsonRpc(endpointUrl, token, payload)

        if (response.status == HttpStatusCode.Unauthorized && binding.authType == McpAuthType.OAUTH_CLIENT_CREDENTIALS) {
            logger.info("MCP server returned 401 for alias='{}'; evicting cached OAuth token and retrying once", binding.alias)
            evictToken(binding.id)
            token = resolveAccessToken(binding)
            response = postJsonRpc(endpointUrl, token, payload)
        }

        if (response.status.value !in 200..299) {
            throw McpClientException(
                statusCode = response.status.value,
                message = "MCP $method failed with HTTP ${response.status.value} for alias '${binding.alias}'",
            )
        }

        val responseText = response.bodyAsText()
        val responseJson =
            runCatching { AssistantJson.codec.parseToJsonElement(responseText).jsonObject }.getOrElse { e ->
                throw McpClientException(
                    statusCode = response.status.value,
                    message = "Invalid JSON-RPC response from MCP server '${binding.alias}'",
                    cause = e,
                )
            }

        val rpcError = responseJson["error"] as? JsonObject
        if (rpcError != null) {
            val errMsg = rpcError["message"]?.jsonPrimitive?.content ?: "Unknown JSON-RPC error"
            throw McpClientException(
                statusCode = response.status.value,
                message = "MCP $method error for '${binding.alias}': $errMsg",
            )
        }

        return responseJson["result"] as? JsonObject
            ?: throw McpClientException(
                statusCode = response.status.value,
                message = "Missing JSON-RPC result object from MCP server '${binding.alias}'",
            )
    }

    private suspend fun postJsonRpc(
        endpointUrl: String,
        accessToken: String,
        payload: String,
    ): HttpResponse =
        executeMcpHttp("MCP JSON-RPC") {
            httpClient.post(endpointUrl) {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
        }

    private suspend fun resolveAccessToken(binding: McpBindingRecord): String =
        when (binding.authType) {
            McpAuthType.BEARER -> {
                binding.credentials.bearerToken?.takeIf { it.isNotBlank() }
                    ?: throw McpClientException(null, "Missing bearer token for binding '${binding.alias}'")
            }

            McpAuthType.OAUTH_CLIENT_CREDENTIALS -> {
                getOrFetchOAuthToken(binding)
            }
        }

    private suspend fun getOrFetchOAuthToken(binding: McpBindingRecord): String {
        val now = clockMs()
        val cacheKey = tokenCacheKey(binding)
        val cached = cacheMutex.withLock { tokenCache[cacheKey] }
        if (cached != null && now + REFRESH_SKEW_MS < cached.expiresAtMs) {
            return cached.accessToken
        }

        val tokenUrl =
            urlValidator.requireValid(
                binding.credentials.tokenUrl?.takeIf { it.isNotBlank() }
                    ?: deriveOAuthTokenUrl(binding.endpointUrl),
            )
        val clientId =
            binding.credentials.clientId?.takeIf { it.isNotBlank() }
                ?: throw McpClientException(null, "Missing OAuth client_id for binding '${binding.alias}'")
        val clientSecret =
            binding.credentials.clientSecret?.takeIf { it.isNotBlank() }
                ?: throw McpClientException(null, "Missing OAuth client_secret for binding '${binding.alias}'")

        val refreshed =
            cached?.refreshToken?.let { refreshTok ->
                tryRefreshToken(tokenUrl, clientId, clientSecret, refreshTok, binding.alias)
            }

        val acquired = refreshed ?: fetchClientCredentialsToken(tokenUrl, clientId, clientSecret, binding.alias)
        val entry =
            CachedOAuthToken(
                accessToken = acquired.accessToken,
                refreshToken = acquired.refreshToken ?: cached?.refreshToken,
                expiresAtMs = clockMs() + (acquired.expiresIn ?: DEFAULT_EXPIRES_IN_SECONDS) * 1000L,
            )
        cacheMutex.withLock {
            tokenCache[cacheKey] = entry
        }
        return entry.accessToken
    }

    /**
     * Builds the OAuth token cache key for [binding]. Keys are scoped by binding id, endpoint URL,
     * and a credential fingerprint so a reused or shared id can never surface tokens fetched for a
     * different endpoint or credential set (e.g. concurrent Magic Link probes).
     */
    private fun tokenCacheKey(binding: McpBindingRecord): TokenCacheKey =
        TokenCacheKey(
            bindingId = binding.id,
            endpointUrl = binding.endpointUrl.trim(),
            credentialFingerprint = credentialFingerprint(binding.credentials),
        )

    private fun credentialFingerprint(credentials: McpCredentials): String {
        val raw = "${credentials.clientId}|${credentials.clientSecret}|${credentials.tokenUrl}"
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private suspend fun tryRefreshToken(
        tokenUrl: String,
        clientId: String,
        clientSecret: String,
        refreshToken: String,
        alias: String,
    ): OAuthTokenResponse? {
        val response =
            postTokenForm(
                tokenUrl,
                Parameters.build {
                    append("grant_type", "refresh_token")
                    append("refresh_token", refreshToken)
                    append("client_id", clientId)
                    append("client_secret", clientSecret)
                },
            )
        if (response.status.value in 200..299) {
            return parseTokenResponse(response.bodyAsText(), alias)
        }
        if (response.status == HttpStatusCode.BadRequest || response.status == HttpStatusCode.Unauthorized) {
            logger.info("OAuth refresh_token rejected ({}) for alias='{}'; falling back to client_credentials", response.status.value, alias)
            return null
        }
        throw McpClientException(
            statusCode = response.status.value,
            message = "OAuth refresh_token failed with HTTP ${response.status.value} for alias '$alias'",
        )
    }

    private suspend fun fetchClientCredentialsToken(
        tokenUrl: String,
        clientId: String,
        clientSecret: String,
        alias: String,
    ): OAuthTokenResponse {
        val response =
            postTokenForm(
                tokenUrl,
                Parameters.build {
                    append("grant_type", "client_credentials")
                    append("client_id", clientId)
                    append("client_secret", clientSecret)
                },
            )
        if (response.status.value !in 200..299) {
            throw McpClientException(
                statusCode = response.status.value,
                message = "OAuth client_credentials failed with HTTP ${response.status.value} for alias '$alias'",
            )
        }
        return parseTokenResponse(response.bodyAsText(), alias)
    }

    private suspend fun postTokenForm(
        tokenUrl: String,
        formParameters: Parameters,
    ): HttpResponse =
        executeMcpHttp("OAuth token endpoint") {
            httpClient.submitForm(url = tokenUrl, formParameters = formParameters)
        }

    /**
     * Runs a single outbound MCP HTTP request (JSON-RPC or OAuth token form).
     *
     * - Rethrows [CancellationException] untouched so structured concurrency keeps working.
     * - Rejects HTTP 3xx responses with [McpClientException] instead of following them: a validated
     *   endpoint must not be able to redirect the client to an unvalidated target (SSRF guard).
     */
    private suspend fun executeMcpHttp(
        label: String,
        send: suspend () -> HttpResponse,
    ): HttpResponse {
        val response =
            try {
                send()
            } catch (e: CancellationException) {
                throw e
            } catch (e: McpClientException) {
                throw e
            } catch (e: Throwable) {
                throw McpClientException(statusCode = null, message = "$label HTTP request failed: ${e.message}", cause = e)
            }
        if (response.status.value in 300..399) {
            throw McpClientException(
                statusCode = response.status.value,
                message = "HTTP redirects are not allowed for MCP endpoints ($label received HTTP ${response.status.value})",
            )
        }
        return response
    }

    private fun parseTokenResponse(
        body: String,
        alias: String,
    ): OAuthTokenResponse =
        runCatching { AssistantJson.codec.decodeFromString<OAuthTokenResponse>(body) }.getOrElse { e ->
            throw McpClientException(
                statusCode = null,
                message = "Invalid OAuth token JSON response for alias '$alias'",
                cause = e,
            )
        }

    /** Evicts every cached OAuth token for [bindingId] (e.g. after binding removal, rebind, or 401). */
    suspend fun evictToken(bindingId: String) {
        cacheMutex.withLock {
            tokenCache.keys.removeAll { it.bindingId == bindingId }
        }
    }

    private fun extractToolResultText(resultObj: JsonObject): String {
        val content = resultObj["content"] as? JsonArray
        if (content != null) {
            val parts =
                content.mapNotNull { item ->
                    val obj = item as? JsonObject ?: return@mapNotNull null
                    obj["text"]?.jsonPrimitive?.content ?: obj.toString()
                }
            if (parts.isNotEmpty()) {
                return parts.joinToString("\n")
            }
        }
        return resultObj.toString()
    }

    companion object {
        private const val MAX_CACHED_TOKENS = 256
        private const val REFRESH_SKEW_MS = 30_000L
        private const val DEFAULT_EXPIRES_IN_SECONDS = 3600L

        /** Derives the default sibling `/oauth/token` URL from an MCP [endpointUrl] origin. */
        fun deriveOAuthTokenUrl(endpointUrl: String): String {
            val uri = URI(endpointUrl.trim())
            val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("Missing URL scheme")
            val authority =
                uri.rawAuthority?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Missing URL authority")
            return "$scheme://$authority/oauth/token"
        }
    }
}

private data class TokenCacheKey(
    val bindingId: String,
    val endpointUrl: String,
    val credentialFingerprint: String,
)

private data class CachedOAuthToken(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAtMs: Long,
)

@Serializable
private data class OAuthTokenResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String? = null,
    @SerialName("expires_in")
    val expiresIn: Long? = null,
)
