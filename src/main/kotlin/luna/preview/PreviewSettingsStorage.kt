package luna.preview

import dev.socialpeek.model.Platform
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong

/** Immutable per-guild preview settings snapshot served from an in-memory cache. */
data class GuildPreviewSettings(
    val enabled: Boolean = true,
    val disabledPlatforms: Set<Platform> = emptySet(),
    val cleanUrlEnabled: Boolean = true,
    val webhookReplaceEnabled: Boolean = true,
) {
    fun isPlatformEnabled(platform: Platform): Boolean = enabled && platform !in disabledPlatforms
}

object GuildPreviewSettingsTable : Table("guild_preview_settings") {
    val guildId = varchar("guild_id", 64)
    val enabled = bool("enabled").default(true)
    val disabledPlatforms = text("disabled_platforms").default("")
    val cleanUrlEnabled = bool("clean_url_enabled").default(true)
    val webhookReplaceEnabled = bool("webhook_replace_enabled").default(true)

    override val primaryKey = PrimaryKey(guildId)
}

class PreviewSettingsStorage(
    private val sqlite: SqliteRuntime,
) {
    // Bounded LRU snapshot cache: guildId -> settings
    private val cache: MutableMap<String, GuildPreviewSettings> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, GuildPreviewSettings>(MAX_CACHE_ENTRIES, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, GuildPreviewSettings>?): Boolean = size > MAX_CACHE_ENTRIES
            },
        )

    // Serializes DB writes with post-commit cache updates so rolled-back writes never pollute cache.
    private val writeMutex = Mutex()

    // Guards against caching a stale snapshot loaded concurrently with a writer.
    private val writeVersion = AtomicLong(0)

    init {
        sqlite.writeBlocking {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(GuildPreviewSettingsTable)
        }
    }

    internal fun cacheSize(): Int = cache.size

    suspend fun getSettings(guildId: String): GuildPreviewSettings {
        check(!sqlite.isClosed) { "SqliteRuntime is already shut down" }

        val cached = cache[guildId]
        if (cached != null) return cached

        val versionBeforeRead = writeVersion.get()
        val loaded =
            sqlite.read {
                val row =
                    GuildPreviewSettingsTable
                        .selectAll()
                        .where(GuildPreviewSettingsTable.guildId eq guildId)
                        .singleOrNull()
                if (row == null) {
                    GuildPreviewSettings()
                } else {
                    GuildPreviewSettings(
                        enabled = row[GuildPreviewSettingsTable.enabled],
                        disabledPlatforms = parseDisabledPlatforms(row[GuildPreviewSettingsTable.disabledPlatforms]),
                        cleanUrlEnabled = row[GuildPreviewSettingsTable.cleanUrlEnabled],
                        webhookReplaceEnabled = row[GuildPreviewSettingsTable.webhookReplaceEnabled],
                    )
                }
            }

        // Only cache when no write landed between our read and now; otherwise a concurrent
        // writer may have already installed a fresher snapshot via updateSettings.
        if (writeVersion.get() == versionBeforeRead) {
            cache.putIfAbsent(guildId, loaded)
        }
        return cache[guildId] ?: loaded
    }

    suspend fun isGuildEnabled(guildId: String): Boolean = getSettings(guildId).enabled

    suspend fun isCleanUrlEnabled(guildId: String): Boolean = getSettings(guildId).cleanUrlEnabled

    suspend fun isWebhookReplaceEnabled(guildId: String): Boolean = getSettings(guildId).webhookReplaceEnabled

    suspend fun getDisabledPlatforms(guildId: String): Set<Platform> = getSettings(guildId).disabledPlatforms

    suspend fun isPlatformEnabled(
        guildId: String,
        platform: Platform,
    ): Boolean = getSettings(guildId).isPlatformEnabled(platform)

    suspend fun setGuildEnabled(
        guildId: String,
        enabled: Boolean,
    ) {
        updateSettings(guildId) { it.copy(enabled = enabled) }
    }

    suspend fun setCleanUrlEnabled(
        guildId: String,
        enabled: Boolean,
    ) {
        updateSettings(guildId) { it.copy(cleanUrlEnabled = enabled) }
    }

    suspend fun setWebhookReplaceEnabled(
        guildId: String,
        enabled: Boolean,
    ) {
        updateSettings(guildId) { it.copy(webhookReplaceEnabled = enabled) }
    }

    suspend fun setPlatformEnabled(
        guildId: String,
        platform: Platform,
        enabled: Boolean,
    ) {
        updateSettings(guildId) { current ->
            val disabled = current.disabledPlatforms.toMutableSet()
            if (enabled) {
                disabled.remove(platform)
            } else {
                disabled.add(platform)
            }
            current.copy(disabledPlatforms = disabled)
        }
    }

    private suspend fun updateSettings(
        guildId: String,
        transform: (GuildPreviewSettings) -> GuildPreviewSettings,
    ): GuildPreviewSettings =
        writeMutex.withLock {
            val updated =
                sqlite.write {
                    val existing =
                        GuildPreviewSettingsTable
                            .selectAll()
                            .where(GuildPreviewSettingsTable.guildId eq guildId)
                            .singleOrNull()

                    val current =
                        if (existing == null) {
                            GuildPreviewSettings()
                        } else {
                            GuildPreviewSettings(
                                enabled = existing[GuildPreviewSettingsTable.enabled],
                                disabledPlatforms = parseDisabledPlatforms(existing[GuildPreviewSettingsTable.disabledPlatforms]),
                                cleanUrlEnabled = existing[GuildPreviewSettingsTable.cleanUrlEnabled],
                                webhookReplaceEnabled = existing[GuildPreviewSettingsTable.webhookReplaceEnabled],
                            )
                        }

                    val next = transform(current)
                    val serializedPlatforms =
                        next.disabledPlatforms
                            .map { it.name }
                            .sorted()
                            .joinToString(",")

                    if (existing != null) {
                        GuildPreviewSettingsTable.update({ GuildPreviewSettingsTable.guildId eq guildId }) {
                            it[GuildPreviewSettingsTable.enabled] = next.enabled
                            it[GuildPreviewSettingsTable.disabledPlatforms] = serializedPlatforms
                            it[GuildPreviewSettingsTable.cleanUrlEnabled] = next.cleanUrlEnabled
                            it[GuildPreviewSettingsTable.webhookReplaceEnabled] = next.webhookReplaceEnabled
                        }
                    } else {
                        GuildPreviewSettingsTable.insert {
                            it[GuildPreviewSettingsTable.guildId] = guildId
                            it[GuildPreviewSettingsTable.enabled] = next.enabled
                            it[GuildPreviewSettingsTable.disabledPlatforms] = serializedPlatforms
                            it[GuildPreviewSettingsTable.cleanUrlEnabled] = next.cleanUrlEnabled
                            it[GuildPreviewSettingsTable.webhookReplaceEnabled] = next.webhookReplaceEnabled
                        }
                    }
                    next
                }

            cache[guildId] = updated
            writeVersion.incrementAndGet()
            updated
        }

    companion object {
        internal const val MAX_CACHE_ENTRIES = 1_000

        private fun parseDisabledPlatforms(raw: String): Set<Platform> =
            if (raw.isBlank()) {
                emptySet()
            } else {
                raw
                    .split(",")
                    .mapNotNull { name ->
                        runCatching { Platform.valueOf(name.trim()) }.getOrNull()
                    }.toSet()
            }
    }
}
