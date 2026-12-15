package luna.assistant.memory

/**
 * Reciprocal rank fusion (RRF) over FTS5 lexical and `sqlite-vec` similarity candidate lists.
 *
 * Each candidate contributes `1 / (RRF_K + rank)` per list it appears in (1-based ranks), so
 * memories retrieved by both channels outrank single-channel memories without mixing
 * incomparable BM25 and cosine score scales.
 */
internal object MemoryRrfMerger {
    /** Standard RRF smoothing constant. */
    const val RRF_K = 60.0

    /**
     * Fuses [ftsHits] (BM25 order) and [vecHits] (cosine similarity order) into a single
     * descending-score list truncated to [limit]. Ties keep FTS-first insertion order.
     */
    fun merge(
        ftsHits: List<PersonalMemoryHit>,
        vecHits: List<PersonalMemoryHit>,
        limit: Int,
    ): List<PersonalMemoryHit> {
        if (limit <= 0) return emptyList()
        val scores = LinkedHashMap<String, Double>()
        val records = LinkedHashMap<String, PersonalMemoryRecord>()
        ftsHits.forEachIndexed { index, hit -> accumulate(hit, index + 1, scores, records) }
        vecHits.forEachIndexed { index, hit -> accumulate(hit, index + 1, scores, records) }
        return scores.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { (memoryId, score) -> PersonalMemoryHit(records.getValue(memoryId), score) }
    }

    private fun accumulate(
        hit: PersonalMemoryHit,
        rank: Int,
        scores: MutableMap<String, Double>,
        records: MutableMap<String, PersonalMemoryRecord>,
    ) {
        scores.merge(hit.memory.id, 1.0 / (RRF_K + rank), Double::plus)
        records.putIfAbsent(hit.memory.id, hit.memory)
    }
}
