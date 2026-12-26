package dev.socialpeek

import dev.socialpeek.exception.UnsupportedPlatformException
import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import dev.socialpeek.network.KtorSocialPeekHttpClient
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.PlatformResolver
import dev.socialpeek.resolver.bilibili.BilibiliResolver
import dev.socialpeek.resolver.facebook.FacebookResolver
import dev.socialpeek.resolver.generic.GenericWebResolver
import dev.socialpeek.resolver.instagram.InstagramResolver
import dev.socialpeek.resolver.reddit.RedditResolver
import dev.socialpeek.resolver.threads.ThreadsResolver
import dev.socialpeek.resolver.x.XResolver
import dev.socialpeek.resolver.youtube.YouTubeResolver
import dev.socialpeek.util.UrlSanitizer
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

class SocialPeekClient(
    val resolvers: List<PlatformResolver> = defaultResolvers(),
    val httpClient: SocialPeekHttpClient = KtorSocialPeekHttpClient(),
    private val ownsHttpClient: Boolean = true,
) : AutoCloseable {
    companion object {
        private val logger = LoggerFactory.getLogger(SocialPeekClient::class.java)

        private val defaultSocialResolvers: List<PlatformResolver> by lazy { socialResolvers() }

        /**
         * The dedicated social/YouTube resolvers, without the generic web fallback.
         */
        fun socialResolvers(
            youtubeApiKey: String? = null,
            includeYouTubeComments: Boolean = false,
        ): List<PlatformResolver> =
            listOf(
                FacebookResolver(),
                BilibiliResolver(),
                XResolver(),
                InstagramResolver(),
                ThreadsResolver(),
                YouTubeResolver(apiKey = youtubeApiKey, includeComments = includeYouTubeComments),
                RedditResolver(),
            )

        fun defaultResolvers(
            youtubeApiKey: String? = null,
            includeYouTubeComments: Boolean = false,
        ): List<PlatformResolver> = socialResolvers(youtubeApiKey, includeYouTubeComments) + GenericWebResolver()

        /**
         * Returns the first dedicated social resolver matching [url], or null if none match.
         * Pure CPU work over the lazy [defaultSocialResolvers] set: it never instantiates an
         * HTTP client, so it is safe for cheap pre-dispatch checks.
         */
        fun findSocialResolver(
            url: String,
            resolvers: List<PlatformResolver> = defaultSocialResolvers,
        ): PlatformResolver? = resolvers.firstOrNull { it.canResolve(url) && it.platform != Platform.GENERIC }
    }

    /**
     * Finds the first resolver matching the given [url] and extracts the structured [PeekPost].
     * Throws [UnsupportedPlatformException] if no resolver supports the URL.
     */
    suspend fun peek(url: String): PeekPost {
        val resolver = findResolver(url) ?: throw UnsupportedPlatformException(url)
        return resolver.resolve(url, httpClient)
    }

    /**
     * Resolves the [url], or returns null if no resolver matches or if resolving fails with an exception.
     * Coroutine [CancellationException] is always rethrown.
     */
    suspend fun peekOrNull(url: String): PeekPost? {
        val resolver = findResolver(url) ?: return null
        return try {
            resolver.resolve(url, httpClient)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Resolver '{}' failed to resolve '{}', degrading to null (cause={}, err={})",
                resolver.platform,
                url,
                e::class.simpleName ?: "Exception",
                e.message ?: "no message",
            )
            null
        }
    }

    /**
     * Checks if any registered resolver can handle this [url].
     */
    fun canResolve(url: String): Boolean = findResolver(url) != null

    /**
     * Checks if any registered social media resolver (excluding generic web fallback) can handle this [url].
     */
    fun canResolveSocial(url: String): Boolean {
        val resolver = findResolver(url) ?: return false
        return resolver.platform != Platform.GENERIC
    }

    /**
     * Finds a matching resolver for the given [url], or null if none match.
     */
    fun findResolver(url: String): PlatformResolver? = resolvers.firstOrNull { it.canResolve(url) }

    /**
     * Cleans the URL by stripping tracking parameters.
     */
    fun cleanUrl(url: String): String = UrlSanitizer.clean(url)

    /**
     * Checks if the URL contains tracking parameters.
     */
    fun hasTrackingParams(url: String): Boolean = UrlSanitizer.hasTrackingParams(url)

    /**
     * Closes the underlying [httpClient] when this client owns it. Callers that supplied a
     * shared [httpClient] ([ownsHttpClient] = false) leave its lifecycle untouched.
     */
    override fun close() {
        if (ownsHttpClient) {
            (httpClient as? AutoCloseable)?.close()
        }
    }
}
