package luna.core.ai

import dev.socialpeek.exception.RateLimitedException
import dev.socialpeek.model.Platform
import dev.socialpeek.network.KtorSocialPeekHttpClient
import dev.socialpeek.network.SocialPeekHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Behavior tests for [SocialPeekLinkEnricher] / [DefaultSocialPeekLinkEnricher]: pure-CPU platform
 * matching, normalized TTL/LRU caching, single-flight coalescing with cancellation-safe retries,
 * transient-failure eviction, YouTube comment opt-in semantics, and Ktor client lifecycle shutdown.
 */
class SocialPeekLinkEnricherTest {
    private companion object {
        const val VIDEO_JSON =
            """{"items":[{"snippet":{"title":"Test Video","description":"Desc","channelTitle":"Test Channel","channelId":"UCtest"},"contentDetails":{"duration":"PT2M30S"}}]}"""
        const val COMMENTS_JSON =
            """{"items":[{"snippet":{"topLevelComment":{"snippet":{"authorDisplayName":"Viewer","textDisplay":"Great video","likeCount":7}}}}]}"""
        const val OEMBED_JSON =
            """{"title":"Test Video","author_name":"Test Channel","author_url":"https://www.youtube.com/@test"}"""

        fun ytUrl(id: String = "dQw4w9WgXcQ"): String = "https://www.youtube.com/watch?v=$id"

        fun defaultResponder(url: String): String =
            when {
                url.contains("/commentThreads") -> COMMENTS_JSON
                url.contains("/videos") -> VIDEO_JSON
                else -> OEMBED_JSON
            }
    }

    /** Recording fake that delegates to [responder]; tracks every requested URL in order. */
    private class FakeSocialPeekHttpClient(
        private val responder: (String) -> String,
    ) : SocialPeekHttpClient {
        val requestedUrls = mutableListOf<String>()
        val callCount: Int get() = requestedUrls.size

        override suspend fun get(
            url: String,
            headers: Map<String, String>,
        ): String {
            requestedUrls += url
            return responder(url)
        }

        override suspend fun resolveFinalUrl(
            url: String,
            headers: Map<String, String>,
        ): String = url

        fun countMatching(fragment: String): Int = requestedUrls.count { it.contains(fragment) }
    }

    @Test
    fun `matchSocialPlatform resolves dedicated platforms purely on CPU without allocating an HTTP client`() {
        var factoryCalls = 0
        val enricher =
            DefaultSocialPeekLinkEnricher(
                httpClientFactory = {
                    factoryCalls++
                    FakeSocialPeekHttpClient(::defaultResponder)
                },
            )
        try {
            assertEquals(Platform.X, enricher.matchSocialPlatform("https://x.com/Kotlin/status/1800000000000000000"), "X status URL must match Platform.X")
            assertEquals(
                Platform.FACEBOOK,
                enricher.matchSocialPlatform("https://www.facebook.com/Meta/posts/10158000000000000"),
                "Facebook post URL must match Platform.FACEBOOK",
            )
            assertEquals(Platform.YOUTUBE, enricher.matchSocialPlatform(ytUrl()), "YouTube watch URL must match Platform.YOUTUBE")
            assertNull(enricher.matchSocialPlatform("https://example.com/article"), "general web URL must not match a dedicated social platform")
            assertNull(enricher.matchSocialPlatform("not-a-url"), "malformed input must not match a dedicated social platform")
            assertEquals(0, factoryCalls, "matchSocialPlatform must never invoke httpClientFactory")
            assertFalse(enricher.hasActiveHttpClient(), "no HTTP client may be active after pure-CPU matching")
        } finally {
            enricher.close()
        }
    }

