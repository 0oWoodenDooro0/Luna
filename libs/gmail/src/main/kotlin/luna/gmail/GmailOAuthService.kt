package luna.gmail

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

private const val MAX_OWNER_LOCK_CACHES = 1024

/**
 * Owns the Gmail OAuth 2.0 lifecycle for one Luna installation: authorization-link creation with
 * PKCE (S256) and a CSRF state, single-use state consumption on callback, token exchange, encrypted
 * binding persistence, access-token refresh with a per-owner lock, and best-effort disconnect.
 *
 * Security invariants:
 * - The start token handed to Luna's start endpoint is stored only as a SHA-256 hash.
 * - OAuth state is single-use: [GmailRepository.consumeState] atomically claims it before the
 *   authorization code is exchanged, so replays and concurrent callbacks cannot double-spend it.
 * - Tokens are persisted only as AES-256-GCM ciphertext via [GmailTokenCipher].
 * - Transient Google failures (HTTP 429/5xx, network errors) surface as [GmailTransientException]
 *   and never overwrite stored tokens.
 */
class GmailOAuthService(
    private val repository: GmailRepository,
    private val tokenCipher: GmailTokenCipher,
    private val config: GmailOAuthConfig,
    httpClient: HttpClient? = null,
    private val clock: Clock = Clock.systemUTC(),
) : Closeable {
    private val logger = LoggerFactory.getLogger(GmailOAuthService::class.java)

    private val ownsHttpClient: Boolean = httpClient == null
    private val httpClient: HttpClient = httpClient ?: createGmailOAuthHttpClient()
    private val closed = AtomicBoolean(false)

    /** True once the HttpClient this service created has been released. */
    val isClosed: Boolean
        get() = !httpClient.isActive

    /** Releases the owned HttpClient only; an injected client stays the caller's responsibility. */
    override fun close() {
        if (ownsHttpClient && closed.compareAndSet(false, true)) {
            httpClient.close()
        }
    }

    /** Per-owner refresh locks, bounded LRU so idle owners cannot grow the map without limit. */
    private val refreshLocks: MutableMap<String, Mutex> =
        object : LinkedHashMap<String, Mutex>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Mutex>): Boolean = size > MAX_OWNER_LOCK_CACHES
        }

    private fun lockFor(ownerId: String): Mutex =
        synchronized(refreshLocks) {
            refreshLocks.getOrPut(ownerId) { Mutex() }
        }

    /**
     * Creates a single-use Luna start link for [ownerId]. The returned URL is safe to send to the
     * user; the underlying start token is stored hashed and expires after [STATE_TTL_MS].
     */
    suspend fun createAuthorizationLink(ownerId: String): GmailAuthorizationLink {
        val normalizedOwnerId = requireNotBlank(ownerId, "ownerId", "authorization link creation")
        val nowMs = clock.millis()
        repository.deleteExpiredStates(nowMs)

        val startToken = randomToken()
        val state = randomToken()
        val codeVerifier = randomToken()
        repository.insertState(
            GmailOAuthStateRecord(
                startTokenHash = sha256Hex(startToken),
                oauthState = state,
                ownerId = normalizedOwnerId,
                codeVerifier = codeVerifier,
                expiresAtMs = nowMs + STATE_TTL_MS,
                createdAtMs = nowMs,
            ),
        )

        val encodedStartToken = URLEncoder.encode(startToken, "UTF-8")
        return GmailAuthorizationLink(
            url = "${config.normalizedBaseUrl}/gmail/oauth/start?token=$encodedStartToken",
            expiresAtMs = nowMs + STATE_TTL_MS,
        )
    }

    /**
     * Validates an unexpired, unconsumed start token and returns the Google authorize URL the user
     * should be redirected to.
     */
    suspend fun resolveStartRedirect(startToken: String): String {
        val normalizedToken = requireNotBlank(startToken, "startToken", "authorization redirect")
        val record =
            repository.findStateByStartTokenHash(sha256Hex(normalizedToken))
                ?: throw GmailOAuthException("Unknown or already used Gmail authorization link; request a new one")
        if (record.consumedAtMs != null) {
            throw GmailOAuthException("Gmail authorization link was already used; request a new one")
        }
        if (record.expiresAtMs <= clock.millis()) {
            throw GmailOAuthException("Gmail authorization link expired; request a new one")
        }
        return buildAuthorizeUrl(record.oauthState, record.codeVerifier)
    }

    /**
     * Completes the OAuth callback: atomically consumes the state, exchanges the authorization code
     * at Google, resolves the account email, and persists the encrypted binding.
     */
    suspend fun completeCallback(
        oauthState: String,
        authorizationCode: String,
    ): GmailAccountBinding {
        val normalizedState = requireNotBlank(oauthState, "oauthState", "callback")
        val normalizedCode = requireNotBlank(authorizationCode, "authorizationCode", "callback")
        val record =
            repository.consumeState(normalizedState, clock.millis())
                ?: throw GmailOAuthException("Unknown, expired, or already used Gmail OAuth state; restart the flow")

        val tokenResponse =
            requestTokenForm(
                tokenForm(
                    "grant_type" to "authorization_code",
                    "code" to normalizedCode,
                    "client_id" to config.clientId,
                    "client_secret" to config.clientSecret,
                    "redirect_uri" to config.redirectUri,
                    "code_verifier" to record.codeVerifier,
                ),
                TokenFlow.CODE_EXCHANGE,
            )
        val accessToken =
            tokenResponse.accessToken
                ?: throw GmailOAuthException("Google token response did not include an access token")
        val email = resolveAccountEmail(accessToken)

        val nowMs = clock.millis()
        val existing = repository.findBinding(record.ownerId)
        val storedRefreshToken =
            tokenResponse.refreshToken?.let { tokenCipher.encrypt(it) }
                ?: existing?.encryptedRefreshToken
                ?: throw GmailOAuthException(
                    "Google did not issue a refresh token and no existing binding was found; retry the flow",
                )

        val binding =
            GmailAccountBinding(
                ownerId = record.ownerId,
                email = email,
                encryptedAccessToken = tokenCipher.encrypt(accessToken),
                accessTokenExpiresAtMs = expiresAtMs(tokenResponse.expiresIn, nowMs),
                encryptedRefreshToken = storedRefreshToken,
                scope = tokenResponse.scope,
                createdAtMs = existing?.createdAtMs ?: nowMs,
                updatedAtMs = nowMs,
            )
        repository.upsertBinding(binding)
        logger.info("Gmail account bound: ownerId={}", record.ownerId)
        return binding
    }

    /**
     * Returns a valid access token for [ownerId], refreshing through Google when the cached token is
     * missing, expired, expiring within [TOKEN_REFRESH_MARGIN_MS], or [forceRefresh] is set.
     *
     * @throws GmailAuthRequiredException when no binding exists or Google rejects the refresh token.
     * @throws GmailTransientException on transient Google failures; stored tokens are left untouched.
     */
    suspend fun getValidAccessToken(
        ownerId: String,
        forceRefresh: Boolean = false,
    ): String {
        val normalizedOwnerId = requireNotBlank(ownerId, "ownerId", "access token request")
        val mutex = lockFor(normalizedOwnerId)
        return mutex.withLock {
            val binding =
                repository.findBinding(normalizedOwnerId)
                    ?: throw GmailAuthRequiredException(
                        "No Gmail account is bound for this owner; request a Gmail Authorization Link",
                    )
            val nowMs = clock.millis()
            val encryptedAccessToken = binding.encryptedAccessToken
            val accessTokenExpiresAtMs = binding.accessTokenExpiresAtMs
            val cachedValid =
                !forceRefresh &&
                    encryptedAccessToken != null &&
                    accessTokenExpiresAtMs != null &&
                    accessTokenExpiresAtMs - nowMs > TOKEN_REFRESH_MARGIN_MS
            if (cachedValid && encryptedAccessToken != null) {
                decryptAccessToken(encryptedAccessToken)
            } else {
                refreshTokens(normalizedOwnerId, binding, nowMs)
            }
        }
    }

    /** Reports whether a Gmail account is bound for [ownerId] and, when bound, its metadata. */
    suspend fun getAccountStatus(ownerId: String): GmailAccountStatus {
        val binding = repository.findBinding(ownerId)
        return if (binding == null) {
            GmailAccountStatus(ownerId = ownerId, bound = false, email = null, accessTokenExpiresAtMs = null)
        } else {
            GmailAccountStatus(
                ownerId = ownerId,
                bound = true,
                email = binding.email,
                scope = binding.scope,
                accessTokenExpiresAtMs = binding.accessTokenExpiresAtMs,
                boundAtMs = binding.createdAtMs,
            )
        }
    }

    /**
     * Disconnects [ownerId]: best-effort revokes the stored refresh token at Google, then deletes
     * the local binding. Revocation failures degrade the operation but never block local cleanup.
     */
    suspend fun disconnect(ownerId: String) {
        val binding = repository.findBinding(ownerId) ?: return
        val revoked = revokeRefreshTokenSafely(binding.encryptedRefreshToken)
        if (!revoked) {
            logger.warn(
                "Gmail token revocation failed status=DEGRADED ownerId={}; the local binding will still be deleted",
                ownerId,
            )
        }
        repository.deleteBinding(ownerId)
        logger.info("Gmail account disconnected: ownerId={}", ownerId)
    }

    private fun decryptAccessToken(encryptedAccessToken: String): String =
        try {
            tokenCipher.decrypt(encryptedAccessToken)
        } catch (exception: Exception) {
            throw GmailAuthRequiredException(
                "Stored Gmail access token could not be decrypted; reconnect the Gmail account",
            )
        }

    private suspend fun refreshTokens(
        ownerId: String,
        binding: GmailAccountBinding,
        nowMs: Long,
    ): String {
        val refreshToken =
            try {
                tokenCipher.decrypt(binding.encryptedRefreshToken)
            } catch (exception: Exception) {
                throw GmailAuthRequiredException(
                    "Stored Gmail refresh token could not be decrypted; reconnect the Gmail account",
                )
            }

        val tokenResponse =
            requestTokenForm(
                tokenForm(
                    "grant_type" to "refresh_token",
                    "refresh_token" to refreshToken,
                    "client_id" to config.clientId,
                    "client_secret" to config.clientSecret,
                ),
                TokenFlow.REFRESH,
            )
        val accessToken =
            tokenResponse.accessToken
                ?: throw GmailOAuthException("Google token response did not include an access token")

        repository.updateTokens(
            ownerId = ownerId,
            encryptedAccessToken = tokenCipher.encrypt(accessToken),
            accessTokenExpiresAtMs = expiresAtMs(tokenResponse.expiresIn, nowMs),
            encryptedRefreshToken = tokenResponse.refreshToken?.let { tokenCipher.encrypt(it) },
            scope = tokenResponse.scope,
            updatedAtMs = nowMs,
        )
        return accessToken
    }

    private suspend fun requestTokenForm(
        form: Parameters,
        flow: TokenFlow,
    ): GoogleTokenResponse {
        val response =
            try {
                httpClient.submitForm(GOOGLE_TOKEN_ENDPOINT, form)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                throw GmailTransientException(
                    "Google token endpoint was unreachable during ${flow.label}: ${exception.message}",
                    exception,
                )
            }

        val status = response.status
        if (status.value == 429 || status.value >= 500) {
            throw GmailTransientException("Google token endpoint returned transient HTTP $status during ${flow.label}")
        }

        val body =
            try {
                response.bodyAsText()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                throw GmailTransientException(
                    "Failed to read the Google token endpoint response during ${flow.label}: ${exception.message}",
                    exception,
                )
            }

        val parsed =
            try {
                GOOGLE_JSON.decodeFromString<GoogleTokenResponse>(body)
            } catch (exception: Exception) {
                throw GmailOAuthException(
                    "Google token endpoint returned an unparseable response during ${flow.label} (HTTP $status)",
                )
            }

        if (!status.isSuccess()) {
            throw tokenErrorException(flow, status, parsed)
        }
        return parsed
    }

    private fun tokenErrorException(
        flow: TokenFlow,
        status: HttpStatusCode,
        response: GoogleTokenResponse,
    ): RuntimeException {
        val error = response.error ?: "unknown_error"
        val description = response.errorDescription?.let { ": $it" }.orEmpty()
        return if (flow == TokenFlow.REFRESH && error == ERROR_INVALID_GRANT) {
            GmailAuthRequiredException(
                "Gmail authorization is no longer valid (invalid_grant$description); reconnect with a new Gmail Authorization Link",
            )
        } else {
            GmailOAuthException("Google token ${flow.label} failed (HTTP $status, error=$error$description)")
        }
    }

    private suspend fun resolveAccountEmail(accessToken: String): String {
        val userinfoEmail =
            fetchEmail(GOOGLE_USERINFO_ENDPOINT, accessToken) { body ->
                GOOGLE_JSON.decodeFromString<GoogleUserEmailResponse>(body).email
            }
        if (!userinfoEmail.isNullOrBlank()) {
            return userinfoEmail
        }

        val profileEmail =
            fetchEmail(GMAIL_PROFILE_ENDPOINT, accessToken) { body ->
                GOOGLE_JSON.decodeFromString<GmailProfileEmailResponse>(body).emailAddress
            }
        if (!profileEmail.isNullOrBlank()) {
            return profileEmail
        }

        logger.warn(
            "Gmail account email resolution failed status=DEGRADED; both the userinfo and Gmail profile endpoints " +
                "degraded or returned no address (see the preceding endpoint warnings for causes)",
        )
        throw GmailOAuthException(
            "Authorization succeeded but the account email could not be resolved from the userinfo or Gmail profile endpoints",
        )
    }

    private suspend fun fetchEmail(
        endpoint: String,
        accessToken: String,
        extract: (String) -> String?,
    ): String? =
        try {
            val response =
                httpClient.get(endpoint) {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                }
            if (!response.status.isSuccess()) {
                logger.warn(
                    "Gmail email endpoint returned an error status status=DEGRADED endpoint={} httpStatus={}",
                    endpoint,
                    response.status.value,
                )
                return null
            }
            extract(response.bodyAsText())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            logger.warn("Gmail email endpoint call failed status=DEGRADED endpoint={}", endpoint, exception)
            null
        }

    private suspend fun revokeRefreshTokenSafely(encryptedRefreshToken: String): Boolean =
        try {
            val refreshToken = tokenCipher.decrypt(encryptedRefreshToken)
            val response =
                httpClient.submitForm(
                    GOOGLE_REVOKE_ENDPOINT,
                    tokenForm("token" to refreshToken),
                )
            response.status.isSuccess()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            logger.warn("Gmail token revocation call failed status=DEGRADED", exception)
            false
        }

    private fun buildAuthorizeUrl(
        state: String,
        codeVerifier: String,
    ): String {
        val codeChallenge =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(sha256(codeVerifier.toByteArray()))
        return "$GOOGLE_AUTHORIZE_ENDPOINT?" +
            "response_type=code&" +
            "client_id=${URLEncoder.encode(config.clientId, "UTF-8")}&" +
            "redirect_uri=${URLEncoder.encode(config.redirectUri, "UTF-8")}&" +
            "scope=${URLEncoder.encode(SCOPE, "UTF-8")}&" +
            "access_type=offline&" +
            "prompt=consent&" +
            "code_challenge=$codeChallenge&" +
            "code_challenge_method=S256&" +
            "state=${URLEncoder.encode(state, "UTF-8")}"
    }

    private fun tokenForm(vararg fields: Pair<String, String>): Parameters =
        parameters {
            fields.forEach { (key, value) -> append(key, value) }
        }

    private fun expiresAtMs(
        expiresIn: Long?,
        nowMs: Long,
    ): Long = if (expiresIn != null) nowMs + expiresIn * 1000L else 0L

    private fun randomToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SECURE_RANDOM.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun requireNotBlank(
        value: String,
        fieldName: String,
        operation: String,
    ): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            throw GmailValidationException("$operation requires a non-blank $fieldName")
        }
        return trimmed
    }

    private fun sha256Hex(value: String): String = sha256(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)

    private enum class TokenFlow(
        val label: String,
    ) {
        CODE_EXCHANGE("code exchange"),
        REFRESH("token refresh"),
    }
}

