package luna.mcp.server

import luna.mcp.data.McpClientRecord
import luna.mcp.data.McpClientRepository
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class AuthorizationCode(
    val code: String,
    val clientId: String,
    val redirectUri: String,
    val codeChallenge: String?,
    val codeChallengeMethod: String?,
    val expiresAt: Long,
)

data class AccessToken(
    val token: String,
    val refreshToken: String,
    val clientId: String,
    val expiresAt: Long,
    val issuedAt: Long = System.currentTimeMillis(),
)

class McpOAuthProvider internal constructor(
    val config: McpOAuthConfig,
    clientRepository: McpClientRepository?,
    private val maxCodes: Int,
    private val maxTokens: Int,
    private val nowMillis: () -> Long,
    private val tokenStoreFactory: (McpClientRepository) -> McpOAuthTokenStore,
) {
    constructor(
        config: McpOAuthConfig = McpOAuthConfig(),
        clientRepository: McpClientRepository? = null,
        maxCodes: Int = MAX_AUTH_CODES,
        maxTokens: Int = MAX_ACCESS_TOKENS,
    ) : this(
        config = config,
        clientRepository = clientRepository,
        maxCodes = maxCodes,
        maxTokens = maxTokens,
        nowMillis = System::currentTimeMillis,
        tokenStoreFactory = { repo -> SqliteMcpOAuthTokenStore(repo.sqlite) },
    )

    private data class PersistenceBinding(
        val repository: McpClientRepository,
        val tokenStore: McpOAuthTokenStore,
    )

    private data class CachedRefreshEntry(
        val token: String,
        val writeSequence: Long,
    )

    private data class CacheLookupSnapshot(
        val revocationVersion: Long,
        val invalidationVersion: Long,
        val token: String?,
        val accessToken: AccessToken?,
    )

    private val lock = Any()
    private val secureRandom = SecureRandom()
    private var revocationVersion: Long = 0L
    private var invalidationVersion: Long = 0L

    @Volatile
    private var persistence: PersistenceBinding? = null

    var clientRepository: McpClientRepository?
        get() = persistence?.repository
        set(value) {
            persistence = value?.let { PersistenceBinding(it, tokenStoreFactory(it)) }
        }

    init {
        this.clientRepository = clientRepository
    }

    private val authCodes: MutableMap<String, AuthorizationCode> =
        object : LinkedHashMap<String, AuthorizationCode>(maxCodes, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AuthorizationCode>?): Boolean = size > maxCodes
        }

    private val accessTokens: MutableMap<String, AccessToken> =
        object : LinkedHashMap<String, AccessToken>(maxTokens, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AccessToken>?): Boolean = size > maxTokens
        }

    private val refreshTokens: MutableMap<String, CachedRefreshEntry> =
        object : LinkedHashMap<String, CachedRefreshEntry>(maxTokens, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRefreshEntry>?): Boolean = size > maxTokens
        }

    fun isValidRedirectUri(redirectUri: String?): Boolean {
        if (redirectUri.isNullOrBlank()) return false
        if (config.allowedRedirectUris.contains(redirectUri)) return true

        // Google official redirect URI patterns
        if (GOOGLE_REDIRECT_URI_REGEX.matches(redirectUri)) {
            return true
        }

        // Localhost / Loopback patterns
        if (LOCALHOST_REDIRECT_URI_REGEX.matches(redirectUri)) {
            return true
        }

        return false
    }

    fun issueAuthorizationCode(
        clientId: String,
        redirectUri: String,
        codeChallenge: String?,
        codeChallengeMethod: String?,
    ): String {
        val randomBytes = ByteArray(24)
        secureRandom.nextBytes(randomBytes)
        val code = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
        val expiresAt = nowMillis() + AUTH_CODE_LIFETIME_MS

        val authCode =
            AuthorizationCode(
                code = code,
                clientId = clientId,
                redirectUri = redirectUri,
                codeChallenge = codeChallenge,
                codeChallengeMethod = codeChallengeMethod ?: "plain",
                expiresAt = expiresAt,
            )

        synchronized(lock) {
            authCodes[code] = authCode
        }
        return code
    }

    fun consumeAuthorizationCode(code: String): AuthorizationCode? {
        val authCode =
            synchronized(lock) {
                authCodes.remove(code)
            } ?: return null

        if (nowMillis() > authCode.expiresAt) {
            return null
        }
        return authCode
    }

    fun verifyPkce(
        challenge: String,
        verifier: String,
        method: String?,
    ): Boolean =
        when (method) {
            "S256" -> {
                val digest = MessageDigest.getInstance("SHA-256")
                val hash = digest.digest(verifier.toByteArray(StandardCharsets.US_ASCII))
                val computed = Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
                computed == challenge
            }

            "plain", null -> {
                verifier == challenge
            }

            else -> {
                false
            }
        }

    suspend fun issueAccessToken(clientId: String): AccessToken {
        val accessToken = generateNewTokenPair(clientId)
        val binding = persistence
        if (binding == null) {
            synchronized(lock) {
                cacheTokenLocked(accessToken, writeSequence = 0L)
            }
            return accessToken
        }

        val revocationBefore = synchronized(lock) { revocationVersion }
        val writeSequence = binding.tokenStore.insert(accessToken)
        synchronized(lock) {
            if (revocationVersion == revocationBefore) {
                cacheTokenLocked(accessToken, writeSequence)
            }
        }

        return accessToken
    }

    suspend fun refreshAccessToken(
        refreshToken: String,
        clientId: String?,
    ): AccessToken? {
        val binding = persistence ?: return refreshInMemoryOnly(refreshToken, clientId)

        val snapshot =
            synchronized(lock) {
                val cachedRefresh = refreshTokens[refreshToken]
                CacheLookupSnapshot(
                    revocationVersion = revocationVersion,
                    invalidationVersion = invalidationVersion,
                    token = cachedRefresh?.token,
                    accessToken = cachedRefresh?.token?.let { accessTokens[it] },
                )
            }

        val currentOldToken =
            snapshot.accessToken ?: binding.tokenStore.findByRefreshToken(refreshToken)
                ?: return null
        val oldToken = snapshot.token ?: currentOldToken.token

        if (clientId != null && clientId != currentOldToken.clientId) {
            return null
        }

        val effectiveClientId = currentOldToken.clientId
        val clientRecord = binding.repository.findByClientId(effectiveClientId)
        if (clientRecord == null || currentOldToken.issuedAt < clientRecord.updatedAt) {
            synchronized(lock) {
                invalidationVersion++
                evictTokenLocked(oldToken, refreshToken)
            }
            binding.tokenStore.deleteByRefreshToken(refreshToken)
            return null
        }

        val newAccessToken = generateRefreshedToken(refreshToken, effectiveClientId)
        val rotation = binding.tokenStore.rotateAccessToken(refreshToken, newAccessToken)
        if (rotation == null) {
            synchronized(lock) {
                invalidationVersion++
                evictTokenLocked(oldToken, refreshToken)
            }
            return null
        }

        synchronized(lock) {
            val existingRefresh = refreshTokens[refreshToken]
            val canCache =
                revocationVersion == snapshot.revocationVersion &&
                    if (existingRefresh != null) {
                        rotation.writeSequence > existingRefresh.writeSequence
                    } else {
                        invalidationVersion == snapshot.invalidationVersion
                    }
            invalidationVersion++
            accessTokens.remove(oldToken)
            accessTokens.remove(rotation.replacedToken)
            if (canCache) {
                cacheTokenLocked(newAccessToken, rotation.writeSequence)
            } else if (
                existingRefresh != null &&
                (existingRefresh.token == oldToken || existingRefresh.token == rotation.replacedToken)
            ) {
                refreshTokens.remove(refreshToken)
            }
        }

        return newAccessToken
    }

    suspend fun findClient(clientId: String?): McpClientRecord? = if (clientId.isNullOrBlank()) null else clientRepository?.findByClientId(clientId)

    suspend fun isValidClientId(clientId: String?): Boolean {
        if (clientId.isNullOrBlank()) return false
        return clientRepository?.findByClientId(clientId) != null
    }

    suspend fun verifyClientSecret(
        clientId: String,
        clientSecret: String?,
    ): Boolean {
        if (clientSecret.isNullOrBlank()) return false
        val dynamicClient = findClient(clientId) ?: return false
        return McpOAuthSecurity.verifySecret(clientSecret, dynamicClient.secretSalt, dynamicClient.secretHash)
    }

    suspend fun getClientIdFromToken(token: String?): String? {
        if (token.isNullOrBlank()) return null

        val binding = persistence
        val snapshot =
            synchronized(lock) {
                CacheLookupSnapshot(
                    revocationVersion = revocationVersion,
                    invalidationVersion = invalidationVersion,
                    token = token,
                    accessToken = accessTokens[token],
                )
            }

        val currentToken =
            snapshot.accessToken ?: binding?.tokenStore?.findByToken(token)
                ?: return null

        if (nowMillis() > currentToken.expiresAt) {
            synchronized(lock) {
                invalidationVersion++
                evictTokenLocked(token, currentToken.refreshToken)
            }
            binding?.tokenStore?.deleteByToken(token)
            return null
        }

        if (binding != null) {
            val clientRecord = binding.repository.findByClientId(currentToken.clientId)
            if (clientRecord == null || currentToken.issuedAt < clientRecord.updatedAt) {
                synchronized(lock) {
                    invalidationVersion++
                    evictTokenLocked(token, currentToken.refreshToken)
                }
                binding.tokenStore.deleteByToken(token)
                return null
            }

            val invalidatedConcurrently =
                synchronized(lock) {
                    if (invalidationVersion != snapshot.invalidationVersion) {
                        true
                    } else {
                        if (snapshot.accessToken == null) {
                            val existingRefresh = refreshTokens[currentToken.refreshToken]
                            if (existingRefresh == null || existingRefresh.token == token) {
                                cacheTokenLocked(currentToken, writeSequence = existingRefresh?.writeSequence ?: 0L)
                            }
                        }
                        false
                    }
                }
            if (invalidatedConcurrently) {
                if (binding.tokenStore.findByToken(token) == null) {
                    return null
                }
            }
        }

        return currentToken.clientId
    }

    suspend fun isValidAccessToken(token: String?): Boolean = getClientIdFromToken(token) != null

    suspend fun revokeClientTokens(clientId: String) {
        synchronized(lock) {
            revocationVersion++
            invalidationVersion++
            evictClientLocked(clientId)
        }
        persistence?.tokenStore?.deleteByClientId(clientId)
        synchronized(lock) {
            revocationVersion++
            invalidationVersion++
            evictClientLocked(clientId)
        }
    }

    private fun refreshInMemoryOnly(
        refreshToken: String,
        clientId: String?,
    ): AccessToken? {
        val existing =
            synchronized(lock) {
                refreshTokens[refreshToken]?.token?.let { accessTokens[it] }
            } ?: return null
        if (clientId != null && clientId != existing.clientId) {
            return null
        }
        val newAccessToken = generateRefreshedToken(refreshToken, existing.clientId)
        return synchronized(lock) {
            val currentTok = refreshTokens[refreshToken]?.token ?: return@synchronized null
            val currentEntry = accessTokens[currentTok] ?: return@synchronized null
            if (clientId != null && clientId != currentEntry.clientId) {
                return@synchronized null
            }
            invalidationVersion++
            accessTokens.remove(currentTok)
            cacheTokenLocked(newAccessToken, writeSequence = 0L)
            newAccessToken
        }
    }

    private fun generateNewTokenPair(clientId: String): AccessToken {
        val randomBytes = ByteArray(32)
        secureRandom.nextBytes(randomBytes)
        val token = "luna_at_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
        val refreshBytes = ByteArray(32)
        secureRandom.nextBytes(refreshBytes)
        val refreshToken = "luna_rt_" + Base64.getUrlEncoder().withoutPadding().encodeToString(refreshBytes)
        val issuedAt = nowMillis()
        val expiresAt = issuedAt + (config.tokenExpirationSeconds * 1000L)
        return AccessToken(
            token = token,
            refreshToken = refreshToken,
            clientId = clientId,
            expiresAt = expiresAt,
            issuedAt = issuedAt,
        )
    }

    private fun generateRefreshedToken(
        refreshToken: String,
        clientId: String,
    ): AccessToken {
        val randomBytes = ByteArray(32)
        secureRandom.nextBytes(randomBytes)
        val newToken = "luna_at_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
        val issuedAt = nowMillis()
        val expiresAt = issuedAt + (config.tokenExpirationSeconds * 1000L)
        return AccessToken(
            token = newToken,
            refreshToken = refreshToken,
            clientId = clientId,
            expiresAt = expiresAt,
            issuedAt = issuedAt,
        )
    }

    private fun cacheTokenLocked(
        accessToken: AccessToken,
        writeSequence: Long,
    ) {
        accessTokens[accessToken.token] = accessToken
        refreshTokens[accessToken.refreshToken] = CachedRefreshEntry(accessToken.token, writeSequence)
    }

    private fun evictTokenLocked(
        token: String,
        refreshToken: String,
    ) {
        accessTokens.remove(token)
        if (refreshTokens[refreshToken]?.token == token) {
            refreshTokens.remove(refreshToken)
        }
    }

    private fun evictClientLocked(clientId: String) {
        val tokensToRemove = accessTokens.values.filter { it.clientId == clientId }
        for (at in tokensToRemove) {
            accessTokens.remove(at.token)
            if (refreshTokens[at.refreshToken]?.token == at.token) {
                refreshTokens.remove(at.refreshToken)
            }
        }
        authCodes.entries.removeIf { it.value.clientId == clientId }
    }

    companion object {
        const val MAX_AUTH_CODES = 1000
        const val MAX_ACCESS_TOKENS = 1000
        const val AUTH_CODE_LIFETIME_MS = 600_000L // 10 minutes

        private val GOOGLE_REDIRECT_URI_REGEX =
            Regex("""^https://(?:oauth-redirect(?:-sandbox)?\.googleusercontent\.com/(?:r|a)/.*|vertexaisearch\.cloud\.google\.com/oauth-redirect.*)$""")
        private val LOCALHOST_REDIRECT_URI_REGEX =
            Regex("""^https?://(?:localhost|127\.0\.0\.1)(?::\d+)?(?:/.*)?$""")
    }
}
