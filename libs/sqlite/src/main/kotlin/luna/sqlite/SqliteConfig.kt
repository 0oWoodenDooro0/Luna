package luna.sqlite

/**
 * Configuration for opening a pooled SQLite WAL database via [SqliteRuntime].
 *
 * Defaults are tuned for memory-constrained 1 GB RAM hosts (`e2-micro`), bounding SQLite's
 * page cache to `cacheSizeKb` per physical connection across 1 writer and up to [maxReaders]
 * lazily allocated read-only reader connections.
 */
data class SqliteConfig(
    val dbPath: String,
    val maxReaders: Int = DEFAULT_MAX_READERS,
    val busyTimeoutMs: Int = DEFAULT_BUSY_TIMEOUT_MS,
    val cacheSizeKb: Int = DEFAULT_CACHE_SIZE_KB,
    val mmapSizeBytes: Long = DEFAULT_MMAP_SIZE_BYTES,
    val vecExtensionPath: String? = null,
) {
    init {
        require(dbPath.isNotBlank()) { "dbPath must not be blank" }
        require(maxReaders >= 1) { "maxReaders must be >= 1, got $maxReaders" }
        require(busyTimeoutMs >= 0) { "busyTimeoutMs must be >= 0, got $busyTimeoutMs" }
        require(cacheSizeKb > 0) { "cacheSizeKb must be > 0, got $cacheSizeKb" }
        require(mmapSizeBytes >= 0L) { "mmapSizeBytes must be >= 0, got $mmapSizeBytes" }
    }

    internal val isInMemory: Boolean
        get() = dbPath == ":memory:" || dbPath.startsWith("file::memory:")

    companion object {
        const val DEFAULT_MAX_READERS: Int = 2
        const val DEFAULT_BUSY_TIMEOUT_MS: Int = 5000
        const val DEFAULT_CACHE_SIZE_KB: Int = 8000
        const val DEFAULT_MMAP_SIZE_BYTES: Long = 0L
        const val DEFAULT_VEC_EXTENSION_PATH: String = "/app/lib/vec0.so"
    }
}
