package luna.core.ai

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.Guild
import dev.kord.core.entity.Member
import dev.kord.core.entity.Message
import dev.kord.core.entity.User
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory

/**
 * Resolved user, role, and channel display names for a single dialogue slice.
 *
 * Names are resolved cache-first (local author metadata, [BoundedGuildMetadataCache], Kord's
 * in-memory cache) and only escalate to Discord REST inside the policy-bounded fallback phase of
 * [DiscordMentionResolver]. [formatText] rewrites mention tokens (`<@id>`, `<@!id>`, `<@&roleId>`,
 * `<#channelId>`) without mutating raw message content.
 */
class ResolvedSliceMentions(
    private val userNames: Map<String, String>,
    private val roleNames: Map<String, String>,
    private val channelNames: Map<String, String>,
    private val speakerNames: Map<Snowflake, String>,
    private val kordSelfId: Snowflake?,
    private val includeMentionUids: Boolean,
) {
    internal val resolvedUserNames: Map<String, String>
        get() = userNames

    internal val resolvedRoleNames: Map<String, String>
        get() = roleNames

    internal val resolvedChannelNames: Map<String, String>
        get() = channelNames

    internal val resolvedSpeakerNames: Map<Snowflake, String>
        get() = speakerNames

    fun speakerDisplayName(authorId: Snowflake): String? = speakerNames[authorId]

    fun formatText(text: String): String {
        if (text.isEmpty() || !text.contains('<')) return text
        val selfIdStr = kordSelfId?.toString()
        var result =
            DiscordMentionResolver.USER_MENTION_REGEX.replace(text) { match ->
                val id = match.groupValues[1]
                when {
                    selfIdStr != null && id == selfIdStr -> {
                        if (includeMentionUids) "@Luna [YOU] (uid:$id)" else "@Luna"
                    }

                    else -> {
                        val name = userNames[id]
                        if (name != null) {
                            if (includeMentionUids) "@$name (uid:$id)" else "@$name"
                        } else {
                            match.value
                        }
                    }
                }
            }
        result =
            DiscordMentionResolver.ROLE_MENTION_REGEX.replace(result) { match ->
                val id = match.groupValues[1]
                val name = roleNames[id]
                if (name != null) {
                    if (includeMentionUids) "@$name (role)" else "@$name"
                } else {
                    match.value
                }
            }
        result =
            DiscordMentionResolver.CHANNEL_MENTION_REGEX.replace(result) { match ->
                val id = match.groupValues[1]
                val name = channelNames[id]
                if (name != null) "#$name" else match.value
            }
        return result
    }
}

/**
 * Resolves Discord user (`<@id>`, `<@!id>`), role (`<@&roleId>`), and channel (`<#channelId>`)
 * mentions plus speaker display names for a dialogue slice.
 *
 * Resolution is strictly cache-first: local author metadata seeds names, [BoundedGuildMetadataCache]
 * absorbs repeat lookups within its short TTL, and Kord's in-memory cache (pinned to
 * [DiscordMentionEntityPort] cache-only methods) serves the rest. Discord REST is touched only in
 * the final fallback phase, never exceeding [DialogueContextPolicy.maxMentionRestFallbacks] total
 * lookups and running at most [maxConcurrentRestLookups] concurrently. Unresolved tokens degrade
 * to their raw form with observable warnings.
 *
 * @param entityPort Seam separating cache-only reads from REST fallbacks (injectable for tests).
 * @param metadataCache Short-TTL bounded cache for stable guild member/role/channel names.
 * @param maxConcurrentRestLookups Upper bound on concurrent REST fallback calls per slice.
 */
