package luna.chatter.memory

/**
 * Scope of a stored [ChatterMemoryRecord].
 */
enum class MemoryScope(
    val dbValue: String,
) {
    USER("user"),
    GUILD("guild"),
    ;

    companion object {
        fun fromDbValue(value: String): MemoryScope =
            entries.firstOrNull { it.dbValue == value }
                ?: throw IllegalArgumentException("Unknown memory scope: $value")
    }
}

/**
 * Query scope filter for [ChatterMemoryStore.search].
 */
enum class SearchScope {
    USER,
    GUILD,
    BOTH,
}

/**
 * Persisted self-contained `Atomic Fact` in `Long-Term Memory`.
 */
data class ChatterMemoryRecord(
    val id: Long,
    val guildId: String,
    val scope: MemoryScope,
    val targetUserId: String?,
    val content: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessedAt: Long,
    val expiresAt: Long? = null,
    val importance: Int = ChatterMemoryStore.DEFAULT_IMPORTANCE,
    val keywords: String = "",
    val heatScore: Double = 0.0,
)

/**
 * Persisted condensed `Core Fact` in `ltm_facts`, promoted from high-heat `Atomic Fact` records.
 */
data class LtmFactRecord(
    val id: Long,
    val guildId: String,
    val scope: MemoryScope,
    val targetUserId: String?,
    val content: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessedAt: Long,
)

/**
 * Persisted pure-relational `Social Understanding` impression in `Long-Term Memory`.
 */
data class SocialUnderstandingRecord(
    val id: Long,
    val guildId: String,
    val scope: MemoryScope,
    val targetUserId: String?,
    val subject: String,
    val content: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessedAt: Long,
)

/**
 * Ranked retrieval hit returned by [ChatterMemoryStore.search].
 */
data class ChatterMemorySearchHit(
    val memory: ChatterMemoryRecord,
    val score: Double,
    val cosineSimilarity: Double? = null,
    val matchedByFts: Boolean = false,
    val matchedByVector: Boolean = false,
)

/**
 * Per-channel `Distillation Cursor` tracking the last processed Discord message ID.
 */
data class ChatterMemoryCursor(
    val channelId: String,
    val guildId: String,
    val lastSummarizedMessageId: String,
    val updatedAt: Long,
)

/**
 * Transactional memory mutation applied during `Memory Distillation` reconciliation.
 */
sealed class MemoryMutation {
    data class Insert(
        val guildId: String,
        val scope: MemoryScope,
        val targetUserId: String?,
        val content: String,
        val embedding: FloatArray?,
        val expiresAt: Long? = null,
        val importance: Int = ChatterMemoryStore.DEFAULT_IMPORTANCE,
        val keywords: String = "",
    ) : MemoryMutation()

    data class Update(
        val id: Long,
        val guildId: String,
        val content: String,
        val embedding: FloatArray?,
        val expiresAt: Long? = null,
        val importance: Int = ChatterMemoryStore.DEFAULT_IMPORTANCE,
        val keywords: String = "",
    ) : MemoryMutation()

    data class Delete(
        val id: Long,
        val guildId: String,
    ) : MemoryMutation()
}

/**
 * Transactional `Social Understanding` mutation applied during `Memory Distillation` Stage 3.
 */
sealed class UnderstandingMutation {
    data class Add(
        val guildId: String,
        val scope: MemoryScope,
        val targetUserId: String?,
        val subject: String,
        val content: String,
    ) : UnderstandingMutation()

    data class Update(
        val id: Long,
        val guildId: String,
        val subject: String,
        val content: String,
    ) : UnderstandingMutation()

    data class Reaffirm(
        val id: Long,
        val guildId: String,
    ) : UnderstandingMutation()

    data class Delete(
        val id: Long,
        val guildId: String,
    ) : UnderstandingMutation()
}

/**
 * Transactional `Core Fact` (`ltm_facts`) mutation applied during background `Heat Promotion`.
 */
sealed class LtmFactMutation {
    data class Add(
        val guildId: String,
        val scope: MemoryScope,
        val targetUserId: String?,
        val content: String,
    ) : LtmFactMutation()

    data class Update(
        val id: Long,
        val guildId: String,
        val content: String,
    ) : LtmFactMutation()

    data class Reaffirm(
        val id: Long,
        val guildId: String,
    ) : LtmFactMutation()

    data class Delete(
        val id: Long,
        val guildId: String,
    ) : LtmFactMutation()
}

/**
 * Per-speaker fetch caps for `Understanding Pre-Injection`.
 */
data class PreInjectionSpeakerSpec(
    val userId: String,
    val understandingLimit: Int,
    val coreFactLimit: Int,
)

/**
 * Single-transaction read request assembling `Understanding Pre-Injection` state for a reply turn.
 */
