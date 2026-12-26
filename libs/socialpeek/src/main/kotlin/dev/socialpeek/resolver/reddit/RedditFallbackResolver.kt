package dev.socialpeek.resolver.reddit

import dev.socialpeek.exception.PostNotFoundException
import dev.socialpeek.model.*
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.util.UrlSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import org.slf4j.LoggerFactory

internal object RedditFallbackResolver {
    private val logger = LoggerFactory.getLogger(RedditFallbackResolver::class.java)

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val JsonElement?.asJsonObject: JsonObject? get() = this as? JsonObject
    private val JsonElement?.asJsonArray: JsonArray? get() = this as? JsonArray
    private val JsonElement?.asJsonPrimitive: JsonPrimitive? get() = this as? JsonPrimitive

    suspend fun resolve(
        postId: String,
        originalUrl: String,
        currentUrl: String,
        canonicalPathUrl: String,
        urlSubreddit: String?,
        client: SocialPeekHttpClient,
    ): PeekPost {
        // 1. Try oEmbed
        var oembedTitle: String? = null
        var authorName: String? = null
        var foundSubreddit: String? = urlSubreddit
        val oembedUrl = "https://www.reddit.com/oembed?url=$canonicalPathUrl"
        try {
            val oembedText = client.get(oembedUrl, RedditResolver.REDDIT_HEADERS)
            val oembedJson = json.parseToJsonElement(oembedText).asJsonObject
            oembedTitle = oembedJson?.get("title")?.asJsonPrimitive?.contentOrNull
            authorName = oembedJson?.get("author_name")?.asJsonPrimitive?.contentOrNull

            val html = oembedJson?.get("html")?.asJsonPrimitive?.contentOrNull
            if (html != null && foundSubreddit == null) {
                val subMatch = Regex("""/r/([a-zA-Z0-9_]+)/""").find(html)
                if (subMatch != null) {
                    foundSubreddit = subMatch.groupValues[1]
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Reddit oEmbed fetch failed for '{}', falling back to HTML scraping (cause={}, err={})",
                oembedUrl,
                e::class.simpleName ?: "Exception",
                e.message ?: "no message",
            )
        }

        // 2. Try HTML scraping
        var scrapedTitle: String? = null
        var scrapedContent: String = ""
        var scrapedVotes: Long? = null
        var scrapedComments: Long? = null
        val scrapedImages = mutableListOf<String>()
        var scrapedVideo: String? = null
        var scrapedCommunityIcon: String? = null
        try {
            val html = client.get(canonicalPathUrl, RedditResolver.REDDIT_HEADERS)
            val doc = Jsoup.parse(html)

            val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")
            if (!ogTitle.isNullOrBlank()) {
                val subMatch = Regex("""From the ([a-zA-Z0-9_]+) community on Reddit""", RegexOption.IGNORE_CASE).find(ogTitle)
                if (subMatch != null && foundSubreddit == null) {
                    foundSubreddit = subMatch.groupValues[1]
                }
                scrapedTitle = ogTitle.replace(Regex("""^From the \w+ community on Reddit:\s*"""), "")
            } else {
                scrapedTitle = doc.selectFirst("title")?.text()
            }

            // Subreddit extraction fallback
            if (foundSubreddit == null) {
                val subEl = doc.selectFirst("meta[name=twitter:creator]") ?: doc.selectFirst("a[href^=/r/]")
                val subText = subEl?.attr("content") ?: subEl?.attr("href") ?: ""
                val subMatch = Regex("""/r/([a-zA-Z0-9_]+)""").find(subText)
                if (subMatch != null) {
                    foundSubreddit = subMatch.groupValues[1]
                }
            }

            val metaDesc =
                doc.selectFirst("meta[property=og:description]")?.attr("content")
                    ?: doc.selectFirst("meta[name=description]")?.attr("content")
            if (!metaDesc.isNullOrBlank()) {
                val descRegex = Regex("""^(?:([0-9,]+)\s*votes?,\s*)?(?:([0-9,]+)\s*comments?\.\s*)?(.*)$""", RegexOption.DOT_MATCHES_ALL)
                val descMatch = descRegex.find(metaDesc)
                if (descMatch != null) {
                    val votesStr = descMatch.groupValues[1].replace(",", "").trim()
                    val commentsStr = descMatch.groupValues[2].replace(",", "").trim()
                    val body = descMatch.groupValues[3].trim()

                    if (votesStr.isNotBlank()) scrapedVotes = votesStr.toLongOrNull()
                    if (commentsStr.isNotBlank()) scrapedComments = commentsStr.toLongOrNull()
                    scrapedContent = body
                } else {
                    scrapedContent = metaDesc
                }
            }

            val ogImages =
                doc
                    .select("meta[property=og:image]")
                    .mapNotNull { it.attr("content").takeIf { c -> c.isNotBlank() && !isPlatformPreviewOrAsset(c) } }
            scrapedImages.addAll(ogImages)

            scrapedVideo = doc.selectFirst("meta[property=og:video]")?.attr("content")
                ?: doc.selectFirst("meta[property=og:video:url]")?.attr("content")

            val communityIconEl = doc.selectFirst("img[src*=\"communityIcon\"], img.shreddit-subreddit-icon__icon")
            scrapedCommunityIcon = communityIconEl?.attr("src")?.replace("&amp;", "&")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Reddit HTML scraping failed for '{}', continuing with oEmbed data (cause={}, err={})",
                canonicalPathUrl,
                e::class.simpleName ?: "Exception",
                e.message ?: "no message",
            )
        }

        val finalTitle = oembedTitle ?: scrapedTitle
        val finalAuthorName = authorName ?: "reddit_user"

        if (scrapedTitle == null && oembedTitle == null) {
            throw PostNotFoundException(canonicalPathUrl, "Reddit post not found or could not be resolved: $canonicalPathUrl")
        }

        val author =
            Author(
                username = finalAuthorName,
                displayName = "u/$finalAuthorName",
                profileUrl = "https://www.reddit.com/user/$finalAuthorName",
            )

        val mediaList = mutableListOf<Media>()
        if (!scrapedVideo.isNullOrBlank()) {
            mediaList.add(
                Media.Video(
                    url = scrapedVideo,
                    previewUrl = scrapedImages.firstOrNull(),
                ),
            )
        } else {
            scrapedImages.distinct().forEach { imgUrl ->
                mediaList.add(
                    Media.Image(
                        url = imgUrl,
                        previewUrl = imgUrl,
                    ),
                )
            }
        }

        val communityIcon = foundSubreddit?.let { fetchSubredditIcon(it, client) } ?: scrapedCommunityIcon

        val rawMap = mutableMapOf<String, String>()
        if (foundSubreddit != null) {
            rawMap["community"] = foundSubreddit
        }
        if (communityIcon != null) {
            rawMap["community_icon"] = communityIcon
        }

        val cleanUrl = UrlSanitizer.clean(currentUrl, Platform.REDDIT)

        return PeekPost(
            platform = Platform.REDDIT,
            id = postId,
            originalUrl = originalUrl,
            cleanUrl = cleanUrl,
            author = author,
            title = finalTitle ?: "Reddit Post",
            content = scrapedContent,
            media = mediaList,
            metrics =
                if (scrapedVotes != null || scrapedComments != null) {
                    Metrics(likes = scrapedVotes, comments = scrapedComments)
                } else {
                    null
                },
            community = foundSubreddit,
            communityIcon = communityIcon,
            rawData = rawMap,
        )
    }