private const val GOOGLE_AUTHORIZE_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
private const val GOOGLE_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
private const val GOOGLE_REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke"
private const val GOOGLE_USERINFO_ENDPOINT = "https://www.googleapis.com/oauth2/v2/userinfo"
private const val GMAIL_PROFILE_ENDPOINT = "https://gmail.googleapis.com/gmail/v1/users/me/profile"
private const val ERROR_INVALID_GRANT = "invalid_grant"
private const val SCOPE = "https://www.googleapis.com/auth/gmail.modify https://www.googleapis.com/auth/userinfo.email"
private const val STATE_TTL_MS = 10 * 60 * 1000L
private const val TOKEN_REFRESH_MARGIN_MS = 60 * 1000L
private const val TOKEN_BYTES = 32
private const val REQUEST_TIMEOUT_MS = 30_000L
private const val CONNECT_TIMEOUT_MS = 10_000L

private val GOOGLE_JSON =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

private val SECURE_RANDOM = SecureRandom()

private fun createGmailOAuthHttpClient(): HttpClient =
    HttpClient(CIO) {
        install(ContentNegotiation) {
            json(GOOGLE_JSON)
        }
        install(HttpTimeout) {
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            socketTimeoutMillis = REQUEST_TIMEOUT_MS
        }
    }

@Serializable
private data class GoogleTokenResponse(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    val scope: String? = null,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
)

@Serializable
private data class GoogleUserEmailResponse(
    val email: String? = null,
)

@Serializable
private data class GmailProfileEmailResponse(
    val emailAddress: String? = null,
)
