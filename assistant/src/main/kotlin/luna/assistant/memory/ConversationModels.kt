package luna.assistant.memory

/**
 * Conversation turn roles persisted in `assistant_messages`.
 */
enum class MessageRole(
    val wireName: String,
) {
    USER("user"),
    ASSISTANT("assistant"),
    ;

    companion object {
        fun fromWireName(name: String): MessageRole? = entries.firstOrNull { it.wireName.equals(name.trim(), ignoreCase = true) }
    }
}

/**
 * Caller-supplied draft of a single conversation turn before persistence.
 *
 * When [estimatedTokens] is not positive, the repository resolves it conservatively via
 * [TokenEstimator.estimateTurn]. [toolTrace] is automatically truncated to `<= 500` chars.
 * Image turns record only the [hasImage] placeholder flag; raw image bytes are never stored.
 */
data class ConversationTurnDraft(
    val channel: String,
    val role: MessageRole,
    val content: String,
    val estimatedTokens: Int = 0,
    val sessionId: String,
    val toolTrace: String? = null,
    val hasImage: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * Persisted conversation turn read model, strictly scoped to one [Assistant Principal].
 */
data class ConversationRecord(
    val id: Long,
    val role: MessageRole,
    val content: String,
    val toolTrace: String?,
    val hasImage: Boolean,
    val estimatedTokens: Int,
    val calibratedTokens: Int?,
    val summarized: Boolean,
    val sessionId: String,
    val createdAt: Long,
)

/**
 * Persisted `Rolling Context Summary` folding older uncompressed turns into a compact narrative.
 */
data class AssistantSummaryRecord(
    val id: String,
    val assistantUserId: String,
    val summaryText: String,
    val tokenCount: Int,
    val coveredUntilMessageId: Long,
    val updatedAt: Long,
)