    suspend fun fetchSubredditIcon(
        subreddit: String,
        client: SocialPeekHttpClient,
    ): String? =
        try {
            val aboutUrl = "https://api.reddit.com/r/$subreddit/about"
            val responseText = client.get(aboutUrl, RedditResolver.REDDIT_HEADERS)
            val root = json.parseToJsonElement(responseText).asJsonObject
            val dataObj = root?.get("data")?.asJsonObject
            val icon =
                dataObj
                    ?.get("community_icon")
                    ?.asJsonPrimitive
                    ?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?: dataObj
                        ?.get("icon_img")
                        ?.asJsonPrimitive
                        ?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
            icon?.replace("&amp;", "&")?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Reddit subreddit icon fetch failed for subreddit '{}', degrading communityIcon (cause={}, err={})",
                subreddit,
                e::class.simpleName ?: "Exception",
                e.message ?: "no message",
            )
            null
        }

    fun isPlatformPreviewOrAsset(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("share.redd.it/preview/post/") ||
            lower.contains("redditstatic.com") ||
            lower.contains("redditinc.com") ||
            lower.contains("/shreddit/assets/") ||
            lower.contains("styles/communityicon") ||
            lower.contains("styles/bannerbackgroundimage") ||
            lower.contains("styles/profileicon")
    }
}
