package luna.gmail

/** Invalid input supplied to a Gmail operation (blank IDs, malformed tokens, bad config). */
class GmailValidationException(
    message: String,
) : IllegalArgumentException(message)

/**
 * Terminal authentication state requiring the owner to reconnect: no binding exists,
 * the stored credentials can no longer be decrypted, or Google rejected the refresh
 * token with `invalid_grant`.
 */
class GmailAuthRequiredException(
    message: String,
) : RuntimeException(message)

/** Failure of the OAuth authorization flow itself (unknown/replayed state, code exchange or email resolution failure). */
class GmailOAuthException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Transient upstream failure (HTTP 429, 5xx, network or timeout errors) that must never be
 * persisted as a terminal state so the next retry can succeed.
 */
class GmailTransientException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * The presented Gmail access token was rejected with HTTP 401. Callers may force-refresh the
 * owner's token once and retry transparently; repeated 401s surface to the caller unchanged.
 */
class GmailUnauthorizedException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** The requested Gmail resource (message, thread, attachment, or label) does not exist (HTTP 404). */
class GmailNotFoundException(
    message: String,
) : RuntimeException(message)

/** Gmail rejected the request itself (HTTP 400/403 or an unparseable success response). */
class GmailApiException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * An attachment exceeds the 5 MB extraction cap. Raised from message metadata before any
 * download or decode so oversized binaries never enter memory.
 */
class GmailAttachmentTooLargeException(
    message: String,
) : RuntimeException(message)

/**
 * Persisted per-owner link between an MCP owner identity and a single authorized personal
 * Gmail mailbox. Tokens are stored only as AES-256-GCM ciphertext produced by [GmailTokenCipher].
 */
data class GmailAccountBinding(
    val ownerId: String,
    val email: String,
    val encryptedRefreshToken: String,
    val encryptedAccessToken: String? = null,
    val accessTokenExpiresAtMs: Long? = null,
    val scope: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/** Short-lived single-use OAuth state record backing one [GmailAuthorizationLink]. */
data class GmailOAuthStateRecord(
    val startTokenHash: String,
    val oauthState: String,
    val ownerId: String,
    val codeVerifier: String,
    val expiresAtMs: Long,
    val consumedAtMs: Long? = null,
    val createdAtMs: Long,
)

/** Single-use, short-lived OAuth start URL bound to one owner identity. */
data class GmailAuthorizationLink(
    val url: String,
    val expiresAtMs: Long,
)

/** Owner-facing view of the binding state for `gmail_account_status`. */
data class GmailAccountStatus(
    val ownerId: String,
    val bound: Boolean,
    val email: String? = null,
    val scope: String? = null,
    val accessTokenExpiresAtMs: Long? = null,
    val boundAtMs: Long? = null,
)

/**
 * OAuth 2.0 credentials and public base URL required by [GmailOAuthService].
 * Bundled as a data class to keep constructor and function parameter counts within limits.
 */
data class GmailOAuthConfig(
    val clientId: String,
    val clientSecret: String,
    val tokenEncryptionKey: String,
    val publicBaseUrl: String,
) {
    init {
        if (clientId.isBlank()) throw GmailValidationException("clientId must not be blank")
        if (clientSecret.isBlank()) throw GmailValidationException("clientSecret must not be blank")
        if (tokenEncryptionKey.isBlank()) throw GmailValidationException("tokenEncryptionKey must not be blank")
        if (publicBaseUrl.isBlank()) throw GmailValidationException("publicBaseUrl must not be blank")
    }

    val normalizedBaseUrl: String
        get() = publicBaseUrl.trimEnd('/')

    val redirectUri: String
        get() = "$normalizedBaseUrl/gmail/oauth/callback"
}