data class PreInjectionLoadRequest(
    val guildId: String,
    val speakers: List<PreInjectionSpeakerSpec>,
    val relationshipUserIds: Collection<String>,
    val guildUnderstandingLimit: Int,
    val guildCoreFactLimit: Int,
)

/**
 * Loaded `Understanding Pre-Injection` state returned by [ChatterMemoryStore.loadPreInjectionState].
 */
data class PreInjectionState(
    val relationships: Map<String, UserRelationship> = emptyMap(),
    val userUnderstandings: Map<String, List<SocialUnderstandingRecord>> = emptyMap(),
    val userCoreFacts: Map<String, List<LtmFactRecord>> = emptyMap(),
    val guildUnderstandings: List<SocialUnderstandingRecord> = emptyList(),
    val guildCoreFacts: List<LtmFactRecord> = emptyList(),
)

/**
 * Single-transaction request for `Agentic Memory Retrieval` (`search_long_term_memory`).
 */
data class AgenticMemoryRetrievalRequest(
    val guildId: String,
    val queryText: String,
    val queryEmbedding: FloatArray? = null,
    val scope: SearchScope = SearchScope.BOTH,
    val targetUserId: String? = null,
    val limit: Int = ChatterMemoryToolHandler.DEFAULT_LIMIT,
    val recencyExcludeMinutes: Int? = null,
    val maxUpdatedAtMs: Long? = null,
    val scoreCutoff: Double? = null,
    val includeTargetUserContext: Boolean = false,
    val maxUserUnderstandings: Int = ChatterMemoryToolHandler.MAX_USER_UNDERSTANDINGS_IN_TOOL,
    val maxUserLtmFacts: Int = ChatterMemoryToolHandler.MAX_USER_LTM_FACTS_IN_TOOL,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AgenticMemoryRetrievalRequest) return false
        return guildId == other.guildId &&
            queryText == other.queryText &&
            queryEmbedding.contentEquals(other.queryEmbedding) &&
            scope == other.scope &&
            targetUserId == other.targetUserId &&
            limit == other.limit &&
            recencyExcludeMinutes == other.recencyExcludeMinutes &&
            maxUpdatedAtMs == other.maxUpdatedAtMs &&
            scoreCutoff == other.scoreCutoff &&
            includeTargetUserContext == other.includeTargetUserContext &&
            maxUserUnderstandings == other.maxUserUnderstandings &&
            maxUserLtmFacts == other.maxUserLtmFacts
    }

    override fun hashCode(): Int {
        var result = guildId.hashCode()
        result = 31 * result + queryText.hashCode()
        result = 31 * result + (queryEmbedding?.contentHashCode() ?: 0)
        result = 31 * result + scope.hashCode()
        result = 31 * result + (targetUserId?.hashCode() ?: 0)
        result = 31 * result + limit
        result = 31 * result + (recencyExcludeMinutes ?: 0)
        result = 31 * result + (maxUpdatedAtMs?.hashCode() ?: 0)
        result = 31 * result + (scoreCutoff?.hashCode() ?: 0)
        result = 31 * result + includeTargetUserContext.hashCode()
        result = 31 * result + maxUserUnderstandings
        result = 31 * result + maxUserLtmFacts
        return result
    }
}

/**
 * Combined result of [ChatterMemoryStore.retrieveForTool]: ranked `Atomic Fact` hits plus optional
 * off-screen target user `Social Understanding` and `Core Fact` context.
 */
data class AgenticMemoryRetrievalResult(
    val hits: List<ChatterMemorySearchHit> = emptyList(),
    val userUnderstandings: List<SocialUnderstandingRecord> = emptyList(),
    val userLtmFacts: List<LtmFactRecord> = emptyList(),
)

/**
 * Per-user `User Relationship` delta applied during `Memory Distillation` Stage 3.
 */
data class RelationshipUpdatePatch(
    val userId: String,
    val affinityDelta: Int,
    val toneStyle: String? = null,
)

/**
 * Batched Stage 3 `UnderstandingPatch` read state loaded in a single read transaction.
 */
data class UnderstandingPatchState(
    val userUnderstandings: Map<String, List<SocialUnderstandingRecord>> = emptyMap(),
    val guildUnderstandings: List<SocialUnderstandingRecord> = emptyList(),
    val userRelationships: Map<String, UserRelationship> = emptyMap(),
    val relationshipLoadError: String? = null,
)

/**
 * Outcome of [ChatterMemoryStore.applyUnderstandingAndRelationshipPatch], preserving isolated
 * fail-open errors for observability and trace degradation.
 */
data class UnderstandingPatchApplyResult(
    val understandingError: String? = null,
    val relationshipErrors: List<String> = emptyList(),
)
