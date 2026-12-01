package luna.factory.storage

import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FactoryGameDatabaseTest {
    @Test
    fun `opens isolated sqlite database in WAL mode and creates parent directories`(
        @TempDir tempDir: Path,
    ) {
        val dbPath = tempDir.resolve("nested/factory-game.db")
        val db = FactoryGameDatabase.open(dbPath)

        assertTrue(Files.exists(dbPath), "SQLite database file should be created on disk")
        val journalMode =
            transaction(db) {
                exec("PRAGMA journal_mode;") { rs ->
                    if (rs.next()) rs.getString(1) else null
                }
            }
        assertEquals("wal", journalMode?.lowercase())
    }
}
