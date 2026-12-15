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
        assertEquals("", config.publicBaseUrl)
        assertEquals(validMasterKey, config.masterKey)
        assertEquals("line-secret", config.lineChannelSecret)
        assertEquals("line-token", config.lineChannelAccessToken)
        assertEquals("gemini-key", config.geminiApiKey)
        assertEquals("gemini-3.5-flash-lite", config.geminiModel)
        assertEquals("gemini-embedding-001", config.embeddingModel)
        assertEquals(24_000, config.contextTokenBudget)
        assertTrue(config.trustedMcpHosts.isEmpty(), "Expected trustedMcpHosts to default to empty list")
        assertEquals(5, config.maxMcpBindings)
        assertEquals(6, config.maxToolSteps)
        assertEquals(ZoneId.of("Asia/Taipei"), config.timezone)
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
    fun `fromEnv trims trailing slash from public base url and validates scheme`() {
        val config = AssistantConfig.fromEnv(baseEnv("ASSISTANT_PUBLIC_BASE_URL" to "https://assistant.example.com///"))
        assertEquals("https://assistant.example.com", config.publicBaseUrl)

        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_PUBLIC_BASE_URL" to "ftp://assistant.example.com"))
        }
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_PUBLIC_BASE_URL" to "not-a-url"))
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
        assertThrows<ConfigValidationException> {
            AssistantConfig.fromEnv(baseEnv("ASSISTANT_MAX_TOOL_STEPS" to "16"))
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
}
