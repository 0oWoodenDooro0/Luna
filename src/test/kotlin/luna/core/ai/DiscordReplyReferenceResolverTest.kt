package luna.core.ai

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.OptionalSnowflake
import dev.kord.core.cache.data.MessageReferenceData
import dev.kord.core.entity.Message
import dev.kord.core.entity.MessageReference
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import luna.core.BoundedSummaryRegistry
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * Verifies the bounded reply-reference resolution contract: in-window local metadata never hits
 * the fetcher, duplicate external ids are fetched once, over-cap references are never fetched,
 * concurrency is capped, and pre-resolved/attempted state short-circuits repeat passes.
 */
class DiscordReplyReferenceResolverTest {
    private val engine = DiscordDialogueContextEngine(summaryRegistry = BoundedSummaryRegistry())

    private fun message(
        id: Long,
        referenced: Message? = null,
    ): Message {
        val msg = mockk<Message>(relaxed = true)
        every { msg.id } returns Snowflake(id)
        every { msg.referencedMessage } returns referenced
        every { msg.messageReference } returns null
        return msg
    }

    private fun messageWithReferenceMetadata(
        id: Long,
        refId: Long,
    ): Message {
        val msg = mockk<Message>(relaxed = true)
        every { msg.id } returns Snowflake(id)
        every { msg.referencedMessage } returns null
        val referenceData = mockk<MessageReferenceData>(relaxed = true)
        every { referenceData.id } returns OptionalSnowflake.Value(Snowflake(refId))
        val reference = mockk<MessageReference>(relaxed = true)
        every { reference.data } returns referenceData
        every { msg.messageReference } returns reference
        return msg
    }

    @Test
    fun `in-window references never invoke the fetcher`() =
        runTest {
            val m2 = message(2L)
            val m1 = message(1L, referenced = m2)
            val fetchedIds = mutableListOf<Long>()

            val result =
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(m1, m2),
                    policy = DialogueContextPolicy.summary(maxExternalReferences = 3),
                    referenceFetcher = { msg ->
                        fetchedIds.add(msg.id.value.toLong())
                        null
                    },
                )

