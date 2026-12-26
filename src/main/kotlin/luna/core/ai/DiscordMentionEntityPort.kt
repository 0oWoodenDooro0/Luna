package luna.core.ai

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.Guild
import dev.kord.core.entity.Message
import dev.kord.core.entity.channel.Channel
import dev.kord.core.entity.channel.GuildChannel
import dev.kord.core.supplier.CacheEntitySupplier
import dev.kord.core.supplier.EntitySupplyStrategy
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

/**
 * Result of a REST user/member mention lookup, distinguishing guild-scoped member display names
 * (eligible for guild member caching) from global user fallbacks (which must not poison guild
 * nickname caches).
 */
data class RestUserResolution(
    val displayName: String,
    val isGuildMember: Boolean,
)

/**
 * Explicit seam separating cache-only (zero-network) Discord entity access from bounded REST
 * fallbacks for the Dialogue Context Engine.
 *
 * Cache-only methods must never trigger Discord REST calls: they read Kord's in-memory cache via
 * [dev.kord.core.supplier.EntitySupplyStrategy.cache] so ambient pipeline passes cannot regress
 * into unbounded serial REST traffic. REST methods are invoked only by the engine's bounded,
 * concurrency-limited fallback phase and may throw; callers are responsible for rethrowing
 * [CancellationException] and degrading on other failures.
 */
interface DiscordMentionEntityPort {
    /** Returns the first cached [Guild] reachable from [messages] without any REST call. */
    suspend fun resolveCachedGuild(messages: List<Message>): Guild?

    /** Cached guild-scoped member display name (`effectiveName`), or `null` when not cached. */
    suspend fun getCachedMemberName(
        guild: Guild?,
        guildId: Snowflake?,
        kord: Kord?,
        userId: Snowflake,
    ): String?

    /** Cached global user display name (`globalName` ?: `username`), or `null` when not cached. */
    suspend fun getCachedUserName(
        kord: Kord?,
        userId: Snowflake,
    ): String?

    /** Cached role name, or `null` when not cached. */
    suspend fun getCachedRoleName(
        guild: Guild?,
        guildId: Snowflake?,
        kord: Kord?,
        roleId: Snowflake,
    ): String?

    /** Cached channel name, or `null` when not cached. */
    suspend fun getCachedChannelName(
        guild: Guild?,
        guildId: Snowflake?,
        kord: Kord?,
        channelId: Snowflake,
    ): String?

    /** REST-resolved guild for [messages]; degrades to `null` when no message yields one. */
    suspend fun resolveRestGuild(messages: List<Message>): Guild?

    /** REST-resolved member (`effectiveName`) or global user display name for [userId]. */
    suspend fun getRestMemberOrUserName(
        guild: Guild?,
        kord: Kord?,
        userId: Snowflake,
    ): String?

    /**
     * REST-resolved user/member display name paired with whether it came from a guild [dev.kord.core.entity.Member].
     * Implementations that fall back from guild member to global user must override this method
     * so global fallbacks are never cached as guild nicknames.
     */
    suspend fun getRestUserResolution(
        guild: Guild?,
        kord: Kord?,
        userId: Snowflake,
    ): RestUserResolution? =
        getRestMemberOrUserName(guild, kord, userId)
            ?.takeIf { it.isNotBlank() }
            ?.let { RestUserResolution(displayName = it, isGuildMember = guild != null) }

    /** REST-resolved role name for [roleId]. */
    suspend fun getRestRoleName(
        guild: Guild?,
        roleId: Snowflake,
    ): String?

    /** REST-resolved channel name for [channelId]. */
    suspend fun getRestChannelName(
        guild: Guild?,
        kord: Kord?,
        channelId: Snowflake,
    ): String?
}

/**
 * Runs [block], rethrowing [CancellationException] and degrading any other failure to `null` so
 * best-effort cache reads never break dialogue formatting.
 */
internal inline fun <T> degradeToNull(block: () -> T): T? =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

/**
 * Default [DiscordMentionEntityPort] backed by Kord. Cache-only lookups pin
 * [EntitySupplyStrategy.cache] on both [Kord] and [Guild] suppliers because Kord's default
 * suppliers (`cacheWithRestFallback`) would silently escalate misses into REST traffic.
 */
object KordDiscordMentionEntityPort : DiscordMentionEntityPort {
    private val logger = LoggerFactory.getLogger(KordDiscordMentionEntityPort::class.java)
    private val CACHE_ONLY: EntitySupplyStrategy<CacheEntitySupplier> = EntitySupplyStrategy.cache

    override suspend fun resolveCachedGuild(messages: List<Message>): Guild? {
        for (msg in messages) {
            val guild = degradeToNull { msg.withStrategy(CACHE_ONLY).getGuildOrNull() }
            if (guild != null) return guild
        }
        return null
    }

