package dev.socialpeek

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.PlatformResolver
import dev.socialpeek.resolver.facebook.FacebookOEmbedAuthor
import dev.socialpeek.resolver.facebook.FacebookOEmbedClient
import dev.socialpeek.resolver.facebook.FacebookResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies that degraded fallback paths log a SLF4J WARN with the failing URL, the exception
 * type, and the exception message (or "no message"), while CancellationException stays silent.
 */
class DegradedFallbackLoggingTest {
    private class ScriptedHttpClient(
        private val onGet: suspend (String) -> String = { throw IllegalStateException("unexpected get") },
        private val onResolveFinalUrl: suspend (String) -> String = { it },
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

    private fun warnMessages(logs: List<ILoggingEvent>): List<String> = logs.filter { it.level == Level.WARN }.map { it.formattedMessage }

    // --- SocialPeekClient.peekOrNull ---

    @Test
    fun `peekOrNull logs WARN with platform url cause and message when resolver fails`() =
        runTest {
            val failingResolver =
                object : PlatformResolver {
                    override val platform = Platform.FACEBOOK

                    override fun canResolve(url: String): Boolean = true

                    override suspend fun resolve(
                        url: String,
                        client: SocialPeekHttpClient,
                    ): PeekPost = throw IOException("resolver boom")
                }
            val client = SocialPeekClient(resolvers = listOf(failingResolver), httpClient = ScriptedHttpClient())

            val (post, logs) =
                captureLogs(SocialPeekClient::class.java) {
                    client.peekOrNull("https://www.facebook.com/zuck/posts/123")
                }

            assertNull(post, "peekOrNull must degrade to null on resolver failure")
            val warns = warnMessages(logs)
            assertEquals(1, warns.size, "Expected exactly one WARN, got: ${warnMessages(logs)}")
            val message = warns.single()
            assertTrue(message.contains("FACEBOOK"), "Expected platform in log: $message")
            assertTrue(message.contains("https://www.facebook.com/zuck/posts/123"), "Expected url in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("resolver boom"), "Expected cause message in log: $message")
        }

    @Test
    fun `peekOrNull logs WARN with Exception and no message fallbacks when cause has neither`() =
        runTest {
            val failingResolver =
                object : PlatformResolver {
                    override val platform = Platform.X

                    override fun canResolve(url: String): Boolean = true

                    override suspend fun resolve(
                        url: String,
                        client: SocialPeekHttpClient,
                    ): PeekPost = throw IllegalStateException()
                }
            val client = SocialPeekClient(resolvers = listOf(failingResolver), httpClient = ScriptedHttpClient())

            val (_, logs) =
                captureLogs(SocialPeekClient::class.java) {
                    client.peekOrNull("https://x.com/user/status/1")
                }

            val message = warnMessages(logs).single()
            assertTrue(message.contains("IllegalStateException"), "Expected cause type in log: $message")
            assertTrue(message.contains("no message"), "Expected no-message fallback in log: $message")
        }

    @Test
    fun `peekOrNull rethrows CancellationException without logging WARN`() =
        runTest {
            val cancellingResolver =
                object : PlatformResolver {
                    override val platform = Platform.FACEBOOK

                    override fun canResolve(url: String): Boolean = true

                    override suspend fun resolve(
                        url: String,
                        client: SocialPeekHttpClient,
                    ): PeekPost = throw CancellationException("caller cancelled")
                }
            val client = SocialPeekClient(resolvers = listOf(cancellingResolver), httpClient = ScriptedHttpClient())

            val (_, logs) =
                captureLogs(SocialPeekClient::class.java) {
                    assertFailsWith<CancellationException> {
                        client.peekOrNull("https://www.facebook.com/zuck/posts/123")
                    }
                }

            assertTrue(warnMessages(logs).isEmpty(), "CancellationException must not log WARN, got: ${warnMessages(logs)}")
        }

    // --- FacebookResolver share/short-link expansion fallback ---

    @Test
    fun `FacebookResolver logs WARN and falls back to original url when short link expansion fails`() =
        runTest {
            val pageHtml =
                """
                <html>
                <head>
                    <meta property="og:title" content="Hello World | Facebook" />
                    <meta property="og:description" content="post body" />
                </head>
                </html>
                """.trimIndent()
            val http =
                ScriptedHttpClient(
                    onGet = { pageHtml },
                    onResolveFinalUrl = { throw IOException("expand boom") },
                )
            val shortUrl = "https://fb.watch/abc123/"

            val (post, logs) =
                captureLogs(FacebookResolver::class.java) {
                    FacebookResolver().resolve(shortUrl, http)
                }

            assertNotNull(post, "Resolver must still produce a post after falling back to the original url")
            assertEquals(shortUrl, post.originalUrl)
            assertEquals(listOf(shortUrl), http.getUrls, "Must fetch the original url after failed expansion")
            val message = warnMessages(logs).single()
            assertTrue(message.contains(shortUrl), "Expected url in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("expand boom"), "Expected cause message in log: $message")
        }

    // --- FacebookOEmbedClient degraded author fetch ---

    private val oembedUrl =
        "https://www.facebook.com/plugins/oembed?url=https%3A%2F%2Fwww.facebook.com%2Fzuck%2Fposts%2F123"

    private fun extractTestUsername(candidate: String): String? = Regex("""facebook\.com/([^/?#]+)""").find(candidate)?.groupValues?.get(1)

    private suspend fun fetchAuthorWith(onGet: suspend (String) -> String): Pair<FacebookOEmbedAuthor?, List<ILoggingEvent>> =
        captureLogs(FacebookOEmbedClient::class.java) {
            FacebookOEmbedClient.fetchAuthor(
                client = ScriptedHttpClient(onGet = onGet),
                oembedUrl = oembedUrl,
                headers = emptyMap(),
                extractUsername = ::extractTestUsername,
            )
        }

    @Test
    fun `fetchAuthor logs WARN and degrades to url-derived author when oEmbed HTTP fetch fails`() =
        runTest {
            val (author, logs) = fetchAuthorWith { throw IOException("fetch boom") }

            assertNotNull(author, "Must fall back to the url-derived author")
            assertEquals("zuck", author.username)
            assertEquals("zuck", author.displayName)
            assertEquals("https://www.facebook.com/zuck", author.profileUrl)
            val message = warnMessages(logs).single()
            assertTrue(message.contains(oembedUrl), "Expected oembedUrl in log: $message")
            assertTrue(message.contains("IOException"), "Expected cause type in log: $message")
            assertTrue(message.contains("fetch boom"), "Expected cause message in log: $message")
        }

    @Test
    fun `fetchAuthor logs WARN and degrades to url-derived author when oEmbed JSON is malformed`() =
        runTest {
            val (author, logs) = fetchAuthorWith { "<html>not json{{{</html>" }

            assertNotNull(author, "Must fall back to the url-derived author")
            assertEquals("zuck", author.username)
            assertEquals("https://www.facebook.com/zuck", author.profileUrl)
            val warns = warnMessages(logs)
            assertEquals(1, warns.size, "Expected exactly one WARN, got: $warns")
            assertTrue(warns.single().contains(oembedUrl), "Expected oembedUrl in log: ${warns.single()}")
        }

    @Test
    fun `fetchAuthor extracts author from blockquote html without logging WARN`() =
        runTest {
            val json =
                """{"html":"<blockquote><a href=\"https://www.facebook.com/janedoe/\">Jane Doe</a></blockquote>"}"""
            val (author, logs) = fetchAuthorWith { json }

            assertNotNull(author)
            assertEquals("Jane Doe", author.displayName)
            assertEquals("janedoe", author.username)
            assertEquals("https://www.facebook.com/janedoe", author.profileUrl)
            assertTrue(warnMessages(logs).isEmpty(), "Successful fetch must not log WARN, got: ${warnMessages(logs)}")
        }

    @Test
    fun `fetchAuthor extracts author from author_name and author_url json without logging WARN`() =
        runTest {
            val json =
                """{"author_name":"John Smith","author_url":"https://www.facebook.com/johnsmith"}"""
            val (author, logs) = fetchAuthorWith { json }

            assertNotNull(author)
            assertEquals("John Smith", author.displayName)
            assertEquals("johnsmith", author.username)
            assertEquals("https://www.facebook.com/johnsmith", author.profileUrl)
            assertFalse(warnMessages(logs).any { it.contains("failed") }, "Successful fetch must not log failures")
        }

    @Test
    fun `fetchAuthor rethrows CancellationException from oEmbed fetch without logging WARN`() =
        runTest {
            val logger = LoggerFactory.getLogger(FacebookOEmbedClient::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                assertFailsWith<CancellationException> {
                    FacebookOEmbedClient.fetchAuthor(
                        client = ScriptedHttpClient(onGet = { throw CancellationException("cancelled fetch") }),
                        oembedUrl = oembedUrl,
                        headers = emptyMap(),
                        extractUsername = ::extractTestUsername,
                    )
                }
            } finally {
                logger.detachAppender(appender)
            }

            assertTrue(warnMessages(appender.list.toList()).isEmpty(), "CancellationException must not log WARN")
        }
}