            assertEquals(emptyMap<Snowflake, Message>(), result.referencesByMessage)
            assertEquals(setOf(1L, 2L), result.attemptedMessageIds.map { it.value.toLong() }.toSet())
            assertEquals(
                listOf(2L),
                fetchedIds,
                "Only the message without local metadata may reach the fetcher; m1 references m2 in-window",
            )
        }

    @Test
    fun `messageReference metadata pointing in-window also skips the fetcher`() =
        runTest {
            val m2 = messageWithReferenceMetadata(2L, refId = 1L)
            val m1 = message(1L, referenced = m2)
            val fetchedIds = mutableListOf<Long>()

            val result =
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(m1, m2),
                    policy = DialogueContextPolicy.summary(maxExternalReferences = 3),
                    referenceFetcher = { msg ->
                        fetchedIds.add(msg.id.value.toLong())
                        null
                    },
                )

            assertEquals(emptyMap<Snowflake, Message>(), result.referencesByMessage)
            assertEquals(
                emptyList(),
                fetchedIds,
                "Neither message may reach the fetcher when local metadata resolves in-window or is absent",
            )
            assertTrue(1L in result.attemptedMessageIds.map { it.value.toLong() }, "In-window reference owner must be recorded as attempted")
        }

    @Test
    fun `duplicate external reference ids are fetched once and attributed to every owner`() =
        runTest {
            val ext = message(100L)
            val a = message(1L, referenced = ext)
            val b = message(2L, referenced = ext)
            var fetchCount = 0

            val result =
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(a, b),
                    policy = DialogueContextPolicy.summary(maxExternalReferences = 3),
                    referenceFetcher = {
                        fetchCount++
                        ext
                    },
                )

            assertEquals(1, fetchCount, "A duplicate external id must be fetched at most once")
            assertEquals(ext, result.referencesByMessage[a.id])
            assertEquals(ext, result.referencesByMessage[b.id])
        }

    @Test
    fun `references beyond the cap never invoke the fetcher`() =
        runTest {
            val logger = LoggerFactory.getLogger(DiscordDialogueContextEngine::class.java) as LogbackLogger
            val previousLevel = logger.level
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.level = Level.DEBUG
            logger.addAppender(appender)
            try {
                val extA = message(100L)
                val extB = message(101L)
                val a = message(1L, referenced = extA)
                val b = message(2L, referenced = extB)
                val fetchedIds = mutableListOf<Long>()

                val result =
                    engine.resolveExternalReplyReferencesDetailed(
                        messages = listOf(a, b),
                        policy = DialogueContextPolicy.summary(maxExternalReferences = 1),
                        referenceFetcher = { msg ->
                            fetchedIds.add(msg.id.value.toLong())
                            if (msg.id == a.id) extA else extB
                        },
                    )

                assertEquals(listOf(1L), fetchedIds, "Over-cap reference b must never reach the fetcher")
                assertEquals(extA, result.referencesByMessage[a.id])
                assertTrue(b.id !in result.referencesByMessage, "Over-cap owner must not receive a reference")
                assertTrue(
                    appender.list.any {
                        it.level == Level.DEBUG &&
                            it.formattedMessage.contains("maxExternalReferences=1") &&
                            it.formattedMessage.contains("101")
                    },
                    "Expected DEBUG log when the reference cap is reached",
                )
            } finally {
                logger.detachAppender(appender)
                appender.stop()
                logger.level = previousLevel
            }
        }

    @Test
    fun `concurrent fetches respect maxConcurrentFetches`() =
        runTest {
            val resolver = DiscordReplyReferenceResolver(maxConcurrentFetches = 2)
            val logger = LoggerFactory.getLogger("DiscordReplyReferenceResolverTest") as LogbackLogger
            val messages = (1L..5L).map { message(it) }
            var active = 0
            var maxActive = 0

            val result =
                resolver.resolve(
                    messages = messages,
                    maxExternalReferences = 10,
                    logger = logger,
                    referenceFetcher = { msg ->
                        active++
                        if (active > maxActive) maxActive = active
                        delay(30)
                        active--
                        message(msg.id.value.toLong() + 1000L)
                    },
                )

            assertEquals(2, maxActive, "Fetches must overlap up to the configured concurrency")
            assertEquals(5, result.referencesByMessage.size)
            assertEquals(5, result.attemptedMessageIds.size)
        }

    @Test
    fun `pre-resolved references are reused and in-window pre-resolved entries are dropped`() =
        runTest {
            val ext = message(100L)
            val m1 = message(1L)
            val m2 = message(2L)
            var fetchCount = 0

            val result =
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(m1, m2),
                    policy = DialogueContextPolicy.summary(maxExternalReferences = 3),
                    referenceFetcher = {
                        fetchCount++
                        ext
                    },
                    preResolvedByMessageId = mapOf(m1.id to ext, m2.id to m1),
                )

            assertEquals(0, fetchCount, "Pre-resolved messages must not reach the fetcher")
            assertEquals(mapOf(m1.id to ext), result.referencesByMessage, "In-window pre-resolved entry must be dropped")
            assertEquals(setOf(1L, 2L), result.attemptedMessageIds.map { it.value.toLong() }.toSet())
        }

    @Test
    fun `already-attempted messages are skipped entirely`() =
        runTest {
            val m1 = message(1L)
            val m2 = message(2L)
            val ext = message(100L)
            val fetchedIds = mutableListOf<Long>()

            val result =
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(m1, m2),
                    policy = DialogueContextPolicy.summary(maxExternalReferences = 3),
                    referenceFetcher = { msg ->
                        fetchedIds.add(msg.id.value.toLong())
                        ext
                    },
                    alreadyAttemptedMessageIds = setOf(m1.id),
                )

            assertEquals(listOf(2L), fetchedIds)
            assertEquals(mapOf(m2.id to ext), result.referencesByMessage)
            assertTrue(m1.id in result.attemptedMessageIds, "Attempted state must carry through")
        }

    @Test
    fun `fetch failures degrade with a warning and do not block other messages`() =
        runTest {
            val logger = LoggerFactory.getLogger(DiscordDialogueContextEngine::class.java) as LogbackLogger
            val previousLevel = logger.level
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val m1 = message(1L)
                val m2 = message(2L)
                val ext = message(100L)

                val result =
                    engine.resolveExternalReplyReferencesDetailed(
                        messages = listOf(m1, m2),
                        policy = DialogueContextPolicy.summary(maxExternalReferences = 3),
                        referenceFetcher = { msg ->
                            if (msg.id == m1.id) error("Discord 500") else ext
                        },
                    )

                assertEquals(mapOf(m2.id to ext), result.referencesByMessage)
                assertEquals(setOf(1L, 2L), result.attemptedMessageIds.map { it.value.toLong() }.toSet())
                assertTrue(
                    appender.list.any {
                        it.level == Level.WARN && it.formattedMessage.contains("Discord 500")
                    },
                    "Expected WARN log when the fetcher throws",
                )
            } finally {
                logger.detachAppender(appender)
                appender.stop()
                logger.level = previousLevel
            }
        }

    @Test
    fun `cancellation from the fetcher propagates instead of degrading`() =
        runTest {
            val m1 = message(1L)

            assertFailsWith<CancellationException> {
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(m1),
                    policy = DialogueContextPolicy.summary(maxExternalReferences = 3),
                    referenceFetcher = { throw CancellationException("cancelled") },
                )
            }
        }

    @Test
    fun `cap-skipped references in narrow window are not marked attempted and resolve once wider window frees slots`() =
        runTest {
            val olderInReplyWindow = message(1L)
            val trueExternal = message(999L)
            // Decision window only sees [m2, m3]: m2 points to m1 (external to decision, in-window for reply),
            // filling maxExternalReferences=1 so m3 (pointing to trueExternal) is cap-skipped.
            val m2 = messageWithReferenceMetadata(2L, refId = 1L)
            val m3 = messageWithReferenceMetadata(3L, refId = 999L)
            val refs = mapOf(2L to olderInReplyWindow, 3L to trueExternal)
            val fetchedIds = mutableListOf<Long>()
            val policy = DialogueContextPolicy.chatter(maxExternalReferences = 1)

            val decisionPass =
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(m2, m3),
                    policy = policy,
                    referenceFetcher = { msg ->
                        fetchedIds.add(msg.id.value.toLong())
                        refs[msg.id.value.toLong()]
                    },
                )
            assertEquals(mapOf(m2.id to olderInReplyWindow), decisionPass.referencesByMessage)
            assertEquals(listOf(2L), fetchedIds, "m3 must be skipped before fetch when decision cap is full")
            assertTrue(m3.id !in decisionPass.attemptedMessageIds, "Cap-skipped m3 must not be poisoned in attemptedMessageIds")

            val replyPass =
                engine.resolveExternalReplyReferencesDetailed(
                    messages = listOf(olderInReplyWindow, m2, m3),
                    policy = policy,
                    referenceFetcher = { msg ->
                        fetchedIds.add(msg.id.value.toLong())
                        refs[msg.id.value.toLong()]
                    },
                    preResolvedByMessageId = decisionPass.referencesByMessage,
                    alreadyAttemptedMessageIds = decisionPass.attemptedMessageIds,
                )
            assertEquals(
                mapOf(m3.id to trueExternal),
                replyPass.referencesByMessage,
                "Wider reply window drops m2->m1 as in-window, freeing the cap slot so m3 resolves trueExternal",
            )
            assertEquals(
                listOf(2L, 1L, 3L),
                fetchedIds,
                "m2 must not be re-fetched; reply pass probes newly-visible m1 and fetches cap-freed m3 once",
            )
        }
}
