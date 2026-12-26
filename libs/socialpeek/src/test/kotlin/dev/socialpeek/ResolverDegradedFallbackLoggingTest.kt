package dev.socialpeek

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.socialpeek.exception.ParsingException
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.instagram.InstagramResolver
import dev.socialpeek.resolver.reddit.RedditFallbackResolver
import dev.socialpeek.resolver.reddit.RedditResolver
import dev.socialpeek.resolver.threads.ThreadsResolver
import dev.socialpeek.resolver.x.XResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Slice 2 of #432: verifies that every degraded fallback in InstagramResolver, ThreadsResolver,
 * XResolver, and RedditResolver (plus the extracted RedditFallbackResolver) logs a SLF4J WARN with
 * the failing URL/identifier, the exception type, and the exception message, while
 * CancellationException stays silent.
 */
class ResolverDegradedFallbackLoggingTest {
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

    private suspend fun <T> captureLogs(
        loggerClass: Class<*>,
        block: suspend () -> T,
    ): Pair<T, List<ILoggingEvent>> {
        val logger = LoggerFactory.getLogger(loggerClass) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            val result = block()
            result to appender.list.toList()
        } finally {
            logger.detachAppender(appender)
        }
    }

    private fun warnMessages(logs: List<ILoggingEvent>): List<String> = logs.map { it.formattedMessage }

    // --- InstagramResolver primary OpenGraph scrape fallback ---

    @Test
    fun `InstagramResolver logs WARN and falls back to embed when OpenGraph scrape fails`() =
        runTest {
            val embedHtml =
                """
                <html>
                <head>
                    <meta property="og:title" content="Photo by John Doe on Instagram" />
                </head>
                <body>
                    <div class="Caption">
                        <a class="CaptionUsername" href="/johndoe/">johndoe</a>
                        <span class="CaptionComments">Beautiful sunset!</span>
                    </div>
                </body>
                </html>
                """.trimIndent()
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        if (url.contains("/embed/")) {
                            embedHtml
                        } else {
                            throw IOException("scrape boom")
                        }
                    },
                )

            val (post, logs) =
                captureLogs(InstagramResolver::class.java) {
                    InstagramResolver().resolve("https://www.instagram.com/p/Cx12345abc/", http)
                }

            assertNotNull(post, "Resolver must still produce a post via embed fallback")
            assertEquals("Cx12345abc", post.id)
            val message = warnMessages(logs).single()
            assertTrue(message.contains("https://www.instagram.com/p/Cx12345abc/"), "Expected canonical url in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("scrape boom"), "Expected cause message in log: $message")
        }

    @Test
    fun `InstagramResolver rethrows CancellationException without logging WARN`() =
        runTest {
            val http = ScriptedHttpClient()

            val (_, logs) =
                captureLogs(InstagramResolver::class.java) {
                    assertFailsWith<CancellationException> {
                        InstagramResolver().resolve("https://www.instagram.com/p/Cx12345abc/", http)
                    }
                }

            assertTrue(warnMessages(logs).isEmpty(), "CancellationException must not log WARN, got: ${warnMessages(logs)}")
        }

    // --- ThreadsResolver share redirect expansion fallback ---

    @Test
    fun `ThreadsResolver logs WARN on share expansion failure before degrading`() =
        runTest {
            val shareUrl = "https://www.threads.net/share/BAENHoOpq1/"
            val http =
                ScriptedHttpClient(
                    onResolveFinalUrl = { throw IOException("expand boom") },
                )

            val (_, logs) =
                captureLogs(ThreadsResolver::class.java) {
                    assertFailsWith<ParsingException> {
                        ThreadsResolver().resolve(shareUrl, http)
                    }
                }

            assertEquals(1, http.resolveUrls.size, "Must invoke resolveFinalUrl for Threads share URL")
            val message = warnMessages(logs).single()
            assertTrue(message.contains(shareUrl), "Expected share url in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("expand boom"), "Expected cause message in log: $message")
        }

    // --- XResolver quoted tweet cross-embed fallback ---

    @Test
    fun `XResolver logs WARN and degrades to null quoted post when cross-embed fetch fails`() =
        runTest {
            val outerJson =
                """
                {
                    "id_str": "1001",
                    "text": "Outer commentary",
                    "user": { "name": "Outer", "screen_name": "outer" },
                    "mediaDetails": [
                        { "expanded_url": "https://x.com/BlackSandStocks/status/2087832788661854276/video/1" }
                    ]
                }
                """.trimIndent()
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        if (url.contains("id=1001")) {
                            outerJson
                        } else {
                            throw IOException("source boom")
                        }
                    },
                )

            val (post, logs) =
                captureLogs(XResolver::class.java) {
                    XResolver().resolve("https://x.com/outer/status/1001", http)
                }

            assertNull(post.quotedPost, "Cross-embed failure must degrade quotedPost to null")
            assertEquals("Outer commentary", post.content)
            val message = warnMessages(logs).single()
            assertTrue(message.contains("2087832788661854276"), "Expected source tweet id in log: $message")
            assertTrue(message.contains("PostNotFoundException"), "Expected cause type in log: $message")
            assertTrue(message.contains("source boom"), "Expected cause message in log: $message")
        }

    // --- RedditResolver share link expansion fallback ---

    @Test
    fun `RedditResolver logs WARN and falls back when share link expansion fails`() =
        runTest {
            val validRedditJson =
                """[{"data":{"children":[{"data":{"id":"abc123","title":"Hello","selftext":"Body","author":"dev","permalink":"/r/kotlin/comments/abc123/test_post/"}}]}}]"""
            val shareUrl = "https://www.reddit.com/r/kotlin/s/ShareToken1"
            val http =
                ScriptedHttpClient(
                    onResolveFinalUrl = { throw IOException("share boom") },
                    onGet = { validRedditJson },
                )

            val (post, logs) =
                captureLogs(RedditResolver::class.java) {
                    RedditResolver().resolve(shareUrl, http)
                }

            assertEquals("abc123", post.id)
            assertEquals(1, http.resolveUrls.size, "Must invoke resolveFinalUrl for Reddit share URL")
            val message = warnMessages(logs).single()
            assertTrue(message.contains(shareUrl), "Expected share url in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("share boom"), "Expected cause message in log: $message")
        }

    @Test
    fun `RedditResolver logs WARN per failing JSON endpoint and falls back to oEmbed or HTML`() =
        runTest {
            val oEmbedJson = """{"title":"Title From Oembed","author_name":"oembed_user"}"""
            val botHtml =
                """
                <html>
                <head>
                    <meta property="og:title" content="Bot Title" />
                    <meta name="description" content="desc body" />
                </head>
                </html>
                """.trimIndent()
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url.startsWith("https://www.reddit.com/oembed") -> oEmbedJson
                            url == "https://www.reddit.com/comments/1wbqdaj/" -> botHtml
                            else -> throw IOException("json boom")
                        }
                    },
                )

            val (post, logs) =
                captureLogs(RedditResolver::class.java) {
                    RedditResolver().resolve("https://reddit.com/comments/1wbqdaj", http)
                }

            assertEquals("1wbqdaj", post.id)
            assertEquals("Title From Oembed", post.title)
            val messages = warnMessages(logs)
            assertEquals(2, messages.size, "Expected one WARN per failing JSON endpoint, got: $messages")
            assertTrue(messages.any { it.contains("https://api.reddit.com/comments/1wbqdaj") }, "Expected api.reddit.com endpoint in log: $messages")
            assertTrue(messages.any { it.contains("https://www.reddit.com/comments/1wbqdaj.json") }, "Expected www.reddit.com endpoint in log: $messages")
            assertTrue(messages.all { it.contains("IOException") && it.contains("json boom") }, "Expected cause in all JSON endpoint logs: $messages")
        }

    // --- RedditFallbackResolver oEmbed fallback ---

    @Test
    fun `RedditFallbackResolver logs WARN when oEmbed fails while HTML scrape succeeds`() =
        runTest {
            val botHtml =
                """
                <html>
                <head>
                    <meta property="og:title" content="Bot Title" />
                    <meta name="description" content="desc body" />
                </head>
                </html>
                """.trimIndent()
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url.startsWith("https://www.reddit.com/oembed") -> throw IOException("oembed boom")
                            url == "https://www.reddit.com/comments/1wbqdaj/" -> botHtml
                            else -> throw IOException("json boom")
                        }
                    },
                )

            val (post, logs) =
                captureLogs(RedditFallbackResolver::class.java) {
                    RedditResolver().resolve("https://reddit.com/comments/1wbqdaj", http)
                }

            assertEquals("Bot Title", post.title)
            val message = warnMessages(logs).single()
            assertTrue(message.contains("https://www.reddit.com/oembed"), "Expected oembed url in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("oembed boom"), "Expected cause message in log: $message")
        }

    @Test
    fun `RedditFallbackResolver logs WARN when HTML scrape fails while oEmbed succeeds`() =
        runTest {
            val oEmbedJson = """{"title":"Title From Oembed","author_name":"oembed_user"}"""
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        when {
                            url.startsWith("https://www.reddit.com/oembed") -> oEmbedJson
                            url == "https://www.reddit.com/comments/1wbqdaj/" -> throw IOException("html boom")
                            else -> throw IOException("json boom")
                        }
                    },
                )

            val (post, logs) =
                captureLogs(RedditFallbackResolver::class.java) {
                    RedditResolver().resolve("https://reddit.com/comments/1wbqdaj", http)
                }

            assertEquals("Title From Oembed", post.title)
            val message = warnMessages(logs).single()
            assertTrue(message.contains("https://www.reddit.com/comments/1wbqdaj/"), "Expected canonical url in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("html boom"), "Expected cause message in log: $message")
        }

    @Test
    fun `RedditFallbackResolver logs WARN and degrades communityIcon when subreddit icon fetch fails`() =
        runTest {
            val validRedditJson =
                """[{"data":{"children":[{"data":{"id":"abc123","title":"Hello","selftext":"Body","author":"dev","subreddit":"kotlin","permalink":"/r/kotlin/comments/abc123/test_post/"}}]}}]"""
            val http =
                ScriptedHttpClient(
                    onGet = { url ->
                        if (url.endsWith("/about")) {
                            throw IOException("icon boom")
                        } else {
                            validRedditJson
                        }
                    },
                )

            val (post, logs) =
                captureLogs(RedditFallbackResolver::class.java) {
                    RedditResolver().resolve("https://www.reddit.com/r/kotlin/comments/abc123/test_post/", http)
                }

            assertEquals("kotlin", post.community)
            assertNull(post.communityIcon, "communityIcon must degrade cleanly to null")
            val message = warnMessages(logs).single()
            assertTrue(message.contains("kotlin"), "Expected subreddit in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("icon boom"), "Expected cause message in log: $message")
        }
}
