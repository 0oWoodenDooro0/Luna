package luna.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LunaHostDatabaseTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `initSqliteRuntime configures memory-bounded SQLite PRAGMAs and fails open when vec0 is missing`() =
        runBlocking {
            val dbPath = tempDir.resolve("test-luna.db").toString()
            val missingVecPath = tempDir.resolve("missing-vec0.so").toString()

            LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = missingVecPath).use { runtime ->
                runtime.write {
                    exec("PRAGMA journal_mode;") { rs ->
                        rs.next()
                        assertEquals("wal", rs.getString(1).lowercase())
                    }
                    exec("PRAGMA busy_timeout;") { rs ->
                        rs.next()
                        assertEquals(5000, rs.getInt(1))
                    }
                    exec("PRAGMA cache_size;") { rs ->
                        rs.next()
                        assertEquals(-8000, rs.getInt(1))
                    }
                    exec("PRAGMA mmap_size;") { rs ->
                        rs.next()
                        assertEquals(0L, rs.getLong(1))
                    }
                    exec("PRAGMA synchronous;") { rs ->
                        rs.next()
                        assertEquals(1, rs.getInt(1))
                    }
                }
                assertFalse(runtime.isClosed, "Runtime should remain open inside use block")
            }
        }

    @Test
    fun `shutdown preserves caller-supplied SqliteRuntime`() =
        runBlocking {
            val dbPath = tempDir.resolve("host-managed.db").toString()
            val missingVecPath = tempDir.resolve("missing-vec0.so").toString()
            val runtime = LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = missingVecPath)
            val host =
                LunaHost(
                    customConfig =
                        mapOf(
                            "DISCORD_TOKEN" to "test-token",
                            "DISCORD_CLIENT_ID" to "test-client-id",
                            "DISCORD_CLIENT_SECRET" to "test-client-secret",
                            "PORT" to 18082,
                        ),
                    customSqliteRuntime = runtime,
                )
            assertEquals(runtime, host.sqliteRuntime)
            host.shutdown()
            assertFalse(runtime.isClosed, "Caller-supplied customSqliteRuntime should not be closed by LunaHost.shutdown")
            runtime.shutdown()
            assertTrue(runtime.isClosed, "Explicit shutdown should close runtime")
        }
}
