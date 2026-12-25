package dev.socialpeek

import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.PlatformResolver
import dev.socialpeek.resolver.bilibili.BilibiliResolver
import dev.socialpeek.resolver.facebook.FacebookResolver
import dev.socialpeek.resolver.generic.GenericWebResolver
import dev.socialpeek.resolver.instagram.InstagramResolver
import dev.socialpeek.resolver.reddit.RedditResolver
import dev.socialpeek.resolver.threads.ThreadsResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Verifies that suspending [PlatformResolver] implementations and [SocialPeekClient.peekOrNull]
 * propagate [CancellationException] instead of swallowing or converting it into a fallback/error.
 */
class CancellationPropagationTest {
    private class ScriptedHttpClient(
        private val onGet: suspend (String) -> String = { throw CancellationException("cancelled get") },
        private val onResolveFinalUrl: suspend (String) -> String = { url -> url },
    ) : SocialPeekHttpClient {
        val getUrls = mutableListOf<String>()
        val resolveUrls = mutableListOf<String>()

        override suspend fun get(
            url: String,
            headers: Map<String, String>,
        ): String {
            getUrls += url
            return onGet(url)
        }

        override suspend fun resolveFinalUrl(
            url: String,
            headers: Map<String, String>,
        ): String {
            resolveUrls += url
            return onResolveFinalUrl(url)
        }
    }

    @Test
    fun `SocialPeekClient peekOrNull rethrows CancellationException from resolver`() =
        runTest {
            val cancellingResolver =
                object : PlatformResolver {
                    override val platform = Platform.X

                    override fun canResolve(url: String): Boolean = true

                    override suspend fun resolve(
                        url: String,
                        client: SocialPeekHttpClient,
                    ): PeekPost = throw CancellationException("caller cancelled")
                }
            val client = SocialPeekClient(resolvers = listOf(cancellingResolver), httpClient = ScriptedHttpClient())

            assertFailsWith<CancellationException> {
                client.peekOrNull("https://x.com/user/status/123")
            }
        }

    @Test
    fun `BilibiliResolver rethrows CancellationException during short-link expansion`() =
        runTest {
            val http =
                ScriptedHttpClient(
                    onResolveFinalUrl = { throw CancellationException("cancelled expand") },
                )

            assertFailsWith<CancellationException> {
                BilibiliResolver().resolve("https://b23.tv/7zYk63w", http)
            }
            assertEquals(1, http.resolveUrls.size, "Must invoke resolveFinalUrl for b23.tv short link")
            assertEquals(0, http.getUrls.size, "Must not issue follow-up GET after resolveFinalUrl cancellation")
        }

    @Test
    fun `BilibiliResolver rethrows CancellationException from BilibiliApiClient getJsonRoot`() =
        runTest {
            val http = ScriptedHttpClient()

            assertFailsWith<CancellationException> {
                BilibiliResolver().resolve("https://www.bilibili.com/video/BV1xx411c7mD", http)
            }
        }

