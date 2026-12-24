package luna.assistant.config

import luna.assistant.mcp.McpBindingRepository
import luna.config.ConfigValidationException
import luna.config.EnvReader
import java.net.URI
import java.time.DateTimeException
import java.time.ZoneId
import java.util.Base64

/**
 * Validated configuration for the standalone Personal Assistant service.
 */
data class AssistantConfig(
    val port: Int = DEFAULT_PORT,
    val dbPath: String = DEFAULT_DB_PATH,
    val masterKey: String,
    val lineChannelSecret: String,
    val lineChannelAccessToken: String,
    val geminiApiKey: String,
    val geminiModel: String = DEFAULT_GEMINI_MODEL,
    val embeddingModel: String = DEFAULT_EMBEDDING_MODEL,
    val decisionModel: String = DEFAULT_DECISION_MODEL,
    val contextTokenBudget: Int = DEFAULT_CONTEXT_TOKEN_BUDGET,
    val trustedMcpHosts: List<String> = emptyList(),
    val maxMcpBindings: Int = DEFAULT_MAX_MCP_BINDINGS,
    val maxToolSteps: Int = DEFAULT_MAX_TOOL_STEPS,
    val maxScheduledPrompts: Int = DEFAULT_MAX_SCHEDULED_PROMPTS,
    val schedulerPollIntervalSeconds: Int = DEFAULT_SCHEDULER_POLL_SECONDS,
    val timezone: ZoneId = ZoneId.of(DEFAULT_TIMEZONE),
    val builtinMcpUrl: String = "",
    val builtinMcpAlias: String = DEFAULT_BUILTIN_MCP_ALIAS,
    val builtinMcpProvisionSecret: String = "",
    val builtinMcpAllowedToolPrefixes: List<String> = DEFAULT_BUILTIN_MCP_ALLOWED_TOOL_PREFIXES,
) {
    /** Whether built-in Luna MCP auto-provisioning is enabled for new principals. */
    val isBuiltinMcpEnabled: Boolean
        get() = builtinMcpUrl.isNotBlank() && builtinMcpProvisionSecret.isNotBlank()

    /** Returns [trustedMcpHosts] augmented with the built-in MCP endpoint host when enabled. */
    fun effectiveTrustedMcpHosts(): List<String> {
        val builtinHost =
            if (isBuiltinMcpEnabled) {
                runCatching {
                    URI(builtinMcpUrl)
                        .host
                        ?.trim()
                        ?.removePrefix("[")
                        ?.removeSuffix("]")
                        ?.lowercase()
                }.getOrNull()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        if (builtinHost == null) return trustedMcpHosts
        val existingLower = trustedMcpHosts.map { it.trim().lowercase() }.toSet()
        return if (builtinHost in existingLower) trustedMcpHosts else trustedMcpHosts + builtinHost
    }

    companion object {
        const val DEFAULT_PORT = 8082
        const val DEFAULT_DB_PATH = ".data/assistant.db"
        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_EMBEDDING_MODEL = "gemini-embedding-001"
        const val DEFAULT_DECISION_MODEL = luna.gemini.DEFAULT_DECISION_MODEL
        const val DEFAULT_CONTEXT_TOKEN_BUDGET = 24_000
        const val MIN_CONTEXT_TOKEN_BUDGET = 2_000
        const val DEFAULT_MAX_MCP_BINDINGS = 5
        const val MAX_MCP_BINDINGS_LIMIT = 20
        const val DEFAULT_MAX_TOOL_STEPS = 15
        const val MAX_TOOL_STEPS_LIMIT = 30
        const val DEFAULT_MAX_SCHEDULED_PROMPTS = 10
        const val MAX_SCHEDULED_PROMPTS_LIMIT = 50
        const val DEFAULT_SCHEDULER_POLL_SECONDS = 30
        const val MIN_SCHEDULER_POLL_SECONDS = 5
        const val MAX_SCHEDULER_POLL_SECONDS = 300
        const val DEFAULT_TIMEZONE = "Asia/Taipei"
        const val DEFAULT_BUILTIN_MCP_URL = "http://mcp-server:8081/mcp"
        const val DEFAULT_BUILTIN_MCP_ALIAS = "luna"
        val DEFAULT_BUILTIN_MCP_ALLOWED_TOOL_PREFIXES: List<String> = listOf("ledger_", "gmail_")
        private val BUILTIN_MCP_TOOL_PREFIX_REGEX = Regex("^[a-zA-Z0-9_.-]+$")
        private const val MIN_MASTER_KEY_BYTES = 32
        private const val MIN_PROVISION_SECRET_CHARS = 32

        /** Loads and validates [AssistantConfig] from the default `.env` / environment sources. */
        fun load(): AssistantConfig = fromEnv(EnvReader.load())

        /** Parses and validates [AssistantConfig] from [env]. */
        fun fromEnv(env: EnvReader): AssistantConfig {
            val port = env.port("ASSISTANT_PORT", DEFAULT_PORT)
            val dbPath = env.string("ASSISTANT_DB_PATH", DEFAULT_DB_PATH)
            val masterKey = validateMasterKey(env.requiredString("ASSISTANT_MASTER_KEY"))
            val lineChannelSecret = env.requiredString("LINE_CHANNEL_SECRET")
            val lineChannelAccessToken = env.requiredString("LINE_CHANNEL_ACCESS_TOKEN")
            val geminiApiKey =
                env.firstString("ASSISTANT_GEMINI_API_KEY", "GEMINI_API_KEY")
                    ?: throw ConfigValidationException(
                        "Missing required configuration: ASSISTANT_GEMINI_API_KEY (or GEMINI_API_KEY) must not be blank",
                    )
            val geminiModel = env.string("ASSISTANT_GEMINI_MODEL", DEFAULT_GEMINI_MODEL)
            val embeddingModel = env.string("ASSISTANT_EMBEDDING_MODEL", DEFAULT_EMBEDDING_MODEL)
            val decisionModel = env.string("ASSISTANT_DECISION_MODEL", DEFAULT_DECISION_MODEL)
            val contextTokenBudget =
                env.int(
                    "ASSISTANT_CONTEXT_TOKEN_BUDGET",
                    DEFAULT_CONTEXT_TOKEN_BUDGET,
                    MIN_CONTEXT_TOKEN_BUDGET..Int.MAX_VALUE,
                )
            val trustedMcpHosts = env.csv("ASSISTANT_TRUSTED_MCP_HOSTS")
            val maxMcpBindings = env.int("ASSISTANT_MAX_MCP_BINDINGS", DEFAULT_MAX_MCP_BINDINGS, 1..MAX_MCP_BINDINGS_LIMIT)
            val maxToolSteps = env.int("ASSISTANT_MAX_TOOL_STEPS", DEFAULT_MAX_TOOL_STEPS, 1..MAX_TOOL_STEPS_LIMIT)
            val maxScheduledPrompts =
                env.int("ASSISTANT_MAX_SCHEDULED_PROMPTS", DEFAULT_MAX_SCHEDULED_PROMPTS, 1..MAX_SCHEDULED_PROMPTS_LIMIT)
            val schedulerPollIntervalSeconds =
                env.int(
                    "ASSISTANT_SCHEDULER_POLL_SECONDS",
                    DEFAULT_SCHEDULER_POLL_SECONDS,
                    MIN_SCHEDULER_POLL_SECONDS..MAX_SCHEDULER_POLL_SECONDS,
                )
            val timezone = parseTimezone(env.string("ASSISTANT_TIMEZONE", DEFAULT_TIMEZONE))
            val rawProvisionSecret = env.string("MCP_INTERNAL_PROVISION_SECRET")?.trim().orEmpty()
            if (rawProvisionSecret.isNotEmpty() && rawProvisionSecret.length < MIN_PROVISION_SECRET_CHARS) {
                throw ConfigValidationException(
                    "Invalid configuration for MCP_INTERNAL_PROVISION_SECRET: must be at least $MIN_PROVISION_SECRET_CHARS characters",
                )
            }
            val rawBuiltinUrl = env.string("ASSISTANT_BUILTIN_MCP_URL")?.trim().orEmpty()
            if (rawBuiltinUrl.isNotEmpty() && rawProvisionSecret.isEmpty()) {
                throw ConfigValidationException(
                    "Invalid configuration for ASSISTANT_BUILTIN_MCP_URL: MCP_INTERNAL_PROVISION_SECRET must also be set",
                )
            }
            val builtinMcpUrl =
                when {
                    rawBuiltinUrl.isNotEmpty() -> normalizeBuiltinMcpUrl(rawBuiltinUrl)
                    rawProvisionSecret.isNotEmpty() -> DEFAULT_BUILTIN_MCP_URL
                    else -> ""
                }
            val builtinMcpAlias = parseBuiltinAlias(env.string("ASSISTANT_BUILTIN_MCP_ALIAS", DEFAULT_BUILTIN_MCP_ALIAS))
            val builtinMcpAllowedToolPrefixes = parseBuiltinMcpToolPrefixes(env.csv("ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES"))

            return AssistantConfig(
                port = port,
                dbPath = dbPath,
                masterKey = masterKey,
                lineChannelSecret = lineChannelSecret,
                lineChannelAccessToken = lineChannelAccessToken,
                geminiApiKey = geminiApiKey,
                geminiModel = geminiModel,
                embeddingModel = embeddingModel,
                decisionModel = decisionModel,
                contextTokenBudget = contextTokenBudget,
                trustedMcpHosts = trustedMcpHosts,
                maxMcpBindings = maxMcpBindings,
                maxToolSteps = maxToolSteps,
                maxScheduledPrompts = maxScheduledPrompts,
                schedulerPollIntervalSeconds = schedulerPollIntervalSeconds,
                timezone = timezone,
                builtinMcpUrl = builtinMcpUrl,
                builtinMcpAlias = builtinMcpAlias,
                builtinMcpProvisionSecret = rawProvisionSecret,
                builtinMcpAllowedToolPrefixes = builtinMcpAllowedToolPrefixes,
            )
        }

        private fun validateMasterKey(raw: String): String {
            if (raw.length >= MIN_MASTER_KEY_BYTES) return raw
            val decoded = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
            if (decoded != null && decoded.size >= MIN_MASTER_KEY_BYTES) return raw
            throw ConfigValidationException(
                "Invalid configuration for ASSISTANT_MASTER_KEY: must be at least $MIN_MASTER_KEY_BYTES characters or a base64-encoded $MIN_MASTER_KEY_BYTES-byte key",
            )
        }

        private fun parseBuiltinMcpToolPrefixes(rawPrefixes: List<String>): List<String> {
            val normalized = rawPrefixes.map { it.trim() }.filter { it.isNotEmpty() }
            if (normalized.isEmpty()) return DEFAULT_BUILTIN_MCP_ALLOWED_TOOL_PREFIXES
            for (prefix in normalized) {
                if (!BUILTIN_MCP_TOOL_PREFIX_REGEX.matches(prefix)) {
                    throw ConfigValidationException(
                        "Invalid configuration for ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES: '$prefix' must match ^[a-zA-Z0-9_.-]+$",
                    )
                }
            }
            return normalized
        }

        private fun normalizeBuiltinMcpUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            val uri =
                runCatching { URI(trimmed) }.getOrElse {
                    throw ConfigValidationException("Invalid configuration for ASSISTANT_BUILTIN_MCP_URL: malformed URL")
                }
            val scheme = uri.scheme?.lowercase()
            if (scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                throw ConfigValidationException(
                    "Invalid configuration for ASSISTANT_BUILTIN_MCP_URL: expected an http or https URL with a host",
                )
            }
            if (uri.userInfo != null || uri.rawUserInfo != null) {
                throw ConfigValidationException(
                    "Invalid configuration for ASSISTANT_BUILTIN_MCP_URL: must not contain embedded credentials",
                )
            }
            return trimmed
        }

        private fun parseBuiltinAlias(raw: String): String =
            try {
                McpBindingRepository.validateAlias(raw)
            } catch (e: IllegalArgumentException) {
                throw ConfigValidationException("Invalid configuration for ASSISTANT_BUILTIN_MCP_ALIAS: ${e.message}", e)
            }

        private fun parseTimezone(raw: String): ZoneId =
            try {
                ZoneId.of(raw)
            } catch (e: DateTimeException) {
                throw ConfigValidationException("Invalid configuration for ASSISTANT_TIMEZONE: unknown ZoneId '$raw'", e)
            }
    }
}
