package luna.curtly.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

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

class InMemoryUrlStorage : UrlStorage {
    private val map = ConcurrentHashMap<String, UrlEntry>()
    private val clickLogsMap = ConcurrentHashMap<String, MutableList<ClickLog>>()

    override suspend fun save(
        key: String,
        entry: UrlEntry,
    ) {
        map[key] = entry
    }

    override suspend fun get(key: String): UrlEntry? = map[key]

    override suspend fun incrementClick(key: String): Boolean =
        map.computeIfPresent(key) { _, current ->
            current.copy(clickCount = current.clickCount + 1)
        } != null

    override suspend fun getAll(): Map<String, UrlEntry> = map.toMap()

    override suspend fun getByOwnerId(ownerId: String): Map<String, UrlEntry> = map.filterValues { it.ownerId == ownerId }

    override suspend fun countByOwnerId(ownerId: String): Int = map.values.count { it.ownerId == ownerId }

    override suspend fun remove(key: String): Boolean {
        clickLogsMap.remove(key)
        return map.remove(key) != null
    }

    override suspend fun removeByOwnerId(ownerId: String): Int {
        val keysToRemove = map.filterValues { it.ownerId == ownerId }.keys
        var count = 0
        for (key in keysToRemove) {
            if (remove(key)) count++
        }
        return count
    }

    override suspend fun recordClickLog(log: ClickLog) {
        clickLogsMap.computeIfAbsent(log.key) { CopyOnWriteArrayList() }.add(log)
    }

    override suspend fun getClickLogs(key: String): List<ClickLog> = clickLogsMap[key]?.toList() ?: emptyList()

    override suspend fun getAllClickLogs(): List<ClickLog> = clickLogsMap.values.flatten()

    override suspend fun clearClickLogs(key: String): Boolean = clickLogsMap.remove(key) != null
}