    @Test
    fun `fromClient adapter delegates platform matching and peeking to the wrapped client`() =
        runTest {
            val fake = FakeSocialPeekHttpClient(::defaultResponder)
            val client = SocialPeekFactory.buildClient("yt-secret-key", httpClient = fake)
            val enricher = SocialPeekLinkEnricher.fromClient(client)
            try {
                assertEquals(Platform.YOUTUBE, enricher.matchSocialPlatform(ytUrl()), "adapter must delegate platform matching")
                assertNull(enricher.matchSocialPlatform("https://example.com/article"), "adapter must not match general web URLs")
                val post = enricher.peekOrNull(ytUrl())
                assertNotNull(post, "adapter must delegate peekOrNull to the wrapped client")
                assertEquals(1, fake.countMatching("/videos"), "delegated peek must fetch through the wrapped client")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `cached entries are shared across tracking-param variants and expire after TTL`() =
        runTest {
            var now = 1_000L
            val fake = FakeSocialPeekHttpClient(::defaultResponder)
            val enricher =
                DefaultSocialPeekLinkEnricher(
                    youtubeApiKey = "yt-key",
                    httpClient = fake,
                    ttlMillis = 60_000L,
                    clock = { now },
                )
            try {
                val plain = ytUrl()
                val tracked = "$plain&si=shareToken&utm_source=newsletter"
                val first = enricher.peekOrNull(plain)
                val second = enricher.peekOrNull(tracked)
                assertNotNull(first, "clean-variant fetch must resolve")
                assertNotNull(second, "tracked-variant fetch must resolve")
                assertEquals(1, fake.callCount, "tracking-param variant must hit the shared normalized cache entry")
                assertEquals(plain, first.originalUrl, "each caller must see its own exact originalUrl on the clean variant")
                assertEquals(tracked, second.originalUrl, "each caller must see its own exact originalUrl on the tracked variant")

                now += 60_000L // clock() >= expiresAtMillis => expired
                enricher.peekOrNull(plain)
                assertEquals(2, fake.callCount, "expired entry must be re-fetched at TTL boundary")
                enricher.peekOrNull(plain)
                assertEquals(2, fake.callCount, "freshly re-fetched entry must be cached again")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `bounded LRU cache evicts the least recently used entry beyond maxEntries`() =
        runTest {
            val fake = FakeSocialPeekHttpClient(::defaultResponder)
            val enricher =
                DefaultSocialPeekLinkEnricher(
                    youtubeApiKey = "yt-key",
                    httpClient = fake,
                    maxEntries = 2,
                    clock = { 1_000L },
                )
            try {
                val urlA = ytUrl("aaaaaaaaaaa")
                val urlB = ytUrl("bbbbbbbbbbb")
                val urlC = ytUrl("ccccccccccc")
                enricher.peekOrNull(urlA)
                enricher.peekOrNull(urlB)
                enricher.peekOrNull(urlA) // touch A: B becomes the least-recently-used entry
                enricher.peekOrNull(urlC) // inserting C evicts LRU entry B
                enricher.peekOrNull(urlB) // B was evicted, so this re-fetches

                assertEquals(1, fake.countMatching("aaaaaaaaaaa"), "recently used entry A must survive eviction")
                assertEquals(2, fake.countMatching("bbbbbbbbbbb"), "least-recently-used entry B must be evicted and re-fetched")
                assertEquals(1, fake.countMatching("ccccccccccc"), "newly inserted entry C must be cached")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `concurrent callers for one URL coalesce into a single in-flight HTTP request`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val firstCallStarted = CompletableDeferred<Unit>()
            var calls = 0
            val fake =
                object : SocialPeekHttpClient {
                    override suspend fun get(
                        url: String,
                        headers: Map<String, String>,
                    ): String {
                        calls++
                        if (calls == 1) {
                            firstCallStarted.complete(Unit)
                            gate.await()
                        }
                        return if (url.contains("/commentThreads")) COMMENTS_JSON else VIDEO_JSON
                    }

                    override suspend fun resolveFinalUrl(
                        url: String,
                        headers: Map<String, String>,
                    ): String = url
                }
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl()
                val callers = List(5) { async { enricher.peekOrNull(url) } }
                firstCallStarted.await()
                gate.complete(Unit)
                callers.forEach { caller ->
                    val post = caller.await()
                    assertNotNull(post, "every coalesced caller must receive the resolved post")
                }
                assertEquals(1, calls, "N concurrent callers for one URL must trigger exactly one upstream HTTP call")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `waiter retries and succeeds when the single-flight leader coroutine is cancelled`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val firstCallStarted = CompletableDeferred<Unit>()
            var calls = 0
            val fake =
                object : SocialPeekHttpClient {
                    override suspend fun get(
                        url: String,
                        headers: Map<String, String>,
                    ): String {
                        calls++
                        if (calls == 1) {
                            firstCallStarted.complete(Unit)
                            gate.await()
                        }
                        return VIDEO_JSON
                    }

                    override suspend fun resolveFinalUrl(
                        url: String,
                        headers: Map<String, String>,
                    ): String = url
                }
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl()
                val leader = async { enricher.peekOrNull(url) }
                firstCallStarted.await() // leader is suspended inside the first upstream call
                val waiter = async { enricher.peekOrNull(url) }
                repeat(20) { yield() } // let the waiter suspend on the leader's deferred
                leader.cancel()
                gate.complete(Unit)
                val recovered = waiter.await()
                assertNotNull(recovered, "waiter must retry as a new leader and succeed after leader cancellation")
                assertEquals(2, calls, "exactly one retry fetch must follow the cancelled leader")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `transient upstream failures degrade to null without being cached`() =
        runTest {
            var failMode = true
            var calls = 0
            val fake =
                object : SocialPeekHttpClient {
                    override suspend fun get(
                        url: String,
                        headers: Map<String, String>,
                    ): String {
                        calls++
                        if (failMode) throw RateLimitedException(url, "youtube")
                        return VIDEO_JSON
                    }

                    override suspend fun resolveFinalUrl(
                        url: String,
                        headers: Map<String, String>,
                    ): String = url
                }
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl()
                val degraded = enricher.peekOrNull(url)
                assertNull(degraded, "transient 429 must degrade to null instead of caching a failure state")
                val callsDuringFailure = calls
                assertTrue(callsDuringFailure >= 1, "failure path must have attempted upstream fetches")

                failMode = false
                val recovered = enricher.peekOrNull(url)
                assertNotNull(recovered, "next call must succeed once upstream recovers (failure was not cached)")
                assertEquals(callsDuringFailure + 1, calls, "recovery must re-fetch rather than serve a cached failure")
                enricher.peekOrNull(url)
                assertEquals(callsDuringFailure + 1, calls, "successful resolution must now be cached")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `YouTube comment fetching is opt-in and a cached full entry upgrades later previews`() =
        runTest {
            val fake = FakeSocialPeekHttpClient(::defaultResponder)
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl()
                val preview = enricher.peekOrNull(url, includeYouTubeComments = false)
                assertNotNull(preview, "preview fetch must resolve")
                assertTrue(preview.comments.isEmpty(), "preview fetch must not include comments")
                assertEquals(1, fake.countMatching("/videos"), "preview fetch must call the videos endpoint exactly once")
                assertEquals(0, fake.countMatching("/commentThreads"), "preview fetch must not call commentThreads")

                val ai = enricher.peekOrNull(url, includeYouTubeComments = true)
                assertNotNull(ai, "comment-enabled fetch must resolve")
                assertEquals(1, ai.comments.size, "comment-enabled fetch must attach audience comments")
                assertEquals(1, fake.countMatching("/commentThreads"), "comment-enabled fetch must call commentThreads exactly once")
                assertEquals(
                    2,
                    fake.countMatching("/videos"),
                    "comment-enabled fetch must not falsely reuse the comment-less preview cache entry",
                )

                val callsBefore = fake.callCount
                val previewAgain = enricher.peekOrNull(url, includeYouTubeComments = false)
                assertNotNull(previewAgain, "preview after full-entry caching must resolve")
                assertEquals(callsBefore, fake.callCount, "preview callers must reuse the cached full entry without extra HTTP calls")
                assertEquals(1, previewAgain.comments.size, "cached full entry must serve comments to preview callers too")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `close shuts down the lazily created Ktor client and blocks subsequent peeks`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        content = VIDEO_JSON,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            var factoryCalls = 0
            lateinit var ktorClient: KtorSocialPeekHttpClient
            val enricher =
                DefaultSocialPeekLinkEnricher(
                    youtubeApiKey = "yt-key",
                    httpClientFactory = {
                        factoryCalls++
                        KtorSocialPeekHttpClient(engine = engine).also { ktorClient = it }
                    },
                )
            try {
                assertFalse(enricher.hasActiveHttpClient(), "no HTTP client may exist before the first fetch")
                val post = enricher.peekOrNull(ytUrl())
                assertNotNull(post, "fetch through the lazily created Ktor client must succeed")
                assertTrue(enricher.hasActiveHttpClient(), "HTTP client must be active after the first fetch")

                enricher.close()
                assertTrue(enricher.isClosed, "enricher must report closed after close()")
                val job = ktorClient.ktor.coroutineContext[Job]
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { job?.join() }
                }
                assertFalse(ktorClient.ktor.isActive, "underlying Ktor client Job must complete when the enricher closes")

                assertNull(enricher.peekOrNull(ytUrl()), "closed enricher must return null without touching resolvers")
                assertEquals(1, factoryCalls, "closed enricher must never invoke httpClientFactory again")
            } finally {
                enricher.close() // idempotent: safe to call twice
            }
        }

    @Test
    fun `close leaves a caller supplied HTTP client open when ownsHttpClient is false`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        content = OEMBED_JSON,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val ktorClient = KtorSocialPeekHttpClient(engine = engine)
            val enricher =
                DefaultSocialPeekLinkEnricher(
                    httpClient = ktorClient,
                    ownsHttpClient = false,
                )
            try {
                val post = enricher.peekOrNull(ytUrl())
                assertNotNull(post, "fetch through the caller-supplied client must succeed")
                enricher.close()
                assertTrue(enricher.isClosed, "enricher must report closed after close()")
                val job = ktorClient.ktor.coroutineContext[Job]
                assertNotNull(job, "caller-supplied Ktor client must expose its Job")
                assertTrue(job.isActive, "caller-supplied client must stay open when ownsHttpClient is false")
                assertNull(enricher.peekOrNull(ytUrl()), "closed enricher must return null")
            } finally {
                enricher.close()
                ktorClient.close()
            }
        }

    @Test
    fun `non-YouTube social URLs hit the TTL cache across preview and AI callers with one upstream call`() =
        runTest {
            val fxTwitterJson =
                """
                {
                  "code": 200,
                  "tweet": {
                    "id": "1800000000000000000",
                    "text": "Hello from Kotlin",
                    "author": { "screen_name": "Kotlin", "name": "Kotlin" },
                    "likes": 42
                  }
                }
                """.trimIndent()
            var calls = 0
            val fake =
                object : SocialPeekHttpClient {
                    override suspend fun get(
                        url: String,
                        headers: Map<String, String>,
                    ): String {
                        calls++
                        return fxTwitterJson
                    }

                    override suspend fun resolveFinalUrl(
                        url: String,
                        headers: Map<String, String>,
                    ): String = url
                }
            val enricher = DefaultSocialPeekLinkEnricher(httpClient = fake)
            try {
                val dirtyUrl = "https://x.com/Kotlin/status/1800000000000000000?s=20&t=abc"
                val cleanUrl = "https://x.com/Kotlin/status/1800000000000000000"

                val previewPost = enricher.peekOrNull(dirtyUrl, includeYouTubeComments = false)
                assertNotNull(previewPost, "first non-YouTube fetch must succeed")
                assertEquals(dirtyUrl, previewPost.originalUrl, "preview caller must receive its own originalUrl")

                val aiPost = enricher.peekOrNull(cleanUrl, includeYouTubeComments = true)
                assertNotNull(aiPost, "subsequent AI fetch must hit cache")
                assertEquals(cleanUrl, aiPost.originalUrl, "AI caller must receive its own originalUrl")
                assertEquals(1, calls, "non-YouTube social URLs must share a single cached upstream fetch")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `preview caller coalescing onto a cancelled full YouTube flight never poisons fullKey cache`() =
        runTest {
            val firstStarted = CompletableDeferred<Unit>()
            val holdFirst = CompletableDeferred<Unit>()
            var videosCalls = 0
            var commentsCalls = 0
            val fake =
                object : SocialPeekHttpClient {
                    override suspend fun get(
                        url: String,
                        headers: Map<String, String>,
                    ): String =
                        when {
                            url.contains("/videos") -> {
                                val callNo = ++videosCalls
                                if (callNo == 1) {
                                    firstStarted.complete(Unit)
                                    holdFirst.await()
                                }
                                VIDEO_JSON
                            }

                            url.contains("/commentThreads") -> {
                                commentsCalls++
                                COMMENTS_JSON
                            }

                            else -> {
                                error("Unexpected URL: $url")
                            }
                        }

                    override suspend fun resolveFinalUrl(
                        url: String,
                        headers: Map<String, String>,
                    ): String = url
                }
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl("CancelRace1")
                val aiLeader = async { enricher.peekOrNull(url, includeYouTubeComments = true) }
                firstStarted.await()

                val previewWaiter = async { enricher.peekOrNull(url, includeYouTubeComments = false) }
                yield()
                aiLeader.cancel()

                val previewResult = previewWaiter.await()
                assertNotNull(previewResult, "preview waiter must recover after AI leader cancellation")
                assertTrue(previewResult.comments.isEmpty(), "recovered preview fallback must not fetch comments")

                val aiAfter = enricher.peekOrNull(url, includeYouTubeComments = true)
                assertNotNull(aiAfter, "subsequent AI caller must resolve full video with comments")
                assertEquals(
                    1,
                    aiAfter.comments.size,
                    "fullKey cache must not be poisoned by the preview fallback after leader cancellation",
                )
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `waiter retries and succeeds when single-flight leader is cancelled on non-YouTube resolvers`() =
        runTest {
            val cases =
                listOf(
                    "https://www.bilibili.com/video/BV1xx411c7mD" to
                        """{"code":0,"data":{"bvid":"BV1xx411c7mD","title":"Test Bilibili","desc":"Desc","owner":{"mid":1,"name":"Author"}}}""",
                    "https://www.facebook.com/Meta/posts/10158000000000000" to
                        """<html><head><meta property="og:title" content="Meta"/><meta property="og:description" content="Hello FB"/></head></html>""",
                    "https://www.instagram.com/p/Cx123456789/" to
                        """<html><head><meta property="og:title" content="user on Instagram: &quot;Hello IG&quot;"/><meta property="og:description" content="10 likes - user: &quot;Hello IG&quot;"/></head></html>""",
                    "https://www.threads.net/@zuck/post/Cu123456789" to
                        """<html><head><meta property="og:title" content="Mark Zuckerberg (@zuck) on Threads"/><meta property="og:description" content="Hello Threads"/></head></html>""",
                    "https://www.reddit.com/r/kotlin/comments/abc123/test_post/" to
                        """[{"data":{"children":[{"data":{"id":"abc123","title":"Hello Reddit","selftext":"Body","author":"dev","subreddit":"kotlin","permalink":"/r/kotlin/comments/abc123/test_post/"}}]}}]""",
                )

            for ((url, payload) in cases) {
                val gate = CompletableDeferred<Unit>()
                val firstCallStarted = CompletableDeferred<Unit>()
                var primaryCalls = 0
                val fake =
                    object : SocialPeekHttpClient {
                        override suspend fun get(
                            requestUrl: String,
                            headers: Map<String, String>,
                        ): String {
                            if (requestUrl.endsWith("/about")) return "{}"
                            primaryCalls++
                            if (primaryCalls == 1) {
                                firstCallStarted.complete(Unit)
                                gate.await()
                            }
                            return payload
                        }

                        override suspend fun resolveFinalUrl(
                            requestUrl: String,
                            headers: Map<String, String>,
                        ): String = requestUrl
                    }
                val enricher = DefaultSocialPeekLinkEnricher(httpClient = fake)
                try {
                    val leader = async { enricher.peekOrNull(url) }
                    firstCallStarted.await()
                    val waiter = async { enricher.peekOrNull(url) }
                    repeat(20) { yield() }
                    leader.cancel()
                    gate.complete(Unit)

                    val recovered = waiter.await()
                    assertNotNull(recovered, "waiter must retry and succeed after leader cancellation for $url")
                    assertEquals(2, primaryCalls, "exactly one retry fetch must follow the cancelled leader for $url")
                } finally {
                    enricher.close()
                }
            }
        }
}
