package luna.assistant.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Bounded per-`AssistantPrincipal` turn serialization lock (Coding Standard Rule 1).
 *
 * Ensures concurrent inbound turns for the same `assistantUserId` execute strictly sequentially
 * while turns for distinct principals run concurrently. Idle entries are evicted LRU-first when
 * the map exceeds [maxPrincipals]; active entries are never evicted while in use.
 */
class PrincipalTurnLock(
    private val maxPrincipals: Int = DEFAULT_MAX_PRINCIPALS,
) {
    init {
        require(maxPrincipals >= 1) { "maxPrincipals must be >= 1, got $maxPrincipals" }
    }

    private class LockEntry(
        val mutex: Mutex = Mutex(),
        var activeCount: Int = 0,
    )

    private val mapLock = Any()
    private val entries = LinkedHashMap<String, LockEntry>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    /** Current number of tracked principal lock entries (for observability and testing). */
    val trackedCount: Int
        get() = synchronized(mapLock) { entries.size }

    /** Executes [block] under the exclusive mutex for [assistantUserId]. */
    suspend fun <T> withLock(
        assistantUserId: String,
        block: suspend () -> T,
    ): T {
        val principalId = assistantUserId.trim()
        require(principalId.isNotEmpty()) { "assistantUserId must not be blank" }

        val entry = acquireEntry(principalId)
        return try {
            entry.mutex.withLock {
                block()
            }
        } finally {
            releaseEntry(principalId, entry)
        }
    }

    private fun acquireEntry(principalId: String): LockEntry =
        synchronized(mapLock) {
            val entry = entries.getOrPut(principalId) { LockEntry() }
            entry.activeCount++
            evictIdleIfNeeded()
            entry
        }

    private fun releaseEntry(
        principalId: String,
        entry: LockEntry,
    ) {
        synchronized(mapLock) {
            entry.activeCount = (entry.activeCount - 1).coerceAtLeast(0)
            if (entry.activeCount == 0 && entries.size > maxPrincipals) {
                entries.remove(principalId, entry)
            }
        }
    }

    private fun evictIdleIfNeeded() {
        if (entries.size <= maxPrincipals) return
        val iterator = entries.entries.iterator()
        while (entries.size > maxPrincipals && iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate.value.activeCount == 0) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_PRINCIPALS = 1024
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}
