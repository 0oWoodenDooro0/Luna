package luna.assistant.mcp

import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class McpUrlValidatorTest {
    private fun validatorWithDns(
        trustedHosts: List<String> = emptyList(),
        records: Map<String, List<String>> = emptyMap(),
    ): McpUrlValidator =
        McpUrlValidator(
            trustedHosts = trustedHosts,
            dnsResolver = { host ->
                val ips = records[host.lowercase()] ?: throw UnknownHostException(host)
                ips.map { InetAddress.getByName(it) }
            },
        )

    @Test
    fun `accepts valid public https and http urls`() {
        val validator =
            validatorWithDns(
                records = mapOf("mcp.example.com" to listOf("93.184.216.34")),
            )

        val result = validator.validate("https://mcp.example.com/mcp")
        assertIs<McpUrlValidationResult.Valid>(result)
        assertTrue(
            result.normalizedUrl == "https://mcp.example.com/mcp",
            "Expected normalized URL to match input, got ${result.normalizedUrl}",
        )
    }

    @Test
    fun `rejects non-http schemes, embedded userinfo, and empty hosts`() {
        val validator =
            validatorWithDns(
                records = mapOf("mcp.example.com" to listOf("93.184.216.34")),
            )

        assertIs<McpUrlValidationResult.Invalid>(validator.validate(""))
        assertIs<McpUrlValidationResult.Invalid>(validator.validate("ftp://mcp.example.com/mcp"))
        assertIs<McpUrlValidationResult.Invalid>(validator.validate("file:///etc/passwd"))
        assertIs<McpUrlValidationResult.Invalid>(validator.validate("https://user:pass@mcp.example.com/mcp"))
        assertIs<McpUrlValidationResult.Invalid>(validator.validate("https:///mcp"))
    }

    @Test
    fun `rejects loopback, private, link-local, metadata, multicast, and ipv6 ula addresses`() {
        val blockedIps =
            mapOf(
                "loopback-v4.test" to listOf("127.0.0.1"),
                "loopback-v6.test" to listOf("::1"),
                "rfc1918-10.test" to listOf("10.0.0.5"),
                "rfc1918-172.test" to listOf("172.16.4.2"),
                "rfc1918-192.test" to listOf("192.168.1.10"),
                "linklocal-meta.test" to listOf("169.254.169.254"),
                "linklocal-v6.test" to listOf("fe80::1"),
                "ula-v6.test" to listOf("fd12:3456:789a::1"),
                "unspecified.test" to listOf("0.0.0.0"),
                "multicast.test" to listOf("224.0.0.1"),
                "cgnat.test" to listOf("100.64.0.1"),
                "mixed.test" to listOf("93.184.216.34", "10.0.0.1"),
            )
        val validator = validatorWithDns(records = blockedIps)

        for (host in blockedIps.keys) {
            val result = validator.validate("https://$host/mcp")
            assertFalse(
                result is McpUrlValidationResult.Valid,
                "Expected SSRF-protected host '$host' to be rejected, but got $result",
            )
        }
    }

    @Test
    fun `allows trustedHosts case-insensitively even when resolving to private addresses`() {
        val validator =
            validatorWithDns(
                trustedHosts = listOf("MCP-SERVER", "internal.mcp.local"),
                records =
                    mapOf(
                        "mcp-server" to listOf("172.18.0.5"),
                        "other-internal" to listOf("172.18.0.6"),
                    ),
            )

        val trustedResult = validator.validate("http://mcp-server:8081/mcp")
        assertIs<McpUrlValidationResult.Valid>(trustedResult)

        val untrustedResult = validator.validate("http://other-internal:8081/mcp")
        assertIs<McpUrlValidationResult.Invalid>(untrustedResult)
    }

    @Test
    fun `rejects unresolvable host when not in trustedHosts`() {
        val validator = validatorWithDns(records = emptyMap())
        val result = validator.validate("https://nonexistent.invalid/mcp")
        assertIs<McpUrlValidationResult.Invalid>(result)
    }
}
