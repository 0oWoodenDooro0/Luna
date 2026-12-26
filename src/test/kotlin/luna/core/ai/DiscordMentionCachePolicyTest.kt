package luna.core.ai

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.Guild
import dev.kord.core.entity.Member
import dev.kord.core.entity.Message
import dev.kord.core.entity.User
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * Verifies the cache-first mention resolution contract: zero REST traffic outside the bounded
 * fallback, seed reuse across passes, metadata-cache absorption of repeat lookups, cancellation
 * propagation, and the concurrency cap of REST fallback calls.
 */
class DiscordMentionCachePolicyTest {
    private val selfId = Snowflake(999L)

    private open class FakePort : DiscordMentionEntityPort {
        val cacheCalls = mutableListOf<String>()
        var restGuildCalls = 0
        var cachedMemberName: (Snowflake) -> String? = { null }
        var cachedUserName: (Snowflake) -> String? = { null }
        var cachedRoleName: (Snowflake) -> String? = { null }
        var cachedChannelName: (Snowflake) -> String? = { null }
        var restMemberName: (Snowflake) -> String? = { "RestUser$it" }
        var restRoleName: (Snowflake) -> String? = { "RestRole$it" }
        var restChannelName: (Snowflake) -> String? = { "RestChannel$it" }
        var restConcurrencyHook: (suspend () -> Unit)? = null
        var failRestWith: Exception? = null

        override suspend fun resolveCachedGuild(messages: List<Message>): Guild? = null

        override suspend fun getCachedMemberName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            userId: Snowflake,
        ): String? {
            cacheCalls += "member:$userId"
            return cachedMemberName(userId)
        }

        override suspend fun getCachedUserName(
            kord: Kord?,
            userId: Snowflake,
        ): String? {
            cacheCalls += "user:$userId"
            return cachedUserName(userId)
        }