open class DiscordMentionResolver(
    val entityPort: DiscordMentionEntityPort = KordDiscordMentionEntityPort,
    val metadataCache: BoundedGuildMetadataCache = BoundedGuildMetadataCache(),
    val maxConcurrentRestLookups: Int = DEFAULT_MAX_CONCURRENT_REST_LOOKUPS,
) {
    private val logger = LoggerFactory.getLogger(DiscordMentionResolver::class.java)

    private enum class RestTargetKind(
        val label: String,
    ) {
        User("user"),
        Role("role"),
        Channel("channel"),
    }

    private data class RestLookupOutcome(
        val kind: RestTargetKind,
        val id: String,
        val name: String?,
        val isGuildMember: Boolean = false,
    )

    private class SliceResolutionState {
        val userNames = linkedMapOf<String, String>()
        val roleNames = linkedMapOf<String, String>()
        val channelNames = linkedMapOf<String, String>()
        val speakerNames = linkedMapOf<Snowflake, String>()
        val targetUserIds = linkedSetOf<String>()
        val targetRoleIds = linkedSetOf<String>()
        val targetChannelIds = linkedSetOf<String>()
    }

    /**
     * Resolves all mention tokens and speaker names for [messages] (plus optional [extraTexts]).
     *
     * @param seedMentions Optional previously resolved names (e.g. from an earlier decision pass)
     *   pre-seeded into this slice so repeat resolutions skip cache/REST work for known ids.
     */
    suspend fun resolveSlice(
        messages: List<Message>,
        extraTexts: List<String> = emptyList(),
        policy: DialogueContextPolicy,
        kordSelfId: Snowflake? = null,
        seedMentions: ResolvedSliceMentions? = null,
    ): ResolvedSliceMentions {
        val selfIdStr = kordSelfId?.toString()
        val state = SliceResolutionState()
        if (seedMentions != null) {
            state.userNames.putAll(seedMentions.resolvedUserNames)
            state.roleNames.putAll(seedMentions.resolvedRoleNames)
            state.channelNames.putAll(seedMentions.resolvedChannelNames)
            state.speakerNames.putAll(seedMentions.resolvedSpeakerNames)
        }

        for (msg in messages) {
            collectTokenIds(msg.content, selfIdStr, state)
            seedFromLocalAuthor(msg, state)
        }
        for (text in extraTexts) {
            collectTokenIds(text, selfIdStr, state)
        }

        val kord = messages.firstNotNullOfOrNull { degradeToNull { it.kord } }
        val cachedGuild = degradeToNull { entityPort.resolveCachedGuild(messages) }
        val guildId = resolveGuildId(messages, cachedGuild)

        applyFromMetadataCache(state, messages, guildId, kordSelfId)
        resolveFromCache(state, messages, kordSelfId, kord, cachedGuild, guildId)

        val unresolvedUserIds = state.targetUserIds.filterNot { it in state.userNames }
        val unresolvedRoleIds = state.targetRoleIds.filterNot { it in state.roleNames }
        val unresolvedChannelIds = state.targetChannelIds.filterNot { it in state.channelNames }
        if (unresolvedUserIds.isNotEmpty() || unresolvedRoleIds.isNotEmpty() || unresolvedChannelIds.isNotEmpty()) {
            resolveViaBoundedRest(
                unresolvedUserIds = unresolvedUserIds,
                unresolvedRoleIds = unresolvedRoleIds,
                unresolvedChannelIds = unresolvedChannelIds,
                messages = messages,
                kord = kord,
                policy = policy,
                state = state,
                guildId = guildId,
            )
        }

        return ResolvedSliceMentions(
            userNames = state.userNames.toMap(),
            roleNames = state.roleNames.toMap(),
            channelNames = state.channelNames.toMap(),
            speakerNames = state.speakerNames.toMap(),
            kordSelfId = kordSelfId,
            includeMentionUids = policy.includeMentionUids,
        )
    }

    private fun collectTokenIds(
        text: String,
        selfIdStr: String?,
        state: SliceResolutionState,
    ) {
        if (text.isEmpty() || !text.contains('<')) return
        USER_MENTION_REGEX.findAll(text).forEach { match ->
            val id = match.groupValues[1]
            if (selfIdStr == null || id != selfIdStr) {
                state.targetUserIds.add(id)
            }
        }
        ROLE_MENTION_REGEX.findAll(text).forEach { state.targetRoleIds.add(it.groupValues[1]) }
        CHANNEL_MENTION_REGEX.findAll(text).forEach { state.targetChannelIds.add(it.groupValues[1]) }
    }

    /**
     * Seeds speaker/mention names from zero-network local metadata: `Member.effectiveName` for
     * member authors (also registering them as speakers), otherwise the author's cached
     * `globalName`/`username`, falling back to raw message data when the author entity is absent.
     */
    private fun seedFromLocalAuthor(
        msg: Message,
        state: SliceResolutionState,
    ) {
        val author = degradeToNull { msg.author }
        if (author != null) {
            val authorId = degradeToNull { author.id }
            if (authorId != null) {
                val memberName =
                    degradeToNull { (author as? Member)?.effectiveName?.takeIf { it.isNotBlank() } }
                if (memberName != null) {
                    state.speakerNames.putIfAbsent(authorId, memberName)
                    state.userNames.putIfAbsent(authorId.toString(), memberName)
                    return
                }
                val displayName = degradeToNull { DiscordMentionResolver.extractUserDisplayName(author) }
                if (!displayName.isNullOrBlank()) {
                    state.userNames.putIfAbsent(authorId.toString(), displayName)
                    return
                }
            }
        }
        val dataAuthorId = degradeToNull { msg.data.author.id }
        if (dataAuthorId != null && dataAuthorId.value > 0UL) {
            val dataName =
                degradeToNull {
                    val globalName = msg.data.author.globalName.value
                    globalName?.takeIf { it.isNotBlank() } ?: msg.data.author.username
                        .takeIf { it.isNotBlank() }
                }
            if (!dataName.isNullOrBlank()) {
                state.userNames.putIfAbsent(dataAuthorId.toString(), dataName)
            }
        }
    }

    private fun resolveGuildId(
        messages: List<Message>,
        cachedGuild: Guild?,
    ): Snowflake? {
        for (msg in messages) {
            val fromData = degradeToNull { msg.data.guildId.value }
            if (fromData != null && fromData.value > 0UL) return fromData
        }
        val fromCache = cachedGuild?.id
        return if (fromCache != null && fromCache.value > 0UL) fromCache else null
    }

    /** Applies previously cached guild metadata (within TTL) before touching Kord's caches. */
    private fun applyFromMetadataCache(
        state: SliceResolutionState,
        messages: List<Message>,
        guildId: Snowflake?,
        kordSelfId: Snowflake?,
    ) {
        val cacheable = guildId != null && guildId.value > 0UL
        if (cacheable && guildId != null) {
            for (idStr in state.targetUserIds) {
                val userId = idStr.toPositiveSnowflakeOrNull() ?: continue
                // Never overwrite a live Member.effectiveName already seeded from this slice.
                if (userId in state.speakerNames) continue
                val cached = metadataCache.getMemberName(guildId, userId)
                if (cached != null) {
                    state.userNames[idStr] = cached
                    state.speakerNames.putIfAbsent(userId, cached)
                }
            }
            for (idStr in state.targetRoleIds) {
                if (idStr in state.roleNames) continue
                val roleId = idStr.toPositiveSnowflakeOrNull() ?: continue
                val cached = metadataCache.getRoleName(guildId, roleId)
                if (cached != null) {
                    state.roleNames[idStr] = cached
                }
            }
        }
        for (idStr in state.targetChannelIds) {
            if (idStr in state.channelNames) continue
            val channelId = idStr.toPositiveSnowflakeOrNull() ?: continue
            val cached = metadataCache.getChannelName(channelId)
            if (cached != null) {
                state.channelNames[idStr] = cached
            }
        }
        for (msg in messages) {
            val authorId = messageAuthorId(msg) ?: continue
            if (kordSelfId != null && authorId == kordSelfId) continue
            if (authorId in state.speakerNames) continue
            if (cacheable && guildId != null) {
                val cached = metadataCache.getMemberName(guildId, authorId)
                if (cached != null) {
                    state.speakerNames[authorId] = cached
                }
            }
        }
    }

    /** Cache-only Kord lookups: upgrades plain-User seeds to Member names and fills remaining gaps. */
    private suspend fun resolveFromCache(
        state: SliceResolutionState,
        messages: List<Message>,
        kordSelfId: Snowflake?,
        kord: Kord?,
        cachedGuild: Guild?,
        guildId: Snowflake?,
    ) {
        val cacheable = guildId != null && guildId.value > 0UL

        for (idStr in state.targetUserIds) {
            val userId = idStr.toPositiveSnowflakeOrNull() ?: continue
            val memberResolvedFromCache =
                cacheable && guildId != null && metadataCache.getMemberName(guildId, userId) != null
            val alreadyMemberGrade = userId in state.speakerNames || memberResolvedFromCache
            if (!alreadyMemberGrade) {
                val memberName =
                    degradeToNull { entityPort.getCachedMemberName(cachedGuild, guildId, kord, userId) }
                        ?.takeIf { it.isNotBlank() }
                if (memberName != null) {
                    state.userNames[idStr] = memberName
                    state.speakerNames.putIfAbsent(userId, memberName)
                    if (cacheable && guildId != null) {
                        metadataCache.putMemberName(guildId, userId, memberName)
                    }
                }
            }
            if (idStr !in state.userNames) {
                val userName =
                    degradeToNull { entityPort.getCachedUserName(kord, userId) }?.takeIf { it.isNotBlank() }
                if (userName != null) {
                    state.userNames[idStr] = userName
                }
            }
        }

        for (msg in messages) {
            val authorId = messageAuthorId(msg) ?: continue
            if (kordSelfId != null && authorId == kordSelfId) continue
            if (authorId in state.speakerNames) continue
            val memberName =
                degradeToNull { entityPort.getCachedMemberName(cachedGuild, guildId, kord, authorId) }
                    ?.takeIf { it.isNotBlank() }
            if (memberName != null) {
                state.speakerNames[authorId] = memberName
                if (cacheable && guildId != null) {
                    metadataCache.putMemberName(guildId, authorId, memberName)
                }
            }
        }

        for (idStr in state.targetRoleIds) {
            if (idStr in state.roleNames) continue
            val roleId = idStr.toPositiveSnowflakeOrNull() ?: continue
            val roleName =
                degradeToNull { entityPort.getCachedRoleName(cachedGuild, guildId, kord, roleId) }
                    ?.takeIf { it.isNotBlank() }
            if (roleName != null) {
                state.roleNames[idStr] = roleName
                if (cacheable && guildId != null) {
                    metadataCache.putRoleName(guildId, roleId, roleName)
                }
            }
        }

        for (idStr in state.targetChannelIds) {
            if (idStr in state.channelNames) continue
            val channelId = idStr.toPositiveSnowflakeOrNull() ?: continue
            val channelName =
                degradeToNull { entityPort.getCachedChannelName(cachedGuild, guildId, kord, channelId) }
                    ?.takeIf { it.isNotBlank() }
            if (channelName != null) {
                state.channelNames[idStr] = channelName
                metadataCache.putChannelName(channelId, channelName)
            }
        }
    }

    /**
     * Policy-bounded REST fallback. Emits exact warning logs for disabled/capped/skipped targets,
     * resolves at most [DialogueContextPolicy.maxMentionRestFallbacks] distinct ids with no more
     * than [maxConcurrentRestLookups] in flight, and caches successful names for reuse.
     */
    private suspend fun resolveViaBoundedRest(
        unresolvedUserIds: List<String>,
        unresolvedRoleIds: List<String>,
        unresolvedChannelIds: List<String>,
        messages: List<Message>,
        kord: Kord?,
        policy: DialogueContextPolicy,
        state: SliceResolutionState,
        guildId: Snowflake?,
    ) {
        val restCap = policy.maxMentionRestFallbacks.coerceAtLeast(0)
        val targets =
            buildList {
                unresolvedUserIds.forEach { add(RestTargetKind.User to it) }
                unresolvedRoleIds.forEach { add(RestTargetKind.Role to it) }
                unresolvedChannelIds.forEach { add(RestTargetKind.Channel to it) }
            }

        if (restCap == 0) {
            for ((kind, id) in targets) {
                logger.warn(
                    "Mention REST fallback disabled (maxMentionRestFallbacks={}) for {} {}; keeping raw token",
                    policy.maxMentionRestFallbacks,
                    kind.label,
                    id,
                )
            }
            return
        }

        val toFetch = targets.take(restCap)
        val skipped = targets.drop(restCap)
        for ((kind, id) in skipped) {
            logger.warn(
                "Mention REST fallback cap exhausted (maxMentionRestFallbacks={}) for {} {}; keeping raw token",
                restCap,
                kind.label,
                id,
            )
        }
        if (toFetch.isEmpty()) return

        val restGuild =
            try {
                entityPort.resolveRestGuild(messages)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(
                    "Failed to resolve guild via REST for mention fallback: {}",
                    e.message ?: e::class.simpleName,
                )
                null
            }
        val semaphore = Semaphore(maxConcurrentRestLookups.coerceAtLeast(1))
        val results =
            coroutineScope {
                toFetch
                    .map { (kind, id) ->
                        async {
                            semaphore.withPermit {
                                fetchRestOutcome(kind, id, restGuild, kord)
                            }
                        }
                    }.awaitAll()
            }

        val effectiveGuildId = guildId ?: restGuild?.id?.takeIf { it.value > 0UL }
        val cacheable = effectiveGuildId != null && effectiveGuildId.value > 0UL
        for (outcome in results) {
            val name = outcome.name ?: continue
            val snowflake = outcome.id.toPositiveSnowflakeOrNull() ?: continue
            when (outcome.kind) {
                RestTargetKind.User -> {
                    state.userNames[outcome.id] = name
                    if (outcome.isGuildMember && cacheable && effectiveGuildId != null) {
                        metadataCache.putMemberName(effectiveGuildId, snowflake, name)
                    }
                }

                RestTargetKind.Role -> {
                    state.roleNames[outcome.id] = name
                    if (cacheable && effectiveGuildId != null) {
                        metadataCache.putRoleName(effectiveGuildId, snowflake, name)
                    }
                }

                RestTargetKind.Channel -> {
                    state.channelNames[outcome.id] = name
                    metadataCache.putChannelName(snowflake, name)
                }
            }
        }
    }

    private suspend fun fetchRestOutcome(
        kind: RestTargetKind,
        id: String,
        restGuild: Guild?,
        kord: Kord?,
    ): RestLookupOutcome {
        val snowflake = id.toPositiveSnowflakeOrNull()
        if (snowflake == null) {
            logger.warn("Could not resolve {} mention {}; keeping raw token", kind.label, id)
            return RestLookupOutcome(kind, id, null)
        }
        val outcome =
            try {
                when (kind) {
                    RestTargetKind.User -> {
                        val resolved = entityPort.getRestUserResolution(restGuild, kord, snowflake)
                        val validName = resolved?.displayName?.takeIf { it.isNotBlank() }
                        RestLookupOutcome(kind, id, validName, isGuildMember = resolved?.isGuildMember == true)
                    }

                    RestTargetKind.Role -> {
                        RestLookupOutcome(kind, id, entityPort.getRestRoleName(restGuild, snowflake)?.takeIf { it.isNotBlank() })
                    }

                    RestTargetKind.Channel -> {
                        RestLookupOutcome(kind, id, entityPort.getRestChannelName(restGuild, kord, snowflake)?.takeIf { it.isNotBlank() })
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(
                    "Failed to resolve {} mention {} via REST: {}; keeping raw token",
                    kind.label,
                    id,
                    e.message ?: e::class.simpleName,
                )
                RestLookupOutcome(kind, id, null)
            }
        if (outcome.name == null) {
            logger.warn("Could not resolve {} mention {}; keeping raw token", kind.label, id)
        }
        return outcome
    }

    private fun messageAuthorId(msg: Message): Snowflake? {
        val fromEntity = degradeToNull { msg.author?.id }
        if (fromEntity != null) return fromEntity
        return degradeToNull { msg.data.author.id }?.takeIf { it.value > 0UL }
    }

    private fun String.toPositiveSnowflakeOrNull(): Snowflake? = toULongOrNull()?.takeIf { it > 0UL }?.let(::Snowflake)

    companion object {
        const val DEFAULT_MAX_CONCURRENT_REST_LOOKUPS = 4

        val USER_MENTION_REGEX = Regex("""<@!?(\d+)>""")
        val ROLE_MENTION_REGEX = Regex("""<@&(\d+)>""")
        val CHANNEL_MENTION_REGEX = Regex("""<#(\d+)>""")

        fun extractUserDisplayName(user: User): String? =
            (user as? Member)?.effectiveName?.takeIf { it.isNotBlank() }
                ?: user.globalName?.takeIf { it.isNotBlank() }
                ?: user.username.takeIf { it.isNotBlank() }

        fun extractSpeakerName(message: Message): String {
            val author = degradeToNull { message.author }
            val memberEffective =
                (author as? Member)?.let { degradeToNull { it.effectiveName } }?.takeIf { it.isNotBlank() }
            if (memberEffective != null) return memberEffective

            val globalName = author?.let { degradeToNull { it.globalName } }?.takeIf { it.isNotBlank() }
            if (globalName != null) return globalName

            val username = author?.let { degradeToNull { it.username } }?.takeIf { it.isNotBlank() }
            if (username != null) return username

            return degradeToNull { message.data.author.username }?.takeIf { it.isNotBlank() } ?: "Unknown"
        }
    }
}
