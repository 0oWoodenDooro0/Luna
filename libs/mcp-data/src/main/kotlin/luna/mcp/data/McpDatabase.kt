package luna.mcp.data

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.SchemaUtils

object McpDatabase {
    fun connect(dbPath: String = ".data/luna.db"): SqliteRuntime {
        val sqlite = SqliteRuntime.open(dbPath = dbPath)
        try {
            initSchema(sqlite)
        } catch (t: Throwable) {
            runCatching { sqlite.close() }
            throw t
        }
        return sqlite
    }

    fun initSchema(sqlite: SqliteRuntime) {
        sqlite.writeBlocking {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(McpClientsTable, McpWebhooksTable)
        }
    }
}
