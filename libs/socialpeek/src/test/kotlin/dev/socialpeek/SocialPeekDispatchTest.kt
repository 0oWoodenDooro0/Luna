package dev.socialpeek

import dev.socialpeek.exception.UnsupportedPlatformException
import dev.socialpeek.model.Author
import dev.socialpeek.model.Media
import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import dev.socialpeek.network.KtorSocialPeekHttpClient
import dev.socialpeek.network.SocialPeekHttpClient
import dev.socialpeek.resolver.PlatformResolver
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class SocialPeekDispatchTest {
    private val dummyResolver =
        object : PlatformResolver {
            override val platform = Platform.X

            override fun canResolve(url: String): Boolean = url.contains("x.com") || url.contains("twitter.com")

            override suspend fun resolve(
                url: String,
                client: SocialPeekHttpClient,
            ): PeekPost =
                PeekPost(
                    platform = Platform.X,
                    id = "12345",
                    originalUrl = url,
                    author = Author(id = "1", username = "dummy", displayName = "Dummy User"),
                    content = "Hello World",
                    media = listOf(Media.Image(url = "https://example.com/img.jpg")),
                )
        }

    @Test
    fun `should dispatch url to matching resolver`() =
        runTest {
            val client = SocialPeekClient(resolvers = listOf(dummyResolver))
            val post = client.peek("https://x.com/dummy/status/12345")

            assertEquals(Platform.X, post.platform)
            assertEquals("12345", post.id)
            assertEquals("Hello World", post.content)
            assertEquals("dummy", post.author.username)
            assertEquals(1, post.media.size)
        }

    @Test
    fun `should throw UnsupportedPlatformException for unregistered url in peek`() =
        runTest {
            val client = SocialPeekClient(resolvers = listOf(dummyResolver))
            assertFailsWith<UnsupportedPlatformException> {
                client.peek("https://unknown-platform.com/post/999")
            }
        }

    @Test
    fun `should return null for unregistered url in peekOrNull`() =
        runTest {
            val client = SocialPeekClient(resolvers = listOf(dummyResolver))
            val result = client.peekOrNull("https://unknown-platform.com/post/999")
            assertNull(result)
        }

    @Test
    fun `SocialPeek facade should clean tracking URLs and detect tracking params`() {
        val dirtyUrl = "https://x.com/user/status/123?s=20&t=abc&utm_source=share"
        assertTrue(SocialPeek.hasTrackingParams(dirtyUrl))
        val cleaned = SocialPeek.cleanUrl(dirtyUrl)
        assertEquals("https://x.com/user/status/123", cleaned)
        assertFalse(SocialPeek.hasTrackingParams(cleaned))

        val client = SocialPeekClient()
        assertTrue(client.hasTrackingParams(dirtyUrl))
        assertEquals("https://x.com/user/status/123", client.cleanUrl(dirtyUrl))
    }

    @Test
    fun `close should close an owned AutoCloseable http client`() {
        val trackingClient = TrackingSocialPeekHttpClient()
        val client = SocialPeekClient(resolvers = emptyList(), httpClient = trackingClient)

        client.close()

        assertTrue(trackingClient.closeCalled, "SocialPeekClient must close its owned http client by default")
    }

    @Test
    fun `close should not close a shared http client when ownsHttpClient is false`() {
        val trackingClient = TrackingSocialPeekHttpClient()
        val client =
            SocialPeekClient(resolvers = emptyList(), httpClient = trackingClient, ownsHttpClient = false)

        client.close()

        assertFalse(trackingClient.closeCalled, "SocialPeekClient must not close a shared http client when ownsHttpClient = false")
    }

    @Test
    fun `close should deactivate the ktor client scope of an owned default http client`() =
        runTest {
            val client = SocialPeekClient(resolvers = emptyList())
            val ktorClient = client.httpClient as KtorSocialPeekHttpClient
            val scopeJob = ktorClient.ktor.coroutineContext[Job] ?: fail("ktor HttpClient must have a scope job")

            client.close()

            val joined = withTimeoutOrNull(5_000) { scopeJob.join() }
            assertNotNull(joined, "ktor client scope job must complete after closing an owned client")
            assertFalse(scopeJob.isActive, "ktor client scope job must be inactive after closing an owned client")
        }

    @Test
    fun `socialResolvers should exclude GenericWebResolver while defaultResolvers includes it`() {
        val social = SocialPeekClient.socialResolvers()
        val defaults = SocialPeekClient.defaultResolvers()

        assertFalse(social.any { it.platform == Platform.GENERIC }, "socialResolvers must never include the generic web resolver")
        assertTrue(defaults.any { it.platform == Platform.GENERIC }, "defaultResolvers must include the generic web resolver")
        assertEquals(defaults.size, social.size + 1, "defaultResolvers must be exactly socialResolvers plus the generic fallback")
    }

    @Test
    fun `findSocialResolver should match social urls without an http client and return null for generic urls`() {
        val xResolver = SocialPeekClient.findSocialResolver("https://x.com/user/status/123")
        assertNotNull(xResolver, "findSocialResolver must resolve x.com URLs from the social resolver set")
        assertEquals(Platform.X, xResolver.platform)

        val ytResolver = SocialPeekClient.findSocialResolver("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertNotNull(ytResolver, "findSocialResolver must resolve YouTube URLs from the social resolver set")
        assertEquals(Platform.YOUTUBE, ytResolver.platform)

        assertNull(SocialPeekClient.findSocialResolver("https://example.com/blog/post"), "findSocialResolver must return null for non-social URLs")
    }

    @Test
    fun `builder with an external httpClient should default to not owning it on close`() {
        val sharedClient = TrackingSocialPeekHttpClient()
        val client =
            SocialPeek
                .builder()
                .httpClient(sharedClient)
                .includeDefaultResolvers(false)
                .build()

        client.close()

        assertFalse(sharedClient.closeCalled, "builder must not close a caller-supplied shared http client by default")
    }

    @Test
    fun `builder with an external httpClient should honor an explicit ownsHttpClient true`() {
        val sharedClient = TrackingSocialPeekHttpClient()
        val client =
            SocialPeek
                .builder()
                .httpClient(sharedClient)
                .ownsHttpClient(true)
                .includeDefaultResolvers(false)
                .build()

        client.close()

        assertTrue(sharedClient.closeCalled, "explicit ownsHttpClient(true) must override the shared-client default")
    }

    private class TrackingSocialPeekHttpClient :
        SocialPeekHttpClient,
        AutoCloseable {
        var closeCalled = false
            private set

        override suspend fun get(
            url: String,
            headers: Map<String, String>,
        ): String = ""

        override suspend fun resolveFinalUrl(
            url: String,
            headers: Map<String, String>,
        ): String = url

        override fun close() {
            closeCalled = true
        }
    }
}
