package luna.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ConfigTest {
    @Test
    fun `DotenvParser parses standard, exported, quoted, and commented variables`() {
        val raw =
            """
            # Database and API keys
            PORT=8080
            export DISCORD_TOKEN="my-secret-token"
            BASE_URL='http://localhost:8080/s/'
            export GEMINI_MODEL=gemini-3.5-flash-lite
            
            # Trailing comment
            UNKNOWN_KEY=hello world
            """.trimIndent()

        val parsed = DotenvParser.parse(raw)
        assertEquals("8080", parsed["PORT"])
        assertEquals("my-secret-token", parsed["DISCORD_TOKEN"])
        assertEquals("http://localhost:8080/s/", parsed["BASE_URL"])
        assertEquals("gemini-3.5-flash-lite", parsed["GEMINI_MODEL"])
        assertEquals("hello world", parsed["UNKNOWN_KEY"])
        assertFalse(parsed.containsKey("# Database and API keys"))
    }

    @Test
    fun `SecretMasker identifies and masks sensitive keys and nested maps`() {
        assertTrue(SecretMasker.isSensitiveKey("DISCORD_TOKEN"))
        assertTrue(SecretMasker.isSensitiveKey("DISCORD_CLIENT_SECRET"))
        assertTrue(SecretMasker.isSensitiveKey("GEMINI_API_KEY"))
        assertTrue(SecretMasker.isSensitiveKey("curtly.clientSecret"))
        assertTrue(SecretMasker.isSensitiveKey("MY_SECRET"))
        assertTrue(SecretMasker.isSensitiveKey("APP_TOKEN"))
        assertTrue(SecretMasker.isSensitiveKey("API_KEY"))
        assertFalse(SecretMasker.isSensitiveKey("PORT"))
        assertFalse(SecretMasker.isSensitiveKey("BASE_URL"))
        assertFalse(SecretMasker.isSensitiveKey("SUMMARY_MAX_HISTORY_MESSAGES"))

        val rawConfig: Map<String, Any?> =
            mapOf(
                "DISCORD_TOKEN" to "super-secret-token",
                "PORT" to 8080,
                "nested" to
                    mapOf(
                        "apiKey" to "gemini-12345",
                        "publicPort" to 9090,
                    ),
            )

        val masked = SecretMasker.maskConfig(rawConfig)
        assertEquals("******", masked["DISCORD_TOKEN"])
        assertEquals(8080, masked["PORT"])

        val nested = masked["nested"] as Map<*, *>
        assertEquals("******", nested["apiKey"])
        assertEquals(9090, nested["publicPort"])
    }

    @Test
    fun `EnvSchemaAuditor parses schema and executes drift audit`() {
        val schemaContent =
            """
            # Section 1: Core
            # [必填] Discord 機器人 Token
            DISCORD_TOKEN=your_token_here
            
            # [選填] 通訊埠
            # 預設值：8080
            PORT=8080
            """.trimIndent()

        val schemas = EnvSchemaAuditor.parseEnvExampleSchema(schemaContent)
        assertEquals(2, schemas.size)
        val tokenSchema = schemas.first { it.name == "DISCORD_TOKEN" }
        assertTrue(tokenSchema.isRequired)
        assertEquals(1, tokenSchema.section)

        val portSchema = schemas.first { it.name == "PORT" }
        assertFalse(portSchema.isRequired)
        assertEquals("8080", portSchema.defaultValue)

        // Test drift audit with missing required key
        val emptyConfig = emptyMap<String, Any?>()
        val drift1 = EnvSchemaAuditor.auditDrift(emptyConfig, schemas)
        assertTrue(drift1.missingRequired.contains("DISCORD_TOKEN"))
        assertEquals("8080", drift1.missingOptional["PORT"])

        // Test drift audit with satisfied config and unknown key
        val satisfiedConfig =
            mapOf(
                "DISCORD_TOKEN" to "token_123",
                "PORT" to "8080",
                "COMPLETELY_RANDOM_KEY" to "value",
            )
        val drift2 = EnvSchemaAuditor.auditDrift(satisfiedConfig, schemas)
        assertTrue(drift2.missingRequired.isEmpty())
        assertTrue(drift2.unknownKeys.contains("COMPLETELY_RANDOM_KEY"))
    }

    @Test
    fun `ConfigFinder discovers direct and parent dotenv files`(
        @TempDir tempDir: File,
    ) {
        val subDir = File(tempDir, "submodule").apply { mkdirs() }
        val envFile = File(tempDir, ".env").apply { writeText("PORT=8080\n") }

        val foundFromSub = ConfigFinder.findDefaultEnvFile(subDir)
        assertNotNull(foundFromSub)
        assertEquals(envFile.canonicalPath, foundFromSub.canonicalPath)

        val foundFromRoot = ConfigFinder.findDefaultEnvFile(tempDir)
        assertNotNull(foundFromRoot)
        assertEquals(envFile.canonicalPath, foundFromRoot.canonicalPath)
    }

    @Test
    fun `EnvSchemaAuditor recognizes canonical schema keys and rejects removed plugin env keys`() {
        val fallbackSchema = EnvSchemaAuditor.defaultFallbackSchema()
        val fallbackKeys = fallbackSchema.map { it.name }.toSet()
        assertTrue(fallbackKeys.contains("LUNA_ADMIN_DISCORD_USER_IDS"), "Fallback schema must include LUNA_ADMIN_DISCORD_USER_IDS")
        assertTrue(fallbackKeys.contains("AI_TRACE_ENABLED"), "Fallback schema must include AI_TRACE_ENABLED")
        assertTrue(fallbackKeys.contains("AI_TRACE_DIR"), "Fallback schema must include AI_TRACE_DIR")
        assertTrue(fallbackKeys.contains("AI_TRACE_MAX_DAYS"), "Fallback schema must include AI_TRACE_MAX_DAYS")
        assertTrue(fallbackKeys.contains("AI_TRACE_MAX_TOTAL_MB"), "Fallback schema must include AI_TRACE_MAX_TOTAL_MB")
        assertTrue(fallbackKeys.contains("CHATTER_DEBOUNCE_SECONDS"), "Fallback schema must include CHATTER_DEBOUNCE_SECONDS")
        assertTrue(fallbackKeys.contains("CHATTER_MENTION_DEBOUNCE_SECONDS"), "Fallback schema must include CHATTER_MENTION_DEBOUNCE_SECONDS")
        assertTrue(fallbackKeys.contains("CHATTER_DEBOUNCE_MAX_SECONDS"), "Fallback schema must include CHATTER_DEBOUNCE_MAX_SECONDS")
        assertTrue(fallbackKeys.contains("CHATTER_MAX_INTERRUPTS"), "Fallback schema must include CHATTER_MAX_INTERRUPTS")
        assertTrue(fallbackKeys.contains("CHATTER_TIMEZONE"), "Fallback schema must include CHATTER_TIMEZONE")
        assertTrue(fallbackKeys.contains("CHATTER_DRIFT_ENABLED"), "Fallback schema must include CHATTER_DRIFT_ENABLED")
        assertTrue(fallbackKeys.contains("CHATTER_REACTION_THRESHOLD"), "Fallback schema must include CHATTER_REACTION_THRESHOLD")

        assertTrue(EnvSchemaAuditor.isRecognizedKey("AI_TRACE_ENABLED", fallbackKeys), "AI_TRACE_ENABLED must be recognized")
        assertTrue(
            EnvSchemaAuditor.isRecognizedKey("LUNA_ADMIN_DISCORD_USER_IDS", fallbackKeys),
            "LUNA_ADMIN_DISCORD_USER_IDS must be recognized",
        )

        // Legacy aliases and removed keys must NOT be recognized
        assertFalse(
            EnvSchemaAuditor.isRecognizedKey("PLUGINS_CHATTER_ENABLED", fallbackKeys),
            "Removed key PLUGINS_CHATTER_ENABLED should not be recognized (ADR-0038)",
        )
        assertFalse(
            EnvSchemaAuditor.isRecognizedKey("PLUGINS_DISABLED", fallbackKeys),
            "Removed key PLUGINS_DISABLED should not be recognized",
        )
        assertFalse(
            EnvSchemaAuditor.isRecognizedKey("ai.trace.enabled", fallbackKeys),
            "Legacy alias ai.trace.enabled should not be recognized",
        )
        assertFalse(
            EnvSchemaAuditor.isRecognizedKey("chatter.debounceSeconds", fallbackKeys),
            "Legacy alias chatter.debounceSeconds should not be recognized",
        )
        assertFalse(
            EnvSchemaAuditor.isRecognizedKey("curtly.baseUrl", fallbackKeys),
            "Legacy alias curtly.baseUrl should not be recognized",
        )
        assertFalse(
            EnvSchemaAuditor.isRecognizedKey("DISCORD_APP_ID", fallbackKeys),
            "Legacy alias DISCORD_APP_ID should not be recognized",
        )
        assertFalse(
            EnvSchemaAuditor.isRecognizedKey("PLUGINS_CURTLY_BASE_URL", fallbackKeys),
            "Legacy alias PLUGINS_CURTLY_BASE_URL should not be recognized",
        )
    }

    @Test
    fun `EnvSchemaAuditor ignores Docker system env keys while flagging removed legacy alias keys as unknown`() {
        val fallbackSchema = EnvSchemaAuditor.defaultFallbackSchema()
        val timeoutSchema = fallbackSchema.firstOrNull { it.name == "CHATTER_DECISION_TIMEOUT_SECONDS" }
        assertNotNull(timeoutSchema)
        assertEquals("15", timeoutSchema.defaultValue)

        val config =
            mapOf(
                "DISCORD_TOKEN" to "tok",
                "JAVA_VERSION" to "jdk-17.0.14+7",
                "JAVA_TOOL_OPTIONS" to "-Xmx384m -XX:+UseSerialGC",
                "LANGUAGE" to "en_US:en",
                "PLUGINS_DISABLED" to "undercover",
                "curtly.baseUrl" to "http://localhost:8080",
                "DISCORD_APP_ID" to "legacy-app-id",
                "PLUGINS_CURTLY_BASE_URL" to "http://localhost:8080",
                "legacy.unknownKey" to "stale",
            )
        val result = EnvSchemaAuditor.auditDrift(config, fallbackSchema)
        assertFalse(
            result.unknownKeys.contains("JAVA_VERSION"),
            "JAVA_VERSION must not be flagged as unknown, got ${result.unknownKeys}",
        )
        assertFalse(
            result.unknownKeys.contains("JAVA_TOOL_OPTIONS"),
            "JAVA_TOOL_OPTIONS must not be flagged as unknown, got ${result.unknownKeys}",
        )
        assertFalse(
            result.unknownKeys.contains("LANGUAGE"),
            "LANGUAGE must not be flagged as unknown, got ${result.unknownKeys}",
        )
        assertEquals(
            listOf("PLUGINS_DISABLED", "curtly.baseUrl", "DISCORD_APP_ID", "PLUGINS_CURTLY_BASE_URL", "legacy.unknownKey"),
            result.unknownKeys,
        )
    }

    @Test
    fun `EnvSchemaAuditor findDuplicateKeys catches duplicate active and commented entries while ignoring unique keys`() {
        val schemaContent =
            """
            ASSISTANT_MAX_TOOL_STEPS=15
            ASSISTANT_MAX_TOOL_STEPS=20
            PORT=8080
            # PORT=9090
            GEMINI_MODEL=gemini-3.5-flash-lite
            """.trimIndent()

        val schemas = EnvSchemaAuditor.parseEnvExampleSchema(schemaContent)
        val duplicates = EnvSchemaAuditor.findDuplicateKeys(schemas)

        assertEquals(
            mapOf("ASSISTANT_MAX_TOOL_STEPS" to 2, "PORT" to 2),
            duplicates,
            "Duplicate active entry ASSISTANT_MAX_TOOL_STEPS and active+commented PORT must both be reported with their counts",
        )
        assertFalse(
            duplicates.containsKey("GEMINI_MODEL"),
            "Unique key GEMINI_MODEL must not be reported as a duplicate",
        )
    }

    @Test
    fun `EnvSchemaAuditor loaded default schema and fallback schema contain no duplicate keys`() {
        val loadedDuplicates = EnvSchemaAuditor.findDuplicateKeys(EnvSchemaAuditor.loadDefaultSchema())
        assertTrue(
            loadedDuplicates.isEmpty(),
            "loadDefaultSchema() must not contain duplicate keys, got $loadedDuplicates",
        )
        val fallbackDuplicates = EnvSchemaAuditor.findDuplicateKeys(EnvSchemaAuditor.defaultFallbackSchema())
        assertTrue(
            fallbackDuplicates.isEmpty(),
            "defaultFallbackSchema() must not contain duplicate keys, got $fallbackDuplicates",
        )
    }

    @Test
    fun `EnvSchemaAuditor defaultFallbackSchema stays in bidirectional parity with bundled env example`() {
        val loadedKeys = EnvSchemaAuditor.loadDefaultSchema().map { it.name }.toSet()
        val fallbackKeys = EnvSchemaAuditor.defaultFallbackSchema().map { it.name }.toSet()
        assertEquals(
            loadedKeys,
            fallbackKeys,
            "EnvSchemaAuditor.defaultFallbackSchema() must declare the exact same keys as .env.example",
        )
    }
}
