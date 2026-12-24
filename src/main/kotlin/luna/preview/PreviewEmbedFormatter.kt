package luna.preview

import dev.kord.rest.builder.message.MessageBuilder
import dev.kord.rest.builder.message.embed
import dev.socialpeek.model.Media
import dev.socialpeek.model.PeekPost

private val SUBREDDIT_REGEX = Regex("""/r/([a-zA-Z0-9_]+)""", RegexOption.IGNORE_CASE)
private const val MAX_LINES = 5
private const val MAX_CHARS = 250

/** Shared preview embed builder used for both webhook and fallback message execution. */
internal fun MessageBuilder.populatePreviewEmbeds(
    post: PeekPost,
    targetUrl: String,
    mediaImageUrls: List<String>,
) {
    embed {
        val platformName = post.platform.displayName
        val platformColor = dev.kord.common.Color(post.platform.brandColorHex)

        color = platformColor

        if (post.platform == dev.socialpeek.model.Platform.REDDIT) {
            // Reddit: author field shows Subreddit link, author is placed at the bottom
            val subreddit =
                post.community
                    ?: post.rawData["subreddit"]
                    ?: SUBREDDIT_REGEX.find(targetUrl)?.groupValues?.getOrNull(1)
                    ?: SUBREDDIT_REGEX.find(post.originalUrl)?.groupValues?.getOrNull(1)

            val redditIcon =
                post.communityIcon?.takeIf { it.isNotBlank() }
                    ?: post.rawData["community_icon"]?.takeIf { it.isNotBlank() }
                    ?: post.platform.defaultIconUrl
                    ?: "https://www.redditstatic.com/shreddit/assets/favicon/192x192.png"

            if (!subreddit.isNullOrBlank()) {
                this.author {
                    name = "r/$subreddit"
                    this.url = "https://www.reddit.com/r/$subreddit"
                    icon = redditIcon
                }
            } else {
                this.author {
                    name = "Reddit"
                    this.url = targetUrl
                    icon = redditIcon
                }
            }
        } else {
            val authorName = post.author.displayName?.takeIf { it.isNotBlank() } ?: post.author.username
            this.author {
                name =
                    if (authorName != post.author.username) {
                        "$authorName (@${post.author.username})"
                    } else {
                        authorName
                    }
                icon = post.author.avatarUrl
                this.url = post.author.profileUrl
            }
        }

        // Always ensure a clickable title leading to the post URL across all platforms
        val postTitle = post.title?.takeIf { it.isNotBlank() }
        val resolvedTitle =
            if (postTitle != null) {
                postTitle
            } else {
                val authorName = post.author.displayName?.takeIf { it.isNotBlank() } ?: post.author.username
                if (authorName.isNotBlank() && authorName != "Unknown") {
                    "$authorName on ${post.platform.displayName}"
                } else {
                    "${post.platform.displayName} Post"
                }
            }

        title = if (resolvedTitle.length > 250) resolvedTitle.take(247) + "..." else resolvedTitle
        this.url = targetUrl

        if (post.content.isNotBlank()) {
            description = truncateContent(post.content)
        }

        // First image for the main embed
        if (mediaImageUrls.isNotEmpty()) {
            image = mediaImageUrls.first()
        }

        // Metrics and image count in footer (without platform emoji/icon)
        val metricsText = formatMetrics(post)
        val imageCountText =
            when {
                mediaImageUrls.size > 10 -> "🖼️ 10/${mediaImageUrls.size} 張圖片"
                mediaImageUrls.size > 1 -> "🖼️ ${mediaImageUrls.size} 張圖片"
                else -> ""
            }
        val footerDetails =
            listOf(imageCountText, metricsText).filter { it.isNotBlank() }.joinToString(" • ")

        footer {
            if (post.platform == dev.socialpeek.model.Platform.REDDIT) {
                val authorName = post.author.username.removePrefix("u/")
                val authorInfo = "u/$authorName"
                text =
                    when {
                        footerDetails.isNotEmpty() -> "$platformName • Posted by $authorInfo • $footerDetails"
                        else -> "$platformName • Posted by $authorInfo"
                    }
            } else {
                text =
                    if (footerDetails.isNotEmpty()) {
                        "$platformName • $footerDetails"
                    } else {
                        platformName
                    }
            }
        }

        post.createdAtEpochSeconds?.let { epoch ->
            timestamp = kotlin.time.Instant.fromEpochSeconds(epoch)
        }
    }

    // If post has multiple images, add secondary embeds with the same url to form a Discord Image Gallery (up to Discord's maximum 10 embeds)
    if (mediaImageUrls.size > 1) {
        val maxEmbeds = minOf(mediaImageUrls.size, 10)
        for (i in 1 until maxEmbeds) {
            embed {
                this.url = targetUrl
                image = mediaImageUrls[i]
            }
        }
    }
}

/** Unified truncation: limits by max lines and max characters. */
internal fun truncateContent(content: String): String {
    val trimmed = content.trim()
    if (trimmed.isEmpty()) return ""

    val lines = trimmed.lines()
    val lineTruncated =
        if (lines.size > MAX_LINES) {
            lines.take(MAX_LINES).joinToString("\n") + "..."
        } else {
            trimmed
        }

    return if (lineTruncated.length > MAX_CHARS) {
        lineTruncated.take(MAX_CHARS).trimEnd() + "..."
    } else {
        lineTruncated
    }
}

/**
 * Extracts full-resolution image URLs and strips cropping parameters where applicable.
 * Preserves original media order and handles both images and video preview thumbnails.
 */
internal fun getNormalizedImageUrls(post: PeekPost): List<String> {
    val urls =
        post.media
            .mapNotNull { media ->
                when (media) {
                    is Media.Image -> media.url
                    is Media.Video -> media.previewUrl ?: media.url
                }
            }.filter { it.isNotBlank() }
            .distinct()

    return urls.map { normalizeImageUrl(it) }
}

/**
 * Normalizes image URLs to prevent unwanted thumbnail cropping:
 * - Bilibili: removes `@...webp` suffix which crops/resizes images
 * - Twitter: replaces `:small` or `name=small` with `name=large`
 */
internal fun normalizeImageUrl(url: String): String {
    var cleanUrl = url
    if (cleanUrl.contains("hdslb.com") && cleanUrl.contains("@")) {
        cleanUrl = cleanUrl.substringBeforeLast("@")
    }
    if (cleanUrl.contains("pbs.twimg.com")) {
        cleanUrl =
            cleanUrl
                .replace("name=small", "name=large")
                .replace("name=medium", "name=large")
                .replace(":small", ":large")
                .replace(":medium", ":large")
    }
    return cleanUrl
}

internal fun formatMetrics(post: PeekPost): String {
    val metrics = post.metrics ?: return ""
    val parts = mutableListOf<String>()

    metrics.likes?.let { parts.add("❤️ ${formatCount(it)}") }
    metrics.comments?.let { parts.add("💬 ${formatCount(it)}") }
    metrics.reposts?.let { parts.add("🔁 ${formatCount(it)}") }
    metrics.bookmarks?.let { parts.add("⭐ ${formatCount(it)}") }

    return parts.joinToString(" ")
}

internal fun formatCount(count: Long): String =
    when {
        count >= 1_000_000 -> String.format("%.1fM", count / 1_000_000.0)
        count >= 1_000 -> String.format("%.1fK", count / 1_000.0)
        else -> count.toString()
    }
