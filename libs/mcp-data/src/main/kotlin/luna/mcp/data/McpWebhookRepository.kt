package luna.mcp.data

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll

class McpWebhookRepository(
    val sqlite: SqliteRuntime,
) {
    init {
        McpDatabase.initSchema(sqlite)
    }

    suspend fun addWebhook(record: McpWebhookRecord) {
        sqlite.write {
            McpWebhooksTable.insert {
                it[id] = record.id
                it[clientId] = record.clientId
                it[tag] = record.tag
                it[guildId] = record.guildId
                it[channelId] = record.channelId
                it[webhookUrl] = record.webhookUrl
                it[isAutoProvisioned] = record.isAutoProvisioned
                it[createdAt] = record.createdAt
            }
        }
    }

    suspend fun findByClientAndTag(
        clientId: String,
        tag: String,
    ): McpWebhookRecord? =
        sqlite.read {
            McpWebhooksTable
                .selectAll()
                .where {
                    (McpWebhooksTable.clientId eq clientId) and
                        (McpWebhooksTable.tag eq tag)
                }.singleOrNull()
                ?.let { rowToWebhook(it) }
        }

    suspend fun listByClientId(clientId: String): List<McpWebhookRecord> =
        sqlite.read {
            McpWebhooksTable
                .selectAll()
                .where { McpWebhooksTable.clientId eq clientId }
                .orderBy(McpWebhooksTable.createdAt)
                .map { rowToWebhook(it) }
        }

    suspend fun removeByTag(
        clientId: String,
        tag: String,
    ): Boolean =
        sqlite.write {
            val deleted =
                McpWebhooksTable.deleteWhere {
                    (McpWebhooksTable.clientId eq clientId) and
                        (McpWebhooksTable.tag eq tag)
                }
            deleted > 0
        }

    suspend fun deleteByClientId(clientId: String): Int =
        sqlite.write {
            McpWebhooksTable.deleteWhere {
                McpWebhooksTable.clientId eq clientId
            }
        }

    suspend fun getAllWebhooks(): List<McpWebhookRecord> =
        sqlite.read {
            McpWebhooksTable
                .selectAll()
                .orderBy(McpWebhooksTable.createdAt)
                .map { rowToWebhook(it) }
        }

    private fun rowToWebhook(row: ResultRow): McpWebhookRecord =
        McpWebhookRecord(
            id = row[McpWebhooksTable.id],
            clientId = row[McpWebhooksTable.clientId],
            tag = row[McpWebhooksTable.tag],
            guildId = row[McpWebhooksTable.guildId],
            channelId = row[McpWebhooksTable.channelId],
            webhookUrl = row[McpWebhooksTable.webhookUrl],
            isAutoProvisioned = row[McpWebhooksTable.isAutoProvisioned],
            createdAt = row[McpWebhooksTable.createdAt],
        )

    companion object {
        fun create(dbPath: String = ".data/luna.db"): McpWebhookRepository {
            val sqlite = McpDatabase.connect(dbPath)
            return McpWebhookRepository(sqlite)
        }
    }
}
