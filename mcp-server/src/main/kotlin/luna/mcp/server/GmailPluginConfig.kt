package luna.mcp.server

import luna.config.ConfigValidationException
import java.time.DateTimeException
import java.time.ZoneId

const val DEFAULT_GMAIL_ENABLED: Boolean = true
const val DEFAULT_GMAIL_DB_PATH: String = "./.data/gmail.db"
const val DEFAULT_GMAIL_TIMEZONE: String = "Asia/Taipei"

private const val GMAIL_CLIENT_ID_ENV = "MCP_GMAIL_CLIENT_ID"
private const val GMAIL_CLIENT_SECRET_ENV = "MCP_GMAIL_CLIENT_SECRET"
private const val GMAIL_TOKEN_ENCRYPTION_KEY_ENV = "MCP_GMAIL_TOKEN_ENCRYPTION_KEY"

/**
 * Configuration for the GmailPlugin MCP plugin (ADR-0040): per-owner Gmail mailbox access over
 * OAuth2.
 *
 * The three Google credentials and the token encryption key are deliberately **blank by default** so
 * the plugin stays inert until an operator provisions them. [isActive] follows the activation matrix:
 *
 * - `enabled = false` → inactive, regardless of credentials.
 * - `enabled = true` with all three credentials blank → inactive (the caller logs a skip notice).
 * - `enabled = true` with only some credentials set → [ConfigValidationException] naming the missing
 *   env vars, so a half-configured deployment fails fast instead of silently degrading.
 * - all three set → active.
 */
data class GmailPluginConfig(
    val enabled: Boolean = DEFAULT_GMAIL_ENABLED,
    val clientId: String = "",
    val clientSecret: String = "",
    val tokenEncryptionKey: String = "",
    val dbPath: String = DEFAULT_GMAIL_DB_PATH,
    val timezone: String = DEFAULT_GMAIL_TIMEZONE,
) {
    /** True when the plugin has both the feature flag and a complete credential set. */
    val isActive: Boolean
        get() = enabled && clientId.isNotBlank() && clientSecret.isNotBlank() && tokenEncryptionKey.isNotBlank()

    init {
        try {
            ZoneId.of(timezone)
        } catch (e: DateTimeException) {
            throw ConfigValidationException(
                "Invalid configuration for MCP_GMAIL_TIMEZONE: '$timezone' is not a valid IANA time zone",
            )
        }

        if (enabled) {
            val missing = missingCredentials()
            if (missing.isNotEmpty() && missing.size < CREDENTIAL_COUNT) {
                throw ConfigValidationException(
                    "Invalid configuration for GmailPlugin: MCP_GMAIL_ENABLED=true requires all three Google OAuth " +
                        "credentials, but ${missing.joinToString(", ")} ${if (missing.size == 1) "is" else "are"} not set",
                )
            }
        }
    }

    /** Env-var names of the credentials that are blank, in declaration order. */
    private fun missingCredentials(): List<String> =
        buildList {
            if (clientId.isBlank()) add(GMAIL_CLIENT_ID_ENV)
            if (clientSecret.isBlank()) add(GMAIL_CLIENT_SECRET_ENV)
            if (tokenEncryptionKey.isBlank()) add(GMAIL_TOKEN_ENCRYPTION_KEY_ENV)
        }

    companion object {
        const val CREDENTIAL_COUNT: Int = 3
    }
}
