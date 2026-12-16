package luna.assistant.mcp

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/** Outcome of validating a user-supplied MCP endpoint or OAuth token URL. */
sealed interface McpUrlValidationResult {
    data class Valid(
        val normalizedUrl: String,
        val uri: URI,
    ) : McpUrlValidationResult

    data class Invalid(
        val reason: String,
    ) : McpUrlValidationResult
}

/**
 * SSRF guard for user-supplied HTTP(S) MCP endpoint and OAuth token URLs.
 *
 * Rejects non-http/https schemes, embedded credentials, empty hosts, and private/loopback/
 * link-local/metadata/multicast/ULA IP addresses unless the host matches [trustedHosts].
 *
 * Note: pre-flight resolution via `HttpMcpClient` + Ktor `CIO` leaves a residual DNS-rebinding
 * TOCTOU window between validation and socket connect. This is non-exploitable while self-service
 * external MCP bindings remain disabled (only operator-configured built-in endpoints are
 * provisioned); see ADR-0039 before enabling untrusted public multi-tenant MCP endpoints.
 */
class McpUrlValidator(
    trustedHosts: Collection<String> = emptyList(),
    private val dnsResolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
) {
    private val trustedHostSet: Set<String> =
        trustedHosts
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** Validates [rawUrl] and returns either [McpUrlValidationResult.Valid] or [McpUrlValidationResult.Invalid]. */
    fun validate(rawUrl: String): McpUrlValidationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return McpUrlValidationResult.Invalid("Endpoint URL must not be blank")
        }

        val uri =
            runCatching { URI(trimmed) }.getOrElse {
                return McpUrlValidationResult.Invalid("Endpoint URL is malformed")
            }

        val scheme = uri.scheme?.lowercase()
        if (scheme !in ALLOWED_SCHEMES) {
            return McpUrlValidationResult.Invalid("Endpoint URL scheme must be http or https")
        }

        if (uri.userInfo != null || uri.rawUserInfo != null) {
            return McpUrlValidationResult.Invalid("Endpoint URL must not contain embedded credentials")
        }

        val rawHost =
            uri.host?.trim()?.takeIf { it.isNotEmpty() }
                ?: return McpUrlValidationResult.Invalid("Endpoint URL must include a host")
        val normalizedHost = rawHost.removePrefix("[").removeSuffix("]").lowercase()

        if (normalizedHost in trustedHostSet) {
            return McpUrlValidationResult.Valid(normalizedUrl = trimmed, uri = uri)
        }

        val addresses =
            runCatching { dnsResolver(normalizedHost) }.getOrElse {
                return McpUrlValidationResult.Invalid("Could not resolve host '$normalizedHost'")
            }

        if (addresses.isEmpty()) {
            return McpUrlValidationResult.Invalid("Host '$normalizedHost' resolved to no IP addresses")
        }

        for (address in addresses) {
            if (isBlockedAddress(address)) {
                return McpUrlValidationResult.Invalid("Host '$normalizedHost' resolves to a blocked network address")
            }
        }

        return McpUrlValidationResult.Valid(normalizedUrl = trimmed, uri = uri)
    }

    /** Validates [rawUrl] and returns the normalized URL string, throwing [IllegalArgumentException] if invalid. */
    fun requireValid(rawUrl: String): String =
        when (val result = validate(rawUrl)) {
            is McpUrlValidationResult.Valid -> result.normalizedUrl
            is McpUrlValidationResult.Invalid -> throw IllegalArgumentException(result.reason)
        }

    companion object {
        private val ALLOWED_SCHEMES = setOf("http", "https")

        private fun isBlockedAddress(address: InetAddress): Boolean {
            if (
                address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) {
                return true
            }

            return when (address) {
                is Inet4Address -> isBlockedIpv4(address.address)
                is Inet6Address -> isBlockedIpv6(address.address)
                else -> true
            }
        }

        private fun isBlockedIpv4(bytes: ByteArray): Boolean {
            if (bytes.size != 4) return true
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            return when {
                b0 == 0 -> true

                // 0.0.0.0/8 "this network"
                b0 == 127 -> true

                // 127.0.0.0/8 loopback
                b0 == 10 -> true

                // 10.0.0.0/8 RFC1918
                b0 == 172 && b1 in 16..31 -> true

                // 172.16.0.0/12 RFC1918
                b0 == 192 && b1 == 168 -> true

                // 192.168.0.0/16 RFC1918
                b0 == 169 && b1 == 254 -> true

                // 169.254.0.0/16 link-local & cloud metadata
                b0 == 100 && b1 in 64..127 -> true

                // 100.64.0.0/10 CGNAT / Tailscale
                b0 >= 224 -> true

                // multicast / reserved
                else -> false
            }
        }

        private fun isBlockedIpv6(bytes: ByteArray): Boolean {
            if (bytes.size != 16) return true
            val first = bytes[0].toInt() and 0xFF
            // fc00::/7 Unique Local Addresses (ULA)
            if ((first and 0xFE) == 0xFC) return true
            // fe80::/10 Link-local
            val second = bytes[1].toInt() and 0xFF
            if (first == 0xFE && (second and 0xC0) == 0x80) return true
            return false
        }
    }
}
