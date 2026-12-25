package luna.core.ai

import dev.socialpeek.SocialPeekClient
import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import dev.socialpeek.network.KtorSocialPeekHttpClient
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.PlatformResolver
import dev.socialpeek.resolver.youtube.YouTubeResolver
import dev.socialpeek.util.UrlSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves dedicated social-platform links (X, Facebook, Instagram, Threads, Bilibili, Reddit,
 * YouTube) into structured [PeekPost] previews for the AI context pipeline.
 *
 * Platform matching is pure CPU work over the SocialPeek resolver set; the underlying HTTP client
 * is created lazily only when an actual fetch is needed.
 */
interface SocialPeekLinkEnricher : AutoCloseable {
    companion object {
        /**
         * Adapts an existing [SocialPeekClient] (e.g. a test override or standalone client) into
         * an enricher, delegating matching, peeking, and close to the wrapped client.
         * Note: `includeYouTubeComments` is governed by the wrapped client's configured resolvers.
         */
        fun fromClient(client: SocialPeekClient): SocialPeekLinkEnricher =
            object : SocialPeekLinkEnricher {
                override fun matchSocialPlatform(url: String): Platform? = client.findResolver(url)?.platform?.takeIf { it != Platform.GENERIC }

                override suspend fun peekOrNull(
                    url: String,
                    includeYouTubeComments: Boolean,
                ): PeekPost? = client.peekOrNull(url)

                override fun close() {
                    client.close()
                }
            }
    }

    /**
     * Returns the dedicated social platform matching [url], or `null` for generic/unknown URLs.
     * Pure CPU work: never allocates or touches an HTTP client.
     */
    fun matchSocialPlatform(url: String): Platform?

    /**
     * Resolves [url] into a [PeekPost], or returns `null` when unsupported, closed, or resolution
     * fails. [includeYouTubeComments] opts YouTube resolutions into audience-comment fetching
     * (used by AI context injection); it is ignored for other platforms.
     */
    suspend fun peekOrNull(
        url: String,
        includeYouTubeComments: Boolean = false,
    ): PeekPost?

    /** Releases resources. Idempotent; safe to call multiple times. */
    override fun close() = Unit
}

/**
 * Default [SocialPeekLinkEnricher] with a bounded LRU short-TTL cache keyed by canonical URL,
 * per-key single-flight coalescing (cancellation-safe leader/waiter retry), transient-failure
 * eviction (failures are never cached), and lazy single HTTP client lifecycle management.
 */
