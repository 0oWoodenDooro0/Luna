package luna.preview

import dev.socialpeek.model.Platform
import kotlinx.coroutines.runBlocking
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewSettingsStorageTest {
    @TempDir
    lateinit var tempDir: Path

    private fun createTestRuntime(): SqliteRuntime =
        SqliteRuntime.fromDatabase(
            Database.connect("jdbc:h2:mem:test_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;", driver = "org.h2.Driver"),
        )

    @Test
    fun `test cleanUrlEnabled default and toggling`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = PreviewSettingsStorage(runtime)
            val guildId = "guild_123"

            // Default should be true
            assertTrue(storage.isCleanUrlEnabled(guildId))

            // Set to false
            storage.setCleanUrlEnabled(guildId, false)
            assertFalse(storage.isCleanUrlEnabled(guildId))

            // Set back to true
            storage.setCleanUrlEnabled(guildId, true)
            assertTrue(storage.isCleanUrlEnabled(guildId))
        }

    @Test
    fun `test webhookReplaceEnabled default and toggling`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = PreviewSettingsStorage(runtime)
            val guildId = "guild_webhook_123"

            // Default should be true
            assertTrue(storage.isWebhookReplaceEnabled(guildId))

            // Set to false
            storage.setWebhookReplaceEnabled(guildId, false)
            assertFalse(storage.isWebhookReplaceEnabled(guildId))

            // Set back to true
            storage.setWebhookReplaceEnabled(guildId, true)
            assertTrue(storage.isWebhookReplaceEnabled(guildId))
        }

    @Test
    fun `test platform toggle and clean url persistence together`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = PreviewSettingsStorage(runtime)
            val guildId = "guild_456"

            storage.setPlatformEnabled(guildId, Platform.X, false)
            assertFalse(storage.isPlatformEnabled(guildId, Platform.X))
            assertTrue(storage.isPlatformEnabled(guildId, Platform.BILIBILI))
            assertTrue(storage.isCleanUrlEnabled(guildId))
            assertTrue(storage.isWebhookReplaceEnabled(guildId))

            storage.setCleanUrlEnabled(guildId, false)
            assertFalse(storage.isCleanUrlEnabled(guildId))
            assertFalse(storage.isPlatformEnabled(guildId, Platform.X))
            assertTrue(storage.isWebhookReplaceEnabled(guildId))

            storage.setWebhookReplaceEnabled(guildId, false)
            assertFalse(storage.isWebhookReplaceEnabled(guildId))
            assertFalse(storage.isCleanUrlEnabled(guildId))
            assertFalse(storage.isPlatformEnabled(guildId, Platform.X))

            storage.setPlatformEnabled(guildId, Platform.X, true)
            assertTrue(storage.isPlatformEnabled(guildId, Platform.X))
            assertFalse(storage.isCleanUrlEnabled(guildId))
            assertFalse(storage.isWebhookReplaceEnabled(guildId))
        }

    @Test
    fun `test guild enabled total toggle`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = PreviewSettingsStorage(runtime)
            val guildId = "guild_789"

            assertTrue(storage.isGuildEnabled(guildId))
            storage.setGuildEnabled(guildId, false)
            assertFalse(storage.isGuildEnabled(guildId))
            assertEquals(false, storage.isPlatformEnabled(guildId, Platform.YOUTUBE))

            storage.setGuildEnabled(guildId, true)
            assertTrue(storage.isGuildEnabled(guildId))
            assertTrue(storage.isPlatformEnabled(guildId, Platform.YOUTUBE))
        }

    @Test
    fun `file-backed SQLite WAL runtime supports reads via query-only pool and rejects operations after shutdown`(): Unit =
        runBlocking {
            val dbPath = tempDir.resolve("preview-settings.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val storage = PreviewSettingsStorage(runtime)
                val guildId = "guild_wal_1"

                assertTrue(storage.isGuildEnabled(guildId), "Default guild setting should be enabled")
                assertEquals(emptySet(), storage.getDisabledPlatforms(guildId))

                storage.setPlatformEnabled(guildId, Platform.X, false)
                storage.setCleanUrlEnabled(guildId, false)
                storage.setWebhookReplaceEnabled(guildId, false)

                assertEquals(setOf(Platform.X), storage.getDisabledPlatforms(guildId))
                assertFalse(storage.isPlatformEnabled(guildId, Platform.X), "Disabled platform should be reported false")
                assertFalse(storage.isCleanUrlEnabled(guildId), "Clean URL setting should persist as false")
                assertFalse(storage.isWebhookReplaceEnabled(guildId), "Webhook replace setting should persist as false")

                runtime.shutdown()

                assertFailsWith<IllegalStateException> {
                    storage.isGuildEnabled(guildId)
                }
                assertFailsWith<IllegalStateException> {
                    storage.setGuildEnabled(guildId, false)
                }
            }
        }
}
