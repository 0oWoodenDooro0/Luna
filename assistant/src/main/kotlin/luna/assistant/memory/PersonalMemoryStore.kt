package luna.assistant.memory

/**
 * Persistence and hybrid retrieval boundary for `Personal Memory` facts. Every operation is
 * strictly scoped by `assistantUserId`; no method may read or mutate another
 * [Assistant Principal]'s memories.
 */
interface PersonalMemoryStore {
    /**
     * Persists (or upserts on identical category+content) one durable fact and syncs
     * `personal_memories_fts` plus, when available, the `sqlite-vec` index.
     *
     * @throws IllegalArgumentException when the principal id, category, content, or source is blank.
     */
    suspend fun saveMemory(
        assistantUserId: String,
        draft: PersonalMemoryDraft,
        embedding: FloatArray? = null,
    ): PersonalMemoryRecord

    /**
     * Returns the principal's live (non soft-deleted) memories ordered by importance then
     * recency, capped at [limit].
     */
    suspend fun listMemories(
        assistantUserId: String,
        limit: Int = 50,
    ): List<PersonalMemoryRecord>

    /**
     * Soft-deletes [memoryId] (sets `deleted_at`) and removes it from FTS5 and `sqlite-vec`.
     * Returns `true` only when the principal owned and deleted the memory.
     */
    suspend fun forgetMemory(
        assistantUserId: String,
        memoryId: String,
    ): Boolean

    /**
     * Hybrid retrieval: FTS5 BM25 fused with `sqlite-vec` cosine similarity via reciprocal
     * rank fusion when vector search is available and [queryEmbedding] is provided; fails open
     * to FTS5-only results, then LIKE fallback, on any vector degradation.
     */
    suspend fun searchMemories(
        assistantUserId: String,
        query: String,
        limit: Int = 10,
        queryEmbedding: FloatArray? = null,
    ): List<PersonalMemoryHit>
}