class DefaultSocialPeekLinkEnricher(
    youtubeApiKey: String? = null,
    httpClient: SocialPeekHttpClient? = null,
    private val ownsHttpClient: Boolean = httpClient == null,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val httpClientFactory: () -> SocialPeekHttpClient = { KtorSocialPeekHttpClient() },
) : SocialPeekLinkEnricher {
    companion object {
        /** Default cache entry lifetime: 5 minutes. */
        const val DEFAULT_TTL_MILLIS = 5 * 60 * 1000L

        /** Default bounded LRU cache capacity. */
        const val DEFAULT_MAX_ENTRIES = 256

        private val logger = LoggerFactory.getLogger(DefaultSocialPeekLinkEnricher::class.java)
    }

    private data class CacheKey(
        val normalizedUrl: String,
        val includeComments: Boolean,
    )

    private data class CacheEntry(
        val post: PeekPost,
        val expiresAtMillis: Long,
    )

    private val normalizedApiKey = youtubeApiKey?.takeIf { it.isNotBlank() }
    private val previewResolvers = SocialPeekClient.socialResolvers(normalizedApiKey, includeYouTubeComments = false)
    private val aiResolvers = SocialPeekClient.socialResolvers(normalizedApiKey, includeYouTubeComments = true)

    private val cacheLock = Any()
    private val maxCacheEntries = maxOf(1, maxEntries)

    private val cache =
        object : LinkedHashMap<CacheKey, CacheEntry>(maxCacheEntries, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean = size > maxCacheEntries
        }

    private val inFlight = ConcurrentHashMap<CacheKey, CompletableDeferred<PeekPost?>>()
    private val clientLock = Any()

    @Volatile
    private var activeHttpClient: SocialPeekHttpClient? = httpClient

    @Volatile
    private var closed = false

    /** Whether this enricher has been closed via [close]. */
    val isClosed: Boolean get() = closed

    internal fun hasActiveHttpClient(): Boolean = activeHttpClient != null

    override fun matchSocialPlatform(url: String): Platform? = SocialPeekClient.findSocialResolver(url, previewResolvers)?.platform

    override suspend fun peekOrNull(
        url: String,
        includeYouTubeComments: Boolean,
    ): PeekPost? {
        if (closed) return null
        val matchedResolver = SocialPeekClient.findSocialResolver(url, previewResolvers) ?: return null
        val platform = matchedResolver.platform
        val effectiveIncludeComments = platform == Platform.YOUTUBE && includeYouTubeComments
        val resolver =
            if (effectiveIncludeComments) {
                SocialPeekClient.findSocialResolver(url, aiResolvers) ?: matchedResolver
            } else {
                matchedResolver
            }
        val cleaned = UrlSanitizer.clean(url, platform)
        val normalizedUrl = ContextUrlClassifier.normalizeUrl(cleaned) ?: cleaned.trim()
        val fullKey = CacheKey(normalizedUrl, true)
        val previewKey = CacheKey(normalizedUrl, false)

        if (platform != Platform.YOUTUBE) {
            // Non-YouTube platforms ignore the comment flag: share one cache entry and flight.
            return resolveWithSingleFlight(url, resolver, previewKey)
        }
        if (!effectiveIncludeComments) {
            // Preview callers may reuse a richer full (comment-bearing) entry or in-flight fetch
            // without ever becoming a leader under fullKey with a comment-less resolver.
            readCached(fullKey)?.let { return it.copy(originalUrl = url) }
            readCached(previewKey)?.let { return it.copy(originalUrl = url) }
            val existingFull = inFlight[fullKey]
            if (existingFull != null) {
                val coalesced = awaitInFlightOrNull(fullKey, existingFull, url)
                if (coalesced != null) {
                    return coalesced.post?.let { post ->
                        post.copy(rawData = post.rawData - YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED)
                    }
                }
                readCached(fullKey)?.let { return it.copy(originalUrl = url) }
            }
            return resolveWithSingleFlight(url, resolver, previewKey, fallbackFullKey = fullKey)
        }
        // Audience-feedback (AI) callers must never be served a comment-less preview entry.
        return resolveWithSingleFlight(url, resolver, fullKey)
    }

    private data class AwaitedFlight(
        val post: PeekPost?,
    )

    private suspend fun awaitInFlightOrNull(
        key: CacheKey,
        existing: CompletableDeferred<PeekPost?>,
        url: String,
    ): AwaitedFlight? =
        try {
            AwaitedFlight(existing.await()?.copy(originalUrl = url))
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            inFlight.remove(key, existing)
            null
        }

    /**
     * Leader/waiter single-flight loop: checks the cache first, then the first caller for [key]
     * performs the fetch and completes the shared [CompletableDeferred]; concurrent callers await
     * it. If the awaited leader is cancelled while this coroutine is still active, loop around and
     * retry instead of failing or hanging.
     */
    private suspend fun resolveWithSingleFlight(
        url: String,
        resolver: PlatformResolver,
        key: CacheKey,
        fallbackFullKey: CacheKey? = null,
    ): PeekPost? {
        while (true) {
            if (closed) return null
            if (fallbackFullKey != null) {
                readCached(fallbackFullKey)?.let { return it.copy(originalUrl = url) }
            }
            readCached(key)?.let { return it.copy(originalUrl = url) }
            val deferred = CompletableDeferred<PeekPost?>()
            val existing = inFlight.putIfAbsent(key, deferred)
            if (existing == null) {
                return fetchAsLeader(url, resolver, key, deferred)
            }
            val awaited = awaitInFlightOrNull(key, existing, url)
            if (awaited != null) return awaited.post
        }
    }

    private suspend fun fetchAsLeader(
        url: String,
        resolver: PlatformResolver,
        key: CacheKey,
        deferred: CompletableDeferred<PeekPost?>,
    ): PeekPost? =
        try {
            val client = obtainHttpClient()
            if (client == null) {
                deferred.complete(null)
                return null
            }
            val post = resolver.resolve(url, client)
            storeInCache(key, post)
            deferred.complete(post)
            post.copy(originalUrl = url)
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Failed to resolve URL '{}' via SocialPeek ({}); degrading without caching failure",
                url,
                e.message ?: e::class.simpleName,
                e,
            )
            deferred.complete(null)
            null
        } finally {
            inFlight.remove(key, deferred)
        }

    private fun obtainHttpClient(): SocialPeekHttpClient? {
        if (closed) return null
        activeHttpClient?.let { if (!closed) return it }
        synchronized(clientLock) {
            if (closed) return null
            activeHttpClient?.let { return it }
            val created = httpClientFactory()
            activeHttpClient = created
            return created
        }
    }

    private fun storeInCache(
        key: CacheKey,
        post: PeekPost,
    ) {
        if (closed) return
        val commentsDegraded = key.includeComments && post.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED] == "true"
        synchronized(cacheLock) {
            if (commentsDegraded) {
                // Transient commentThreads failure: cache only under previewKey so preview callers
                // reuse video metadata while subsequent AI callers retry commentThreads.
                val previewPost = post.copy(rawData = post.rawData - YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED)
                cache[CacheKey(key.normalizedUrl, false)] = CacheEntry(previewPost, clock() + ttlMillis)
                return
            }
            cache[key] = CacheEntry(post, clock() + ttlMillis)
            if (key.includeComments) {
                // The full entry supersedes any comment-less preview entry for the same URL.
                cache.remove(CacheKey(key.normalizedUrl, false))
            }
        }
    }

    private fun readCached(key: CacheKey): PeekPost? =
        synchronized(cacheLock) {
            val entry = cache[key] ?: return@synchronized null
            if (clock() >= entry.expiresAtMillis) {
                cache.remove(key)
                null
            } else {
                entry.post
            }
        }

    override fun close() {
        synchronized(clientLock) {
            if (closed) return
            closed = true
            val client = activeHttpClient
            activeHttpClient = null
            if (ownsHttpClient) {
                (client as? AutoCloseable)?.close()
            }
        }
        synchronized(cacheLock) { cache.clear() }
        inFlight.keys.toList().forEach { key ->
            inFlight.remove(key)?.cancel(CancellationException("SocialPeekLinkEnricher closed"))
        }
    }
}
