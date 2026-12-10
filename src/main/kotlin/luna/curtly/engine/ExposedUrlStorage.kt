package luna.curtly.engine

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert

object UrlEntries : Table("curtly_urls") {
    val key = varchar("key", 255)
    val longUrl = text("long_url")
    val expiresAt = long("expires_at").nullable()
    val maxClicks = integer("max_clicks").nullable()
    val clickCount = integer("click_count").default(0)
    val ownerId = varchar("owner_id", 255).nullable()

    override val primaryKey = PrimaryKey(key)
}

object ClickLogsEntries : Table("curtly_click_logs") {
    val id = varchar("id", 36)
    val key = varchar("key", 255)
    val timestamp = long("timestamp")
    val ip = varchar("ip", 45).nullable()
    val userAgent = text("user_agent").nullable()
    val referer = text("referer").nullable()

    override val primaryKey = PrimaryKey(id)
}

class ExposedUrlStorage(
    private val sqlite: SqliteRuntime,
    autoCreateTable: Boolean = true,
) : UrlStorage {
    init {
        if (autoCreateTable) {
            sqlite.writeBlocking {
                SchemaUtils.create(UrlEntries, ClickLogsEntries)
            }
        }
    }

    override suspend fun save(
        key: String,
        entry: UrlEntry,
    ) {
        sqlite.write {
            UrlEntries.upsert {
                it[UrlEntries.key] = key
                it[longUrl] = entry.longUrl
                it[expiresAt] = entry.expiresAt
                it[maxClicks] = entry.maxClicks
                it[clickCount] = entry.clickCount
                it[ownerId] = entry.ownerId
            }
        }
    }

    override suspend fun get(key: String): UrlEntry? =
        sqlite.read {
            UrlEntries
                .selectAll()
                .where { UrlEntries.key.eq(key) }
                .map { rowToUrlEntry(it) }
                .singleOrNull()
        }

    override suspend fun incrementClick(key: String): Boolean =
        sqlite.write {
            val updatedRows =
                UrlEntries.update({ UrlEntries.key.eq(key) }) {
                    it.update(UrlEntries.clickCount, UrlEntries.clickCount.plus(1))
                }
            updatedRows > 0
        }

    override suspend fun getAll(): Map<String, UrlEntry> =
        sqlite.read {
            UrlEntries.selectAll().associate { row ->
                row[UrlEntries.key] to rowToUrlEntry(row)
            }
        }

    override suspend fun getByOwnerId(ownerId: String): Map<String, UrlEntry> =
        sqlite.read {
            UrlEntries
                .selectAll()
                .where { UrlEntries.ownerId.eq(ownerId) }
                .associate { row ->
                    row[UrlEntries.key] to rowToUrlEntry(row)
                }
        }

    override suspend fun countByOwnerId(ownerId: String): Int =
        sqlite.read {
            UrlEntries
                .selectAll()
                .where { UrlEntries.ownerId.eq(ownerId) }
                .count()
                .toInt()
        }

    override suspend fun remove(key: String): Boolean =
        sqlite.write {
            ClickLogsEntries.deleteWhere { ClickLogsEntries.key.eq(key) }
            UrlEntries.deleteWhere { UrlEntries.key.eq(key) } > 0
        }

    override suspend fun removeByOwnerId(ownerId: String): Int =
        sqlite.write {
            val keys =
                UrlEntries
                    .selectAll()
                    .where { UrlEntries.ownerId.eq(ownerId) }
                    .map { it[UrlEntries.key] }
            if (keys.isNotEmpty()) {
                ClickLogsEntries.deleteWhere { ClickLogsEntries.key.inList(keys) }
            }
            UrlEntries.deleteWhere { UrlEntries.ownerId.eq(ownerId) }
        }

    override suspend fun recordClickLog(log: ClickLog) {
        sqlite.write {
            ClickLogsEntries.insert {
                it[id] = log.id
                it[key] = log.key
                it[timestamp] = log.timestamp
                it[ip] = log.ip
                it[userAgent] = log.userAgent
                it[referer] = log.referer
            }
        }
    }

    override suspend fun getClickLogs(key: String): List<ClickLog> =
        sqlite.read {
            ClickLogsEntries
                .selectAll()
                .where { ClickLogsEntries.key.eq(key) }
                .map { rowToClickLog(it) }
        }

    override suspend fun getAllClickLogs(): List<ClickLog> =
        sqlite.read {
            ClickLogsEntries
                .selectAll()
                .map { rowToClickLog(it) }
        }

    override suspend fun clearClickLogs(key: String): Boolean =
        sqlite.write {
            ClickLogsEntries.deleteWhere { ClickLogsEntries.key.eq(key) } > 0
        }

    private fun rowToUrlEntry(row: ResultRow): UrlEntry =
        UrlEntry(
            longUrl = row[UrlEntries.longUrl],
            expiresAt = row[UrlEntries.expiresAt],
            maxClicks = row[UrlEntries.maxClicks],
            clickCount = row[UrlEntries.clickCount],
            ownerId = row[UrlEntries.ownerId],
        )

    private fun rowToClickLog(row: ResultRow): ClickLog =
        ClickLog(
            id = row[ClickLogsEntries.id],
            key = row[ClickLogsEntries.key],
            timestamp = row[ClickLogsEntries.timestamp],
            ip = row[ClickLogsEntries.ip],
            userAgent = row[ClickLogsEntries.userAgent],
            referer = row[ClickLogsEntries.referer],
        )
}
