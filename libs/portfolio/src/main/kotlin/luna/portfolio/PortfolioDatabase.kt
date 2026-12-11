package luna.portfolio

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.SchemaUtils

object PortfolioDatabase {
    fun connect(dbPath: String = ".data/portfolio.db"): SqliteRuntime {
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
            SchemaUtils.createMissingTablesAndColumns(PortfolioTradesTable)
        }
    }
}
