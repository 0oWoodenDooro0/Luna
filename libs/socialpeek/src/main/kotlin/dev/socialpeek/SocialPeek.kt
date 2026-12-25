package dev.socialpeek

import dev.socialpeek.model.PeekPost
import dev.socialpeek.network.KtorSocialPeekHttpClient
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.PlatformResolver
import dev.socialpeek.util.UrlSanitizer

object SocialPeek {
    /**
     * Default global instance with all standard resolvers.
     */
    val defaultClient: SocialPeekClient by lazy {
        SocialPeekClient()
    }

    /**
     * Parses a social media [url] using the default client.
     */
    suspend fun peek(url: String): PeekPost = defaultClient.peek(url)

    /**
     * Safely parses a social media [url] or returns null on failure.
     */
    suspend fun peekOrNull(url: String): PeekPost? = defaultClient.peekOrNull(url)

    /**
     * Checks if the default client can resolve the given [url].
     */
    fun canResolve(url: String): Boolean = defaultClient.canResolve(url)

    /**
     * Checks if the default client can resolve the given [url] via a dedicated social platform resolver.
     */
    fun canResolveSocial(url: String): Boolean = defaultClient.canResolveSocial(url)

    /**
     * Convenience method to clean a URL without making a network request.
     */
    fun cleanUrl(url: String): String = UrlSanitizer.clean(url)

    /**
     * Checks if the given URL contains known tracking/marketing parameters.
     */
    fun hasTrackingParams(url: String): Boolean = UrlSanitizer.hasTrackingParams(url)

    /**
     * Builder for custom [SocialPeekClient] instances.
     */
    class Builder {
        private var httpClient: SocialPeekHttpClient? = null
        private val customResolvers = mutableListOf<PlatformResolver>()
        private var includeDefaults: Boolean = true
        private var youtubeApiKey: String? = null
        private var includeYouTubeComments: Boolean = false
        private var ownsHttpClient: Boolean? = null

        fun youtubeApiKey(key: String?) =
            apply {
                this.youtubeApiKey = key
            }

        fun includeYouTubeComments(include: Boolean) =
            apply {
                this.includeYouTubeComments = include
            }

        /**
         * Controls whether [build] closes the [httpClient] on [SocialPeekClient.close].
         * Defaults to true when the builder creates its own client, and false when a
         * caller-supplied shared client is passed via [httpClient].
         */
        fun ownsHttpClient(owns: Boolean) =
            apply {
                this.ownsHttpClient = owns
            }

        fun httpClient(client: SocialPeekHttpClient) =
            apply {
                this.httpClient = client
            }

        fun addResolver(resolver: PlatformResolver) =
            apply {
                this.customResolvers.add(resolver)
            }

        fun includeDefaultResolvers(include: Boolean) =
            apply {
                this.includeDefaults = include
            }

        fun build(): SocialPeekClient {
            val list = mutableListOf<PlatformResolver>()
            list.addAll(customResolvers)
            if (includeDefaults) {
                list.addAll(SocialPeekClient.defaultResolvers(youtubeApiKey, includeYouTubeComments))
            }
            val client = httpClient ?: KtorSocialPeekHttpClient()
            return SocialPeekClient(
                resolvers = list,
                httpClient = client,
                ownsHttpClient = ownsHttpClient ?: (httpClient == null),
            )
        }
    }

    fun builder(): Builder = Builder()
}
