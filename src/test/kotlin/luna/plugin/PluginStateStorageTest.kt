package luna.plugin

import kotlinx.coroutines.test.runTest
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginStateStorageTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `unrecorded plugins default to disabled`() =
        runTest {
            val dbPath = tempDir.resolve("plugin-state-default.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val storage = PluginStateStorage(runtime)
                assertFalse(storage.isEnabled("chatter"), "Unrecorded plugin must default to disabled")
                assertNull(storage.getState("chatter"))
                assertEquals(emptyMap(), storage.getAllStates())
            }
        }

    @Test
    fun `persists plugin toggle state across SQLite restarts and normalizes plugin names`() =
        runTest {
            val dbPath = tempDir.resolve("plugin-state-persist.db").toString()
            val t1 = Instant.parse("2026-06-01T10:00:00Z")
            val t2 = Instant.parse("2026-06-01T11:30:00Z")

            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val storage = PluginStateStorage(runtime, clock = Clock.fixed(t1, ZoneOffset.UTC))
                val enabledRecord = storage.setEnabled(" Social-Preview ", enabled = true, updatedBy = "111111111111111111")
                assertEquals("social-preview", enabledRecord.pluginName)
                assertTrue(enabledRecord.enabled, "Record must reflect enabled=true")
                assertEquals(t1.toEpochMilli(), enabledRecord.updatedAtEpochMs)
                assertEquals("111111111111111111", enabledRecord.updatedBy)
                assertTrue(storage.isEnabled("social-preview"), "Enabled plugin must return true")
                assertTrue(storage.isEnabled("SOCIAL-PREVIEW"), "Lookup must be case-insensitive")
            }

            // Reopen DB to prove durability across process restarts
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val storage = PluginStateStorage(runtime, clock = Clock.fixed(t2, ZoneOffset.UTC))
                assertTrue(storage.isEnabled("social-preview"), "Persisted enabled state must survive restart")
                val loaded = storage.getState("social-preview")
                assertNotNull(loaded)
                assertEquals(t1.toEpochMilli(), loaded.updatedAtEpochMs)
                assertEquals("111111111111111111", loaded.updatedBy)

                val disabledRecord = storage.setEnabled("social-preview", enabled = false, updatedBy = "222222222222222222")
                assertFalse(disabledRecord.enabled, "Updated record must reflect enabled=false")
                assertEquals(t2.toEpochMilli(), disabledRecord.updatedAtEpochMs)
                assertEquals("222222222222222222", disabledRecord.updatedBy)
                assertFalse(storage.isEnabled("social-preview"), "Disabled plugin must return false")
                assertEquals(mapOf("social-preview" to disabledRecord), storage.getAllStates())
            }
        }

    @Test
    fun `rejects blank plugin name`() =
        runTest {
            val dbPath = tempDir.resolve("plugin-state-blank.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val storage = PluginStateStorage(runtime)
                assertThrows<IllegalArgumentException> {
                    storage.setEnabled("   ", enabled = true, updatedBy = "111111111111111111")
                }
            }
        }
}
