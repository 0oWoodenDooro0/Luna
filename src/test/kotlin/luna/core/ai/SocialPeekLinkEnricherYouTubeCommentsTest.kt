package luna.core.ai

import dev.socialpeek.exception.HttpStatusException
import dev.socialpeek.exception.RateLimitedException
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.youtube.YouTubeResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cache-isolation tests for [DefaultSocialPeekLinkEnricher] when YouTube `commentThreads` fails
 * transiently (429, 5xx, timeout, 403 quota) versus permanently (403 `commentsDisabled`).
 */
class SocialPeekLinkEnricherYouTubeCommentsTest {
    private companion object {
        const val VIDEO_JSON =
            """{"items":[{"snippet":{"title":"Test Video","description":"Desc","channelTitle":"Test Channel","channelId":"UCtest"},"contentDetails":{"duration":"PT2M30S"}}]}"""
        const val COMMENTS_JSON =
            """{"items":[{"snippet":{"topLevelComment":{"snippet":{"authorDisplayName":"Viewer","textDisplay":"Great video","likeCount":7}}}}]}"""
        const val OEMBED_JSON =
            """{"title":"Test Video","author_name":"Test Channel","author_url":"https://www.youtube.com/@test"}"""
        const val DISABLED_COMMENTS_403_JSON =
            """{"error":{"code":403,"errors":[{"domain":"youtube.commentThread","reason":"commentsDisabled"}]}}"""
        const val QUOTA_EXCEEDED_403_JSON =
            """{"error":{"code":403,"errors":[{"domain":"youtube.quota","reason":"quotaExceeded"}]}}"""

        fun ytUrl(id: String): String = "https://www.youtube.com/watch?v=$id"
    }

