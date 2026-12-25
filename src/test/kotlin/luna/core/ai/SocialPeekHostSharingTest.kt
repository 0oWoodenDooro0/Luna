package luna.core.ai

import dev.kord.core.Kord
import dev.kord.core.event.Event
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import luna.chatter.ChatterPlugin
import luna.config.EnvReader
import luna.core.LunaHost
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import luna.plugin.LunaPlugin
import luna.plugin.PluginLoader
import luna.preview.SocialPreviewPlugin
import luna.summarizer.SummarizerPlugin
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Slice-3 host-sharing behavior tests: LunaHost owns (or preserves) a single [SocialPeekLinkEnricher],
 * propagates it through [DefaultPluginContext.forPlugin], closes it on shutdown only when owned, and
 * lets SocialPreview/Chatter/Summarizer plugins share one cached resolution pipeline.
 */
class SocialPeekHostSharingTest {
    private companion object {
        const val VIDEO_JSON =
            """{"items":[{"snippet":{"title":"Test Video","description":"Desc","channelTitle":"Test Channel","channelId":"UCtest"},"contentDetails":{"duration":"PT2M30S"}}]}"""
        const val COMMENTS_JSON =
            """{"items":[{"snippet":{"topLevelComment":{"snippet":{"authorDisplayName":"Viewer","textDisplay":"Great video","likeCount":7}}}}]}"""
        const val OEMBED_JSON = """{"title":"Test Video","author_name":"Test Channel","author_url":"https://www.youtube.com/@test"}"""
        const val X_JSON =
            """{"code":200,"tweet":{"id":"1800000000000000000","text":"Hello","author":{"screen_name":"Kotlin","name":"Kotlin"},"likes":42}}"""

        fun ytUrl(): String = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"

        fun responder(url: String): String =
            when {
                url.contains("/commentThreads") -> COMMENTS_JSON
                url.contains("/videos") -> VIDEO_JSON
                url.contains("cdn.syndication.twimg.com") -> X_JSON
                else -> OEMBED_JSON
            }
    }

    /** Counting fake HTTP client that records every requested URL. */
    private class FakeSocialPeekHttpClient : dev.socialpeek.network.SocialPeekHttpClient {
        val requestedUrls = mutableListOf<String>()
        private val counter = AtomicInteger()

        fun calls(): Int = counter.get()

        fun countMatching(fragment: String): Int = requestedUrls.count { it.contains(fragment) }

        override suspend fun get(
            url: String,
            headers: Map<String, String>,
        ): String {
            counter.incrementAndGet()
            requestedUrls += url
            return responder(url)
        }

        override suspend fun resolveFinalUrl(
            url: String,
            headers: Map<String, String>,
        ): String = url
    }

    private fun createMockKord(): Kord =
        mockk<Kord>(relaxed = true) {
            every { coroutineContext } returns EmptyCoroutineContext
            every { events } returns MutableSharedFlow<Event>()
        }

    private fun hostConfig(port: Int): Map<String, Any?> =
        mapOf(
            "PORT" to port,
            "DISCORD_TOKEN" to "dummy_token",
            "DISCORD_CLIENT_ID" to "dummy_client_id",
            "DISCORD_CLIENT_SECRET" to "dummy_client_secret",
        )

    @Test
    fun `LunaHost owns a DefaultSocialPeekLinkEnricher wires it into PluginContext and closes it on shutdown`() =
        runTest {
            val host =
                LunaHost(
                    customConfig = hostConfig(18091),
                    customSqliteRuntime = mockk(relaxed = true),
                    pluginLoader = PluginLoader(plugins = emptyList<LunaPlugin>()),
                    kordFactory = { createMockKord() },
                )

            val enricher = host.linkEnricher
            assertTrue(enricher is DefaultSocialPeekLinkEnricher, "LunaHost must own a DefaultSocialPeekLinkEnricher")
            assertFalse(enricher.isClosed, "Host-owned enricher must be open before shutdown")

            val context = host.start(loginKord = false)
            assertSame(enricher, context.linkEnricher, "LunaHost must wire its enricher into the PluginContext")

            // forPlugin must propagate the exact same host enricher instance to scoped plugin contexts.
            val scoped =
                (context as DefaultPluginContext).forPlugin(
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                    scopedRouter = InteractionRouter(),
                )
            assertSame(enricher, scoped.linkEnricher, "forPlugin must propagate the host enricher instance")

            host.shutdown()
            assertTrue(enricher.isClosed, "LunaHost.shutdown must close the host-owned enricher")
            assertNull(enricher.peekOrNull(ytUrl()), "Closed enricher must reject further peeks")
        }

