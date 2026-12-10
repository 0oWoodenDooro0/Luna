package luna.curtly.engine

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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CurtlyEngineTest {
    @TempDir
    lateinit var tempDir: Path

    private fun createTestRuntime(): SqliteRuntime =
        SqliteRuntime.fromDatabase(
            Database.connect(
                "jdbc:h2:mem:engine_test_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                driver = "org.h2.Driver",
            ),
        )

    @Test
    fun `UrlEntry detects expiration and max click bounds`() {
        val entry = UrlEntry("https://example.com", maxClicks = 2, clickCount = 1)
        assertFalse(entry.isExpired())

        val expiredClicks = entry.copy(clickCount = 2)
        assertTrue(expiredClicks.isExpired())

        val timeExpired = UrlEntry("https://example.com", expiresAt = 1000L)
        assertTrue(timeExpired.isExpired(now = 2000L))
        assertFalse(timeExpired.isExpired(now = 500L))
    }

    @Test
    fun `InMemoryUrlStorage and CurtlyService shorten and resolve urls with analytics`() =
        runBlocking {
            val storage = InMemoryUrlStorage()
            val service = CurtlyService(storage = storage, baseUrl = "https://luna.test/s/", enableAuditMode = true)

            val shortUrl =
                service.shorten(
                    longUrl = "example.com/docs",
                    customKey = "docs-custom",
                    ownerId = "owner-1",
                )
            assertEquals("https://luna.test/s/docs-custom", shortUrl)

            val resolved =
                service.resolve(
                    key = "docs-custom",
                    ip = "127.0.0.1",
                    userAgent = "Mozilla/5.0",
                    referer = "https://google.com",
                )
            assertEquals("https://example.com/docs", resolved)

            val analytics = service.getAnalytics("docs-custom")
            assertNotNull(analytics)
            assertEquals(1, analytics.totalClicks)
            assertEquals(1, analytics.topUserAgents["Mozilla/5.0"])
            assertEquals(1, analytics.topReferers["https://google.com"])
            assertEquals(1, analytics.topIps["127.0.0.1"])

            val ownerUrls = service.getByOwnerId("owner-1")
            assertEquals(1, ownerUrls.size)
            assertTrue(ownerUrls.containsKey("docs-custom"))
        }

    @Test
    fun `ExposedUrlStorage persists and queries url entries and click logs in relational database`() =
        runBlocking {
            val runtime = createTestRuntime()
            val storage = ExposedUrlStorage(sqlite = runtime, autoCreateTable = true)
            val service = CurtlyService(storage = storage, baseUrl = "https://luna.test/s/", enableAuditMode = true)

            val url = service.shorten(longUrl = "https://kotlinlang.org", ownerId = "dev-1")
            val key = url.substringAfterLast("/")

            val resolved = service.resolve(key, ip = "10.0.0.1")
            assertEquals("https://kotlinlang.org", resolved)

            val logs = storage.getClickLogs(key)
            assertEquals(1, logs.size)
            assertEquals("10.0.0.1", logs.first().ip)

            assertEquals(1, storage.countByOwnerId("dev-1"))
            assertTrue(storage.remove(key))
            assertNull(storage.get(key))
        }

    @Test
    fun `ExposedUrlStorage supports WAL reader pool queries and rejects operations after shutdown`(): Unit =
        runBlocking {
            val dbPath = tempDir.resolve("curtly-wal.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val storage = ExposedUrlStorage(sqlite = runtime, autoCreateTable = true)
                val service = CurtlyService(storage = storage, baseUrl = "https://luna.test/s/", enableAuditMode = true)

                val firstUrl = service.shorten(longUrl = "https://example.com/1", customKey = "wal-1", ownerId = "owner-wal")
                val secondUrl = service.shorten(longUrl = "https://example.com/2", customKey = "wal-2", ownerId = "owner-wal")
                assertEquals("https://luna.test/s/wal-1", firstUrl)
                assertEquals("https://luna.test/s/wal-2", secondUrl)

                assertEquals("https://example.com/1", service.resolve("wal-1", ip = "192.0.2.1"))
                assertEquals(2, service.getAll().size)
                assertEquals(2, service.getByOwnerId("owner-wal").size)
                assertEquals(2, service.countByOwnerId("owner-wal"))
                assertEquals(1, service.getAllClickLogs().size)
                assertEquals(2, service.getAllAnalytics().size)
                assertEquals(2, service.getAnalyticsByOwnerId("owner-wal").size)

                assertTrue(service.clearClickLogs("wal-1"), "Clearing click logs for wal-1 should return true")
                assertEquals(0, service.getClickLogs("wal-1").size)
                assertEquals(2, service.deleteByOwnerId("owner-wal"))
                assertEquals(0, service.getAll().size)

                runtime.shutdown()

                assertFailsWith<IllegalStateException> {
                    storage.get("wal-1")
                }
                assertFailsWith<IllegalStateException> {
                    storage.save("wal-3", "https://example.com/3")
                }
            }
        }

    @Test
    fun `CurtlyWebPage renders HTML shortener markup`() {
        val html = CurtlyWebPage.getHtml(apiEndpoint = "/api/shorten", title = "Test Shortener")
        assertTrue(html.contains("<title>Test Shortener</title>"))
        assertTrue(html.contains("id=\"shorten-form\""))
        assertTrue(html.contains("/api/shorten"))
    }
}
