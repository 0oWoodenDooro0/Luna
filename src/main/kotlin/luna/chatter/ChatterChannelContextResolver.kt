package luna.chatter

import dev.kord.core.entity.Message
import dev.kord.core.entity.channel.Channel
import dev.kord.core.entity.channel.ForumChannel
import dev.kord.core.entity.channel.TopGuildChannel
import dev.kord.core.entity.channel.TopGuildMessageChannel
import dev.kord.core.entity.channel.thread.ThreadChannel
import kotlinx.coroutines.CancellationException
import luna.core.ai.BoundedGuildMetadataCache
import org.slf4j.LoggerFactory

/**
 * Resolves and sanitizes Discord channel/thread spatial metadata into a `[頻道脈絡]` block.
 *
 * When a [BoundedGuildMetadataCache] is supplied, cleanly resolved blocks are cached per channel id
 * for the cache's short TTL so repeated assembly passes (decision + reply) and consecutive turns
 * skip redundant channel metadata fetches. Degraded fallback blocks (e.g. an unresolvable thread
 * parent) are never cached, so transient failures retry on the next assembly.
 */
internal object ChatterChannelContextResolver {
    const val MAX_TOPIC_LENGTH: Int = 120
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val logger = LoggerFactory.getLogger(ChatterChannelContextResolver::class.java)

    /** A formatted channel-context block plus whether it degraded to an uncachable fallback form. */
    internal data class ChannelContextResolution(
        val block: String,
        val degraded: Boolean,
    )

    suspend fun resolveBlock(
        messages: List<Message>,
        metadataCache: BoundedGuildMetadataCache? = null,
    ): String? {
        val anchor = messages.lastOrNull() ?: return null
        val cacheKey = runCatching { anchor.channelId }.getOrNull()?.takeIf { it.value > 0UL }
        if (metadataCache != null && cacheKey != null) {
            metadataCache.getChannelContext(cacheKey)?.let { return it }
        }
        val channel =
            runCatching { anchor.channel.asChannelOrNull() }
                .onFailure { ex ->
                    if (ex is CancellationException) throw ex
                    logger.debug("Failed to resolve channel metadata for message {}: {}", anchor.id, ex.message)
                }.getOrNull()
                ?: return null
        val resolution = formatChannel(channel) ?: return null
        if (!resolution.degraded && metadataCache != null && cacheKey != null) {
            metadataCache.putChannelContext(cacheKey, resolution.block)
        }
        return resolution.block
    }

    internal suspend fun formatChannel(channel: Channel): ChannelContextResolution? {
        var degraded = false
        val location: String
        val rawTopic: String?
        when (channel) {
            is ThreadChannel -> {
                val threadTitle = sanitizeMetadataText(channel.name) ?: return null
                val parent =
                    runCatching { channel.parent.asChannelOrNull() }
                        .onFailure { ex ->
                            if (ex is CancellationException) throw ex
                            logger.debug(
                                "Failed to resolve parent channel for thread {}: {}",
                                channel.id,
                                ex.message,
                            )
                        }.getOrNull()
                val parentName = (parent as? TopGuildChannel)?.name?.let(::sanitizeMetadataText)
                degraded = parentName == null
                val locationText =
                    if (parentName != null) {
                        "#$parentName > 討論串「$threadTitle」"
                    } else {
                        "討論串「$threadTitle」"
                    }
                location = locationText
                rawTopic = extractTopic(parent)
            }

            is TopGuildChannel -> {
                val channelName = sanitizeMetadataText(channel.name) ?: return null
                location = "#$channelName"
                rawTopic = extractTopic(channel)
            }

            else -> {
                return null
            }
        }

        val topic = truncateTopic(sanitizeMetadataText(rawTopic))
        val block =
            buildString {
                append("[頻道脈絡]\n")
                append("位置：").append(location)
                if (topic != null) {
                    append("\n主題：").append(topic)
                }
            }
        return ChannelContextResolution(block, degraded)
    }

    private fun extractTopic(channel: Channel?): String? =
        when (channel) {
            is TopGuildMessageChannel -> channel.topic
            is ForumChannel -> channel.topic
            else -> null
        }

    internal fun sanitizeMetadataText(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val flattened =
            buildString(raw.length) {
                for (ch in raw) {
                    if (ch.isISOControl()) append(" ") else append(ch)
                }
            }
        return flattened.replace(WHITESPACE_REGEX, " ").trim().ifEmpty { null }
    }

    internal fun truncateTopic(sanitizedTopic: String?): String? {
        if (sanitizedTopic.isNullOrBlank()) return null
        if (sanitizedTopic.length <= MAX_TOPIC_LENGTH) return sanitizedTopic
        return sanitizedTopic.take(MAX_TOPIC_LENGTH - 3).trimEnd() + "..."
    }
}