        override suspend fun getCachedRoleName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            roleId: Snowflake,
        ): String? {
            cacheCalls += "role:$roleId"
            return cachedRoleName(roleId)
        }

        override suspend fun getCachedChannelName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            channelId: Snowflake,
        ): String? {
            cacheCalls += "channel:$channelId"
            return cachedChannelName(channelId)
        }

        override suspend fun resolveRestGuild(messages: List<Message>): Guild? {
            restGuildCalls++
            return null
        }

        override suspend fun getRestMemberOrUserName(
            guild: Guild?,
            kord: Kord?,
            userId: Snowflake,
        ): String? {
            failRestWith?.let { throw it }
            restConcurrencyHook?.invoke()
            return restMemberName(userId)
        }

        override suspend fun getRestRoleName(
            guild: Guild?,
            roleId: Snowflake,
        ): String? {
            failRestWith?.let { throw it }
            return restRoleName(roleId)
        }

        override suspend fun getRestChannelName(
            guild: Guild?,
            kord: Kord?,
            channelId: Snowflake,
        ): String? {
            failRestWith?.let { throw it }
            return restChannelName(channelId)
        }
    }

    /** Fails loudly if the seeded second pass performs any name lookup or REST call. */
    private class ThrowingPort : FakePort() {
        private fun violate(what: String): Nothing = throw AssertionError("$what must be seeded, not looked up")

        override suspend fun resolveCachedGuild(messages: List<Message>): Guild? = null

        override suspend fun getCachedMemberName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            userId: Snowflake,
        ): String? = violate("member lookup")

        override suspend fun getCachedUserName(
            kord: Kord?,
            userId: Snowflake,
        ): String? = violate("user lookup")

        override suspend fun getCachedRoleName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            roleId: Snowflake,
        ): String? = violate("role lookup")

        override suspend fun getCachedChannelName(
            guild: Guild?,
            guildId: Snowflake?,
            kord: Kord?,
            channelId: Snowflake,
        ): String? = violate("channel lookup")

        override suspend fun resolveRestGuild(messages: List<Message>): Guild? = violate("REST guild resolution")

        override suspend fun getRestMemberOrUserName(
            guild: Guild?,
            kord: Kord?,
            userId: Snowflake,
        ): String? = violate("REST user resolution")

        override suspend fun getRestRoleName(
            guild: Guild?,
            roleId: Snowflake,
        ): String? = violate("REST role resolution")

        override suspend fun getRestChannelName(
            guild: Guild?,
            kord: Kord?,
            channelId: Snowflake,
        ): String? = violate("REST channel resolution")
    }

    private fun memberAuthor(
        id: Long,
        effectiveName: String,
    ): Member {
        val author = mockk<Member>(relaxed = true)
        every { author.id } returns Snowflake(id)
        every { author.username } returns "raw$id"
        every { author.globalName } returns null
        every { author.effectiveName } returns effectiveName
        every { author.isBot } returns false
        return author
    }

    private fun plainUserAuthor(
        id: Long,
        globalName: String?,
    ): User {
        val author = mockk<User>(relaxed = true)
        every { author.id } returns Snowflake(id)
        every { author.username } returns "raw$id"
        every { author.globalName } returns globalName
        every { author.isBot } returns false
        return author
    }

    private fun message(
        id: Long,
        author: User,
        content: String,
    ): Message {
        val msg = mockk<Message>(relaxed = true)
        every { msg.id } returns Snowflake(id)
        every { msg.author } returns author
        every { msg.content } returns content
        every { msg.kord.selfId } returns selfId
        return msg
    }

    @Test
    fun `resolveSlice never touches mentionedUsers mentionedRoles or mentionedChannels`() =
        runTest {
            val port = FakePort()
            val resolver = DiscordMentionResolver(entityPort = port)
            val msg =
                message(
                    id = 1L,
                    author = memberAuthor(101L, "AliceNick"),
                    content = "Ping <@202>, check <@&303> in <#404>",
                )
            // Any production touch of these legacy flows would throw and fail the test.
            every { msg.mentionedUsers } throws AssertionError("mentionedUsers must not be touched")
            every { msg.mentionedRoles } throws AssertionError("mentionedRoles must not be touched")
            every { msg.mentionedChannels } throws AssertionError("mentionedChannels must not be touched")

            val resolved =
                resolver.resolveSlice(
                    messages = listOf(msg),
                    policy = DialogueContextPolicy.chatter(maxMentionRestFallbacks = 0),
                    kordSelfId = selfId,
                )

            assertEquals(
                listOf("member:202", "user:202", "role:303", "channel:404"),
                port.cacheCalls,
                "Resolution must go through the cache-only port methods",
            )
            assertEquals(0, port.restGuildCalls, "REST fallback disabled means no REST guild resolution")
            assertEquals("Ping <@202>, check <@&303> in <#404>", resolved.formatText(msg.content))
        }

    @Test
    fun `seedMentions short-circuits every lookup on the seeded second pass`() =
        runTest {
            val port =
                FakePort().apply {
                    cachedMemberName = { "Nick$it" }
                }
            val resolver = DiscordMentionResolver(entityPort = port)
            val msg =
                message(
                    id = 1L,
                    author = memberAuthor(101L, "AliceNick"),
                    content = "Ping <@202>, check <@&303> in <#404>",
                )

            val first =
                resolver.resolveSlice(
                    messages = listOf(msg),
                    policy = DialogueContextPolicy.chatter(),
                    kordSelfId = selfId,
                )
            assertEquals(listOf("member:202", "role:303", "channel:404"), port.cacheCalls)
            assertEquals("Nick202", first.resolvedUserNames["202"])

            val seededResolver = DiscordMentionResolver(entityPort = ThrowingPort())
            val second =
                seededResolver.resolveSlice(
                    messages = listOf(msg),
                    policy = DialogueContextPolicy.chatter(),
                    kordSelfId = selfId,
                    seedMentions = first,
                )

            assertEquals(
                first.formatText(msg.content),
                second.formatText(msg.content),
                "Seeded pass renders identically without performing any lookup",
            )
        }

    @Test
    fun `metadata cache absorbs repeat lookups for the same guild within ttl`() =
        runTest {
            val port =
                FakePort().apply {
                    cachedMemberName = { "Nick$it" }
                    cachedRoleName = { "Role$it" }
                    cachedChannelName = { "Channel$it" }
                }
            val resolver = DiscordMentionResolver(entityPort = port)
            val guildId = Snowflake(500L)
            val msg =
                message(
                    id = 1L,
                    author = memberAuthor(101L, "AliceNick"),
                    content = "Ping <@202>, check <@&303> in <#404>",
                )
            every { msg.data.guildId.value } returns guildId

            val first =
                resolver.resolveSlice(
                    messages = listOf(msg),
                    policy = DialogueContextPolicy.chatter(),
                    kordSelfId = selfId,
                )
            val callsAfterFirst = port.cacheCalls.toList()
            assertEquals(listOf("member:202", "role:303", "channel:404"), callsAfterFirst)
            assertEquals(0, port.restGuildCalls)

            val second =
                resolver.resolveSlice(
                    messages = listOf(msg),
                    policy = DialogueContextPolicy.chatter(),
                    kordSelfId = selfId,
                )

            assertEquals(
                callsAfterFirst,
                port.cacheCalls,
                "Metadata cache must serve the second pass without new port lookups",
            )
            assertEquals(first.formatText(msg.content), second.formatText(msg.content))
        }

    @Test
    fun `cancellation from a REST fallback propagates instead of degrading`() =
        runTest {
            val port =
                FakePort().apply {
                    failRestWith = CancellationException("cancelled mid-flight")
                }
            val resolver = DiscordMentionResolver(entityPort = port)
            val msg = message(id = 1L, author = plainUserAuthor(101L, "Alice"), content = "Ping <@202>")

            assertFailsWith<CancellationException> {
                resolver.resolveSlice(
                    messages = listOf(msg),
                    policy = DialogueContextPolicy.chatter(maxMentionRestFallbacks = 3),
                    kordSelfId = selfId,
                )
            }
        }

    @Test
    fun `concurrent REST fallback respects maxConcurrentRestLookups`() =
        runTest {
            val port = FakePort()
            var active = 0
            var maxActive = 0
            port.restConcurrencyHook = {
                active++
                if (active > maxActive) maxActive = active
                delay(30)
                active--
            }
            val resolver = DiscordMentionResolver(entityPort = port, maxConcurrentRestLookups = 2)
            val msg =
                message(
                    id = 1L,
                    author = plainUserAuthor(101L, "Alice"),
                    content = "Ping <@201> <@202> <@203> <@204>",
                )

            val resolved =
                resolver.resolveSlice(
                    messages = listOf(msg),
                    policy = DialogueContextPolicy.chatter(maxMentionRestFallbacks = 10),
                    kordSelfId = selfId,
                )

            assertEquals(2, maxActive, "REST fallback must overlap up to the configured concurrency")
            assertEquals(
                "Ping @RestUser201 (uid:201) @RestUser202 (uid:202) @RestUser203 (uid:203) @RestUser204 (uid:204)",
                resolved.formatText(msg.content),
            )
        }

    @Test
    fun `global user REST fallback does not poison member metadata cache and live member wins over stale cache`() =
        runTest {
            val guildId = Snowflake(500L)
            val cache = BoundedGuildMetadataCache()
            val port =
                object : FakePort() {
                    var allowGuildMemberCache = false

                    override suspend fun getCachedMemberName(
                        guild: Guild?,
                        guildId: Snowflake?,
                        kord: Kord?,
                        userId: Snowflake,
                    ): String? = if (allowGuildMemberCache && userId == Snowflake(202L)) "BobServerNick" else null

                    override suspend fun getRestUserResolution(
                        guild: Guild?,
                        kord: Kord?,
                        userId: Snowflake,
                    ): RestUserResolution = RestUserResolution(displayName = "BobGlobalFallback", isGuildMember = false)
                }
            val resolver = DiscordMentionResolver(entityPort = port, metadataCache = cache)
            val msg = message(id = 1L, author = plainUserAuthor(101L, "Alice"), content = "Ping <@202>")
            every { msg.data.guildId.value } returns guildId

            val first = resolver.resolveSlice(listOf(msg), policy = DialogueContextPolicy.chatter(), kordSelfId = selfId)
            assertEquals("Ping @BobGlobalFallback (uid:202)", first.formatText(msg.content))
            assertNull(
                cache.getMemberName(guildId, Snowflake(202L)),
                "Global user REST fallback must not poison guild member metadata cache",
            )

            port.allowGuildMemberCache = true
            val upgraded = resolver.resolveSlice(listOf(msg), policy = DialogueContextPolicy.chatter(), kordSelfId = selfId)
            assertEquals("Ping @BobServerNick (uid:202)", upgraded.formatText(msg.content))
            assertEquals("BobServerNick", cache.getMemberName(guildId, Snowflake(202L)))

            // A live Member author with a newer nickname in the slice must not be overwritten by stale cache
            cache.putMemberName(guildId, Snowflake(101L), "StaleAliceNick")
            val liveMsg = message(id = 2L, author = memberAuthor(101L, "FreshAliceNick"), content = "Self <@101>")
            every { liveMsg.data.guildId.value } returns guildId
            val liveResolved = resolver.resolveSlice(listOf(liveMsg), policy = DialogueContextPolicy.chatter(), kordSelfId = selfId)
            assertEquals("Self @FreshAliceNick (uid:101)", liveResolved.formatText(liveMsg.content))
        }

    @Test
    fun `resolveRestGuild failure logs observable warning instead of silently dropping`() =
        runTest {
            val portLogger = LoggerFactory.getLogger(KordDiscordMentionEntityPort::class.java) as LogbackLogger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            portLogger.addAppender(appender)
            try {
                val msg = message(id = 10L, author = plainUserAuthor(101L, "Alice"), content = "Ping <@202>")
                coEvery { msg.getGuildOrNull() } throws RuntimeException("Discord 503 guild lookup")
                val guild = KordDiscordMentionEntityPort.resolveRestGuild(listOf(msg))
                assertNull(guild, "Transient REST guild lookup failure should degrade to null")
                assertTrue(
                    appender.list.any {
                        it.level == Level.WARN && it.formattedMessage.contains("Discord 503 guild lookup")
                    },
                    "Expected WARN log with underlying failure cause when resolveRestGuild fails",
                )
            } finally {
                portLogger.detachAppender(appender)
                appender.stop()
            }
        }
}
