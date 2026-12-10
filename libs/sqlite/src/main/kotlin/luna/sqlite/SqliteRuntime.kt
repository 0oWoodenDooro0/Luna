package luna.sqlite

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import org.sqlite.SQLiteConfig
import java.io.Closeable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Extracts the raw JDBC [Connection] from an active Exposed [JdbcTransaction].
 */
fun JdbcTransaction.jdbcConnection(): Connection = connection.connection as Connection

/**
 * Shared SQLite persistence execution boundary owning bounded WAL connection pooling,
 * one-time PRAGMA and native extension initialization, [Dispatchers.IO] offloading,
 * in-process write serialization, and graceful shutdown.
 */
class SqliteRuntime private constructor(
    private val writerDatabase: Database,
    private val readerDatabaseProvider: () -> Database,
    private val writerPool: SqliteConnectionPool?,
    private val readerPool: SqliteConnectionPool?,
    private val ioDispatcher: CoroutineDispatcher,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val writeMutex = Mutex()
    private val lazyReaderDatabase: Database by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        readerDatabaseProvider()
    }

    val isClosed: Boolean
        get() = closed.get()

    /**
     * Transitional writer [Database] accessor used during expand-contract migration (#341).
     */
    val underlyingDatabase: Database
        get() = writerDatabase

    /**
     * Executes a read-only transaction off the caller dispatcher on [ioDispatcher].
     * Uses the bounded WAL reader pool when backed by a file-based SQLite database.
     */
    suspend fun <T> read(block: JdbcTransaction.() -> T): T {
        ensureOpen()
        return withContext(ioDispatcher) {
            readBlocking(block)
        }
    }

    /**
     * Executes a serialized read-write transaction off the caller dispatcher on [ioDispatcher].
     * Acquires [writeMutex] before dispatching so contending coroutines suspend without consuming IO threads.
     */
    suspend fun <T> write(block: JdbcTransaction.() -> T): T {
        ensureOpen()
        return writeMutex.withLock {
            withContext(ioDispatcher) {
                writeBlocking(block)
            }
        }
    }

    /**
     * Synchronous read transaction for initialization or non-coroutine bridges.
     */
    fun <T> readBlocking(block: JdbcTransaction.() -> T): T {
        ensureOpen()
        return transaction(lazyReaderDatabase) {
            block()
        }
    }

    /**
     * Synchronous serialized write transaction for schema initialization or non-coroutine bridges.
     */
    fun <T> writeBlocking(block: JdbcTransaction.() -> T): T {
        ensureOpen()
        return transaction(writerDatabase) {
            block()
        }
    }

    /**
     * Gracefully drains active checkouts, runs best-effort `PRAGMA optimize` on the writer connection,
     * and closes all managed physical SQLite connections. Idempotent.
     */
    fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        readerPool?.shutdown()
        writerPool?.shutdown()
    }

    override fun close() {
        shutdown()
    }

    internal fun writerPhysicalConnectionCount(): Int = writerPool?.physicalConnectionCount() ?: 0

    internal fun readerPhysicalConnectionCount(): Int = readerPool?.physicalConnectionCount() ?: 0

    private fun ensureOpen() {
        check(!closed.get()) { "SqliteRuntime is already closed" }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(SqliteRuntime::class.java)

        fun open(
            config: SqliteConfig,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): SqliteRuntime {
            if (!config.isInMemory) {
                File(config.dbPath).parentFile?.mkdirs()
            }

            val warnedVecUnavailable = AtomicBoolean(false)
            val writerPool =
                SqliteConnectionPool(
                    poolName = "sqlite-writer(${config.dbPath})",
                    maxConnections = 1,
                    connectionFactory = {
                        createSqliteConnection(
                            config = config,
                            readOnly = false,
                            warnedVecUnavailable = warnedVecUnavailable,
                        )
                    },
                    onBeforeClose = { conn ->
                        conn.createStatement().use { stmt ->
                            stmt.execute("PRAGMA optimize;")
                        }
                    },
                )

            // Eagerly establish the single writer connection so WAL mode is active before any reader connects.
            writerPool.getConnection().use { /* initial connection warm-up */ }
            val writerDatabase = Database.connect(datasource = writerPool)

            if (config.isInMemory) {
                return SqliteRuntime(
                    writerDatabase = writerDatabase,
                    readerDatabaseProvider = { writerDatabase },
                    writerPool = writerPool,
                    readerPool = null,
                    ioDispatcher = ioDispatcher,
                )
            }

            val readerPool =
                SqliteConnectionPool(
                    poolName = "sqlite-reader(${config.dbPath})",
                    maxConnections = config.maxReaders,
                    connectionFactory = {
                        createSqliteConnection(
                            config = config,
                            readOnly = true,
                            warnedVecUnavailable = warnedVecUnavailable,
                        )
                    },
                )

            return SqliteRuntime(
                writerDatabase = writerDatabase,
                readerDatabaseProvider = { Database.connect(datasource = readerPool) },
                writerPool = writerPool,
                readerPool = readerPool,
                ioDispatcher = ioDispatcher,
            )
        }

        fun open(
            dbPath: String,
            vecExtensionPath: String? = null,
            maxReaders: Int = SqliteConfig.DEFAULT_MAX_READERS,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): SqliteRuntime =
            open(
                config =
                    SqliteConfig(
                        dbPath = dbPath,
                        maxReaders = maxReaders,
                        vecExtensionPath = vecExtensionPath,
                    ),
                ioDispatcher = ioDispatcher,
            )

        /**
         * Adapts an externally managed Exposed [Database] (such as an in-memory H2 test database)
         * into the [SqliteRuntime] execution seam without altering its connection lifecycle.
         */
        fun fromDatabase(
            database: Database,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): SqliteRuntime =
            SqliteRuntime(
                writerDatabase = database,
                readerDatabaseProvider = { database },
                writerPool = null,
                readerPool = null,
                ioDispatcher = ioDispatcher,
            )

        private fun createSqliteConnection(
            config: SqliteConfig,
            readOnly: Boolean,
            warnedVecUnavailable: AtomicBoolean,
        ): Connection {
            val enableVec = !config.vecExtensionPath.isNullOrBlank()
            val sqliteConfig =
                SQLiteConfig().apply {
                    if (enableVec) {
                        enableLoadExtension(true)
                    }
                    if (!readOnly) {
                        setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
                    }
                }

            val url = "jdbc:sqlite:${config.dbPath}"
            val connection = DriverManager.getConnection(url, sqliteConfig.toProperties())
            try {
                connection.createStatement().use { stmt ->
                    if (!readOnly) {
                        stmt.execute("PRAGMA journal_mode=WAL;")
                    }
                    stmt.execute("PRAGMA busy_timeout=${config.busyTimeoutMs};")
                    stmt.execute("PRAGMA cache_size=-${config.cacheSizeKb};")
                    stmt.execute("PRAGMA mmap_size=${config.mmapSizeBytes};")
                    stmt.execute("PRAGMA synchronous=NORMAL;")
                    if (readOnly) {
                        stmt.execute("PRAGMA query_only=ON;")
                    }
                }
                if (enableVec) {
                    loadSqliteVecExtensionFailOpen(connection, config.vecExtensionPath, warnedVecUnavailable)
                }
            } catch (t: Throwable) {
                runCatching { connection.close() }
                throw t
            }
            return connection
        }

        private fun loadSqliteVecExtensionFailOpen(
            connection: Connection,
            vecExtensionPath: String?,
            warnedVecUnavailable: AtomicBoolean,
        ) {
            val normalizedPath = vecExtensionPath?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val extFile = File(normalizedPath)
            if (!extFile.exists()) {
                if (warnedVecUnavailable.compareAndSet(false, true)) {
                    logger.warn(
                        "sqlite-vec extension not found at '{}'; continuing without native vector search (Fail-Open)",
                        normalizedPath,
                    )
                }
                return
            }
            runCatching {
                connection.prepareStatement("SELECT load_extension(?)").use { ps ->
                    ps.setString(1, extFile.absolutePath)
                    ps.execute()
                }
            }.onFailure { error ->
                if (warnedVecUnavailable.compareAndSet(false, true)) {
                    logger.warn(
                        "Failed to load sqlite-vec extension from '{}'; continuing without native vector search (Fail-Open): {}",
                        normalizedPath,
                        error.message,
                    )
                }
            }
        }
    }
}
