package luna.preview

import dev.kord.common.entity.DiscordMessage
import dev.kord.common.entity.Permission
import dev.kord.common.entity.Permissions
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.OptionalSnowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.channel.CategorizableChannelBehavior
import dev.kord.core.cache.data.MessageData
import dev.kord.core.entity.Message
import dev.kord.core.entity.User
import dev.kord.core.entity.Webhook
import dev.kord.core.entity.channel.TextChannel
import dev.kord.rest.request.Request
import dev.kord.rest.request.RequestHandler
import dev.kord.rest.service.RestClient
import dev.kord.rest.service.WebhookService
import dev.socialpeek.SocialPeek
import dev.socialpeek.SocialPeekClient
import dev.socialpeek.model.Author
import dev.socialpeek.model.PeekPost
import dev.socialpeek.model.Platform
import dev.socialpeek.resolver.PlatformResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import luna.core.LunaWebhookRegistry
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

            val handle1 = service.getOrCreateWebhook(channel, kord)
            assertNotNull(handle1, "Webhook should be resolved on cache miss")
            assertEquals(webhookId, handle1.behavior.id)
            assertEquals("token123", handle1.token)
            assertTrue(LunaWebhookRegistry.contains(webhookId), "Cache miss must register webhook ID")

            // Clear registry to verify cache hit re-registers the webhook ID with zero REST calls.
            LunaWebhookRegistry.clear()
            assertFalse(LunaWebhookRegistry.contains(webhookId), "Registry should be empty after clear")

            val handle2 = service.getOrCreateWebhook(channel, kord)
            assertNotNull(handle2, "Webhook should be returned from cache on hit")
            assertEquals(webhookId, handle2.behavior.id)
            assertEquals("token123", handle2.token)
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

            val handle = service.getOrCreateWebhook(channel, kord)
            assertNotNull(handle, "Name-matched webhook should be resolved")
            assertEquals(Snowflake(777L), handle.behavior.id)
            coVerify(exactly = 1) { channel.webhooks }
        }

    @Test
    fun `executeWebhookReplacement evicts stale cached webhook refreshes list and retries once`() =
        runTest {
            val selfId = Snowflake(42L)
            val channelId = Snowflake(2001L)
            val staleId = Snowflake(3001L)
            val freshId = Snowflake(3002L)

            val executedPaths = mutableListOf<String>()
            val discordMessage = mockk<DiscordMessage>(relaxed = true)
            val requestHandler =
                object : RequestHandler {
                    override val token: String = "test-token"

                    @Suppress("UNCHECKED_CAST")
                    override suspend fun <B : Any, R> handle(request: Request<B, R>): R {
                        executedPaths.add(request.path)
                        if (request.path.contains(staleId.toString())) {
                            throw RuntimeException("404 Unknown Webhook")
                        }
                        return discordMessage as R
                    }
                }
            val webhookService = WebhookService(requestHandler)
            val restClient = mockk<RestClient>()
            every { restClient.webhook } returns webhookService
            val kord = mockk<Kord>(relaxed = true)
            every { kord.selfId } returns selfId
            every { kord.rest } returns restClient

            val staleWebhook = mockk<Webhook>(relaxed = true)
            every { staleWebhook.id } returns staleId
            every { staleWebhook.creatorId } returns selfId
            every { staleWebhook.name } returns "Luna Preview"
            every { staleWebhook.token } returns "stale-tok"
            every { staleWebhook.kord } returns kord

            val freshWebhook = mockk<Webhook>(relaxed = true)
            every { freshWebhook.id } returns freshId
            every { freshWebhook.creatorId } returns selfId
            every { freshWebhook.name } returns "Luna Preview"
            every { freshWebhook.token } returns "fresh-tok"
            every { freshWebhook.kord } returns kord

            val channel = mockk<TextChannel>(relaxed = true)
            every { channel.id } returns channelId
            coEvery { channel.getEffectivePermissions(selfId) } returns
                Permissions(Permission.ManageMessages, Permission.ManageWebhooks)
            every { channel.webhooks } returnsMany listOf(flowOf(staleWebhook), flowOf(freshWebhook))

            val message = mockMessage(content = "https://x.com/a/status/1", guildIdValue = Snowflake(1L))
            coEvery { message.channel.asChannelOrNull() } returns channel
            coEvery { message.getAuthorAsMemberOrNull() } returns null
            every { message.messageReference } returns null
            coEvery { message.delete(any()) } returns Unit

            val post =
                PeekPost(
                    platform = Platform.X,
                    id = "1",
                    originalUrl = "https://x.com/a/status/1",
                    cleanUrl = "https://x.com/a/status/1",
                    author = Author(username = "kotlin"),
                    content = "hello",
                )

            val service = SocialPreviewService(settingsStorage = mockk(relaxed = true))

            // Prime cache with the stale webhook.
            val primed = service.getOrCreateWebhook(channel, kord)
            assertNotNull(primed, "Initial webhook lookup should populate cache")
            assertEquals(staleId, primed.behavior.id)

            // Execute replacement: stale cached webhook fails -> evicted -> refreshed -> retry succeeds.
            val replaced =
                service.executeWebhookReplacement(
                    kord = kord,
                    message = message,
                    post = post,
                    targetUrl = post.cleanUrl,
                    content = post.cleanUrl,
                    mediaImageUrls = emptyList(),
                )

            assertTrue(replaced, "Webhook replacement must succeed after evicting stale cached webhook and retrying")
            assertEquals(2, executedPaths.size, "Should execute stale webhook once and retry with refreshed webhook once")
            assertTrue(executedPaths[0].contains(staleId.toString()), "First execution attempt must use stale cached webhook")
            assertTrue(executedPaths[1].contains(freshId.toString()), "Retry attempt must use refreshed webhook")
            assertTrue(LunaWebhookRegistry.contains(freshId), "Refreshed webhook ID must be registered in LunaWebhookRegistry")
            coVerify(exactly = 2) { channel.webhooks }
            coVerify(exactly = 1) { message.delete(any()) }

            // Subsequent lookup must hit the cache with the refreshed webhook (no 3rd list call).
            val afterRetry = service.getOrCreateWebhook(channel, kord)
            assertNotNull(afterRetry, "Refreshed webhook must be cached after retry")
            assertEquals(freshId, afterRetry.behavior.id)
            coVerify(exactly = 2) { channel.webhooks }
        }

    @Test
    fun `getOrCreateWebhook does not cache transient list or create failures`() =
        runTest {
            val kord = mockk<Kord>(relaxed = true)
            val selfId = Snowflake(42L)
            every { kord.selfId } returns selfId
            val service = SocialPreviewService(settingsStorage = mockk(relaxed = true))

            // Case 1: channel.webhooks throws transiently -> returns null without caching, next call recovers.
            val listFailChannel = mockk<CategorizableChannelBehavior>(relaxed = true)
            every { listFailChannel.id } returns Snowflake(4001L)
            val recoveredWebhook = mockk<Webhook>(relaxed = true)
            every { recoveredWebhook.id } returns Snowflake(5001L)
            every { recoveredWebhook.creatorId } returns selfId
            every { recoveredWebhook.name } returns "Luna Preview"
            every { recoveredWebhook.token } returns "recovered-tok"
            every { listFailChannel.webhooks } returnsMany
                listOf(
                    flow { throw RuntimeException("transient 503") },
                    flowOf(recoveredWebhook),
                )

            assertNull(service.getOrCreateWebhook(listFailChannel, kord), "List failure should return null")
            assertEquals(0, service.webhookCacheSize(), "Transient list failure must not populate webhook cache")

            val recovered = service.getOrCreateWebhook(listFailChannel, kord)
            assertNotNull(recovered, "Subsequent call after transient list failure should recover")
            assertEquals(Snowflake(5001L), recovered.behavior.id)

            // Case 2: empty webhook list and createWebhook throws -> returns null without caching.
            val failingRequestHandler =
                object : RequestHandler {
                    override val token: String = "test-token"

                    override suspend fun <B : Any, R> handle(request: Request<B, R>): R = throw RuntimeException("403 Missing Permissions")
                }
            val webhookService = WebhookService(failingRequestHandler)
            val restClient = mockk<RestClient>()
            every { restClient.webhook } returns webhookService
            every { kord.rest } returns restClient

            val createFailChannel = mockk<CategorizableChannelBehavior>(relaxed = true)
            every { createFailChannel.id } returns Snowflake(4002L)
            every { createFailChannel.kord } returns kord
            every { createFailChannel.webhooks } returns emptyFlow()

            assertNull(service.getOrCreateWebhook(createFailChannel, kord), "Create failure should return null")
            assertEquals(1, service.webhookCacheSize(), "Create failure must not add an entry to webhook cache")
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
