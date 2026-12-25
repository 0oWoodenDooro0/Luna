package luna.preview

import dev.kord.common.entity.AllowedMentionType
import dev.kord.common.entity.MessageFlag
import dev.kord.common.entity.MessageFlags
import dev.kord.common.entity.Permission
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.WebhookBehavior
import dev.kord.core.behavior.channel.CategorizableChannelBehavior
import dev.kord.core.behavior.channel.createMessage
import dev.kord.core.behavior.channel.createWebhook
import dev.kord.core.behavior.edit
import dev.kord.core.behavior.execute
import dev.kord.core.entity.Message
import dev.kord.core.entity.channel.TopGuildChannel
import dev.kord.core.entity.channel.thread.ThreadChannel
import dev.kord.core.event.message.MessageCreateEvent
import dev.kord.core.on
import dev.kord.rest.builder.message.allowedMentions
import dev.kord.rest.builder.message.create.WebhookMessageCreateBuilder
import dev.socialpeek.SocialPeekClient
import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.toList
import luna.core.JsonLogger
import luna.core.LunaWebhookRegistry
import luna.core.ai.DefaultSocialPeekLinkEnricher
import luna.core.ai.SocialPeekLinkEnricher
import org.slf4j.LoggerFactory
import java.util.Collections
import java.util.LinkedHashMap

internal data class WebhookHandle(
    val behavior: WebhookBehavior,
    val token: String,
)

