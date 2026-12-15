package luna.assistant.memory

/**
 * Caller-supplied draft of a durable `Personal Memory` fact before persistence.
 */
data class PersonalMemoryDraft(
    val category: String,
    val content: String,
    val source: String,
    val importance: Int = 5,
)

/**
 * Persisted `Personal Memory` read model, strictly scoped to one [Assistant Principal].
 * Soft-deleted rows ([deletedAt] non-null) are never surfaced by reads.
 */
data class PersonalMemoryRecord(
    val id: String,
    val assistantUserId: String,
    val category: String,
    val content: String,
    val source: String,
    val importance: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * A retrieved `Personal Memory` with its relevance score (higher is better).
 */
data class PersonalMemoryHit(
    val memory: PersonalMemoryRecord,
    val score: Double,
)
