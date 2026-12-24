package luna.assistant.config

import luna.config.ConfigValidationException
import luna.config.EnvReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.ZoneId
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AssistantConfigTest {
    private val validMasterKey = "0123456789abcdef0123456789abcdef"

    private fun baseEnv(vararg overrides: Pair<String, String>): EnvReader {
        val map =
            mutableMapOf(
                "ASSISTANT_MASTER_KEY" to validMasterKey,
                "LINE_CHANNEL_SECRET" to "line-secret",
                "LINE_CHANNEL_ACCESS_TOKEN" to "line-token",
                "ASSISTANT_GEMINI_API_KEY" to "gemini-key",
            )
        for ((k, v) in overrides) {
            if (v.isEmpty()) {
                map.remove(k)
            } else {
                map[k] = v
            }
        }
        return EnvReader.of(map)
    }

    @Test
    fun `fromEnv loads defaults when required secrets are present`() {
        val config = AssistantConfig.fromEnv(baseEnv())

        assertEquals(8082, config.port)
        assertEquals(".data/assistant.db", config.dbPath)
        assertEquals(listOf("ledger_", "gmail_"), config.builtinMcpAllowedToolPrefixes)
        assertEquals(validMasterKey, config.masterKey)
        assertEquals("line-secret", config.lineChannelSecret)
        assertEquals("line-token", config.lineChannelAccessToken)
        assertEquals("gemini-key", config.geminiApiKey)
        assertEquals("gemini-3.5-flash-lite", config.geminiModel)
        assertEquals("gemini-embedding-001", config.embeddingModel)
        assertEquals("gemini-decision-2", config.decisionModel)
        assertEquals(24_000, config.contextTokenBudget)
        assertTrue(config.trustedMcpHosts.isEmpty(), "Expected trustedMcpHosts to default to empty list")
        assertEquals(5, config.maxMcpBindings)
        assertEquals(15, config.maxToolSteps)
        assertEquals(10, config.maxScheduledPrompts)
        assertEquals(30, config.schedulerPollIntervalSeconds)
        assertEquals(ZoneId.of("Asia/Taipei"), config.timezone)
    }

    @Test
    fun `fromEnv allows overriding ASSISTANT_DECISION_MODEL`() {
        val config = AssistantConfig.fromEnv(baseEnv("ASSISTANT_DECISION_MODEL" to "gemini-decision-custom"))
        assertEquals("gemini-decision-custom", config.decisionModel)
    }

    @Test
    fun `fromEnv falls back to GEMINI_API_KEY when ASSISTANT_GEMINI_API_KEY is unset`() {
        val env =
            baseEnv(
                "ASSISTANT_GEMINI_API_KEY" to "",
                "GEMINI_API_KEY" to "shared-gemini-key",
            )
        val config = AssistantConfig.fromEnv(env)
        assertEquals("shared-gemini-key", config.geminiApiKey)
    }

    @Test
    fun `fromEnv accepts base64 encoded 32-byte master key`() {
        val base64Key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val config = AssistantConfig.fromEnv(baseEnv("ASSISTANT_MASTER_KEY" to base64Key))
        assertEquals(base64Key, config.masterKey)
    }

    @Test
    fun `fromEnv rejects blank or too-short master key`() {
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MASTER_KEY" to ""))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MASTER_KEY" to "too-short-key"))
        }
    }

    @Test
    fun `fromEnv parses builtin MCP allowed tool prefixes from csv and defaults to ledger_ and gmail_`() {
        val defaultConfig = AssistantConfig.fromEnv(baseEnv())
        assertEquals(listOf("ledger_", "gmail_"), defaultConfig.builtinMcpAllowedToolPrefixes)

        val blankConfig = AssistantConfig.fromEnv(baseEnv("ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES" to " , , "))
        assertEquals(listOf("ledger_", "gmail_"), blankConfig.builtinMcpAllowedToolPrefixes)

        val customConfig =
            AssistantConfig.fromEnv(
                baseEnv("ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES" to " ledger_ , portfolio_ "),
            )
        assertEquals(listOf("ledger_", "portfolio_"), customConfig.builtinMcpAllowedToolPrefixes)
    }

    @Test
    fun `fromEnv rejects invalid builtin MCP tool prefixes`() {
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES" to "ledger_,bad prefix!"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES" to "ledger_*"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES" to "ledger_:"))
        }
    }

    @Test
    fun `fromEnv rejects missing required channel and gemini keys`() {
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("LINE_CHANNEL_SECRET" to ""))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("LINE_CHANNEL_ACCESS_TOKEN" to ""))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_GEMINI_API_KEY" to ""))
        }
    }

    @Test
    fun `fromEnv validates numeric ranges and timezone`() {
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_PORT" to "0"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_PORT" to "65536"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_CONTEXT_TOKEN_BUDGET" to "1999"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_MCP_BINDINGS" to "0"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_MCP_BINDINGS" to "21"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_TOOL_STEPS" to "0"))
        }
        assertEquals(30, AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_TOOL_STEPS" to "30")).maxToolSteps)
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_TOOL_STEPS" to "31"))
        }
        assertEquals(1, AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_SCHEDULED_PROMPTS" to "1")).maxScheduledPrompts)
        assertEquals(50, AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_SCHEDULED_PROMPTS" to "50")).maxScheduledPrompts)
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_SCHEDULED_PROMPTS" to "0"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_SCHEDULED_PROMPTS" to "51"))
        }
        assertEquals(
            5,
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_SCHEDULER_POLL_SECONDS" to "5")).schedulerPollIntervalSeconds,
        )
        assertEquals(
            300,
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_SCHEDULER_POLL_SECONDS" to "300")).schedulerPollIntervalSeconds,
        )
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_SCHEDULER_POLL_SECONDS" to "4"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_SCHEDULER_POLL_SECONDS" to "301"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_TIMEZONE" to "Invalid/Zone"))
        }
    }

    @Test
    fun `fromEnv parses trusted mcp hosts csv`() {
        val config =
            AssistantConfig.fromEnv(
                baseEnv("ASSISTANT_TRUSTED_MCP_HOSTS" to " mcp-server , localhost , 127.0.0.1 "),
            )
        assertEquals(listOf("mcp-server", "localhost", "127.0.0.1"), config.trustedMcpHosts)
    }

    @Test
    fun `fromEnv configures built-in MCP auto-provisioning when internal secret is set and validates boundaries`() {
        val disabled = AssistantConfig.fromEnv(baseEnv())
        assertEquals("", disabled.builtinMcpUrl)
        assertEquals("luna", disabled.builtinMcpAlias)
        assertEquals("", disabled.builtinMcpProvisionSecret)
        assertEquals(false, disabled.isBuiltinMcpEnabled)

        val secret = "0123456789abcdef0123456789abcdef"
        val defaultUrlEnabled = AssistantConfig.fromEnv(baseEnv("MCP_INTERNAL_PROVISION_SECRET" to secret))
        assertTrue(defaultUrlEnabled.isBuiltinMcpEnabled, "Built-in MCP must enable when internal secret is set")
        assertEquals("http://mcp-server:8081/mcp", defaultUrlEnabled.builtinMcpUrl)
        assertEquals("luna", defaultUrlEnabled.builtinMcpAlias)
        assertTrue(
            "mcp-server" in defaultUrlEnabled.effectiveTrustedMcpHosts(),
            "Built-in MCP host must be auto-added to effectiveTrustedMcpHosts()",
        )

        val custom =
            AssistantConfig.fromEnv(
                baseEnv(
                    "MCP_INTERNAL_PROVISION_SECRET" to secret,
                    "ASSISTANT_BUILTIN_MCP_URL" to "http://internal-mcp.local:9000/mcp",
                    "ASSISTANT_BUILTIN_MCP_ALIAS" to "ledger_builtin",
                ),
            )
        assertEquals("http://internal-mcp.local:9000/mcp", custom.builtinMcpUrl)
        assertEquals("ledger_builtin", custom.builtinMcpAlias)
        assertTrue(
            "internal-mcp.local" in custom.effectiveTrustedMcpHosts(),
            "Custom built-in MCP host must be added to effectiveTrustedMcpHosts()",
        )

        val ipv6 =
            AssistantConfig.fromEnv(
                baseEnv(
                    "MCP_INTERNAL_PROVISION_SECRET" to secret,
                    "ASSISTANT_BUILTIN_MCP_URL" to "http://[::1]:8081/mcp",
                ),
            )
        assertTrue(
            "::1" in ipv6.effectiveTrustedMcpHosts(),
            "IPv6 literal host must have brackets stripped to match McpUrlValidator",
        )

        // Short secret rejected
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("MCP_INTERNAL_PROVISION_SECRET" to "short-secret"))
        }
        // Explicit URL without secret rejected
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_BUILTIN_MCP_URL" to "http://mcp-server:8081/mcp"))
        }
        // Invalid alias rejected
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(
                baseEnv(
                    "MCP_INTERNAL_PROVISION_SECRET" to secret,
                    "ASSISTANT_BUILTIN_MCP_ALIAS" to "BAD ALIAS!",
                ),
            )
        }
        // Embedded credentials in built-in URL rejected
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(
                baseEnv(
                    "MCP_INTERNAL_PROVISION_SECRET" to secret,
                    "ASSISTANT_BUILTIN_MCP_URL" to "http://user:pass@mcp-server:8081/mcp",
                ),
            )
        }
    }
}
