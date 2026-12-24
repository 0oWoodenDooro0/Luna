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

object AssistantScheduledPromptsTable : Table("assistant_scheduled_prompts") {
    val id = varchar("id", 36)
    val assistantUserId = varchar("assistant_user_id", 36).index()
    val channel = varchar("channel", 32)
    val externalUserId = varchar("external_user_id", 128)
    val title = varchar("title", 120)
    val prompt = text("prompt")
    val scheduleKind = varchar("schedule_kind", 16)
    val timezone = varchar("timezone", 64)
    val timeOfDay = varchar("time_of_day", 5).nullable()
    val daysOfWeek = text("days_of_week").nullable()
    val dayOfMonth = integer("day_of_month").nullable()
    val intervalMinutes = integer("interval_minutes").nullable()
    val runAt = long("run_at").nullable()
    val notifyMode = varchar("notify_mode", 16).default("ALWAYS")
    val executionMode = varchar("execution_mode", 16).default("PROMPT")
    val pipelineJson = text("pipeline_json").nullable()
    val status = varchar("status", 16).index()
    val nextRunAt = long("next_run_at").nullable().index()
    val lastRunAt = long("last_run_at").nullable()
    val lastStatus = varchar("last_status", 16).nullable()
    val lastError = text("last_error").nullable()
    val consecutiveFailures = integer("consecutive_failures").default(0)
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, status, nextRunAt)
    }
}
