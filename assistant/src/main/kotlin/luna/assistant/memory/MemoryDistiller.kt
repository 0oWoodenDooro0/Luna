package luna.assistant.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * Per-principal debounced background distillation of recent transcript turns into durable
 * `Personal Memory` facts via [MemoryExtractor].
 *
 * Scheduling is coalesced per [Assistant Principal]: repeated schedules within the debounce
 * window cancel the pending run and restart the timer. The pending-principal map is bounded
 * (Rule 1): when full, unknown principals are skipped with a `WARN` `status=DEGRADED` log.
 * All failures fail open — distillation is best-effort and never breaks the caller.
 */
class MemoryDistiller(
    private val conversationRepository: ConversationRepository,
    private val memoryStore: PersonalMemoryStore,
    private val extractor: MemoryExtractor,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    init {
        require(debounceMs >= 0) { "debounceMs must be non-negative" }
    }

    private val lock = Any()
    private val pending = LinkedHashMap<String, PendingDistillation>()

    /** Number of principals with a pending (not yet completed) distillation. */
    val pendingPrincipalCount: Int
        get() = synchronized(lock) { pending.size }

    /**
     * Schedules a debounced distillation for the principal, coalescing with any pending run.
     * Returns the launched [Job], or `null` when the principal is blank or the bounded pending
     * map is full.
     */
    fun scheduleDistillation(assistantUserId: String): Job? {
        val userId = assistantUserId.trim()
        if (userId.isEmpty()) return null
        synchronized(lock) {
            val existing = pending[userId]
            if (existing == null && pending.size >= MAX_PRINCIPALS) {
                logger.warn(
                    "status=DEGRADED distillation backlog full ({} principals); skipping {}",
                    MAX_PRINCIPALS,
                    userId,
                )
                return null
            }
            existing?.job?.cancel()
            val job =
                scope.launch {
                    try {
                        delay(debounceMs)
                        runCatching { distillNow(userId) }
                            .onFailure { error ->
                                if (error is CancellationException) throw error
                                logger.warn(
                                    "status=DEGRADED scheduled distillation failed for principal {}: {}",
                                    userId,
                                    error.message,
                                )
                            }
                    } finally {
                        synchronized(lock) {
                            val entry = pending[userId]
                            if (entry != null && entry.job === coroutineContext[Job]) {
                                pending.remove(userId)
                            }
                        }
                    }
                }
            pending[userId] = PendingDistillation(job)
            return job
        }
    }

    /**
     * Runs one distillation pass immediately: extracts facts from the principal's most recent
     * uncompressed turns and upserts them into the [PersonalMemoryStore]. Returns the number of
     * persisted facts. Fails open with a `WARN` `status=DEGRADED` log on any degradation.
     */
    suspend fun distillNow(assistantUserId: String): Int {
        val userId = assistantUserId.trim()
        require(userId.isNotEmpty()) { "assistantUserId must not be blank" }
        val turns =
            conversationRepository.getRecentUncompressed(
                assistantUserId = userId,
                limit = MAX_TURNS_PER_DISTILLATION,
            )
        if (turns.isEmpty()) return 0
        val facts =
            runCatching { extractor.extractFacts(turns) }
                .onFailure { error ->
                    logger.warn(
                        "status=DEGRADED fact extraction failed for principal {}: {}",
                        userId,
                        error.message,
                    )
                }.getOrDefault(emptyList())
        var saved = 0
        for (fact in facts) {
            val category = fact.category.trim()
            val content = fact.content.trim()
            if (category.isEmpty() || content.isEmpty()) continue
            runCatching {
                memoryStore.saveMemory(
                    assistantUserId = userId,
                    draft =
                        PersonalMemoryDraft(
                            category = category,
                            content = content,
                            source = DISTILLER_SOURCE,
                            importance = fact.importance.coerceIn(MIN_IMPORTANCE, MAX_IMPORTANCE),
                        ),
                )
            }.onFailure { error ->
                logger.warn(
                    "status=DEGRADED failed to persist distilled fact for principal {}: {}",
                    userId,
                    error.message,
                )
            }.onSuccess { saved++ }
        }
        return saved
    }

    /** Cancels every pending scheduled distillation. Called on graceful shutdown. */
    suspend fun cancelAllPending() {
        val jobs = synchronized(lock) { pending.values.map { it.job }.also { pending.clear() } }
        for (job in jobs) {
            runCatching { job.cancelAndJoin() }
        }
    }

    private data class PendingDistillation(
        val job: Job,
    )

    companion object {
        /** Rule 1: bounded pending-principal map. */
        const val MAX_PRINCIPALS = 512

        /** Most recent turns considered per distillation pass. */
        const val MAX_TURNS_PER_DISTILLATION = 30

        /** Default debounce window: wait for a conversation lull before distilling. */
        const val DEFAULT_DEBOUNCE_MS = 60_000L

        const val DISTILLER_SOURCE = "distiller"
        private const val MIN_IMPORTANCE = 1
        private const val MAX_IMPORTANCE = 10

        private val logger = LoggerFactory.getLogger(MemoryDistiller::class.java)
    }
}
