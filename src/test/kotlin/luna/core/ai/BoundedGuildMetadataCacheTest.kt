package luna.core.ai

import dev.kord.common.entity.Snowflake
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BoundedGuildMetadataCacheTest {
    private val guildId = Snowflake(1L)

    @Test
    fun `member name round-trips and rejects blank values and zero snowflakes`() {
        val cache = BoundedGuildMetadataCache()
        cache.putMemberName(guildId, Snowflake(2L), "AliceNick")
        assertEquals("AliceNick", cache.getMemberName(guildId, Snowflake(2L)))

        cache.putMemberName(guildId, Snowflake(3L), "   ")
        assertNull(cache.getMemberName(guildId, Snowflake(3L)), "Blank values must not be cached")

        cache.putMemberName(Snowflake(0UL), Snowflake(4L), "Bob")
        assertNull(cache.getMemberName(Snowflake(0UL), Snowflake(4L)), "Zero guild ids must be rejected")

        assertNull(cache.getMemberName(guildId, Snowflake(9L)), "Missing keys return null")
    }

    @Test
    fun `entries expire after ttl using the injected clock and are evicted on read`() {
        var now = 1_000L
        val cache = BoundedGuildMetadataCache(ttlMs = 500L, clock = { now })
        cache.putRoleName(guildId, Snowflake(5L), "Devs")

        now = 1_400L
        assertEquals("Devs", cache.getRoleName(guildId, Snowflake(5L)), "Entry within ttl remains readable")

        now = 1_501L
        assertNull(cache.getRoleName(guildId, Snowflake(5L)), "Entry past ttl is expired")
        assertEquals(0, cache.size, "Expired entry is removed from the map")
    }

    @Test
    fun `lru eviction drops the least recently used entries beyond maxEntries`() {
        val cache = BoundedGuildMetadataCache(maxEntries = 2)
        cache.putChannelName(guildId, Snowflake(1L), "one")
        cache.putChannelName(guildId, Snowflake(2L), "two")
        assertEquals("one", cache.getChannelName(guildId, Snowflake(1L)), "Read refreshes recency")

        cache.putChannelName(guildId, Snowflake(3L), "three")
        assertNull(cache.getChannelName(guildId, Snowflake(2L)), "Least recently used entry is evicted")
        assertEquals("one", cache.getChannelName(guildId, Snowflake(1L)))
        assertEquals("three", cache.getChannelName(guildId, Snowflake(3L)))
        assertEquals(2, cache.size)
    }

    @Test
    fun `channel context keys stay independent from guild channel keys and clear resets everything`() {
        val cache = BoundedGuildMetadataCache()
        cache.putChannelContext(Snowflake(7L), "dm-general")
        assertEquals("dm-general", cache.getChannelContext(Snowflake(7L)))
        assertNull(cache.getChannelName(guildId, Snowflake(7L)), "ChannelContext must not leak into guild channel keys")

        cache.putChannelName(guildId, Snowflake(8L), "guild-chat")
        cache.clear()
        assertEquals(0, cache.size, "clear() empties the cache")
        assertNull(cache.getChannelContext(Snowflake(7L)))
        assertNull(cache.getChannelName(guildId, Snowflake(8L)))
    }
}
