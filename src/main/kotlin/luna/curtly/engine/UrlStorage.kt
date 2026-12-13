package luna.curtly.engine

interface UrlStorage {
    suspend fun save(
        key: String,
        entry: UrlEntry,
    )

    suspend fun save(
        key: String,
        longUrl: String,
    ) {
        save(key, UrlEntry(longUrl))
    }

    suspend fun get(key: String): UrlEntry?

    suspend fun incrementClick(key: String): Boolean

    suspend fun getAll(): Map<String, UrlEntry>

    suspend fun getByOwnerId(ownerId: String): Map<String, UrlEntry> = emptyMap()

    suspend fun countByOwnerId(ownerId: String): Int = getByOwnerId(ownerId).size

    suspend fun remove(key: String): Boolean

    suspend fun delete(key: String): Boolean = remove(key)

    suspend fun removeByOwnerId(ownerId: String): Int = 0

    suspend fun recordClickLog(log: ClickLog) {}

    suspend fun getClickLogs(key: String): List<ClickLog> = emptyList()

    suspend fun getAllClickLogs(): List<ClickLog> = emptyList()

    suspend fun clearClickLogs(key: String): Boolean = false
}
