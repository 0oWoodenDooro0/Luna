package luna.core.ai

import dev.kord.common.entity.Snowflake

/**
 * Short-TTL bounded LRU cache for stable Discord guild metadata (member display names, role names,
 * and channel names) shared by the Dialogue Context Engine's cache-first resolution phases.
 *
 * Every entry is stored with its write timestamp and expires once `now - cachedAtMs > ttlMs`, so
 * degraded or stale external lookups are retried instead of being cached indefinitely. Capacity is
 * hard-bounded via [maxEntries] with access-order LRU eviction, keeping the cache safe for
 * long-running daemon pipelines. Keys with non-positive Snowflake ids are never read or written.
 */
class BoundedGuildMetadataCache(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val ttlMs: Long = DEFAULT_TTL_MS,
    val clock: () -> Long = System::currentTimeMillis,
) {
    /** Discriminator + id payload for a cached metadata lookup. */
    internal sealed interface CacheKey {
        val snowflakeIds: List<Snowflake>
    }

    internal data class MemberNameKey(
        val guildId: Snowflake,
        val userId: Snowflake,
    ) : CacheKey {
        override val snowflakeIds: List<Snowflake>
            get() = listOf(guildId, userId)
    }

    internal data class RoleNameKey(
        val guildId: Snowflake,
        val roleId: Snowflake,
    ) : CacheKey {
        override val snowflakeIds: List<Snowflake>
            get() = listOf(guildId, roleId)
    }

    internal data class ChannelNameKey(
        val channelId: Snowflake,
    ) : CacheKey {
        override val snowflakeIds: List<Snowflake>
            get() = listOf(channelId)
    }

    internal data class ChannelContextKey(
        val channelId: Snowflake,
    ) : CacheKey {
        override val snowflakeIds: List<Snowflake>
            get() = listOf(channelId)
    }

    private data class CacheEntry(
        val value: String,
        val cachedAtMs: Long,
    )

    private val effectiveMaxEntries: Int = maxEntries.coerceAtLeast(1)
    private val lock = Any()
    private val entries =
        object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>): Boolean = size > effectiveMaxEntries
        }

    /** Current number of retained entries (primarily for tests and diagnostics). */
    val size: Int
        get() = synchronized(lock) { entries.size }

    fun getMemberName(
        guildId: Snowflake,
        userId: Snowflake,
    ): String? = get(MemberNameKey(guildId, userId))

    fun putMemberName(
        guildId: Snowflake,
        userId: Snowflake,
        value: String,
    ) = put(MemberNameKey(guildId, userId), value)

    fun getRoleName(
        guildId: Snowflake,
        roleId: Snowflake,
    ): String? = get(RoleNameKey(guildId, roleId))

    fun putRoleName(
        guildId: Snowflake,
        roleId: Snowflake,
        value: String,
    ) = put(RoleNameKey(guildId, roleId), value)

    fun getChannelName(
        guildId: Snowflake,
        channelId: Snowflake,
    ): String? = if (guildId.value > 0UL) get(ChannelNameKey(channelId)) else null

    fun putChannelName(
        guildId: Snowflake,
        channelId: Snowflake,
        value: String,
    ) {
        if (guildId.value > 0UL) put(ChannelNameKey(channelId), value)
    }

    fun getChannelName(channelId: Snowflake): String? = get(ChannelNameKey(channelId))

    fun putChannelName(
        channelId: Snowflake,
        value: String,
    ) = put(ChannelNameKey(channelId), value)

    fun getChannelContext(channelId: Snowflake): String? = get(ChannelContextKey(channelId))

    fun putChannelContext(
        channelId: Snowflake,
        value: String,
    ) = put(ChannelContextKey(channelId), value)

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    private fun get(key: CacheKey): String? {
        if (!isKeyValid(key)) return null
        synchronized(lock) {
            val entry = entries[key] ?: return null
            val now = clock()
            if (now - entry.cachedAtMs > ttlMs) {
                entries.remove(key)
                return null
            }
            return entry.value
        }
    }

    private fun put(
        key: CacheKey,
        value: String,
    ) {
        if (!isKeyValid(key) || value.isBlank()) return
        val now = clock()
        synchronized(lock) {
            entries[key] = CacheEntry(value, now)
        }
    }

    private fun isKeyValid(key: CacheKey): Boolean = ttlMs >= 0 && key.snowflakeIds.all { it.value > 0UL }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 1024
        const val DEFAULT_TTL_MS = 120_000L
    }
}
