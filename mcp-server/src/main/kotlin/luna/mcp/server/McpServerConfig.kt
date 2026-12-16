package luna.mcp.server

import luna.config.ConfigFinder
import luna.config.ConfigValidationException
import luna.config.DotenvParser
import luna.config.EnvReader
import luna.config.EnvSchemaAuditor
import luna.config.SecretMasker
import luna.ledger.LedgerMoney
import luna.ledger.LedgerValidationException
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.time.DateTimeException
import java.time.ZoneId

typealias EnvVarSchema = luna.config.EnvVarSchema
typealias DriftAuditResult = luna.config.DriftAuditResult

/**
 * McpServerConfig defines typed configuration for the standalone MCP microservice.
 * Underlying parsing, secret masking, and drift audit rules are delegated to the
 * shared [luna.config] deep module (:libs:config).
 * Uses [EnvReader] for strict fail-fast environment configuration.
 */
data class McpServerConfig(
    val port: Int = DEFAULT_PORT,
    val dbPath: String = DEFAULT_DB_PATH,
    val publicBaseUrl: String = DEFAULT_PUBLIC_BASE_URL,
    val ledgerEnabled: Boolean = DEFAULT_LEDGER_ENABLED,
    val ledgerDbPath: String = DEFAULT_LEDGER_DB_PATH,
    val ledgerDefaultCurrency: String = DEFAULT_LEDGER_DEFAULT_CURRENCY,
    val ledgerTimezone: String = DEFAULT_LEDGER_TIMEZONE,
    val ledgerAllowedUserIds: Set<String> = emptySet(),
    val portfolioEnabled: Boolean = DEFAULT_PORTFOLIO_ENABLED,
    val portfolioDbPath: String = DEFAULT_PORTFOLIO_DB_PATH,
    val portfolioTimezone: String = DEFAULT_PORTFOLIO_TIMEZONE,
    val portfolioAllowedUserIds: Set<String> = emptySet(),
    val internalProvisionSecret: String = DEFAULT_INTERNAL_PROVISION_SECRET,
    val gmail: GmailPluginConfig = GmailPluginConfig(),
) {
    val normalizedBaseUrl: String = publicBaseUrl.trimEnd('/')

    init {
        if (port !in 1..65535) {
            throw ConfigValidationException("Invalid configuration: MCP_PORT must be between 1 and 65535, but got: $port")
        }
        try {
            LedgerMoney.normalizeCurrency(ledgerDefaultCurrency)
        } catch (e: LedgerValidationException) {
            throw ConfigValidationException("Invalid configuration for MCP_LEDGER_DEFAULT_CURRENCY: ${e.message}")
        }
        try {
            ZoneId.of(ledgerTimezone)
        } catch (e: DateTimeException) {
            throw ConfigValidationException(
                "Invalid configuration for MCP_LEDGER_TIMEZONE: '$ledgerTimezone' is not a valid IANA time zone",
            )
        }
        try {
            ZoneId.of(portfolioTimezone)
        } catch (e: DateTimeException) {
            throw ConfigValidationException(
                "Invalid configuration for MCP_PORTFOLIO_TIMEZONE: '$portfolioTimezone' is not a valid IANA time zone",
            )
        }
        if (internalProvisionSecret.isNotBlank() && internalProvisionSecret.length < MIN_INTERNAL_PROVISION_SECRET_CHARS) {
            throw ConfigValidationException(
                "Invalid configuration for MCP_INTERNAL_PROVISION_SECRET: must be at least $MIN_INTERNAL_PROVISION_SECRET_CHARS characters",
            )
        }
    }

    /**
     * Converts this MCP server configuration to a compatible [McpOAuthConfig] instance.
     */
    fun toOAuthConfig(): McpOAuthConfig =
        McpOAuthConfig(
            publicBaseUrl = normalizedBaseUrl,
        )

    /**
     * Returns a representation of active configuration with sensitive values masked.
     */
    fun toMaskedMap(): Map<String, Any?> =
        mapOf(
            "MCP_PORT" to port,
            "MCP_DB_PATH" to dbPath,
            "MCP_PUBLIC_BASE_URL" to publicBaseUrl,
            "MCP_LEDGER_ENABLED" to ledgerEnabled,
            "MCP_LEDGER_DB_PATH" to ledgerDbPath,
            "MCP_LEDGER_DEFAULT_CURRENCY" to ledgerDefaultCurrency,
            "MCP_LEDGER_TIMEZONE" to ledgerTimezone,
            "MCP_LEDGER_ALLOWED_USER_IDS" to ledgerAllowedUserIds.joinToString(","),
            "MCP_PORTFOLIO_ENABLED" to portfolioEnabled,
            "MCP_PORTFOLIO_DB_PATH" to portfolioDbPath,
            "MCP_PORTFOLIO_TIMEZONE" to portfolioTimezone,
            "MCP_PORTFOLIO_ALLOWED_USER_IDS" to portfolioAllowedUserIds.joinToString(","),
            "MCP_INTERNAL_PROVISION_SECRET" to
                if (internalProvisionSecret.isBlank()) {
                    ""
                } else {
                    SecretMasker.maskValue("MCP_INTERNAL_PROVISION_SECRET", internalProvisionSecret)
                },
            "MCP_GMAIL_ENABLED" to gmail.enabled,
            "MCP_GMAIL_CLIENT_ID" to gmail.clientId,
            "MCP_GMAIL_CLIENT_SECRET" to SecretMasker.maskValue("MCP_GMAIL_CLIENT_SECRET", gmail.clientSecret),
            "MCP_GMAIL_TOKEN_ENCRYPTION_KEY" to
                SecretMasker.maskValue("MCP_GMAIL_TOKEN_ENCRYPTION_KEY", gmail.tokenEncryptionKey),
            "MCP_GMAIL_DB_PATH" to gmail.dbPath,
            "MCP_GMAIL_TIMEZONE" to gmail.timezone,
        )

    /**
     * Logs the masked active configuration to the provided or default logger.
     */
    fun auditLog(logger: Logger = LoggerFactory.getLogger(McpServerConfig::class.java)) {
        Companion.auditLog(this, logger)
    }

    companion object {
        private val defaultLogger: Logger = LoggerFactory.getLogger(McpServerConfig::class.java)

        const val DEFAULT_PORT = 8081
        const val DEFAULT_DB_PATH = "./.data/luna.db"
        const val DEFAULT_PUBLIC_BASE_URL = "https://woodendoor.website"
        const val DEFAULT_LEDGER_ENABLED = false
        const val DEFAULT_LEDGER_DB_PATH = "./.data/ledger.db"
        const val DEFAULT_LEDGER_DEFAULT_CURRENCY = "TWD"
        const val DEFAULT_LEDGER_TIMEZONE = "Asia/Taipei"
        const val DEFAULT_PORTFOLIO_ENABLED = false
        const val DEFAULT_PORTFOLIO_DB_PATH = "./.data/portfolio.db"
        const val DEFAULT_PORTFOLIO_TIMEZONE = "Asia/Taipei"
        const val DEFAULT_INTERNAL_PROVISION_SECRET = ""
        const val MIN_INTERNAL_PROVISION_SECRET_CHARS = 32

        val SENSITIVE_EXPLICIT_KEYS: Set<String> get() = SecretMasker.SENSITIVE_EXPLICIT_KEYS

        /**
         * Checks if the configuration key contains sensitive information that must be masked.
         */
        fun isSensitiveKey(key: String): Boolean = SecretMasker.isSensitiveKey(key)

        /**
         * Masks sensitive configuration values in a map with '******'.
         */
        fun maskConfig(config: Map<String, Any?>): Map<String, Any?> = SecretMasker.maskConfig(config)

        fun maskValue(
            key: String,
            value: Any?,
        ): Any? = SecretMasker.maskValue(key, value)

        /**
         * Emits structured audit log displaying active configuration with sensitive values masked.
         */
        fun auditLog(
            config: McpServerConfig,
            logger: Logger = LoggerFactory.getLogger(McpServerConfig::class.java),
        ) {
            val masked = config.toMaskedMap()
            logger.info("MCP server configuration: {}", masked)
        }

        /**
         * Emits structured audit log displaying raw configuration map with sensitive values masked.
         */
        fun auditLog(
            config: Map<String, Any?>,
            logger: Logger = LoggerFactory.getLogger(McpServerConfig::class.java),
        ) {
            val masked = maskConfig(config)
            logger.info("MCP server configuration: {}", masked)
        }

        /**
         * Parses a .env format string or sequence into a key-value map.
         */
        fun parseDotenv(lines: Sequence<String>): Map<String, String> = DotenvParser.parse(lines)

        fun parseDotenv(content: String): Map<String, String> = DotenvParser.parse(content)

        fun parseDotenv(file: File): Map<String, String> = DotenvParser.parse(file)

        /**
         * Automatically detects the project root .env file when running outside Docker.
         */
        fun findDefaultEnvFile(baseDir: File = File(".")): File? = ConfigFinder.findDefaultEnvFile(baseDir)

        /**
         * Builds [McpServerConfig] from a strict [EnvReader] with canonical keys and fail-fast validation.
         */
        fun from(env: EnvReader): McpServerConfig {
            val rawCurrency = env.string("MCP_LEDGER_DEFAULT_CURRENCY", DEFAULT_LEDGER_DEFAULT_CURRENCY)
            val normalizedCurrency =
                try {
                    LedgerMoney.normalizeCurrency(rawCurrency)
                } catch (e: LedgerValidationException) {
                    throw ConfigValidationException("Invalid configuration for MCP_LEDGER_DEFAULT_CURRENCY: ${e.message}")
                }
            return McpServerConfig(
                port = env.port("MCP_PORT", DEFAULT_PORT),
                dbPath = env.string("MCP_DB_PATH", DEFAULT_DB_PATH),
                publicBaseUrl = env.string("MCP_PUBLIC_BASE_URL", DEFAULT_PUBLIC_BASE_URL),
                ledgerEnabled = env.boolean("MCP_LEDGER_ENABLED", DEFAULT_LEDGER_ENABLED),
                ledgerDbPath = env.string("MCP_LEDGER_DB_PATH", DEFAULT_LEDGER_DB_PATH),
                ledgerDefaultCurrency = normalizedCurrency,
                ledgerTimezone = env.string("MCP_LEDGER_TIMEZONE", DEFAULT_LEDGER_TIMEZONE),
                ledgerAllowedUserIds = env.csv("MCP_LEDGER_ALLOWED_USER_IDS").toSet(),
                portfolioEnabled = env.boolean("MCP_PORTFOLIO_ENABLED", DEFAULT_PORTFOLIO_ENABLED),
                portfolioDbPath = env.string("MCP_PORTFOLIO_DB_PATH", DEFAULT_PORTFOLIO_DB_PATH),
                portfolioTimezone = env.string("MCP_PORTFOLIO_TIMEZONE", DEFAULT_PORTFOLIO_TIMEZONE),
                portfolioAllowedUserIds = env.csv("MCP_PORTFOLIO_ALLOWED_USER_IDS").toSet(),
                internalProvisionSecret = env.string("MCP_INTERNAL_PROVISION_SECRET", DEFAULT_INTERNAL_PROVISION_SECRET).trim(),
                gmail =
                    GmailPluginConfig(
                        enabled = env.boolean("MCP_GMAIL_ENABLED", DEFAULT_GMAIL_ENABLED),
                        clientId = env.string("MCP_GMAIL_CLIENT_ID", "").trim(),
                        clientSecret = env.string("MCP_GMAIL_CLIENT_SECRET", "").trim(),
                        tokenEncryptionKey = env.string("MCP_GMAIL_TOKEN_ENCRYPTION_KEY", "").trim(),
                        dbPath = env.string("MCP_GMAIL_DB_PATH", DEFAULT_GMAIL_DB_PATH),
                        timezone = env.string("MCP_GMAIL_TIMEZONE", DEFAULT_GMAIL_TIMEZONE),
                    ),
            )
        }

        /**
         * Builds [McpServerConfig] from a key-value map with canonical defaults and fail-fast validation.
         */
        fun fromMap(config: Map<String, Any?>): McpServerConfig = from(EnvReader.of(toStringMap(config)))

        private fun toStringMap(config: Map<String, Any?>): Map<String, String> =
            config.entries.mapNotNull { (key, value) -> value?.toString()?.let { key to it } }.toMap()

        /**
         * Loads configuration raw key-value map with layered precedence:
         * .env file < System.getenv() < customConfig overrides.
         */
        fun loadRawConfig(
            envFile: File? = findDefaultEnvFile(),
            systemEnv: Map<String, String> = System.getenv(),
            customConfig: Map<String, Any?>? = null,
        ): Map<String, Any?> =
            EnvReader
                .load(
                    envFile = envFile,
                    systemEnv = systemEnv,
                    overrides = customConfig?.let(::toStringMap),
                    auditDrift = false,
                ).toMap()

        /**
         * In-memory source loader for deterministic unit testing of precedence layers.
         */
        fun loadFromSources(
            dotenvContent: String? = null,
            systemEnv: Map<String, String> = emptyMap(),
            customConfig: Map<String, Any?>? = null,
        ): McpServerConfig {
            val merged = mutableMapOf<String, String>()
            if (dotenvContent != null) {
                merged.putAll(parseDotenv(dotenvContent))
            }
            merged.putAll(systemEnv)
            if (customConfig != null) {
                merged.putAll(toStringMap(customConfig))
            }
            return from(EnvReader.of(merged))
        }

        /**
         * Loads and validates the standalone MCP server configuration with fail-fast validation.
         */
        fun load(
            envFile: File? = findDefaultEnvFile(),
            systemEnv: Map<String, String> = System.getenv(),
            customConfig: Map<String, Any?>? = null,
        ): McpServerConfig {
            val env =
                EnvReader.load(
                    envFile = envFile,
                    systemEnv = systemEnv,
                    overrides = customConfig?.let(::toStringMap),
                    auditDrift = false,
                )
            auditDrift(env.toMap())
            return from(env)
        }

        val STANDARD_SYSTEM_KEYS: Set<String> get() = EnvSchemaAuditor.STANDARD_SYSTEM_KEYS

        fun parseDefaultValue(raw: String): String? = EnvSchemaAuditor.parseDefaultValue(raw)

        fun parseEnvExampleSchema(content: String): List<EnvVarSchema> = EnvSchemaAuditor.parseEnvExampleSchema(content)

        fun loadEnvExampleSchema(): List<EnvVarSchema> = EnvSchemaAuditor.loadDefaultSchema()

        fun loadEnvExampleStream(): InputStream? = EnvSchemaAuditor.loadDefaultEnvExampleStream()

        fun loadEnvExample(): String? = EnvSchemaAuditor.loadDefaultEnvExample()

        fun isRecognizedKey(
            key: String,
            schemaKeys: Set<String>,
        ): Boolean = EnvSchemaAuditor.isRecognizedKey(key, schemaKeys)

        fun resolveVariableValue(
            key: String,
            config: Map<String, Any?>,
        ): Any? = EnvSchemaAuditor.resolveVariableValue(key, config)

        /**
         * Performs startup drift audit checking missing required, missing optional with defaults,
         * and unknown or deprecated variables for MCP server.
         */
        fun auditDrift(
            config: Map<String, Any?>,
            envExampleContent: String? = loadEnvExample(),
            requiredKeys: Set<String>? = null,
            logger: Logger = LoggerFactory.getLogger(McpServerConfig::class.java),
        ): DriftAuditResult {
            val schemaList =
                if (envExampleContent != null) {
                    val parsed = parseEnvExampleSchema(envExampleContent)
                    if (parsed.isNotEmpty()) parsed else loadEnvExampleSchema()
                } else {
                    loadEnvExampleSchema()
                }

            val schemaKeys = schemaList.map { it.name }.toSet()
            val mcpSchema = schemaList.filter { it.section == 5 || it.name.startsWith("MCP_") }

            val fallbackDefaults =
                mapOf(
                    "MCP_PORT" to DEFAULT_PORT,
                    "MCP_DB_PATH" to DEFAULT_DB_PATH,
                    "MCP_PUBLIC_BASE_URL" to DEFAULT_PUBLIC_BASE_URL,
                    "MCP_LEDGER_ENABLED" to DEFAULT_LEDGER_ENABLED,
                    "MCP_LEDGER_DB_PATH" to DEFAULT_LEDGER_DB_PATH,
                    "MCP_LEDGER_DEFAULT_CURRENCY" to DEFAULT_LEDGER_DEFAULT_CURRENCY,
                    "MCP_LEDGER_TIMEZONE" to DEFAULT_LEDGER_TIMEZONE,
                    "MCP_LEDGER_ALLOWED_USER_IDS" to "",
                    "MCP_PORTFOLIO_ENABLED" to DEFAULT_PORTFOLIO_ENABLED,
                    "MCP_PORTFOLIO_DB_PATH" to DEFAULT_PORTFOLIO_DB_PATH,
                    "MCP_PORTFOLIO_TIMEZONE" to DEFAULT_PORTFOLIO_TIMEZONE,
                    "MCP_PORTFOLIO_ALLOWED_USER_IDS" to "",
                    "MCP_INTERNAL_PROVISION_SECRET" to DEFAULT_INTERNAL_PROVISION_SECRET,
                    "MCP_GMAIL_ENABLED" to DEFAULT_GMAIL_ENABLED,
                    "MCP_GMAIL_CLIENT_ID" to "",
                    "MCP_GMAIL_CLIENT_SECRET" to "",
                    "MCP_GMAIL_TOKEN_ENCRYPTION_KEY" to "",
                    "MCP_GMAIL_DB_PATH" to DEFAULT_GMAIL_DB_PATH,
                    "MCP_GMAIL_TIMEZONE" to DEFAULT_GMAIL_TIMEZONE,
                )

            val auditResult =
                EnvSchemaAuditor.auditDrift(
                    config = config,
                    schema = mcpSchema,
                    allSchemaKeys = schemaKeys,
                    requiredKeys = requiredKeys,
                    fallbackDefaults = fallbackDefaults,
                )

            if (auditResult.missingRequired.isNotEmpty()) {
                val errMsg = "Missing required configuration: ${auditResult.missingRequired.joinToString(", ")} must not be blank"
                logger.error(
                    "Layer: {}, Component: {}, Operation: {}, Error: {}",
                    kv("layer", "CONFIG"),
                    kv("component", "McpServer"),
                    kv("operation", "startupValidation"),
                    kv("error_message", errMsg),
                    kv("data", mapOf("missingRequired" to auditResult.missingRequired)),
                    kv("status", "FAILURE"),
                )
                throw ConfigValidationException(errMsg)
            }

            for ((key, defaultVal) in auditResult.missingOptional) {
                val maskedDefault = maskValue(key, defaultVal)
                logger.info(
                    "Layer: {}, Component: {}, Operation: {}, Key: {}, DefaultValue: {}",
                    kv("layer", "CONFIG"),
                    kv("component", "McpServer"),
                    kv("operation", "optionalDefaultApplied"),
                    kv("key", key),
                    kv("defaultValue", maskedDefault),
                    kv("data", mapOf("component" to "McpServer", "key" to key, "defaultValue" to maskedDefault)),
                )
            }

            if (auditResult.unknownKeys.isNotEmpty()) {
                val warnMessage = "[CONFIG_DRIFT] Unknown or deprecated environment keys: ${auditResult.unknownKeys}"
                logger.warn(
                    "{}",
                    warnMessage,
                    kv("layer", "CONFIG"),
                    kv("component", "McpServer"),
                    kv("operation", "startupDriftAudit"),
                    kv("message", warnMessage),
                    kv("level", "WARN"),
                    kv("data", mapOf("unknownKeys" to auditResult.unknownKeys)),
                )
            }

            return auditResult
        }
    }
}