    @Test
    fun `BilibiliResolver rethrows CancellationException from BilibiliApiClient getJsonDataOrNull during creator enrichment`() =
        runTest {
            val seasonJson =
                """
                {
                  "code": 0,
                  "data": {
                    "info": { "id": 678, "title": "Collection", "upper": { "mid": 12345, "name": "Old" } },
                    "medias": [{ "bvid": "BV1aa1111111", "title": "Ep 1" }]
                  }
                }
                """.trimIndent()
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url.contains("/season/list") -> seasonJson
                            url.contains("/x/web-interface/view") -> throw CancellationException("cancelled enrichment")
                            else -> error("Unexpected URL: $url")
                        }
                    },
                )

            assertFailsWith<CancellationException> {
                BilibiliResolver().resolve("https://space.bilibili.com/12345/channel/collectiondetail?sid=678", http)
            }
        }

    @Test
    fun `BilibiliListResolver rethrows CancellationException during season lookup without falling back to series`() =
        runTest {
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url.contains("/season/list") -> throw CancellationException("cancelled season")
                            else -> error("Must not fall back to series after cancellation: $url")
                        }
                    },
                )

            assertFailsWith<CancellationException> {
                BilibiliResolver().resolve("https://space.bilibili.com/12345/lists/678", http)
            }
            assertEquals(1, http.getUrls.size, "Series fallback must not execute after season cancellation")
        }

    @Test
    fun `BilibiliListResolver rethrows CancellationException during series fallback even when empty season exists`() =
        runTest {
            val emptySeasonJson =
                """
                {
                  "code": 0,
                  "data": {
                    "info": { "id": 678, "title": "Empty Season", "upper": { "mid": 12345, "name": "Creator" } },
                    "medias": []
                  }
                }
                """.trimIndent()
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url.contains("/season/list") -> emptySeasonJson
                            url.contains("/x/series/series") -> throw CancellationException("cancelled series")
                            else -> error("Unexpected URL: $url")
                        }
                    },
                )

            assertFailsWith<CancellationException> {
                BilibiliResolver().resolve("https://space.bilibili.com/12345/lists/678", http)
            }
        }

    @Test
    fun `FacebookResolver rethrows CancellationException across short-link expansion, HTML fetch, and oEmbed fetch`() =
        runTest {
            val resolver = FacebookResolver()

            val shareHttp =
                ScriptedHttpClient(
                    onResolveFinalUrl = { throw CancellationException("cancelled share expand") },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.facebook.com/share/p/1AbCdEfG/", shareHttp)
            }
            assertEquals(1, shareHttp.resolveUrls.size, "Must invoke resolveFinalUrl for Facebook share URL")
            assertEquals(0, shareHttp.getUrls.size, "Must not fetch HTML after share redirect cancellation")

            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.facebook.com/Meta/posts/10158000000000000", ScriptedHttpClient())
            }

            val htmlWithOembed =
                """
                <html>
                  <head>
                    <meta property="og:title" content="Meta"/>
                    <link rel="alternate" type="application/json+oembed" href="https://www.facebook.com/plugins/post/oembed.json/?url=https%3A%2F%2Fwww.facebook.com%2FMeta%2Fposts%2F10158000000000000"/>
                  </head>
                </html>
                """.trimIndent()
            val oembedHttp =
                ScriptedHttpClient(
                    onGet = { url ->
                        if (url.contains("oembed.json")) {
                            throw CancellationException("cancelled oembed")
                        } else {
                            htmlWithOembed
                        }
                    },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.facebook.com/Meta/posts/10158000000000000", oembedHttp)
            }
        }

    @Test
    fun `GenericWebResolver rethrows CancellationException from HTML fetch`() =
        runTest {
            assertFailsWith<CancellationException> {
                GenericWebResolver().resolve("https://example.com/article", ScriptedHttpClient())
            }
        }

    @Test
    fun `InstagramResolver rethrows CancellationException from primary page fetch and embed fallback`() =
        runTest {
            val resolver = InstagramResolver()

            val primaryHttp = ScriptedHttpClient()
            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.instagram.com/p/Cx123456789/", primaryHttp)
            }
            assertEquals(1, primaryHttp.getUrls.size, "Must not fall back to embed after primary cancellation")

            val embedHttp =
                ScriptedHttpClient(
                    onGet = { url ->
                        if (url.contains("/embed/")) {
                            throw CancellationException("cancelled embed")
                        } else {
                            "<html><head></head><body></body></html>"
                        }
                    },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.instagram.com/p/Cx123456789/", embedHttp)
            }
        }

    @Test
    fun `ThreadsResolver rethrows CancellationException during share expansion and HTML fetch`() =
        runTest {
            val resolver = ThreadsResolver()

            val shareHttp =
                ScriptedHttpClient(
                    onResolveFinalUrl = { throw CancellationException("cancelled share") },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.threads.net/share/Cu123456789", shareHttp)
            }
            assertEquals(1, shareHttp.resolveUrls.size, "Must invoke resolveFinalUrl for Threads share URL")
            assertEquals(0, shareHttp.getUrls.size, "Must not fetch HTML after share redirect cancellation")

            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.threads.net/@zuck/post/Cu123456789", ScriptedHttpClient())
            }
        }

    @Test
    fun `RedditResolver rethrows CancellationException across redirect, JSON API, icon fetch, oEmbed, and HTML fallback`() =
        runTest {
            val resolver = RedditResolver()
            val postUrl = "https://www.reddit.com/r/kotlin/comments/abc123/test_post/"

            val shareHttp =
                ScriptedHttpClient(
                    onResolveFinalUrl = { throw CancellationException("cancelled reddit share") },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve("https://www.reddit.com/r/kotlin/s/ShareToken1", shareHttp)
            }
            assertEquals(1, shareHttp.resolveUrls.size, "Must invoke resolveFinalUrl for Reddit share URL")
            assertEquals(0, shareHttp.getUrls.size, "Must not fetch JSON after share redirect cancellation")

            val jsonHttp = ScriptedHttpClient()
            assertFailsWith<CancellationException> {
                resolver.resolve(postUrl, jsonHttp)
            }
            assertEquals(1, jsonHttp.getUrls.size, "Must not try remaining JSON or fallback endpoints after cancellation")

            val validRedditJson =
                """[{"data":{"children":[{"data":{"id":"abc123","title":"Hello","selftext":"Body","author":"dev","subreddit":"kotlin","permalink":"/r/kotlin/comments/abc123/test_post/"}}]}}]"""
            val iconHttp =
                ScriptedHttpClient(
                    onGet = { url ->
                        if (url.endsWith("/about")) {
                            throw CancellationException("cancelled subreddit icon")
                        } else {
                            validRedditJson
                        }
                    },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve(postUrl, iconHttp)
            }

            val oembedHttp =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url.contains("/oembed") -> throw CancellationException("cancelled oembed")
                            else -> throw RuntimeException("HTTP 403")
                        }
                    },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve(postUrl, oembedHttp)
            }

            val htmlHttp =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url == "https://www.reddit.com/r/kotlin/comments/abc123/" -> throw CancellationException("cancelled html")
                            else -> throw RuntimeException("HTTP 403")
                        }
                    },
                )
            assertFailsWith<CancellationException> {
                resolver.resolve(postUrl, htmlHttp)
            }
        }
}
