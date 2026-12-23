package luna.assistant.domain

/**
 * Supported messaging platform identifiers for [ChannelAdapter] and [ChannelIdentity].
 */
enum class ChannelType(
    val wireName: String,
) {
    LINE("line"),
    DISCORD("discord"),
    ;

    companion object {
        fun fromWireName(name: String): ChannelType? = entries.firstOrNull { it.wireName.equals(name.trim(), ignoreCase = true) }
    }
}

/**
 * Platform-independent internal identity owning all assistant transcripts, memories, and MCP bindings.
 */
data class AssistantPrincipal(
    val id: String,
    val createdAt: Long,
    val updatedAt: Long,
    val builtinMcpProvisioned: Boolean = false,
)

/**
 * Mapping from an external messaging platform user identifier to an [AssistantPrincipal].
 */
data class ChannelIdentity(
    val channel: String,
    val externalUserId: String,
    val assistantUserId: String,
    val displayName: String?,
    val createdAt: Long,
)

/**
 * Ephemeral inbound image payload downloaded from a messaging channel for a single turn.
 */
data class InboundImage(
    val mimeType: String,
    val bytes: ByteArray,
    val filename: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InboundImage) return false
        return mimeType == other.mimeType && bytes.contentEquals(other.bytes) && filename == other.filename
    }

    override fun hashCode(): Int {
        var result = mimeType.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + (filename?.hashCode() ?: 0)
        return result
    }
}

/**
 * Channel-agnostic representation of a single user turn received by the Personal Assistant.
 */
data class InboundTurn(
    val channel: String,
    val externalUserId: String,
    val displayName: String? = null,
    val text: String,
    val images: List<InboundImage> = emptyList(),
    val replyContext: Map<String, String> = emptyMap(),
    val receivedAtEpochMs: Long,
)

/**
 * Channel-agnostic assistant response emitted to a [ChannelAdapter].
 */
data class OutboundReply(
    val text: String,
    val isError: Boolean = false,
)

/**
 * Messaging platform boundary isolating webhook parsing, signature verification, and reply delivery.
 */
interface ChannelAdapter {
    val channelName: String

    suspend fun sendReply(
        turn: InboundTurn,
        reply: OutboundReply,
    )

    suspend fun sendPush(
        externalUserId: String,
        reply: OutboundReply,
    )
}

/**
 * Persistence boundary for resolving and inspecting [AssistantPrincipal] and [ChannelIdentity] records.
 */
interface PrincipalRepository {
    suspend fun resolveOrCreate(
        channel: String,
        externalUserId: String,
        displayName: String? = null,
    ): AssistantPrincipal

    suspend fun findPrincipal(assistantUserId: String): AssistantPrincipal?

    suspend fun listIdentities(assistantUserId: String): List<ChannelIdentity>

    suspend fun markBuiltinMcpProvisioned(assistantUserId: String)
}