class SocialPreviewService(
    private val settingsStorage: PreviewSettingsStorage,
    private val linkEnricher: SocialPeekLinkEnricher = DefaultSocialPeekLinkEnricher(),
) {
    constructor(
        settingsStorage: PreviewSettingsStorage,
        peekClient: SocialPeekClient,
    ) : this(
        settingsStorage = settingsStorage,
        linkEnricher = SocialPeekLinkEnricher.fromClient(peekClient),
    )

    companion object {
        private val logger = LoggerFactory.getLogger(SocialPreviewService::class.java)

        internal const val MAX_WEBHOOK_CACHE_ENTRIES = 500

        // Regex to match URLs in messages
        internal val URL_REGEX = Regex("""https?://[^\s<>"']+""")
    }

    // Bounded LRU webhook cache: channelId -> WebhookHandle
    private val webhookCache: MutableMap<Snowflake, WebhookHandle> =
        Collections.synchronizedMap(
            object : LinkedHashMap<Snowflake, WebhookHandle>(MAX_WEBHOOK_CACHE_ENTRIES, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Snowflake, WebhookHandle>?): Boolean = size > MAX_WEBHOOK_CACHE_ENTRIES
            },
        )

    fun register(
        kord: Kord,
        scope: CoroutineScope = kord,
    ) {
        logger.info("SocialPreviewService registered successfully!")

        // Listen to messages for auto preview
        kord.on<MessageCreateEvent>(scope = scope) {
            handleMessage(message)
        }
    }

    internal suspend fun handleMessage(message: Message) {
        val author = message.author ?: return
        if (author.isBot) return

        val content = message.content
        if (content.isBlank()) return

        val urls =
            URL_REGEX
                .findAll(content)
                .map { it.value }
                .distinct()
                .toList()
        if (urls.isEmpty()) return

        // Pure in-memory resolution gate: only dedicated social platforms proceed, so generic
        // non-social URLs never trigger a settings read or an external HTTP resolve.
        var matchedUrl: String? = null
        var matchedPlatform: Platform? = null
        for (url in urls) {
            val platform = linkEnricher.matchSocialPlatform(url)
            if (platform != null) {
                matchedUrl = url
                matchedPlatform = platform
                break
            }
        }
        val url = matchedUrl ?: return
        val platform = matchedPlatform ?: return

        val guildId =
            message.data.guildId.value
                ?.toString()
        val settings = guildId?.let { settingsStorage.getSettings(it) }
        if (settings != null && !settings.isPlatformEnabled(platform)) return

        processUrl(url, message, guildId, settings)
    }

    private suspend fun processUrl(
        url: String,
        originalMessage: Message,
        guildId: String?,
        settings: GuildPreviewSettings?,
    ) {
        try {
            logger.debug("Resolving URL via SocialPeek: {}", url)
            val post = linkEnricher.peekOrNull(url, includeYouTubeComments = false)
            if (post == null) {
                logger.warn("SocialPeek returned null for URL: {}", url)
                return
            }

            // Defensive re-check in case the resolver reports a different concrete platform.
            if (settings != null && !settings.isPlatformEnabled(post.platform)) {
                logger.debug("Preview for platform {} is disabled in guild {}", post.platform, guildId)
                return
            }

            logger.info(
                "Successfully resolved post: platform={}, title={}, author={}",
                post.platform,
                post.title,
                post.author.displayName ?: post.author.username,
            )

            // Extract and normalize media image URLs
            val mediaImageUrls = getNormalizedImageUrls(post)
            val targetUrl = post.cleanUrl.ifBlank { post.originalUrl }
            val hasCleanUrlNotice =
                (settings == null || settings.cleanUrlEnabled) &&
                    post.cleanUrl.isNotBlank() &&
                    post.cleanUrl != post.originalUrl

            val isWebhookEnabled = settings != null && settings.webhookReplaceEnabled
            var webhookSucceeded = false

            // Attempt seamless Webhook replacement if enabled and no attachments
            if (isWebhookEnabled && originalMessage.attachments.isEmpty()) {
                var cleanContent = originalMessage.content.replace(url, targetUrl)
                if (post.originalUrl.isNotBlank() && post.originalUrl != targetUrl) {
                    cleanContent = cleanContent.replace(post.originalUrl, targetUrl)
                }

                webhookSucceeded =
                    runCatching {
                        executeWebhookReplacement(
                            kord = originalMessage.kord,
                            message = originalMessage,
                            post = post,
                            targetUrl = targetUrl,
                            content = cleanContent,
                            mediaImageUrls = mediaImageUrls,
                        )
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        logger.warn("Webhook replacement failed, falling back to standard embed: {}", e.message)
                    }.getOrDefault(false)
            }

            // Fallback: If webhook replacement was not performed or failed
            if (!webhookSucceeded) {
                // Suppress original message's embeds so Discord's native preview doesn't conflict
                val suppressResult =
                    runCatching {
                        originalMessage.edit {
                            flags = (originalMessage.flags ?: MessageFlags()) + MessageFlag.SuppressEmbeds
                        }
                    }
                if (suppressResult.isFailure) {
                    logger.warn(
                        "Failed to suppress embeds on message {}: {}",
                        originalMessage.id,
                        suppressResult.exceptionOrNull()?.message,
                    )
                }

                // Send clean standalone embed message in the same channel
                originalMessage.channel.createMessage {
                    if (hasCleanUrlNotice) {
                        content = "🧹 **乾淨連結**：<${post.cleanUrl}>"
                    }
                    allowedMentions {}
                    populatePreviewEmbeds(post, targetUrl, mediaImageUrls)
                }
            }

            JsonLogger.log(
                layer = "PREVIEW",
                component = "SocialPreviewService",
                operation = "processUrl",
                data =
                    mapOf(
                        "platform" to post.platform.name,
                        "url" to url,
                        "cleanUrl" to post.cleanUrl,
                        "replacedByWebhook" to webhookSucceeded,
                        "messageId" to originalMessage.id.toString(),
                        "imageCount" to mediaImageUrls.size,
                    ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error processing preview for URL $url", e)
            JsonLogger.error(
                layer = "PREVIEW",
                component = "SocialPreviewService",
                operation = "processUrl",
                data = mapOf("url" to url),
                errorMessage = e.message,
            )
        }
    }

    /**
     * Executes webhook message replacement: sends the message masquerading as the author
     * with tracking parameters removed and rich embeds attached, then deletes the original message.
     */
    internal suspend fun executeWebhookReplacement(
        kord: Kord,
        message: Message,
        post: PeekPost,
        targetUrl: String,
        content: String,
        mediaImageUrls: List<String>,
    ): Boolean {
        val channel = message.channel.asChannelOrNull() ?: return false
        val (webhookChannel, threadId) =
            when (channel) {
                is ThreadChannel -> channel.parent to channel.id
                is CategorizableChannelBehavior -> channel to null
                else -> return false
            }

        val rawGuildId = message.data.guildId.value
        val topGuildChannel =
            when (channel) {
                is ThreadChannel -> channel.parent.asChannelOrNull() as? TopGuildChannel
                is TopGuildChannel -> channel
                else -> null
            }

        if (topGuildChannel != null) {
            val perms = topGuildChannel.getEffectivePermissions(kord.selfId)
            val canManageMessages =
                perms.contains(Permission.ManageMessages) || perms.contains(Permission.Administrator)
            val canManageWebhooks =
                perms.contains(Permission.ManageWebhooks) || perms.contains(Permission.Administrator)
            if (!canManageMessages || !canManageWebhooks) {
                logger.debug(
                    "Missing ManageMessages or ManageWebhooks permissions in channel {}, skipping webhook replacement",
                    channel.id,
                )
                return false
            }
        }

        val webhookHandle = getOrCreateWebhook(webhookChannel, kord) ?: return false
        LunaWebhookRegistry.register(webhookHandle.behavior.id)

        val member = if (rawGuildId != null) message.getAuthorAsMemberOrNull() else null
        val author = message.author

        val displayName = member?.effectiveName ?: author?.globalName ?: author?.username ?: "User"
        val avatarUrl =
            member?.memberAvatar?.cdnUrl?.toUrl()
                ?: author?.avatar?.cdnUrl?.toUrl()
                ?: author?.defaultAvatar?.cdnUrl?.toUrl()

        // If user replied to another message, include a quote jump link
        val ref = message.messageReference
        val replyPrefix =
            if (ref != null && rawGuildId != null) {
                val refMsgId = ref.data.id.value
                if (refMsgId != null) {
                    "> 💬 回覆: https://discord.com/channels/$rawGuildId/${message.channelId}/$refMsgId\n"
                } else {
                    ""
                }
            } else {
                ""
            }

        val finalContent = (replyPrefix + content).trim()

        val webhookExecuteBlock: WebhookMessageCreateBuilder.() -> Unit = {
            this.username = displayName
            this.avatarUrl = avatarUrl
            this.content = finalContent
            allowedMentions {
                add(AllowedMentionType.UserMentions)
                add(AllowedMentionType.RoleMentions)
            }
            populatePreviewEmbeds(post, targetUrl, mediaImageUrls)
        }

        // Try executing, retry once if cached webhook was deleted/invalidated
        var currentHandle = webhookHandle
        val executeResult =
            runCatching {
                currentHandle.behavior.execute(
                    token = currentHandle.token,
                    threadId = threadId,
                    builder = webhookExecuteBlock,
                )
            }

        if (executeResult.exceptionOrNull() is CancellationException) {
            throw executeResult.exceptionOrNull() as CancellationException
        }

        if (executeResult.isFailure) {
            webhookCache.remove(webhookChannel.id)
            val retryHandle = getOrCreateWebhook(webhookChannel, kord) ?: return false
            currentHandle = retryHandle
            LunaWebhookRegistry.register(currentHandle.behavior.id)
            currentHandle.behavior.execute(
                token = currentHandle.token,
                threadId = threadId,
                builder = webhookExecuteBlock,
            )
        }

        // Delete the original message now that the replacement has been posted
        runCatching {
            message.delete("Replaced by Luna Preview Webhook with clean URL")
        }.onFailure { e ->
            logger.warn("Failed to delete original message {}: {}", message.id, e.message)
        }

        return true
    }

    internal fun webhookCacheSize(): Int = webhookCache.size

    internal suspend fun getOrCreateWebhook(
        channel: CategorizableChannelBehavior,
        kord: Kord,
    ): WebhookHandle? {
        val cached = webhookCache[channel.id]
        if (cached != null) {
            // Cache hit: reuse the stored behavior and token without a network round-trip.
            LunaWebhookRegistry.register(cached.behavior.id)
            return cached
        }

        // Fetch the webhook list exactly once and match against it.
        val webhooks =
            runCatching {
                channel.webhooks.toList()
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                logger.warn("Failed to list webhooks in channel {}: {}", channel.id, e.message)
                return null
            }

        // Find existing webhook created by Luna or named "Luna Preview"
        val existing =
            webhooks.firstOrNull { it.creatorId == kord.selfId && it.token != null }
                ?: webhooks.firstOrNull { it.name == "Luna Preview" && it.token != null }

        if (existing != null && existing.token != null) {
            val handle = WebhookHandle(existing, existing.token!!)
            webhookCache[channel.id] = handle
            LunaWebhookRegistry.register(existing.id)
            return handle
        }

        // Create new webhook
        val created =
            runCatching {
                channel.createWebhook(name = "Luna Preview")
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                logger.warn("Failed to create webhook in channel {}: {}", channel.id, e.message)
                return null
            }

        if (created.token != null) {
            val handle = WebhookHandle(created, created.token!!)
            webhookCache[channel.id] = handle
            LunaWebhookRegistry.register(created.id)
            return handle
        }

        return null
    }
}
