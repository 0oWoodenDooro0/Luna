package luna.assistant.mcp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Supported authentication modes for a per-principal [McpBindingRecord]. */
@Serializable
enum class McpAuthType(
    val wireName: String,
) {
    @SerialName("oauth_client_credentials")
    OAUTH_CLIENT_CREDENTIALS("oauth_client_credentials"),

    @SerialName("bearer")
    BEARER("bearer"),
    ;

    companion object {
        fun fromWireName(raw: String): McpAuthType? = entries.firstOrNull { it.wireName.equals(raw.trim(), ignoreCase = true) }
    }
}

/**
 * Decrypted credential payload persisted in `mcp_bindings.encrypted_credentials` via [BindingSecretCipher].
 */
@Serializable
data class McpCredentials(
    val authType: McpAuthType,
    val bearerToken: String? = null,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val tokenUrl: String? = null,
) {
    /** Validates that required credential fields for [authType] are present and non-blank. */
    fun validate() {
        when (authType) {
            McpAuthType.BEARER -> {
                require(!bearerToken.isNullOrBlank()) { "bearerToken must not be blank for bearer auth" }
            }

            McpAuthType.OAUTH_CLIENT_CREDENTIALS -> {
                require(!clientId.isNullOrBlank()) { "clientId must not be blank for oauth_client_credentials auth" }
                require(!clientSecret.isNullOrBlank()) {
                    "clientSecret must not be blank for oauth_client_credentials auth"
                }
            }
        }
    }
}

/** Public, secret-free summary of an MCP server binding owned by an `AssistantPrincipal`. */
data class McpBindingSummary(
    val id: String,
    val assistantUserId: String,
    val alias: String,
    val endpointUrl: String,
    val authType: McpAuthType,
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/** Full MCP server binding including decrypted [credentials] for internal [HttpMcpClient] execution. */
data class McpBindingRecord(
    val summary: McpBindingSummary,
    val credentials: McpCredentials,
) {
    val id: String get() = summary.id
    val assistantUserId: String get() = summary.assistantUserId
    val alias: String get() = summary.alias
    val endpointUrl: String get() = summary.endpointUrl
    val authType: McpAuthType get() = summary.authType
    val enabled: Boolean get() = summary.enabled
}

/** Thrown when a principal attempts to create more than the configured maximum number of MCP bindings. */
class MaxMcpBindingsExceededException(
    message: String,
) : IllegalStateException(message)