    private class FakeSocialPeekHttpClient(
        private val responder: suspend (String) -> String,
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
    fun `transient YouTube commentThreads failure caches under previewKey only and lets later AI callers retry`() =
        runTest {
            val failures =
                listOf(
                    "429" to { url: String -> throw RateLimitedException(url, "youtube") },
                    "503" to { url: String -> throw HttpStatusException(url, 503, "Service Unavailable") },
                    "timeout" to { _: String -> throw IOException("socket timeout") },
                    "403 quotaExceeded" to { url: String -> throw HttpStatusException(url, 403, QUOTA_EXCEEDED_403_JSON) },
                )

            for ((index, failureCase) in failures.withIndex()) {
                val (label, failAction) = failureCase
                var failComments = true
                val fake =
                    FakeSocialPeekHttpClient { url ->
                        when {
                            url.contains("/commentThreads") -> if (failComments) failAction(url) else COMMENTS_JSON
                            url.contains("/videos") -> VIDEO_JSON
                            else -> OEMBED_JSON
                        }
                    }
                val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
                try {
                    val url = ytUrl("Degraded00$index")
                    val degraded = enricher.peekOrNull(url, includeYouTubeComments = true)
                    assertNotNull(degraded, "transient commentThreads failure ($label) must still degrade to video metadata")
                    assertTrue(degraded.comments.isEmpty(), "degraded response ($label) must have empty comments")
                    assertEquals(
                        "true",
                        degraded.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                        "direct AI caller ($label) must see the degraded marker",
                    )
                    assertEquals(1, fake.countMatching("/videos"), "first AI call ($label) must fetch /videos once")
                    assertEquals(1, fake.countMatching("/commentThreads"), "first AI call ($label) must attempt commentThreads once")

                    val preview = enricher.peekOrNull(url, includeYouTubeComments = false)
                    assertNotNull(preview, "preview caller ($label) must reuse degraded response cached under previewKey")
                    assertNull(
                        preview.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                        "cached preview entry ($label) must strip the AI-only commentsDegraded marker",
                    )
                    assertEquals(1, fake.countMatching("/videos"), "preview caller ($label) must hit previewKey without extra /videos")

                    failComments = false
                    val recovered = enricher.peekOrNull(url, includeYouTubeComments = true)
                    assertNotNull(recovered, "subsequent AI caller ($label) must retry after transient failure")
                    assertEquals(1, recovered.comments.size, "subsequent AI caller ($label) must receive recovered comments")
                    assertNull(
                        recovered.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                        "recovered full response ($label) must not carry commentsDegraded",
                    )
                    assertEquals(2, fake.countMatching("/commentThreads"), "subsequent AI caller ($label) must retry commentThreads")

                    val callsAfterRecovery = fake.callCount
                    val cachedAi = enricher.peekOrNull(url, includeYouTubeComments = true)
                    assertNotNull(cachedAi, "recovered full entry ($label) must be served from fullKey cache")
                    assertEquals(1, cachedAi.comments.size, "cached full entry ($label) must preserve recovered comments")
                    assertEquals(callsAfterRecovery, fake.callCount, "recovered full entry ($label) must not re-fetch")
                } finally {
                    enricher.close()
                }
            }
        }

    @Test
    fun `transient YouTube commentThreads failure preserves existing previewKey cache entry`() =
        runTest {
            var failComments = true
            val fake =
                FakeSocialPeekHttpClient { url ->
                    when {
                        url.contains("/commentThreads") -> {
                            if (failComments) throw RateLimitedException(url, "youtube")
                            COMMENTS_JSON
                        }

                        url.contains("/videos") -> {
                            VIDEO_JSON
                        }

                        else -> {
                            OEMBED_JSON
                        }
                    }
                }
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl("KeepPrev123")
                val initialPreview = enricher.peekOrNull(url, includeYouTubeComments = false)
                assertNotNull(initialPreview, "initial preview must resolve")
                assertEquals(1, fake.countMatching("/videos"), "initial preview must fetch /videos once")

                val degradedAi = enricher.peekOrNull(url, includeYouTubeComments = true)
                assertNotNull(degradedAi, "degraded AI call must still return video metadata")
                assertTrue(degradedAi.comments.isEmpty(), "degraded AI call must have empty comments")
                assertEquals(2, fake.countMatching("/videos"), "AI call must fetch /videos + /commentThreads")

                val previewAfterDegraded = enricher.peekOrNull(url, includeYouTubeComments = false)
                assertNotNull(previewAfterDegraded, "previewKey must remain cached after degraded AI fetch")
                assertEquals(
                    2,
                    fake.countMatching("/videos"),
                    "degraded AI fetch must not evict previewKey and force preview callers to re-fetch",
                )

                failComments = false
                val recoveredAi = enricher.peekOrNull(url, includeYouTubeComments = true)
                assertNotNull(recoveredAi, "AI caller must retry once commentThreads recovers")
                assertEquals(1, recoveredAi.comments.size, "recovered AI call must include comments")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `permanent YouTube commentsDisabled 403 caches under fullKey without retrying commentThreads`() =
        runTest {
            val fake =
                FakeSocialPeekHttpClient { url ->
                    when {
                        url.contains("/commentThreads") -> throw HttpStatusException(url, 403, DISABLED_COMMENTS_403_JSON)
                        url.contains("/videos") -> VIDEO_JSON
                        else -> OEMBED_JSON
                    }
                }
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl("Disabled123")
                val first = enricher.peekOrNull(url, includeYouTubeComments = true)
                assertNotNull(first, "comments-disabled video must still resolve video metadata")
                assertTrue(first.comments.isEmpty(), "comments-disabled video must have empty comments")
                assertNull(
                    first.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                    "permanently disabled comments must not set commentsDegraded",
                )
                assertEquals(1, fake.countMatching("/commentThreads"), "first AI call must query commentThreads once")

                val callsAfterFirst = fake.callCount
                val second = enricher.peekOrNull(url, includeYouTubeComments = true)
                assertNotNull(second, "subsequent AI caller must hit fullKey cache for permanently disabled comments")
                assertTrue(second.comments.isEmpty(), "cached comments-disabled video must remain comment-less")
                assertEquals(callsAfterFirst, fake.callCount, "permanently disabled comments must be cached under fullKey")
            } finally {
                enricher.close()
            }
        }

    @Test
    fun `preview caller coalescing onto a transiently degraded full flight receives clean preview metadata`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var failComments = true
            val fake =
                FakeSocialPeekHttpClient { url ->
                    when {
                        url.contains("/commentThreads") -> {
                            if (failComments) {
                                started.complete(Unit)
                                release.await()
                                throw RateLimitedException(url, "youtube")
                            }
                            COMMENTS_JSON
                        }

                        url.contains("/videos") -> {
                            VIDEO_JSON
                        }

                        else -> {
                            OEMBED_JSON
                        }
                    }
                }
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            try {
                val url = ytUrl("Coalesce123")
                val aiJob = async { enricher.peekOrNull(url, includeYouTubeComments = true) }
                started.await()
                val previewJob = async { enricher.peekOrNull(url, includeYouTubeComments = false) }
                repeat(10) { yield() }
                release.complete(Unit)

                val aiPost = aiJob.await()
                val previewPost = previewJob.await()
                assertNotNull(aiPost, "AI leader must still resolve video metadata")
                assertNotNull(previewPost, "coalesced preview waiter must receive video metadata")
                assertNull(
                    previewPost.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                    "coalesced preview caller must not see AI-only commentsDegraded marker",
                )

                failComments = false
                val retryAi = enricher.peekOrNull(url, includeYouTubeComments = true)
                assertNotNull(retryAi, "subsequent AI caller must retry after coalesced degraded flight")
                assertEquals(1, retryAi.comments.size, "subsequent AI caller must receive comments after recovery")
            } finally {
                enricher.close()
            }
        }
}
