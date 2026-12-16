package luna.mcp.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import luna.config.ConfigValidationException
import luna.config.EnvReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpServerConfigTest {
    @Test
    fun `parses custom settings from map accurately`() {
        val map =
            mapOf(
                "MCP_PORT" to "9090",
                "MCP_DB_PATH" to "/tmp/test.db",
                "MCP_PUBLIC_BASE_URL" to "https://api.example.com/",
            )

        val config = McpServerConfig.fromMap(map)

        assertEquals(9090, config.port)
        assertEquals("/tmp/test.db", config.dbPath)
        assertEquals("https://api.example.com/", config.publicBaseUrl)
        assertEquals("https://api.example.com", config.normalizedBaseUrl)
    }

    @Test
    fun `ignores legacy alternative property key names and uses defaults`() {
        val map =
            mapOf(
                "port" to 8085,
                "dbPath" to "./custom/urls.db",
                "publicBaseUrl" to "https://alt.example.com",
            )

        val config = McpServerConfig.fromMap(map)

        assertEquals(McpServerConfig.DEFAULT_PORT, config.port)
        assertEquals(McpServerConfig.DEFAULT_DB_PATH, config.dbPath)
        assertEquals(McpServerConfig.DEFAULT_PUBLIC_BASE_URL, config.publicBaseUrl)
    }

    @Test
    fun `uses default 8081 when only PORT is set and MCP_PORT is unset`() {
        val config = McpServerConfig.from(EnvReader.of("PORT" to "9999"))
        assertEquals(8081, config.port)
    }

    @Test
    fun `validates port boundary lower and upper limits`() {
        assertThrows<ConfigValidationException> {
            McpServerConfig(port = 0)
        }
        assertThrows<ConfigValidationException> {
            McpServerConfig(port = -8081)
        }
        assertThrows<ConfigValidationException> {
            McpServerConfig(port = 70000)
        }
        assertThrows<ConfigValidationException> {
            McpServerConfig.from(EnvReader.of("MCP_PORT" to "70000"))
        }

        val minConfig = McpServerConfig(port = 1)
        val maxConfig = McpServerConfig(port = 65535)
        assertEquals(1, minConfig.port)
        assertEquals(65535, maxConfig.port)
    }

    @Test
    fun `throws when port string cannot be converted to integer`() {
        val ex =
            assertThrows<ConfigValidationException> {
                McpServerConfig.from(EnvReader.of("MCP_PORT" to "not-a-number"))
            }
        assertTrue(ex.message!!.contains("MCP_PORT"), "Exception must name MCP_PORT")
        assertTrue(ex.message!!.contains("integer"), "Exception must mention expected integer type")
    }

    @Test
    fun `empty or blank port in map falls back to default 8081`() {
        val mapEmpty = mapOf("MCP_PORT" to "")
        val mapBlank = mapOf("MCP_PORT" to "   ")
        assertEquals(8081, McpServerConfig.fromMap(mapEmpty).port)
        assertEquals(8081, McpServerConfig.fromMap(mapBlank).port)
    }

    @Test
    fun `precedence order obeys dotenv overridden by system env and custom config`() {
        val dotenv =
            """
            MCP_PORT=8082
            MCP_DB_PATH=./from-dotenv.db
            MCP_PUBLIC_BASE_URL=https://from-dotenv.com
            """.trimIndent()
        val systemEnv =
            mapOf(
                "MCP_PORT" to "8083",
                "MCP_DB_PATH" to "./from-env.db",
            )
        val customConfig = mapOf("MCP_PORT" to 8084)

        val config =
            McpServerConfig.loadFromSources(
                dotenvContent = dotenv,
                systemEnv = systemEnv,
                customConfig = customConfig,
            )

        assertEquals(8084, config.port)
        assertEquals("./from-env.db", config.dbPath)
        assertEquals("https://from-dotenv.com", config.publicBaseUrl)
    }

    @Test
    fun `loads dotenv file from current directory or falls back to parent directory`(
        @TempDir tempDir: File,
    ) {
        val rootEnvFile = File(tempDir, ".env")
        rootEnvFile.writeText("MCP_PORT=9292\nMCP_DB_PATH=./parent/urls.db")

        val subprojectDir = File(tempDir, "mcp-server")
        subprojectDir.mkdirs()

        val parentDetected = McpServerConfig.findDefaultEnvFile(subprojectDir)
        assertNotNull(parentDetected)
        assertEquals(rootEnvFile.canonicalPath, parentDetected.canonicalPath)

        val parentConfig = McpServerConfig.load(envFile = parentDetected, systemEnv = emptyMap())
        assertEquals(9292, parentConfig.port)
        assertEquals("./parent/urls.db", parentConfig.dbPath)

        val localEnvFile = File(subprojectDir, ".env")
        localEnvFile.writeText("MCP_PORT=9191")

        val localDetected = McpServerConfig.findDefaultEnvFile(subprojectDir)
        assertNotNull(localDetected)
        assertEquals(localEnvFile.canonicalPath, localDetected.canonicalPath)

        val localConfig = McpServerConfig.load(envFile = localDetected, systemEnv = emptyMap())
        assertEquals(9191, localConfig.port)
    }

    @Test
    fun `returns null when no dotenv file exists in current or parent`(
        @TempDir tempDir: File,
    ) {
        val subDir = File(tempDir, "child")
        subDir.mkdirs()
        val detected = McpServerConfig.findDefaultEnvFile(subDir)
        assertNull(detected)
    }

    @Test
    fun `toMaskedMap produces active configuration map`() {
        val config =
            McpServerConfig(
                port = 8081,
                dbPath = "./.data/luna.db",
                publicBaseUrl = "https://woodendoor.website",
            )

        val masked = config.toMaskedMap()

        assertEquals(8081, masked["MCP_PORT"])
        assertEquals("./.data/luna.db", masked["MCP_DB_PATH"])
        assertEquals("https://woodendoor.website", masked["MCP_PUBLIC_BASE_URL"])
    }

    @Test
    fun `converts to compatible McpOAuthConfig accurately`() {
        val serverConfig =
            McpServerConfig(
                publicBaseUrl = "https://custom.woodendoor.website/",
            )

        val oauthConfig = serverConfig.toOAuthConfig()

        assertEquals("https://custom.woodendoor.website", oauthConfig.publicBaseUrl)
        assertEquals("https://custom.woodendoor.website", oauthConfig.normalizedBaseUrl)
    }

    @Test
    fun `audit drift throws on missing required variables in custom schema`() {
        val customSchemaWithRequired =
            """
            # Section 5: MCP
            # [必填] 必要的測試金鑰
            MCP_MANDATORY_SECRET=
            """.trimIndent()

        val exSchema =
            assertThrows<ConfigValidationException> {
                McpServerConfig.auditDrift(
                    emptyMap(),
                    envExampleContent = customSchemaWithRequired,
                )
            }
        assertTrue(exSchema.message!!.contains("MCP_MANDATORY_SECRET"), "Exception must detail MCP_MANDATORY_SECRET")
    }

    @Test
    fun `audit drift logs structured info events for missing optional variables with applied defaults`() {
        val mcpLogger = LoggerFactory.getLogger(McpServerConfig::class.java) as Logger
        val listAppender = ListAppender<ILoggingEvent>()
        listAppender.start()
        mcpLogger.addAppender(listAppender)

        try {
            val result = McpServerConfig.auditDrift(emptyMap())

            // Assert applied defaults in missingOptional
            assertTrue(result.missingOptional.containsKey("MCP_PORT"), "MCP_PORT must be in missingOptional")
            assertEquals("8081", result.missingOptional["MCP_PORT"].toString())
            assertTrue(result.missingOptional.containsKey("MCP_DB_PATH"), "MCP_DB_PATH must be in missingOptional")
            assertEquals("./.data/luna.db", result.missingOptional["MCP_DB_PATH"])
            assertTrue(result.missingOptional.containsKey("MCP_PUBLIC_BASE_URL"), "MCP_PUBLIC_BASE_URL must be in missingOptional")
            assertEquals("https://woodendoor.website", result.missingOptional["MCP_PUBLIC_BASE_URL"])

            // Assert structured INFO events emitted
            val infoEvents =
                listAppender.list.filter { event ->
                    event.level == Level.INFO && event.message.contains("Layer:")
                }
            assertTrue(infoEvents.isNotEmpty(), "Audit must emit structured INFO logs for missing optional defaults")
        } finally {
            mcpLogger.detachAppender(listAppender)
        }
    }

    @Test
    fun `audit drift emits structured warn log for deprecated or unrecognized keys without terminating process`() {
        val mcpLogger = LoggerFactory.getLogger(McpServerConfig::class.java) as Logger
        val listAppender = ListAppender<ILoggingEvent>()
        listAppender.start()
        mcpLogger.addAppender(listAppender)

        try {
            val mapWithUnknown =
                mapOf(
                    "MCP_PORT" to 8081,
                    "DEPRECATED_MCP_KEY" to "legacy_val",
                    "UNKNOWN_MCP_OPTION" to "random_foo",
                )

            // Must NOT throw
            val result = McpServerConfig.auditDrift(mapWithUnknown)

            assertTrue(result.unknownKeys.contains("DEPRECATED_MCP_KEY"), "DEPRECATED_MCP_KEY must be in unknownKeys")
            assertTrue(result.unknownKeys.contains("UNKNOWN_MCP_OPTION"), "UNKNOWN_MCP_OPTION must be in unknownKeys")

            val warnEvent =
                listAppender.list.firstOrNull { event ->
                    event.level == Level.WARN && event.formattedMessage.contains("[CONFIG_DRIFT]")
                }
            assertNotNull(warnEvent, "Must emit structured WARN log containing [CONFIG_DRIFT]")
            val formatted = warnEvent.formattedMessage
            assertTrue(formatted.contains("[CONFIG_DRIFT] Unknown or deprecated environment keys:"), "Message must contain standard prefix")
            assertTrue(formatted.contains("DEPRECATED_MCP_KEY"), "Message must detail unrecognized key")
        } finally {
            mcpLogger.detachAppender(listAppender)
        }
    }

    @Test
    fun `audit drift does not emit false drift warnings for recognized alias keys`() {
        val mcpLogger = LoggerFactory.getLogger(McpServerConfig::class.java) as Logger
        val listAppender = ListAppender<ILoggingEvent>()
        listAppender.start()
        mcpLogger.addAppender(listAppender)

        try {
            val canonicalMap =
                mapOf(
                    "MCP_PORT" to 8081,
                    "MCP_DB_PATH" to "./.data/luna.db",
                    "MCP_PUBLIC_BASE_URL" to "https://woodendoor.website",
                    "BASE_URL" to "https://woodendoor.website/s/",
                    "DISCORD_CLIENT_ID" to "cli-123",
                )

            val result = McpServerConfig.auditDrift(canonicalMap)

            assertTrue(
                result.unknownKeys.isEmpty(),
                "Canonical keys must not produce unknown drift keys, but got: ${result.unknownKeys}",
            )

            val warnEvents =
                listAppender.list.filter { event ->
                    event.level == Level.WARN && event.formattedMessage.contains("[CONFIG_DRIFT]")
                }
            assertTrue(warnEvents.isEmpty(), "No [CONFIG_DRIFT] warning should be emitted for canonical keys")

            val legacyAliasResult =
                McpServerConfig.auditDrift(
                    mapOf(
                        "curtly.baseUrl" to "https://woodendoor.website/s/",
                        "DISCORD_APP_ID" to "app-123",
                    ),
                )
            assertEquals(listOf("curtly.baseUrl", "DISCORD_APP_ID"), legacyAliasResult.unknownKeys)
        } finally {
            mcpLogger.detachAppender(listAppender)
        }
    }

    @Test
    fun `audit drift handles empty or corrupt schema safely and masks secrets during audit`() {
        // Corrupt schema fallback
        val corruptSchema = "### Corrupt schema without sections ###"
        val fallbackResult = McpServerConfig.auditDrift(emptyMap(), envExampleContent = corruptSchema)
        assertNotNull(fallbackResult, "Corrupt schema must fall back to default schema gracefully")
        assertTrue(fallbackResult.missingRequired.isEmpty(), "Default fallback schema without auth must not fail")

        // Secret masking verification
        val sensitiveConfig =
            mapOf(
                "MCP_PORT" to 8081,
                "API_KEY" to "super_secret_api_key",
                "MY_SECRET" to "super_secret_token_val",
            )

        val result = McpServerConfig.auditDrift(sensitiveConfig)
        assertEquals("******", result.activeConfig["API_KEY"], "API_KEY must be masked")
        assertEquals("******", result.activeConfig["MY_SECRET"], "MY_SECRET must be masked")
    }

    @Test
    fun `ledger settings default and parse from EnvReader with fail-fast validation`() {
        val defaults = McpServerConfig.from(EnvReader.of())
        assertFalse(defaults.ledgerEnabled, "MCP_LEDGER_ENABLED must default to false")
        assertEquals("./.data/ledger.db", defaults.ledgerDbPath)
        assertEquals("TWD", defaults.ledgerDefaultCurrency)
        assertEquals("Asia/Taipei", defaults.ledgerTimezone)
        assertTrue(defaults.ledgerAllowedUserIds.isEmpty(), "MCP_LEDGER_ALLOWED_USER_IDS must default to empty")

        val custom =
            McpServerConfig.from(
                EnvReader.of(
                    "MCP_LEDGER_ENABLED" to "true",
                    "MCP_LEDGER_DB_PATH" to "/tmp/custom-ledger.db",
                    "MCP_LEDGER_DEFAULT_CURRENCY" to "usd",
                    "MCP_LEDGER_TIMEZONE" to "America/New_York",
                    "MCP_LEDGER_ALLOWED_USER_IDS" to "user-1, user-2 , ,user-3",
                ),
            )
        assertTrue(custom.ledgerEnabled, "MCP_LEDGER_ENABLED should parse true")
        assertEquals("/tmp/custom-ledger.db", custom.ledgerDbPath)
        assertEquals("USD", custom.ledgerDefaultCurrency)
        assertEquals("America/New_York", custom.ledgerTimezone)
        assertEquals(setOf("user-1", "user-2", "user-3"), custom.ledgerAllowedUserIds)

        assertThrows<ConfigValidationException> {
            McpServerConfig.from(EnvReader.of("MCP_LEDGER_ENABLED" to "yes"))
        }
        assertThrows<ConfigValidationException> {
            McpServerConfig.from(EnvReader.of("MCP_LEDGER_DEFAULT_CURRENCY" to "XYZ"))
        }
        assertThrows<ConfigValidationException> {
            McpServerConfig.from(EnvReader.of("MCP_LEDGER_TIMEZONE" to "Invalid/Timezone"))
        }
    }

    @Test
    fun `portfolio settings default and parse from EnvReader with fail-fast validation`() {
        val defaults = McpServerConfig.from(EnvReader.of())
        assertFalse(defaults.portfolioEnabled, "MCP_PORTFOLIO_ENABLED must default to false")
        assertEquals("./.data/portfolio.db", defaults.portfolioDbPath)
        assertEquals("Asia/Taipei", defaults.portfolioTimezone)
        assertTrue(defaults.portfolioAllowedUserIds.isEmpty(), "MCP_PORTFOLIO_ALLOWED_USER_IDS must default to empty")

        val custom =
            McpServerConfig.from(
                EnvReader.of(
                    "MCP_PORTFOLIO_ENABLED" to "true",
                    "MCP_PORTFOLIO_DB_PATH" to "/tmp/custom-portfolio.db",
                    "MCP_PORTFOLIO_TIMEZONE" to "America/New_York",
                    "MCP_PORTFOLIO_ALLOWED_USER_IDS" to "user-a, user-b , ,user-c",
                ),
            )
        assertTrue(custom.portfolioEnabled, "MCP_PORTFOLIO_ENABLED should parse true")
        assertEquals("/tmp/custom-portfolio.db", custom.portfolioDbPath)
        assertEquals("America/New_York", custom.portfolioTimezone)
        assertEquals(setOf("user-a", "user-b", "user-c"), custom.portfolioAllowedUserIds)

        val drift =
            McpServerConfig.auditDrift(
                mapOf(
                    "MCP_PORTFOLIO_ENABLED" to "true",
                    "MCP_PORTFOLIO_DB_PATH" to "./.data/portfolio.db",
                    "MCP_PORTFOLIO_TIMEZONE" to "Asia/Taipei",
                    "MCP_PORTFOLIO_ALLOWED_USER_IDS" to "user-a",
                ),
            )
        assertTrue(
            drift.unknownKeys.isEmpty(),
            "Portfolio keys must be recognized in .env.example schema, got: ${drift.unknownKeys}",
        )

        assertThrows<ConfigValidationException> {
            McpServerConfig.from(EnvReader.of("MCP_PORTFOLIO_ENABLED" to "yes"))
        }
        assertThrows<ConfigValidationException> {
            McpServerConfig.from(EnvReader.of("MCP_PORTFOLIO_TIMEZONE" to "Invalid/Timezone"))
        }
    }

    @Test
    fun `internal provision secret defaults blank validates min length and masks in audit map`() {
        val defaults = McpServerConfig.from(EnvReader.of())
        assertEquals("", defaults.internalProvisionSecret)

        assertThrows<ConfigValidationException> {
            McpServerConfig.from(EnvReader.of("MCP_INTERNAL_PROVISION_SECRET" to "too-short"))
        }

        val validSecret = "0123456789abcdef0123456789abcdef"
        val custom = McpServerConfig.from(EnvReader.of("MCP_INTERNAL_PROVISION_SECRET" to validSecret))
        assertEquals(validSecret, custom.internalProvisionSecret)
        assertEquals(
            "******",
            custom.toMaskedMap()["MCP_INTERNAL_PROVISION_SECRET"],
            "MCP_INTERNAL_PROVISION_SECRET must be masked in toMaskedMap()",
        )

        val drift = McpServerConfig.auditDrift(mapOf("MCP_INTERNAL_PROVISION_SECRET" to validSecret))
        assertTrue(
            drift.unknownKeys.isEmpty(),
            "MCP_INTERNAL_PROVISION_SECRET must be recognized in .env.example schema, got: ${drift.unknownKeys}",
        )
    }

    @Test
    fun `gmail config defaults are inert and mask secrets`() {
        val defaults = McpServerConfig.from(EnvReader.of())
        assertTrue(defaults.gmail.enabled, "MCP_GMAIL_ENABLED must default to true")
        assertEquals("./.data/gmail.db", defaults.gmail.dbPath, "MCP_GMAIL_DB_PATH must default to ./.data/gmail.db")
        assertEquals("Asia/Taipei", defaults.gmail.timezone, "MCP_GMAIL_TIMEZONE must default to Asia/Taipei")
        assertEquals("", defaults.gmail.clientId, "MCP_GMAIL_CLIENT_ID must default to blank")
        assertFalse(defaults.gmail.isActive, "GmailPlugin must stay inert until credentials are provisioned")

        val configured =
            McpServerConfig.fromMap(
                mapOf(
                    "MCP_GMAIL_CLIENT_ID" to "client-id",
                    "MCP_GMAIL_CLIENT_SECRET" to "client-secret",
                    "MCP_GMAIL_TOKEN_ENCRYPTION_KEY" to "encryption-key",
                    "MCP_GMAIL_DB_PATH" to "/tmp/gmail.db",
                    "MCP_GMAIL_TIMEZONE" to "UTC",
                ),
            )
        assertEquals("client-id", configured.gmail.clientId, "MCP_GMAIL_CLIENT_ID must be parsed")
        assertEquals("/tmp/gmail.db", configured.gmail.dbPath, "MCP_GMAIL_DB_PATH must be parsed")
        assertEquals("UTC", configured.gmail.timezone, "MCP_GMAIL_TIMEZONE must be parsed")
        assertTrue(configured.gmail.isActive, "GmailPlugin must activate once all three credentials are set")

        val masked = configured.toMaskedMap()
        assertEquals(
            "******",
            masked["MCP_GMAIL_CLIENT_SECRET"],
            "MCP_GMAIL_CLIENT_SECRET must be masked in toMaskedMap()",
        )
        assertEquals(
            "******",
            masked["MCP_GMAIL_TOKEN_ENCRYPTION_KEY"],
            "MCP_GMAIL_TOKEN_ENCRYPTION_KEY must be masked in toMaskedMap()",
        )
        assertEquals("client-id", masked["MCP_GMAIL_CLIENT_ID"], "MCP_GMAIL_CLIENT_ID is not a secret and must stay visible")
    }

    @Test
    fun `gmail activation matrix covers flag and credential combinations`() {
        val enabledWithoutCredentials = GmailPluginConfig(enabled = true)
        assertFalse(
            enabledWithoutCredentials.isActive,
            "Enabled with no credentials must stay inert rather than half-start",
        )

        val disabledWithCredentials =
            GmailPluginConfig(
                enabled = false,
                clientId = "client-id",
                clientSecret = "client-secret",
                tokenEncryptionKey = "encryption-key",
            )
        assertFalse(disabledWithCredentials.isActive, "Disabled must stay inert even when credentials are present")

        val active =
            GmailPluginConfig(
                enabled = true,
                clientId = "client-id",
                clientSecret = "client-secret",
                tokenEncryptionKey = "encryption-key",
            )
        assertTrue(active.isActive, "Enabled with all three credentials must be active")

        val halfConfigured =
            assertThrows<ConfigValidationException> {
                GmailPluginConfig(enabled = true, clientId = "client-id", clientSecret = "", tokenEncryptionKey = "encryption-key")
            }
        assertTrue(
            halfConfigured.message!!.contains("MCP_GMAIL_CLIENT_SECRET"),
            "The half-configured error must name the missing env var, got: ${halfConfigured.message}",
        )
    }

    @Test
    fun `gmail invalid timezone fails fast`() {
        val exception =
            assertThrows<ConfigValidationException> {
                McpServerConfig.fromMap(mapOf("MCP_GMAIL_TIMEZONE" to "Not/AZone"))
            }
        assertTrue(
            exception.message!!.contains("MCP_GMAIL_TIMEZONE"),
            "The invalid-timezone error must name the env var, got: ${exception.message}",
        )
    }

    @Test
    fun `gmail keys are recognized by the env schema auditor`() {
        val drift =
            McpServerConfig.auditDrift(
                mapOf(
                    "MCP_GMAIL_ENABLED" to true,
                    "MCP_GMAIL_CLIENT_ID" to "client-id",
                    "MCP_GMAIL_CLIENT_SECRET" to "client-secret",
                    "MCP_GMAIL_TOKEN_ENCRYPTION_KEY" to "encryption-key",
                    "MCP_GMAIL_DB_PATH" to "/tmp/gmail.db",
                    "MCP_GMAIL_TIMEZONE" to "UTC",
                ),
            )
        assertTrue(
            drift.unknownKeys.isEmpty(),
            "All MCP_GMAIL_* keys must be recognized in the .env.example schema, got: ${drift.unknownKeys}",
        )
        assertTrue(
            drift.missingRequired.none { it.startsWith("MCP_GMAIL_") },
            "No MCP_GMAIL_* key may be marked required, got: ${drift.missingRequired}",
        )
    }
}
