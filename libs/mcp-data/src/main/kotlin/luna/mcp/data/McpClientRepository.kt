package luna.mcp.data

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

class McpClientRepository(
    val sqlite: SqliteRuntime,
) {
    init {
        McpDatabase.initSchema(sqlite)
    }

    suspend fun createClient(record: McpClientRecord) {
        sqlite.write {
            McpClientsTable.insert {
                it[clientId] = record.clientId
                it[userId] = record.userId
                it[clientName] = record.clientName
                it[secretHash] = record.secretHash
                it[secretSalt] = record.secretSalt
                it[createdAt] = record.createdAt
                it[updatedAt] = record.updatedAt
            }
        }
    }

    suspend fun findByClientId(clientId: String): McpClientRecord? =
        sqlite.read {
            McpClientsTable
                .selectAll()
                .where { McpClientsTable.clientId eq clientId }
                .singleOrNull()
                ?.let { rowToClient(it) }
        }

    suspend fun findByUserId(userId: String): McpClientRecord? =
        sqlite.read {
            McpClientsTable
                .selectAll()
                .where { McpClientsTable.userId eq userId }
                .singleOrNull()
                ?.let { rowToClient(it) }
        }

    suspend fun listAllClients(): List<McpClientRecord> =
        sqlite.read {
            McpClientsTable
                .selectAll()
                .orderBy(McpClientsTable.createdAt)
                .map { rowToClient(it) }
        }

    suspend fun updateSecret(
        clientId: String,
        newHash: String,
        newSalt: String,
        updatedAt: Long,
    ): Boolean =
        sqlite.write {
            val updated =
                McpClientsTable.update({ McpClientsTable.clientId eq clientId }) {
                    it[secretHash] = newHash
                    it[secretSalt] = newSalt
                    it[McpClientsTable.updatedAt] = updatedAt
                }
            updated > 0
        }

    suspend fun deleteClient(clientId: String): Boolean =
        sqlite.write {
            val deleted =
                McpClientsTable.deleteWhere {
                    McpClientsTable.clientId eq clientId
                }
            deleted > 0
        }

    private fun rowToClient(row: ResultRow): McpClientRecord =
        McpClientRecord(
            clientId = row[McpClientsTable.clientId],
            userId = row[McpClientsTable.userId],
            clientName = row[McpClientsTable.clientName],
            secretHash = row[McpClientsTable.secretHash],
            secretSalt = row[McpClientsTable.secretSalt],
            createdAt = row[McpClientsTable.createdAt],
            updatedAt = row[McpClientsTable.updatedAt],
        )

    companion object {
        fun create(dbPath: String = ".data/luna.db"): McpClientRepository {
            val sqlite = McpDatabase.connect(dbPath)
            return McpClientRepository(sqlite)
        }
    }
}
