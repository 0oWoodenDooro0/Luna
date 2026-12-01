package luna.factory.storage

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

/**
 * Isolated SQLite persistence boundary for Factory Game (`./.data/factory-game.db`),
 * decoupled from Luna's shared `luna.db` to prevent write-lock contention.
 */
object FactoryGameDatabase {
    const val DEFAULT_DB_FILENAME: String = "factory-game.db"

    @Volatile
    private var inMemoryAnchor: Connection? = null

    fun open(dbPath: Path): Database {
        val normalized = dbPath.toAbsolutePath().normalize()
        normalized.parent?.let { Files.createDirectories(it) }
        return connectSqlite("jdbc:sqlite:$normalized")
    }

    fun openInMemory(name: String = "factory_game_test"): Database {
        val url = "jdbc:sqlite:file:$name?mode=memory&cache=shared"
        inMemoryAnchor?.runCatching { close() }
        inMemoryAnchor = DriverManager.getConnection(url)
        return connectSqlite(url)
    }

    private fun connectSqlite(url: String): Database {
        val db =
            Database.connect(
                url = url,
                driver = "org.sqlite.JDBC",
                setupConnection = { connection ->
                    connection.createStatement().use { stmt ->
                        stmt.execute("PRAGMA journal_mode=WAL;")
                        stmt.execute("PRAGMA busy_timeout=5000;")
                        stmt.execute("PRAGMA foreign_keys=ON;")
                    }
                },
            )
        TransactionManager.managerFor(db)?.defaultIsolationLevel = Connection.TRANSACTION_SERIALIZABLE
        transaction(db) {
            exec("SELECT 1;")
        }
        return db
    }
}
