package luna.sqlite

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SqliteRuntimeTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `config rejects invalid bounds`() {
        assertFailsWith<IllegalArgumentException> {
            SqliteConfig(dbPath = "   ")
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteConfig(dbPath = tempDir.resolve("a.db").toString(), maxReaders = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteConfig(dbPath = tempDir.resolve("a.db").toString(), busyTimeoutMs = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteConfig(dbPath = tempDir.resolve("a.db").toString(), cacheSizeKb = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteConfig(dbPath = tempDir.resolve("a.db").toString(), mmapSizeBytes = -1L)
        }
    }

    @Test
    fun `open applies WAL PRAGMAs once and reuses physical connections across transactions`() {
        val dbPath = tempDir.resolve("reuse.db").toString()
        val missingVec = tempDir.resolve("missing-vec0.so").toString()

        SqliteRuntime.open(SqliteConfig(dbPath = dbPath, maxReaders = 2, vecExtensionPath = missingVec)).use { runtime ->
            assertEquals(1, runtime.writerPhysicalConnectionCount())
            assertEquals(0, runtime.readerPhysicalConnectionCount())

            var writerConn1: Any? = null
            var writerConn2: Any? = null
            runtime.writeBlocking {
                writerConn1 = jdbcConnection().unwrap(org.sqlite.SQLiteConnection::class.java)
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
                exec("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT NOT NULL);")
                exec("INSERT INTO items (id, name) VALUES (1, 'alpha');")
            }

            runtime.writeBlocking {
                writerConn2 = jdbcConnection().unwrap(org.sqlite.SQLiteConnection::class.java)
                exec("INSERT INTO items (id, name) VALUES (2, 'beta');")
            }

            assertSame(writerConn1, writerConn2, "Sequential writes should reuse the same physical writer connection")
            assertEquals(1, runtime.writerPhysicalConnectionCount())

            var readerConn1: Any? = null
            var readerConn2: Any? = null
            val names1 =
                runtime.readBlocking {
                    readerConn1 = jdbcConnection().unwrap(org.sqlite.SQLiteConnection::class.java)
                    exec("PRAGMA query_only;") { rs ->
                        rs.next()
                        assertEquals(1, rs.getInt(1))
                    }
                    buildList {
                        exec("SELECT name FROM items ORDER BY id;") { rs ->
                            while (rs.next()) add(rs.getString(1))
                        }
                    }
                }
            val names2 =
                runtime.readBlocking {
                    readerConn2 = jdbcConnection().unwrap(org.sqlite.SQLiteConnection::class.java)
                    buildList {
                        exec("SELECT name FROM items ORDER BY id;") { rs ->
                            while (rs.next()) add(rs.getString(1))
                        }
                    }
                }

            assertEquals(listOf("alpha", "beta"), names1)
            assertEquals(listOf("alpha", "beta"), names2)
            assertSame(readerConn1, readerConn2, "Sequential reads should reuse the same physical reader connection")
            assertEquals(1, runtime.readerPhysicalConnectionCount())
        }
    }

    @Test
    fun `missing or invalid vec0 extension fails open and logs warning once per runtime`() {
        val logger = LoggerFactory.getLogger(SqliteRuntime::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val missingVec = tempDir.resolve("missing-vec0.so").toString()
            SqliteRuntime
                .open(
                    dbPath = tempDir.resolve("vec-missing.db").toString(),
                    vecExtensionPath = missingVec,
                ).use { runtime ->
                    runtime.writeBlocking { exec("CREATE TABLE t (id INTEGER PRIMARY KEY);") }
                    runtime.readBlocking { exec("SELECT COUNT(*) FROM t;") { rs -> rs.next() } }
                }

            val missingWarns = appender.list.filter { it.level == Level.WARN && it.formattedMessage.contains(missingVec) }
            assertEquals(1, missingWarns.size, "Missing vec0 warning should emit once across writer and reader connections")

            appender.list.clear()
            val invalidVecFile = tempDir.resolve("corrupt-vec0.so")
            Files.writeString(invalidVecFile, "not a shared library")
            SqliteRuntime
                .open(
                    dbPath = tempDir.resolve("vec-invalid.db").toString(),
                    vecExtensionPath = invalidVecFile.toString(),
                ).use { runtime ->
                    runtime.writeBlocking { exec("CREATE TABLE t (id INTEGER PRIMARY KEY);") }
                    runtime.readBlocking { exec("SELECT COUNT(*) FROM t;") { rs -> rs.next() } }
                }

            val invalidWarns =
                appender.list.filter {
                    it.level == Level.WARN && it.formattedMessage.contains(invalidVecFile.toString())
                }
            assertEquals(1, invalidWarns.size, "Failed vec0 load warning should emit once per runtime")
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `reader pool rejects write statements via query_only`() {
        val dbPath = tempDir.resolve("readonly.db").toString()
        SqliteRuntime.open(dbPath = dbPath).use { runtime ->
            runtime.writeBlocking {
                exec("CREATE TABLE notes (id INTEGER PRIMARY KEY, body TEXT);")
            }
            assertThrows<Exception> {
                runtime.readBlocking {
                    exec("INSERT INTO notes (id, body) VALUES (1, 'should-fail');")
                }
            }
        }
    }

    @Test
    fun `suspend read and write offload off caller thread and serialize concurrent writers`() =
        runBlocking {
            val dbPath = tempDir.resolve("async.db").toString()
            val callerDispatcher =
                Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "caller-loop-thread") }.asCoroutineDispatcher()
            try {
                SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                    runtime.write {
                        exec("CREATE TABLE counters (id INTEGER PRIMARY KEY AUTOINCREMENT, v INTEGER NOT NULL);")
                    }

                    val ioWriteThread =
                        withContext(callerDispatcher) {
                            runtime.write {
                                exec("INSERT INTO counters (v) VALUES (0);")
                                Thread.currentThread().name
                            }
                        }
                    val ioReadThread =
                        withContext(callerDispatcher) {
                            runtime.read {
                                Thread.currentThread().name
                            }
                        }

                    assertNotEquals("caller-loop-thread", ioWriteThread)
                    assertNotEquals("caller-loop-thread", ioReadThread)

                    // Concurrent writes across many coroutines must serialize cleanly without SQLITE_BUSY
                    val jobs =
                        (1..25).map { i ->
                            async(Dispatchers.Default) {
                                runtime.write {
                                    exec("INSERT INTO counters (v) VALUES ($i);")
                                }
                            }
                        }
                    jobs.awaitAll()

                    val count =
                        runtime.read {
                            var total = 0
                            exec("SELECT COUNT(*) FROM counters;") { rs ->
                                if (rs.next()) total = rs.getInt(1)
                            }
                            total
                        }
                    assertEquals(26, count)
                }
            } finally {
                callerDispatcher.close()
            }
        }

    @Test
    fun `parallel readers are bounded by maxReaders`() =
        runBlocking {
            val dbPath = tempDir.resolve("bounded-readers.db").toString()
            SqliteRuntime.open(SqliteConfig(dbPath = dbPath, maxReaders = 2)).use { runtime ->
                runtime.write {
                    exec("CREATE TABLE t (id INTEGER PRIMARY KEY);")
                    exec("INSERT INTO t (id) VALUES (1);")
                }

                val twoReadersActive = CountDownLatch(2)
                val releaseReaders = CountDownLatch(1)
                val readers =
                    (1..2).map {
                        async(Dispatchers.Default) {
                            runtime.read {
                                twoReadersActive.countDown()
                                assertTrue(
                                    releaseReaders.await(5, TimeUnit.SECONDS),
                                    "Readers should be released within timeout",
                                )
                                exec("SELECT id FROM t;") { rs -> rs.next() }
                            }
                        }
                    }
                assertTrue(
                    twoReadersActive.await(5, TimeUnit.SECONDS),
                    "Both reader connections should run concurrently",
                )
                assertEquals(2, runtime.readerPhysicalConnectionCount())
                releaseReaders.countDown()
                readers.awaitAll()
            }
        }

    @Test
    fun `in-memory sqlite shares writer connection so reads see written tables`() =
        runBlocking {
            SqliteRuntime.open(dbPath = ":memory:").use { runtime ->
                runtime.write {
                    exec("CREATE TABLE mem_items (id INTEGER PRIMARY KEY, label TEXT);")
                    exec("INSERT INTO mem_items (id, label) VALUES (1, 'in-memory');")
                }
                val label =
                    runtime.read {
                        var value: String? = null
                        exec("SELECT label FROM mem_items WHERE id = 1;") { rs ->
                            if (rs.next()) value = rs.getString(1)
                        }
                        value
                    }
                assertEquals("in-memory", label)
            }
        }

    @Test
    fun `shutdown closes physical connections and rejects subsequent operations`() {
        val dbPath = tempDir.resolve("shutdown.db").toString()
        val runtime = SqliteRuntime.open(dbPath = dbPath)
        runtime.writeBlocking {
            exec("CREATE TABLE s (id INTEGER PRIMARY KEY);")
        }
        runtime.readBlocking {
            exec("SELECT COUNT(*) FROM s;") { rs -> rs.next() }
        }
        assertFalse(runtime.isClosed, "Runtime should be open before shutdown")

        runtime.shutdown()
        assertTrue(runtime.isClosed, "Runtime should report closed after shutdown")
        // Idempotent second shutdown
        runtime.shutdown()

        assertThrows<IllegalStateException> {
            runtime.writeBlocking { exec("SELECT 1;") }
        }
        assertThrows<IllegalStateException> {
            runtime.readBlocking { exec("SELECT 1;") }
        }
    }

    @Test
    fun `fromDatabase adapts external H2 database cleanly`() =
        runBlocking {
            val db =
                Database.connect(
                    "jdbc:h2:mem:sqlite_runtime_adapter_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                    driver = "org.h2.Driver",
                )
            SqliteRuntime.fromDatabase(db).use { runtime ->
                runtime.write {
                    exec("CREATE TABLE demo (id INT PRIMARY KEY, label VARCHAR(64));")
                    exec("INSERT INTO demo (id, label) VALUES (1, 'ok');")
                }
                val label =
                    runtime.read {
                        var value: String? = null
                        exec("SELECT label FROM demo WHERE id = 1;") { rs ->
                            if (rs.next()) value = rs.getString(1)
                        }
                        value
                    }
                assertEquals("ok", label)
            }
        }
}
