package luna.core.ai

import dev.socialpeek.SocialPeekClient
import dev.socialpeek.model.PeekPost
import dev.socialpeek.network.KtorSocialPeekHttpClient
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.PlatformResolver

/**
 * Builds dedicated social-platform [SocialPeekClient] instances (excluding the generic web
 * fallback) and lazy `peekResolver` callbacks for AI context enrichment pipelines.
 */
object SocialPeekFactory {
    /**
     * Pure-CPU lookup of the first dedicated social resolver matching [url], or `null` when none
     * match. Never allocates an HTTP client, so it is safe for cheap pre-dispatch checks.
     */
    fun findSocialResolver(url: String): PlatformResolver? = SocialPeekClient.findSocialResolver(url)

    /**
     * Creates a [SocialPeekClient] over the dedicated social resolvers (no generic web fallback).
     * When [httpClient] is supplied the caller retains ownership unless [ownsHttpClient] is true;
     * otherwise a private [KtorSocialPeekHttpClient] is created and owned by the client.
     */
    fun buildClient(
        youtubeApiKey: String? = null,
        httpClient: SocialPeekHttpClient? = null,
        includeYouTubeComments: Boolean = true,
        ownsHttpClient: Boolean = (httpClient == null),
    ): SocialPeekClient =
        SocialPeekClient(
            resolvers =
                SocialPeekClient.socialResolvers(
                    youtubeApiKey = youtubeApiKey?.takeIf { it.isNotBlank() },
                    includeYouTubeComments = includeYouTubeComments,
                ),
            httpClient = httpClient ?: KtorSocialPeekHttpClient(),
            ownsHttpClient = ownsHttpClient,
        )

    /**
     * Returns a suspend `(url) -> PeekPost?` callback that resolves dedicated social links and
     * returns `null` for everything else. The underlying [SocialPeekClient] (and its HTTP client)
     * is created lazily on the first social URL, so unused callbacks allocate zero HTTP engines.
     */
    fun buildPeekResolver(youtubeApiKey: String? = null): suspend (String) -> PeekPost? {
        val client by lazy { buildClient(youtubeApiKey) }
        return { url ->
            if (findSocialResolver(url) == null) {
                null
            } else {
                client.peekOrNull(url)
            }
        }
    }
}
