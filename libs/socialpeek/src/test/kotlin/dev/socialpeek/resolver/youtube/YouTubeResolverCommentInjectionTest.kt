package dev.socialpeek.resolver.youtube

import dev.socialpeek.test.createMockHttpClient
import dev.socialpeek.test.jsonResponse
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
}