    override suspend fun getCachedMemberName(
        guild: Guild?,
        guildId: Snowflake?,
        kord: Kord?,
        userId: Snowflake,
    ): String? {
        if (guild != null) {
            val memberName =
                degradeToNull { guild.withStrategy(CACHE_ONLY).getMemberOrNull(userId)?.effectiveName }
                    ?.takeIf { it.isNotBlank() }
            if (memberName != null) return memberName
        }
        if (guildId != null && guildId.value > 0UL && kord != null) {
            val memberName =
                degradeToNull { kord.with(CACHE_ONLY).getMemberOrNull(guildId, userId)?.effectiveName }
                    ?.takeIf { it.isNotBlank() }
            if (memberName != null) return memberName
        }
        return null
    }

    override suspend fun getCachedUserName(
        kord: Kord?,
        userId: Snowflake,
    ): String? {
        if (kord == null) return null
        val user = degradeToNull { kord.with(CACHE_ONLY).getUserOrNull(userId) } ?: return null
        return DiscordMentionResolver.extractUserDisplayName(user)?.takeIf { it.isNotBlank() }
    }

    override suspend fun getCachedRoleName(
        guild: Guild?,
        guildId: Snowflake?,
        kord: Kord?,
        roleId: Snowflake,
    ): String? {
        if (guild != null) {
            val roleName =
                degradeToNull { guild.withStrategy(CACHE_ONLY).getRoleOrNull(roleId)?.name }
                    ?.takeIf { it.isNotBlank() }
            if (roleName != null) return roleName
        }
        if (guildId != null && guildId.value > 0UL && kord != null) {
            val roleName =
                degradeToNull { kord.with(CACHE_ONLY).getRoleOrNull(guildId, roleId)?.name }
                    ?.takeIf { it.isNotBlank() }
            if (roleName != null) return roleName
        }
        return null
    }

    override suspend fun getCachedChannelName(
        guild: Guild?,
        guildId: Snowflake?,
        kord: Kord?,
        channelId: Snowflake,
    ): String? {
        if (guild != null) {
            val channelName =
                degradeToNull { extractChannelName(guild.withStrategy(CACHE_ONLY).getChannelOrNull(channelId)) }
                    ?.takeIf { it.isNotBlank() }
            if (channelName != null) return channelName
        }
        if (kord != null) {
            val channelName =
                degradeToNull { extractChannelName(kord.with(CACHE_ONLY).getChannelOrNull(channelId)) }
                    ?.takeIf { it.isNotBlank() }
            if (channelName != null) return channelName
        }
        return null
    }

    override suspend fun resolveRestGuild(messages: List<Message>): Guild? {
        for (msg in messages) {
            val guild =
                try {
                    msg.getGuildOrNull()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(
                        "Failed to resolve guild via REST for message {}: {}",
                        msg.id,
                        e.message ?: e::class.simpleName,
                    )
                    null
                }
            if (guild != null) return guild
        }
        return null
    }

    // REST fallbacks intentionally let exceptions (including CancellationException) propagate:
    // DiscordMentionResolver's bounded fallback phase rethrows cancellation and owns degradation
    // logging ("Failed to resolve ... via REST") so failure causes stay observable.
    override suspend fun getRestMemberOrUserName(
        guild: Guild?,
        kord: Kord?,
        userId: Snowflake,
    ): String? = getRestUserResolution(guild, kord, userId)?.displayName

    override suspend fun getRestUserResolution(
        guild: Guild?,
        kord: Kord?,
        userId: Snowflake,
    ): RestUserResolution? {
        val memberName =
            guild
                ?.getMemberOrNull(userId)
                ?.let { DiscordMentionResolver.extractUserDisplayName(it) }
                ?.takeIf { it.isNotBlank() }
        if (memberName != null) {
            return RestUserResolution(displayName = memberName, isGuildMember = true)
        }
        val userName =
            kord
                ?.getUser(userId)
                ?.let(DiscordMentionResolver::extractUserDisplayName)
                ?.takeIf { it.isNotBlank() }
        return userName?.let { RestUserResolution(displayName = it, isGuildMember = false) }
    }

    override suspend fun getRestRoleName(
        guild: Guild?,
        roleId: Snowflake,
    ): String? = guild?.getRoleOrNull(roleId)?.name?.takeIf { it.isNotBlank() }

    override suspend fun getRestChannelName(
        guild: Guild?,
        kord: Kord?,
        channelId: Snowflake,
    ): String? {
        val channelName =
            extractChannelName(guild?.getChannelOrNull(channelId))?.takeIf { it.isNotBlank() }
        if (channelName != null) return channelName
        return extractChannelName(kord?.getChannel(channelId))?.takeIf { it.isNotBlank() }
    }

    private fun extractChannelName(channel: Channel?): String? {
        if (channel == null) return null
        return (channel as? GuildChannel)?.let { degradeToNull { it.name } }?.takeIf { it.isNotBlank() }
            ?: degradeToNull { channel.data.name.value }?.takeIf { it.isNotBlank() }
    }
}
