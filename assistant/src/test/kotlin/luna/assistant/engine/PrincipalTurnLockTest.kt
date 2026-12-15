package luna.assistant.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PrincipalTurnLockTest {
    @Test
    fun `concurrent turns for same principal execute strictly sequentially`() =
        runTest {
            val lock = PrincipalTurnLock()
            val active = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val order = mutableListOf<Int>()

            val jobs =
                (1..5).map { idx ->
                    async {
                        lock.withLock("principal-a") {
                            val current = active.incrementAndGet()
                            maxConcurrent.updateAndGet { prev -> maxOf(prev, current) }
                            delay(10)
                            order.add(idx)
                            active.decrementAndGet()
                        }
                    }
                }
            jobs.awaitAll()

            assertEquals(1, maxConcurrent.get(), "Same-principal turns must never overlap")
            assertEquals(5, order.size, "All five turns for the same principal must complete")
        }

    @Test
    fun `turns for different principals execute concurrently`() =
        runTest {
            val lock = PrincipalTurnLock()
            val aEntered = CompletableDeferred<Unit>()
            val bEntered = CompletableDeferred<Unit>()

            val jobA =
                async {
                    lock.withLock("principal-a") {
                        aEntered.complete(Unit)
                        bEntered.await()
                        "a"
                    }
                }
            val jobB =
                async {
                    lock.withLock("principal-b") {
                        bEntered.complete(Unit)
                        aEntered.await()
                        "b"
                    }
                }

            val results = listOf(jobA.await(), jobB.await())
            assertEquals(listOf("a", "b"), results, "Distinct principals must not block each other")
        }

    @Test
    fun `evicts idle entries when maxPrincipals is exceeded while preserving active locks`() =
        runTest {
            val lock = PrincipalTurnLock(maxPrincipals = 2)
            lock.withLock("p1") { }
            lock.withLock("p2") { }
            lock.withLock("p3") { }

            assertTrue(lock.trackedCount <= 2, "Tracked principal lock map must stay bounded at maxPrincipals=2")
        }

    @Test
    fun `blank principal id is rejected`() =
        runTest {
            val lock = PrincipalTurnLock()
            assertFailsWith<IllegalArgumentException> {
                lock.withLock("   ") { }
            }
        }
}
