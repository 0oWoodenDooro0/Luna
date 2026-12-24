package luna.preview

import dev.socialpeek.model.Platform
import kotlinx.coroutines.runBlocking
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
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
                    storage.getSettings(guildId)
                }
                assertFailsWith<IllegalStateException> {
                    storage.setGuildEnabled(guildId, false)
                }
            }
        }

    @Test
    fun `getSettings serves cached snapshot and ignores external database mutations`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = PreviewSettingsStorage(runtime)
            val guildId = "guild_cache_hit"

            val first = storage.getSettings(guildId)
            assertTrue(first.enabled, "Fresh guild should default to enabled")
            assertTrue(
                storage.cacheSize() >= 1,
                "Reading settings should populate the snapshot cache",
            )

            // Simulate an external writer mutating the row behind the storage cache.
            runtime.write {
                GuildPreviewSettingsTable.insert {
                    it[GuildPreviewSettingsTable.guildId] = guildId
                    it[GuildPreviewSettingsTable.enabled] = false
                    it[GuildPreviewSettingsTable.disabledPlatforms] = ""
                    it[GuildPreviewSettingsTable.cleanUrlEnabled] = true
                    it[GuildPreviewSettingsTable.webhookReplaceEnabled] = true
                }
            }

            val second = storage.getSettings(guildId)
            assertTrue(
                second.enabled,
                "Cache hit must serve the stored snapshot without re-querying the database",
            )
        }

    @Test
    fun `all setters write through to the cached snapshot immediately`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = PreviewSettingsStorage(runtime)
            val guildId = "guild_write_through"

            storage.getSettings(guildId)
            val sizeAfterPrime = storage.cacheSize()

            storage.setGuildEnabled(guildId, false)
            assertFalse(storage.getSettings(guildId).enabled, "setGuildEnabled must write through to cache")

            storage.setPlatformEnabled(guildId, Platform.X, false)
            assertTrue(
                storage.getSettings(guildId).disabledPlatforms.contains(Platform.X),
                "setPlatformEnabled must write through to cache",
            )

            storage.setCleanUrlEnabled(guildId, false)
            assertFalse(storage.getSettings(guildId).cleanUrlEnabled, "setCleanUrlEnabled must write through to cache")

            storage.setWebhookReplaceEnabled(guildId, false)
            assertFalse(
                storage.getSettings(guildId).webhookReplaceEnabled,
                "setWebhookReplaceEnabled must write through to cache",
            )

            assertTrue(
                storage.cacheSize() <= sizeAfterPrime,
                "Setters must update the existing cache entry instead of growing the cache",
            )
        }

    @Test
    fun `settings cache stays bounded at MAX_CACHE_ENTRIES`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = PreviewSettingsStorage(runtime)

            repeat(PreviewSettingsStorage.MAX_CACHE_ENTRIES + 50) {
                storage.getSettings("guild_bound_$it")
            }

            assertTrue(
                storage.cacheSize() <= PreviewSettingsStorage.MAX_CACHE_ENTRIES,
                "Snapshot cache must evict eldest entries beyond ${PreviewSettingsStorage.MAX_CACHE_ENTRIES}",
            )
        }
}