    @Test
    fun `LunaHost preserves a caller-supplied customLinkEnricher and does not close it on shutdown`() =
        runTest {
            val custom = DefaultSocialPeekLinkEnricher(httpClient = FakeSocialPeekHttpClient())
            val host =
                LunaHost(
                    customConfig = hostConfig(18092),
                    customSqliteRuntime = mockk(relaxed = true),
                    customLinkEnricher = custom,
                    pluginLoader = PluginLoader(plugins = emptyList<LunaPlugin>()),
                    kordFactory = { createMockKord() },
                )

            assertSame(custom, host.linkEnricher, "LunaHost must adopt the caller-supplied enricher")
            val context = host.start(loginKord = false)
            assertSame(custom, context.linkEnricher, "Caller-supplied enricher must be wired into PluginContext")

            host.shutdown()
            assertFalse(custom.isClosed, "LunaHost.shutdown must not close a caller-supplied enricher")

            custom.close()
            assertTrue(custom.isClosed, "Explicit close must close the caller-supplied enricher")
        }

    @Test
    fun `SocialPreview Chatter and Summarizer plugins share one host enricher and its cached resolutions`() =
        runTest {
            val fake = FakeSocialPeekHttpClient()
            val enricher = DefaultSocialPeekLinkEnricher(youtubeApiKey = "yt-key", httpClient = fake)
            val context =
                DefaultPluginContext(
                    kord = createMockKord(),
                    routing = mockk(relaxed = true),
                    sqlite = mockk(relaxed = true),
                    env =
                        EnvReader.of(
                            mapOf(
                                "GEMINI_API_KEY" to "test-gemini-key",
                                // Rule 23: ChatterPlugin tests must disable the daily schedule.
                                "CHATTER_SCHEDULE_ENABLED" to "false",
                                "YOUTUBE_API_KEY" to "yt-key",
                            ),
                        ),
                    linkEnricher = enricher,
                )

            val previewPlugin = SocialPreviewPlugin()
            previewPlugin.initialize(context)
            assertSame(enricher, previewPlugin.linkEnricher, "SocialPreviewPlugin must adopt the host enricher")
            assertNull(previewPlugin.peekClient, "Production path must not construct its own SocialPeekClient")

            val chatterPlugin = ChatterPlugin()
            val summarizerPlugin = SummarizerPlugin()
            try {
                chatterPlugin.initialize(context)
                summarizerPlugin.initialize(context)

                val xUrl = "https://x.com/Kotlin/status/1800000000000000000"
                val viaPreview = previewPlugin.linkEnricher!!.peekOrNull(xUrl, includeYouTubeComments = false)
                assertNotNull(viaPreview, "Preview enricher must resolve the X URL")
                val viaChatter = requireNotNull(chatterPlugin.contextCollector).peekResolver(xUrl)
                assertNotNull(viaChatter, "Chatter collector must resolve the X URL through the shared enricher")
                val viaSummary = requireNotNull(summarizerPlugin.summaryService).collector.peekResolver(xUrl)
                assertNotNull(viaSummary, "Summarizer collector must resolve the X URL through the shared enricher")
                assertEquals(
                    1,
                    fake.countMatching("cdn.syndication.twimg.com"),
                    "All three plugins must share a single cached X resolution",
                )

                val yt = ytUrl()
                val previewYt = previewPlugin.linkEnricher!!.peekOrNull(yt, includeYouTubeComments = false)
                assertNotNull(previewYt, "Preview must resolve the YouTube URL")
                assertEquals(0, fake.countMatching("/commentThreads"), "Preview-only resolution must not fetch comments")

                val chatterYt = requireNotNull(chatterPlugin.contextCollector).peekResolver(yt)
                assertNotNull(chatterYt, "Chatter collector must resolve the YouTube URL")
                assertTrue(chatterYt.comments.isNotEmpty(), "Chatter AI resolution must attach audience comments")
                assertEquals(1, fake.countMatching("/commentThreads"), "Chatter AI fetch must request comments exactly once")

                val summaryYt = requireNotNull(summarizerPlugin.summaryService).collector.peekResolver(yt)
                assertNotNull(summaryYt, "Summarizer collector must resolve the YouTube URL")
                assertTrue(summaryYt.comments.isNotEmpty(), "Summarizer must receive the comment-bearing entry")
                assertEquals(
                    1,
                    fake.countMatching("/commentThreads"),
                    "Summarizer must reuse Chatter's cached comment-bearing entry without refetching",
                )
            } finally {
                summarizerPlugin.shutdown()
                chatterPlugin.shutdown()
                context.pluginScope.cancel()
                enricher.close()
            }
        }
}
