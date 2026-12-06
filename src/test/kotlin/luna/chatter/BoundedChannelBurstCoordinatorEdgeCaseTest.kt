package luna.chatter

import dev.kord.common.entity.Snowflake
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BoundedChannelBurstCoordinatorEdgeCaseTest {
    @Test
    fun `ambient burst upgrades to direct mention during active debounce window via executeWithDirectInteraction`() =
        runTest {
            val coordinator =
                BoundedChannelBurstCoordinator(
                    debounceMs = 2_500L,
                    mentionDebounceMs = 500L,
                )
            val channelId = Snowflake(100L)
            val executed = mutableListOf<Triple<Long, DirectInteractionType, Long>>()

            val first =
                async {
                    coordinator.executeWithDirectInteraction(
                        channelId = channelId,
                        messageId = Snowflake(1L),
                        authorId = Snowflake(10L),
                        directInteraction = DirectInteractionType.NONE,
                    ) { effectiveInteraction, _ ->
                        executed.add(Triple(1L, effectiveInteraction, currentTime))
                        true
                    }
                }

            advanceTimeBy(400L)
            runCurrent()

            val second =
                async {
                    coordinator.executeWithDirectInteraction(
                        channelId = channelId,
                        messageId = Snowflake(2L),
                        authorId = Snowflake(11L),
                        directInteraction = DirectInteractionType.MENTION,
                    ) { effectiveInteraction, _ ->
                        executed.add(Triple(2L, effectiveInteraction, currentTime))
                        true
                    }
                }

            // Upgraded to mentionDebounceMs=500ms from t=400ms -> closes at t=900ms (not 2500ms)
            advanceTimeBy(499L)
            runCurrent()
            assertTrue(executed.isEmpty(), "Upgraded mention burst must not execute before mentionDebounceMs elapses")

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(listOf(Triple(2L, DirectInteractionType.MENTION, 900L)), executed)

            advanceUntilIdle()
            assertFalse(first.await(), "Initial ambient runner should yield to direct mention joiner")
            assertTrue(second.await(), "Direct mention joiner should win and execute")
            assertFalse(coordinator.isActive(channelId), "Channel should be cleaned up after upgraded burst completes")
        }

    @Test
    fun `cancelling coalesced waiter job during executeWithDebounce cleans up active channel`() =
        runTest {
            val coordinator = BoundedChannelBurstCoordinator(debounceMs = 1_000L)
            val channelId = Snowflake(200L)
            val waiterEntered = CompletableDeferred<Unit>()

            val runner =
                async {
                    coordinator.executeWithDebounce(
                        channelId = channelId,
                        messageId = Snowflake(1L),
                        authorId = Snowflake(10L),
                        isDirectMention = false,
                    ) { _, _ ->
                        true
                    }
                }
            runCurrent()

            val waiter =
                async {
                    coordinator.executeWithDebounce(
                        channelId = channelId,
                        messageId = Snowflake(2L),
                        authorId = Snowflake(11L),
                        isDirectMention = false,
                    ) { _, _ ->
                        waiterEntered.complete(Unit)
                        delay(5_000L)
                        true
                    }
                }

            waiterEntered.await()
            assertTrue(coordinator.isActive(channelId), "Channel should be active while coalesced waiter executes")

            waiter.cancel()
            advanceUntilIdle()

            assertFalse(runner.await(), "Initial debounce runner should return false after handing off")
            assertTrue(waiter.isCancelled, "Coalesced waiter job should be cancelled")
            assertFalse(coordinator.isActive(channelId), "Cancelling coalesced waiter must clean up active channel")
            assertEquals(0, coordinator.size)
        }

    @Test
    fun `cancelling debounce runner during executeWithDebounce completes coalesced waiter without hanging and cleans up channel`() =
        runTest {
            val coordinator = BoundedChannelBurstCoordinator(debounceMs = 2_500L)
            val channelId = Snowflake(300L)

            val runner =
                async {
                    coordinator.executeWithDebounce(
                        channelId = channelId,
                        messageId = Snowflake(1L),
                        authorId = Snowflake(10L),
                        isDirectMention = false,
                    ) { _, _ ->
                        true
                    }
                }
            runCurrent()

            val waiter =
                async {
                    coordinator.executeWithDebounce(
                        channelId = channelId,
                        messageId = Snowflake(2L),
                        authorId = Snowflake(11L),
                        isDirectMention = false,
                    ) { _, _ ->
                        true
                    }
                }
            runCurrent()

            runner.cancel()
            advanceUntilIdle()

            assertTrue(runner.isCancelled, "Debounce runner should be cancelled")
            assertFalse(waiter.await(), "Coalesced waiter should complete with false when debounce runner is cancelled")
            assertFalse(coordinator.isActive(channelId), "Channel should be inactive after runner cancellation")
            assertEquals(0, coordinator.size)
        }

    @Test
    fun `clear aborts active debouncing and executing rounds and cleans up coordinator`() =
        runTest {
            val coordinator = BoundedChannelBurstCoordinator(debounceMs = 2_500L)
            val ch1 = Snowflake(401L)
            val ch2 = Snowflake(402L)
            val enteredCh2 = CompletableDeferred<Unit>()
            val ch2Cancelled = CompletableDeferred<Boolean>()

            // ch1 remains in DEBOUNCING with a coalesced waiter
            val r1 =
                async {
                    coordinator.executeWithDebounce(ch1, Snowflake(1L), Snowflake(10L), false) { _, _ -> true }
                }
            runCurrent()
            val r1Waiter =
                async {
                    coordinator.executeWithDebounce(ch1, Snowflake(2L), Snowflake(11L), false) { _, _ -> true }
                }
            runCurrent()

            // ch2 transitions to EXECUTING while ch1 stays debouncing
            val r2 =
                async {
                    coordinator.executeWithDebounce(ch2, Snowflake(3L), Snowflake(20L), false) { _, _ ->
                        try {
                            enteredCh2.complete(Unit)
                            delay(10_000L)
                            true
                        } catch (e: CancellationException) {
                            ch2Cancelled.complete(true)
                            throw e
                        }
                    }
                }
            advanceTimeBy(1_000L)
            runCurrent()
            val r1KeepAlive =
                async {
                    coordinator.executeWithDebounce(ch1, Snowflake(4L), Snowflake(12L), false) { _, _ -> true }
                }
            runCurrent()
            enteredCh2.await()

            assertEquals(2, coordinator.size)
            assertTrue(coordinator.isActive(ch1), "ch1 should be active before clear")
            assertTrue(coordinator.isActive(ch2), "ch2 should be active before clear")

            coordinator.clear()

            assertEquals(0, coordinator.size)
            assertFalse(coordinator.isActive(ch1), "ch1 should be inactive after clear")
            assertFalse(coordinator.isActive(ch2), "ch2 should be inactive after clear")

            advanceUntilIdle()
            assertFalse(r1.await(), "Cleared debouncing runner on ch1 should return false")
            assertFalse(r1Waiter.await(), "Cleared debouncing waiter on ch1 should return false")
            assertFalse(r1KeepAlive.await(), "Cleared latest waiter on ch1 should return false")
            assertFalse(r2.await(), "Cleared executing round on ch2 should return false")
            assertTrue(ch2Cancelled.await(), "Executing round on ch2 should receive CancellationException on clear")
        }
}
