package luna.sqlite

import org.slf4j.LoggerFactory
import java.io.PrintWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Lightweight, zero-dependency bounded JDBC [DataSource] tailored for SQLite WAL pooling.
 *
 * Physical connections are allocated lazily up to [maxConnections] and returned in LIFO order
 * so hot SQLite page caches remain warm across transactions without background housekeeper threads.
 */
internal class SqliteConnectionPool(
    private val poolName: String,
    private val maxConnections: Int,
    private val connectionFactory: () -> Connection,
    private val onBeforeClose: ((Connection) -> Unit)? = null,
) : DataSource {
    private val logger = LoggerFactory.getLogger(SqliteConnectionPool::class.java)
    private val closed = AtomicBoolean(false)
    private val permits = Semaphore(maxConnections, true)
    private val idle = ConcurrentLinkedDeque<Connection>()
    private val allConnections = ConcurrentHashMap.newKeySet<Connection>()
    private val createdCount = AtomicInteger(0)

    @Volatile
    private var logWriterRef: PrintWriter? = null

    @Volatile
    private var loginTimeoutSeconds: Int = 0

    val isClosed: Boolean
        get() = closed.get()

    fun physicalConnectionCount(): Int = createdCount.get()

    override fun getConnection(): Connection {
        if (closed.get()) {
            throw SQLException("SQLite connection pool '$poolName' is closed")
        }
        try {
            permits.acquire()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SQLException("Interrupted while waiting for SQLite connection from '$poolName'", interrupted)
        }

        if (closed.get()) {
            permits.release()
            throw SQLException("SQLite connection pool '$poolName' is closed")
        }

        val physical =
            try {
                acquireOrCreatePhysical()
            } catch (t: Throwable) {
                permits.release()
                throw t
            }

        return wrapPooledConnection(physical)
    }

    override fun getConnection(
        username: String?,
        password: String?,
    ): Connection = getConnection()

    fun shutdown(drainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS) {
        if (!closed.compareAndSet(false, true)) return

        val acquiredPermits = acquirePermitsUpTo(drainTimeoutMs)
        try {
            val snapshot = allConnections.toList()
            for (connection in snapshot) {
                closePhysical(connection)
            }
            idle.clear()
        } finally {
            if (acquiredPermits > 0) {
                permits.release(acquiredPermits)
            }
        }
    }

    private fun acquireOrCreatePhysical(): Connection {
        while (true) {
            val existing = idle.pollFirst() ?: break
            val alive = runCatching { !existing.isClosed }.getOrDefault(false)
            if (alive) {
                return existing
            }
            allConnections.remove(existing)
        }

        val created = connectionFactory()
        createdCount.incrementAndGet()
        allConnections.add(created)

        if (closed.get()) {
            closePhysical(created)
            throw SQLException("SQLite connection pool '$poolName' closed during connection initialization")
        }
        return created
    }

    private fun wrapPooledConnection(physical: Connection): Connection {
        val handleClosed = AtomicBoolean(false)
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "close" -> {
                    if (handleClosed.compareAndSet(false, true)) {
                        releasePhysical(physical)
                    }
                    null
                }

                "isClosed" -> {
                    handleClosed.get() || physical.isClosed
                }

                "equals" -> {
                    proxy === args?.firstOrNull()
                }

                "hashCode" -> {
                    System.identityHashCode(proxy)
                }

                "toString" -> {
                    "PooledSqliteConnection($poolName, closed=${handleClosed.get()})"
                }

                else -> {
                    if (handleClosed.get()) {
                        throw SQLException("Pooled SQLite connection handle from '$poolName' is already closed")
                    }
                    try {
                        if (args == null) {
                            method.invoke(physical)
                        } else {
                            method.invoke(physical, *args)
                        }
                    } catch (invocation: InvocationTargetException) {
                        throw invocation.targetException
                    }
                }
            }
        } as Connection
    }

    private fun releasePhysical(physical: Connection) {
        var shouldClose = closed.get()
        try {
            val stillOpen = runCatching { !physical.isClosed }.getOrDefault(false)
            if (!stillOpen) {
                shouldClose = true
            } else {
                val resetResult =
                    runCatching {
                        if (!physical.autoCommit) {
                            runCatching { physical.rollback() }
                            physical.autoCommit = true
                        }
                    }
                if (resetResult.isFailure) {
                    logger.warn("Resetting SQLite connection in '{}' failed; discarding connection", poolName, resetResult.exceptionOrNull())
                    shouldClose = true
                }
            }

            if (shouldClose) {
                closePhysical(physical)
            } else {
                idle.addFirst(physical)
                if (closed.get() && idle.remove(physical)) {
                    closePhysical(physical)
                }
            }
        } finally {
            permits.release()
        }
    }

    private fun closePhysical(connection: Connection) {
        allConnections.remove(connection)
        idle.remove(connection)
        val isOpen = runCatching { !connection.isClosed }.getOrDefault(false)
        if (!isOpen) return
        val beforeClose = onBeforeClose
        if (beforeClose != null) {
            runCatching { beforeClose.invoke(connection) }
                .onFailure { error ->
                    logger.debug("Pre-close hook on SQLite pool '{}' failed: {}", poolName, error.message)
                }
        }
        runCatching { connection.close() }
            .onFailure { error ->
                logger.warn("Failed closing physical SQLite connection in '{}': {}", poolName, error.message)
            }
    }

    private fun acquirePermitsUpTo(drainTimeoutMs: Long): Int {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainTimeoutMs.coerceAtLeast(0L))
        var acquired = 0
        while (acquired < maxConnections) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) break
            val got =
                try {
                    permits.tryAcquire(1, remainingNanos, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            if (!got) break
            acquired++
        }
        return acquired
    }

    override fun getLogWriter(): PrintWriter? = logWriterRef

    override fun setLogWriter(out: PrintWriter?) {
        logWriterRef = out
    }

    override fun setLoginTimeout(seconds: Int) {
        loginTimeoutSeconds = seconds
    }

    override fun getLoginTimeout(): Int = loginTimeoutSeconds

    override fun getParentLogger(): java.util.logging.Logger = throw SQLFeatureNotSupportedException("JUL logging not supported")

    override fun <T : Any?> unwrap(iface: Class<T>): T {
        if (iface.isInstance(this)) {
            return iface.cast(this)
        }
        throw SQLException("Not a wrapper for ${iface.name}")
    }

    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)

    companion object {
        private const val DEFAULT_DRAIN_TIMEOUT_MS: Long = 5_000L
    }
}
