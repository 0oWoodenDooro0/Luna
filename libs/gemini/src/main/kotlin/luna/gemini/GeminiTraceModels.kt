package luna.gemini

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Failure categories produced by Gemini API execution and tool loops.
 */
@Serializable
enum class AiTraceFailureCategory {
    RATE_LIMIT,
    TIMEOUT,
    HTTP_ERROR,
    SAFETY_BLOCK,
    PARSE_ERROR,
    EMPTY_OUTPUT,
    NOT_CONFIGURED,
    DURATION_EXCEEDED,
    CONTEXT_ERROR,
    UNEXPECTED_ERROR,
}

/**
 * Generic outcome of a single Gemini API attempt.
 */
enum class GeminiAttemptOutcome {
    SUCCESS,
    TOOL_CALL,
    ERROR,
}

/**
 * Sanitized request summary captured for a single Gemini API attempt.
 */
data class GeminiAttemptRequest(
    val payload: JsonElement? = null,
    val hasImages: Boolean = false,
    val imageCount: Int = 0,
    val hasVideo: Boolean = false,
    val videoDurationSeconds: Long? = null,
    val transcriptLength: Int = 0,
    val webUrlCount: Int = 0,
    val enabledTools: List<String> = emptyList(),
)

/**
 * Structured diagnostics for a single Gemini interaction attempt.
 */
data class GeminiTraceAttempt(
    val stage: String,
    val variant: String? = null,
    val model: String? = null,
    val endpoint: String? = null,
    val latencyMs: Long = 0L,
    val httpStatus: Int? = null,
    val request: GeminiAttemptRequest? = null,
    val responseRaw: String? = null,
    val finishReason: String? = null,
    val usageMetadata: GeminiUsageMetadata? = null,
    val pollingAttempts: Int? = null,
    val parsedOutcome: GeminiAttemptOutcome,
    val errorMessage: String? = null,
    val urlContextResults: List<UrlContextResultEntry> = emptyList(),
    val googleSearchQueries: List<String> = emptyList(),
    val rawCitations: List<GroundingCitation> = emptyList(),
    val filteredCitations: List<GroundingCitation> = emptyList(),
)

/**
 * Active trace session handle passed to [GeminiInteractionClient] during execution.
 */
interface GeminiTraceSession {
    val isEnabled: Boolean

    fun recordAttempt(attempt: GeminiTraceAttempt)
}

/**
 * Platform-agnostic trace sink seam for [GeminiInteractionClient].
 * Callers (such as Discord `Luna Host` or `Personal Assistant`) provide an implementation
 * that manages session lifecycle and persistence.
 */
interface GeminiTraceSink {
    suspend fun withSession(
        metadata: Map<String, String>,
        secret: String? = null,
        block: suspend (session: GeminiTraceSession?, isStandalone: Boolean) -> InteractionExecutionResult,
    ): InteractionExecutionResult
}

/**
 * Default no-op [GeminiTraceSink] used when tracing is disabled or unconfigured.
 */
object NoOpGeminiTraceSink : GeminiTraceSink {
    override suspend fun withSession(
        metadata: Map<String, String>,
        secret: String?,
        block: suspend (session: GeminiTraceSession?, isStandalone: Boolean) -> InteractionExecutionResult,
    ): InteractionExecutionResult = block(null, false)
}

/**
 * Lightweight secret redactor for sanitizing API keys from endpoints and error messages inside `:libs:gemini`.
 */
internal object GeminiSecretRedactor {
    private const val MASK = "***"
    private val QUERY_KEY_REGEX = Regex("""([?&]key=)[^&\s]+""", RegexOption.IGNORE_CASE)

    fun sanitizeEndpoint(endpoint: String): String = QUERY_KEY_REGEX.replace(endpoint) { "${it.groupValues[1]}$MASK" }

    fun redactString(
        input: String?,
        secret: String?,
    ): String? {
        if (input == null) return null
        val sanitizedEndpoint = sanitizeEndpoint(input)
        val cleanSecret = secret?.takeIf { it.isNotBlank() } ?: return sanitizedEndpoint
        return sanitizedEndpoint.replace(cleanSecret, MASK)
    }
}
