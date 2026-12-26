package dev.socialpeek.resolver.youtube

import dev.socialpeek.exception.HttpStatusException
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.test.createMockHttpClient
import dev.socialpeek.test.jsonResponse
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class YouTubeResolverCommentInjectionTest {
    @Test
    fun `resolve should never request commentThreads when includeComments defaults to false`() =
        runTest {
            val resolverWithKey = YouTubeResolver(apiKey = "TEST_API_KEY")
            val videosJson =
                """
                {
                  "items": [
                    {
                      "snippet": {
                        "title": "Comments Not Opted In",
                        "channelTitle": "Creator",
                        "channelId": "UC123"
                      },
                      "contentDetails": {
                        "duration": "PT1M0S"
                      }
                    }
                  ]
                }
                """.trimIndent()

            val requestedPaths = mutableListOf<String>()
            val client =
                createMockHttpClient { request ->
                    requestedPaths.add(request.url.encodedPath)
                    when {
                        request.url.encodedPath.contains("/videos") -> {
                            jsonResponse(videosJson)
                        }

                        request.url.encodedPath.contains("/commentThreads") -> {
                            fail("commentThreads must not be requested when includeComments is false")
                        }

                        else -> {
                            jsonResponse("Not found", status = HttpStatusCode.NotFound)
                        }
                    }
                }

            val post = resolverWithKey.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", client)

            assertTrue(post.comments.isEmpty(), "comments must be empty when includeComments is false")
            assertFalse(
                requestedPaths.any { it.contains("commentThreads") },
                "no /commentThreads request may be made when includeComments is false",
            )
        }

    @Test
    fun `resolve should fetch videos and commentThreads concurrently when includeComments is true`() =
        runTest {
            val resolverWithKey = YouTubeResolver(apiKey = "TEST_API_KEY", includeComments = true)
            val videosJson =
                """
                {
                  "items": [
                    {
                      "snippet": {
                        "title": "Concurrent Fetch Video",
                        "channelTitle": "Creator",
                        "channelId": "UC123"
                      },
                      "contentDetails": {
                        "duration": "PT1M0S"
                      }
                    }
                  ]
                }
                """.trimIndent()

            // Barrier: /commentThreads signals it started; /videos refuses to return until that
            // signal arrives. Under serial execution /videos would block until the timeout below
            // expires, proving the two requests overlap.
            val commentsStarted = CompletableDeferred<Unit>()
            val client =
                createMockHttpClient { request ->
                    when {
                        request.url.encodedPath.contains("/commentThreads") -> {
                            commentsStarted.complete(Unit)
                            jsonResponse("""{"items":[]}""")
                        }

                        request.url.encodedPath.contains("/videos") -> {
                            val started = withTimeoutOrNull(5_000) { commentsStarted.await() }
                            assertNotNull(started, "/videos must not block past a concurrently started /commentThreads")
                            jsonResponse(videosJson)
                        }

                        else -> {
                            jsonResponse("Not found", status = HttpStatusCode.NotFound)
                        }
                    }
                }

            val post = resolverWithKey.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", client)

            assertEquals("Concurrent Fetch Video", post.title)
            assertTrue(commentsStarted.isCompleted, "commentThreads must have started while /videos was in flight")
        }

    @Test
    fun `resolve should fall back to oEmbed when Data API returns 403 with includeComments enabled`() =
        runTest {
            val resolverWithKey = YouTubeResolver(apiKey = "EXHAUSTED_KEY", includeComments = true)
            val oembedJson =
                """
                {
                    "title": "Fallback Oembed Title With Comments Flag",
                    "author_name": "Fallback Creator",
                    "author_url": "https://www.youtube.com/@FallbackCreator"
                }
                """.trimIndent()

            val client =
                createMockHttpClient { request ->
                    when {
                        request.url.encodedPath.contains("/videos") -> jsonResponse("Quota Exceeded", status = HttpStatusCode.Forbidden)
                        request.url.host.contains("youtube.com") && request.url.encodedPath.contains("/oembed") -> jsonResponse(oembedJson)
                        else -> jsonResponse("Not Found", status = HttpStatusCode.NotFound)
                    }
                }

            val post = resolverWithKey.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", client)

            assertEquals("Fallback Oembed Title With Comments Flag", post.title)
            assertEquals("Fallback Creator", post.author.displayName)
            assertTrue(post.comments.isEmpty(), "comments must be empty after falling back to oEmbed")
            assertTrue(post.rawData.isEmpty(), "rawData must be empty after falling back to oEmbed")
        }

    @Test
    fun `resolve marks commentsDegraded on transient commentThreads failures (429, 5xx, timeout, 403 quota)`() =
        runTest {
            val resolverWithKey = YouTubeResolver(apiKey = "TEST_API_KEY", includeComments = true)
            val videosJson =
                """
                {
                  "items": [
                    {
                      "snippet": {
                        "title": "Transient Comment Failure Video",
                        "channelTitle": "Creator",
                        "channelId": "UC123"
                      },
                      "contentDetails": {
                        "duration": "PT2M0S"
                      }
                    }
                  ]
                }
                """.trimIndent()
            val quotaExceededJson =
                """
                {
                  "error": {
                    "code": 403,
                    "message": "Quota exceeded even when comments are not disabled",
                    "errors": [
                      {
                        "domain": "youtube.quota",
                        "reason": "quotaExceeded"
                      }
                    ]
                  }
                }
                """.trimIndent()

            val transientCases =
                listOf(
                    "429" to
                        createMockHttpClient { request ->
                            if (request.url.encodedPath.contains("/videos")) {
                                jsonResponse(videosJson)
                            } else {
                                jsonResponse("Rate limited", status = HttpStatusCode.TooManyRequests)
                            }
                        },
                    "503" to
                        createMockHttpClient { request ->
                            if (request.url.encodedPath.contains("/videos")) {
                                jsonResponse(videosJson)
                            } else {
                                jsonResponse("Service Unavailable", status = HttpStatusCode.ServiceUnavailable)
                            }
                        },
                    "403 quotaExceeded" to
                        createMockHttpClient { request ->
                            if (request.url.encodedPath.contains("/videos")) {
                                jsonResponse(videosJson)
                            } else {
                                jsonResponse(quotaExceededJson, status = HttpStatusCode.Forbidden)
                            }
                        },
                    "timeout/IO" to
                        createMockHttpClient { request ->
                            if (request.url.encodedPath.contains("/videos")) {
                                jsonResponse(videosJson)
                            } else {
                                throw IOException("socket timeout")
                            }
                        },
                )

            for ((label, client) in transientCases) {
                val post = resolverWithKey.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", client)
                assertEquals("Transient Comment Failure Video", post.title, "video title must still resolve for $label")
                assertEquals("120", post.rawData["durationSeconds"], "durationSeconds must still populate for $label")
                assertTrue(post.comments.isEmpty(), "comments must degrade to empty for $label")
                assertEquals(
                    "true",
                    post.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                    "transient commentThreads failure ($label) must set ${YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED}=true",
                )
            }
        }

    @Test
    fun `resolve treats non-403 HttpStatusException containing commentsDisabled as transient`() =
        runTest {
            val resolverWithKey = YouTubeResolver(apiKey = "TEST_API_KEY", includeComments = true)
            val videosJson =
                """
                {
                  "items": [
                    {
                      "snippet": {
                        "title": "Non-403 Disabled Body",
                        "channelTitle": "Creator",
                        "channelId": "UC123"
                      },
                      "contentDetails": {
                        "duration": "PT1M0S"
                      }
                    }
                  ]
                }
                """.trimIndent()

            for (status in listOf(HttpStatusCode.InternalServerError, HttpStatusCode.BadRequest)) {
                val client =
                    createMockHttpClient { request ->
                        if (request.url.encodedPath.contains("/videos")) {
                            jsonResponse(videosJson)
                        } else {
                            jsonResponse("commentsDisabled", status = status)
                        }
                    }
                val post = resolverWithKey.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", client)
                assertEquals(
                    "true",
                    post.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                    "non-403 HttpStatusException ($status) must be treated as transient even when the body mentions commentsDisabled",
                )
            }
        }

    @Test
    fun `resolve treats untyped HTTP 403 message from custom clients as transient`() =
        runTest {
            val resolverWithKey = YouTubeResolver(apiKey = "TEST_API_KEY", includeComments = true)
            val videosJson =
                """
                {
                  "items": [
                    {
                      "snippet": {
                        "title": "Untyped 403 Body",
                        "channelTitle": "Creator",
                        "channelId": "UC123"
                      },
                      "contentDetails": {
                        "duration": "PT1M0S"
                      }
                    }
                  ]
                }
                """.trimIndent()
            val customClient =
                object : SocialPeekHttpClient {
                    override suspend fun get(
                        url: String,
                        headers: Map<String, String>,
                    ): String {
                        if (url.contains("/commentThreads")) {
                            throw RuntimeException("HTTP 403: commentsDisabled")
                        }
                        return videosJson
                    }

                    override suspend fun resolveFinalUrl(
                        url: String,
                        headers: Map<String, String>,
                    ): String = url
                }

            val post = resolverWithKey.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", customClient)
            assertTrue(
                post.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED] == "true",
                "untyped RuntimeException must not be classified as permanently disabled",
            )
        }

    @Test
    fun `resolve omits commentsDegraded for permanent commentsDisabled 403 and empty comment lists`() =
        runTest {
            val resolverWithKey = YouTubeResolver(apiKey = "TEST_API_KEY", includeComments = true)
            val videosJson =
                """
                {
                  "items": [
                    {
                      "snippet": {
                        "title": "Comments Disabled Video",
                        "channelTitle": "Creator",
                        "channelId": "UC123"
                      },
                      "contentDetails": {
                        "duration": "PT1M0S"
                      }
                    }
                  ]
                }
                """.trimIndent()
            val disabledJson =
                """
                {
                  "error": {
                    "code": 403,
                    "message": "The video identified by the videoId parameter has disabled comments.",
                    "errors": [
                      {
                        "domain": "youtube.commentThread",
                        "reason": "commentsDisabled"
                      }
                    ]
                  }
                }
                """.trimIndent()

            val nonDegradedCases =
                listOf(
                    "403 JSON commentsDisabled" to (disabledJson to HttpStatusCode.Forbidden),
                    "403 text Comments Disabled" to ("Comments Disabled" to HttpStatusCode.Forbidden),
                    "200 empty items" to ("""{"items":[]}""" to HttpStatusCode.OK),
                )

            for ((label, responseSpec) in nonDegradedCases) {
                val (body, status) = responseSpec
                val client =
                    createMockHttpClient { request ->
                        if (request.url.encodedPath.contains("/videos")) {
                            jsonResponse(videosJson)
                        } else {
                            jsonResponse(body, status = status)
                        }
                    }
                val post = resolverWithKey.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", client)
                assertTrue(post.comments.isEmpty(), "comments must be empty for $label")
                assertNull(
                    post.rawData[YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED],
                    "non-transient outcome ($label) must not set ${YouTubeResolver.RAW_DATA_COMMENTS_DEGRADED}",
                )
            }
        }
}
