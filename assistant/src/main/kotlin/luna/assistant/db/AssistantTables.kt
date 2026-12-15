package luna.assistant.db

import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.Table

/**
 * Shared JSON configuration for SQLite JSON columns (Rule 13: coerceInputValues = true).
 */
object AssistantJson {
    val codec: Json =
        Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = true
        }
}

object AssistantPrincipalsTable : Table("assistant_principals") {
    val id = varchar("id", 36)
    val builtinMcpProvisioned = bool("builtin_mcp_provisioned").default(false)
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

object ChannelIdentitiesTable : Table("channel_identities") {
    val channel = varchar("channel", 32)
    val externalUserId = varchar("external_user_id", 128)
    val assistantUserId = varchar("assistant_user_id", 36).references(AssistantPrincipalsTable.id).index()
    val displayName = varchar("display_name", 256).nullable()
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(channel, externalUserId)
}

object AssistantMessagesTable : Table("assistant_messages") {
    val id = long("id").autoIncrement()
    val assistantUserId = varchar("assistant_user_id", 36).index()
    val channel = varchar("channel", 32)
    val role = varchar("role", 16)
    val content = text("content")
    val toolTrace = text("tool_trace").nullable()
    val hasImage = bool("has_image").default(false)
    val estimatedTokens = integer("estimated_tokens")
    val calibratedTokens = integer("calibrated_tokens").nullable()
    val summarized = bool("summarized").default(false)
    val sessionId = varchar("session_id", 64)
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(id)
}

object AssistantSummariesTable : Table("assistant_summaries") {
    val id = varchar("id", 36)
    val assistantUserId = varchar("assistant_user_id", 36).index()
    val summaryText = text("summary_text")
    val tokenCount = integer("token_count")
    val coveredUntilMessageId = long("covered_until_message_id")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

object PersonalMemoriesTable : Table("personal_memories") {
    val id = varchar("id", 36)
    val assistantUserId = varchar("assistant_user_id", 36).index()
    val category = varchar("category", 64)
    val content = text("content")
    val memorySource = varchar("source", 32)
    val importance = integer("importance").default(5)
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")
    val deletedAt = long("deleted_at").nullable()

    override val primaryKey = PrimaryKey(id)
}

object McpBindingsTable : Table("mcp_bindings") {
    val id = varchar("id", 36)
    val assistantUserId = varchar("assistant_user_id", 36).index()
    val alias = varchar("alias", 32)
    val endpointUrl = text("endpoint_url")
    val authType = varchar("auth_type", 32)
    val encryptedCredentials = text("encrypted_credentials")
    val enabled = bool("enabled").default(true)
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(assistantUserId, alias)
    }
}

object MagicLinkTokensTable : Table("magic_link_tokens") {
    val tokenHash = varchar("token_hash", 128)
    val assistantUserId = varchar("assistant_user_id", 36).index()
    val expiresAt = long("expires_at")
    val consumedAt = long("consumed_at").nullable()
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(tokenHash)
}
