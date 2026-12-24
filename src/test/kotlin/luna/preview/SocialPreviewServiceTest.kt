package luna.preview

import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.OptionalSnowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.channel.CategorizableChannelBehavior
import dev.kord.core.cache.data.MessageData
import dev.kord.core.entity.Message
import dev.kord.core.entity.User
import dev.kord.core.entity.Webhook
import dev.socialpeek.SocialPeek
import dev.socialpeek.SocialPeekClient
import dev.socialpeek.model.Platform
import dev.socialpeek.resolver.PlatformResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import luna.core.LunaWebhookRegistry
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SocialPreviewServiceTest {
    @BeforeEach
    fun clearRegistry() {
        LunaWebhookRegistry.clear()
    }

    @Test
    fun `canResolveSocial strictly excludes non-social and generic web URLs`() {
        val nonSocialUrls =
            listOf(
                "https://example.com",
                "https://example.com/article/123",
                "https://github.com/0oWoodenDooro0/Luna",
                "https://news.ycombinator.com/item?id=12345",
                "https://en.wikipedia.org/wiki/Kotlin_(programming_language)",
                "https://blog.google/technology/ai/",
                "http://localhost:8080/test",
                "https://space.bilibili.com/12345",
                "https://space.bilibili.com/12345/",
                "https://space.bilibili.com/12345/video",
                "https://space.bilibili.com/12345/dynamic",
                "https://space.bilibili.com/12345/favlist",
            )

        for (url in nonSocialUrls) {
            assertTrue(
                SocialPeek.canResolve(url),
                "Expected generic SocialPeek.canResolve to resolve non-social URL: $url",
            )
            assertFalse(
                SocialPeek.canResolveSocial(url),
                "SocialPeek.canResolveSocial must reject non-social URL to prevent auto-preview scope creep: $url",
            )
        }
    }

    @Test
    fun `canResolveSocial recognizes dedicated social platform URLs`() {
        val socialUrls =
            listOf(
                "https://x.com/Kotlin/status/1800000000000000000",
                "https://twitter.com/Kotlin/status/1800000000000000000",
                "https://www.reddit.com/r/Kotlin/comments/12345/discussion/",
                "https://www.instagram.com/p/C-example123/",
                "https://www.threads.net/@zuck/post/C-example123",
                "https://www.bilibili.com/video/BV1xx411c7mD",
                "https://space.bilibili.com/12345/channel/collectiondetail?sid=678",
                "https://space.bilibili.com/12345/channel/seriesdetail/?sid=888",
                "https://space.bilibili.com/12345/lists/678",
                "https://space.bilibili.com/12345/lists/678/?type=series",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "https://youtu.be/dQw4w9WgXcQ",
            )

        for (url in socialUrls) {
            assertTrue(
                SocialPeek.canResolve(url),
                "Expected SocialPeek.canResolve to match social URL: $url",
            )
            assertTrue(
                SocialPeek.canResolveSocial(url),
                "Expected SocialPeek.canResolveSocial to accept social URL: $url",
            )
        }
    }

    private fun mockMessage(
        content: String,
        guildIdValue: Snowflake?,
    ): Message {
        val author = mockk<User>(relaxed = true)
        every { author.isBot } returns false
        val optionalGuildId = mockk<OptionalSnowflake>()
        every { optionalGuildId.value } returns guildIdValue
        val messageData = mockk<MessageData>(relaxed = true)
        every { messageData.guildId } returns optionalGuildId
        val message = mockk<Message>(relaxed = true)
        every { message.author } returns author
        every { message.content } returns content
        every { message.data } returns messageData
        return message
    }

    @Test
    fun `plain text message without URLs skips settings and peek`() =
        runTest {
            val storage = mockk<PreviewSettingsStorage>(relaxed = true)
            val peekClient = mockk<SocialPeekClient>(relaxed = true)
            val service = SocialPreviewService(settingsStorage = storage, peekClient = peekClient)

            service.handleMessage(mockMessage(content = "hello world", guildIdValue = Snowflake(1L)))

            coVerify(exactly = 0) { storage.getSettings(any()) }
            coVerify(exactly = 0) { peekClient.peekOrNull(any()) }
        }

    @Test
    fun `generic non-social URL skips settings and peek`() =
        runTest {
            val storage = mockk<PreviewSettingsStorage>(relaxed = true)
            val peekClient = mockk<SocialPeekClient>(relaxed = true)
            val resolver = mockk<PlatformResolver>()
            every { resolver.platform } returns Platform.GENERIC
            every { peekClient.findResolver("https://example.com/page") } returns resolver
            val service = SocialPreviewService(settingsStorage = storage, peekClient = peekClient)

            service.handleMessage(mockMessage(content = "see https://example.com/page", guildIdValue = Snowflake(1L)))

            coVerify(exactly = 0) { storage.getSettings(any()) }
            coVerify(exactly = 0) { peekClient.peekOrNull(any()) }
        }

    @Test
    fun `disabled guild skips external peek`() =
        runTest {
            val storage = mockk<PreviewSettingsStorage>()
            coEvery { storage.getSettings(any()) } returns GuildPreviewSettings(enabled = false)
            val peekClient = mockk<SocialPeekClient>(relaxed = true)
            val resolver = mockk<PlatformResolver>()
            every { resolver.platform } returns Platform.X
            every { peekClient.findResolver(any()) } returns resolver
            val service = SocialPreviewService(settingsStorage = storage, peekClient = peekClient)

            service.handleMessage(mockMessage(content = "look https://x.com/a/status/1", guildIdValue = Snowflake(1L)))

            coVerify(exactly = 0) { peekClient.peekOrNull(any()) }
        }

    @Test
    fun `disabled platform skips external peek`() =
        runTest {
            val storage = mockk<PreviewSettingsStorage>()
            coEvery { storage.getSettings(any()) } returns GuildPreviewSettings(disabledPlatforms = setOf(Platform.X))
            val peekClient = mockk<SocialPeekClient>(relaxed = true)
            val resolver = mockk<PlatformResolver>()
            every { resolver.platform } returns Platform.X
            every { peekClient.findResolver(any()) } returns resolver
            val service = SocialPreviewService(settingsStorage = storage, peekClient = peekClient)

            service.handleMessage(mockMessage(content = "look https://x.com/a/status/1", guildIdValue = Snowflake(1L)))

            coVerify(exactly = 0) { peekClient.peekOrNull(any()) }
        }

    @Test
    fun `enabled social URL reaches external peek`() =
        runTest {
            val storage = mockk<PreviewSettingsStorage>()
            coEvery { storage.getSettings(any()) } returns GuildPreviewSettings()
            val peekClient = mockk<SocialPeekClient>(relaxed = true)
            coEvery { peekClient.peekOrNull(any()) } returns null
            val resolver = mockk<PlatformResolver>()
            every { resolver.platform } returns Platform.X
            every { peekClient.findResolver(any()) } returns resolver
            val service = SocialPreviewService(settingsStorage = storage, peekClient = peekClient)

            service.handleMessage(mockMessage(content = "look https://x.com/a/status/1", guildIdValue = Snowflake(1L)))

            coVerify(exactly = 1) { peekClient.peekOrNull("https://x.com/a/status/1") }
        }

    @Test
    fun `getOrCreateWebhook caches and avoids extra network call on hit`() =
        runTest {
            val kord = mockk<Kord>(relaxed = true)
            every { kord.resources } returns mockk(relaxed = true)
            val selfId = Snowflake(42L)
            every { kord.selfId } returns selfId
            val channel = mockk<CategorizableChannelBehavior>(relaxed = true)
            every { channel.id } returns Snowflake(1001L)
            val webhook = mockk<Webhook>(relaxed = true)
            val webhookId = Snowflake(555L)
            every { webhook.id } returns webhookId
            every { webhook.creatorId } returns selfId
            every { webhook.name } returns "Luna Preview"
            every { webhook.token } returns "token123"
            every { channel.webhooks } returns flowOf(webhook)

            val service = SocialPreviewService(settingsStorage = mockk(relaxed = true))

            val pair1 = service.getOrCreateWebhook(channel, kord)
            assertNotNull(pair1, "Webhook should be resolved on cache miss")
            assertEquals(webhookId, pair1.first.id)
            assertEquals("token123", pair1.second)
            assertTrue(LunaWebhookRegistry.contains(webhookId), "Cache miss must register webhook ID")

            // Clear registry to verify cache hit re-registers the webhook ID with zero REST calls.
            LunaWebhookRegistry.clear()
            assertFalse(LunaWebhookRegistry.contains(webhookId), "Registry should be empty after clear")

            val pair2 = service.getOrCreateWebhook(channel, kord)
            assertNotNull(pair2, "Webhook should be returned from cache on hit")
            assertEquals(webhookId, pair2.first.id)
            assertEquals("token123", pair2.second)
            assertTrue(LunaWebhookRegistry.contains(webhookId), "Cache hit must re-register webhook ID")

            // Cache hit must not re-fetch the webhook entity or list over the network.
            coVerify(exactly = 1) { channel.webhooks }
            coVerify(exactly = 0) { kord.getWebhookWithTokenOrNull(any(), any()) }
        }

    @Test
    fun `getOrCreateWebhook fetches webhook list once when matching by name`() =
        runTest {
            val kord = mockk<Kord>(relaxed = true)
            every { kord.selfId } returns Snowflake(42L)
            val channel = mockk<CategorizableChannelBehavior>(relaxed = true)
            every { channel.id } returns Snowflake(1002L)
            val foreignWebhook = mockk<Webhook>(relaxed = true)
            every { foreignWebhook.id } returns Snowflake(777L)
            every { foreignWebhook.creatorId } returns Snowflake(999L)
            every { foreignWebhook.name } returns "Luna Preview"
            every { foreignWebhook.token } returns "tok"
            every { channel.webhooks } returns flowOf(foreignWebhook)

            val service = SocialPreviewService(settingsStorage = mockk(relaxed = true))

            val pair = service.getOrCreateWebhook(channel, kord)
            assertNotNull(pair, "Name-matched webhook should be resolved")
            assertEquals(Snowflake(777L), pair.first.id)
            coVerify(exactly = 1) { channel.webhooks }
        }

    @Test
    fun `webhookCache stays bounded at MAX_WEBHOOK_CACHE_ENTRIES`() =
        runTest {
            val kord = mockk<Kord>(relaxed = true)
            val selfId = Snowflake(42L)
            every { kord.selfId } returns selfId
            val service = SocialPreviewService(settingsStorage = mockk(relaxed = true))

            val totalChannels = SocialPreviewService.MAX_WEBHOOK_CACHE_ENTRIES + 25
            for (i in 1..totalChannels) {
                val channel = mockk<CategorizableChannelBehavior>(relaxed = true)
                every { channel.id } returns Snowflake(10_000L + i)
                val webhook = mockk<Webhook>(relaxed = true)
                every { webhook.id } returns Snowflake(20_000L + i)
                every { webhook.creatorId } returns selfId
                every { webhook.name } returns "Luna Preview"
                every { webhook.token } returns "tok-$i"
                every { channel.webhooks } returns flowOf(webhook)

                service.getOrCreateWebhook(channel, kord)
            }

            assertTrue(
                service.webhookCacheSize() <= SocialPreviewService.MAX_WEBHOOK_CACHE_ENTRIES,
                "webhookCache must stay bounded at ${SocialPreviewService.MAX_WEBHOOK_CACHE_ENTRIES} entries",
            )
        }
}
