package luna.chatter.memory

/**
 * Storage and hybrid retrieval contract for Chatter `Long-Term Memory` and `Distillation Cursor` state.
 */
interface ChatterMemoryStore {
    val isVectorSearchEnabled: Boolean

    suspend fun getCursor(channelId: String): ChatterMemoryCursor?

    suspend fun upsertCursor(
        channelId: String,
        guildId: String,
        lastSummarizedMessageId: String,
    ): ChatterMemoryCursor

    suspend fun insertMemory(
        guildId: String,
        scope: MemoryScope,
        targetUserId: String? = null,
        content: String,
        embedding: FloatArray? = null,
        expiresAt: Long? = null,
        importance: Int = DEFAULT_IMPORTANCE,
        keywords: String = "",
    ): ChatterMemoryRecord

    suspend fun updateMemory(
        id: Long,
        guildId: String,
        content: String,
        embedding: FloatArray? = null,
        expiresAt: Long? = null,
        importance: Int = DEFAULT_IMPORTANCE,
        keywords: String = "",
    ): Boolean

    suspend fun deleteMemory(
        id: Long,
        guildId: String,
    ): Boolean

    suspend fun applyReconciliation(
        mutations: List<MemoryMutation>,
        cursorUpdate: ChatterMemoryCursor? = null,
    )

    suspend fun listUserMemories(
        guildId: String,
        userId: String,
    ): List<ChatterMemoryRecord>

    suspend fun deleteOwnedUserMemory(
        id: Long,
        guildId: String,
        userId: String,
    ): Boolean

    suspend fun deleteAllOwnedUserMemories(
        guildId: String,
        userId: String,
    ): Int

    suspend fun purgeExpiredMemories(nowMs: Long): Int

    suspend fun search(
        guildId: String,
        queryText: String,
        queryEmbedding: FloatArray? = null,
        scope: SearchScope = SearchScope.BOTH,
        targetUserId: String? = null,
        limit: Int = 5,
        recencyExcludeMinutes: Int? = null,
        maxUpdatedAtMs: Long? = null,
        scoreCutoff: Double? = null,
        updateLastAccessed: Boolean = true,
    ): List<ChatterMemorySearchHit>

    suspend fun insertUnderstanding(
        guildId: String,
        scope: MemoryScope,
        targetUserId: String? = null,
        subject: String,
        content: String,
    ): SocialUnderstandingRecord

    suspend fun updateUnderstanding(
        id: Long,
        guildId: String,
        subject: String,
        content: String,
    ): Boolean

    suspend fun reaffirmUnderstanding(
        id: Long,
        guildId: String,
    ): Boolean

    suspend fun deleteUnderstanding(
        id: Long,
        guildId: String,
    ): Boolean

    suspend fun deleteOwnedUserUnderstanding(
        id: Long,
        guildId: String,
        userId: String,
    ): Boolean

    suspend fun deleteAllOwnedUserUnderstandings(
        guildId: String,
        userId: String,
    ): Int

    suspend fun listUserUnderstandings(
        guildId: String,
        userId: String,
        limit: Int = Int.MAX_VALUE,
    ): List<SocialUnderstandingRecord>

    suspend fun listGuildUnderstandings(
        guildId: String,
        limit: Int = Int.MAX_VALUE,
    ): List<SocialUnderstandingRecord>

    suspend fun touchUnderstandings(
        guildId: String,
        ids: List<Long>,
    )

    suspend fun applyUnderstandingMutations(mutations: List<UnderstandingMutation>)

    suspend fun getUserRelationship(
        guildId: String,
        userId: String,
        now: Long? = null,
    ): UserRelationship = UserRelationship.neutral(guildId = guildId, userId = userId, now = now ?: 0L)

    suspend fun listUserRelationships(
        guildId: String,
        userIds: Collection<String>,
        now: Long? = null,
    ): Map<String, UserRelationship> = emptyMap()

    suspend fun applyRelationshipUpdate(
        guildId: String,
        userId: String,
        affinityDelta: Int,
        toneStyle: String? = null,
        now: Long? = null,
    ): UserRelationship = UserRelationship.neutral(guildId = guildId, userId = userId, now = now ?: 0L)

    suspend fun deleteUserRelationship(
        guildId: String,
        userId: String,
    ): Boolean = false

    suspend fun findHotMemories(
        nowMs: Long,
        limit: Int = DEFAULT_HOT_MEMORY_SCAN_LIMIT,
    ): List<ChatterMemoryRecord> = emptyList()

    suspend fun insertLtmFact(
        guildId: String,
        scope: MemoryScope,
        targetUserId: String? = null,
        content: String,
    ): LtmFactRecord = throw UnsupportedOperationException("ltm_facts not supported by this ChatterMemoryStore")

    suspend fun listUserLtmFacts(
        guildId: String,
        userId: String,
        limit: Int = Int.MAX_VALUE,
    ): List<LtmFactRecord> = emptyList()

    suspend fun listGuildLtmFacts(
        guildId: String,
        limit: Int = Int.MAX_VALUE,
    ): List<LtmFactRecord> = emptyList()

    suspend fun touchLtmFacts(
        guildId: String,
        ids: List<Long>,
    ) {}

    suspend fun deleteOwnedUserLtmFact(
        id: Long,
        guildId: String,
        userId: String,
    ): Boolean = false

    suspend fun deleteAllOwnedUserLtmFacts(
        guildId: String,
        userId: String,
    ): Int = 0

    suspend fun applyHeatPromotion(
        mutations: List<LtmFactMutation>,
        promotedMemoryIds: List<Long>,
        guildId: String,
    ) {}

    suspend fun loadPreInjectionState(request: PreInjectionLoadRequest): PreInjectionState = PreInjectionState()

    suspend fun touchPreInjected(
        guildId: String,
        understandingIds: List<Long>,
        ltmFactIds: List<Long>,
    ) {}

    suspend fun retrieveForTool(request: AgenticMemoryRetrievalRequest): AgenticMemoryRetrievalResult = AgenticMemoryRetrievalResult()

    suspend fun loadUnderstandingPatchState(
        guildId: String,
        speakerIds: Collection<String>,
    ): UnderstandingPatchState = UnderstandingPatchState()

    suspend fun applyUnderstandingAndRelationshipPatch(
        guildId: String,
        understandingMutations: List<UnderstandingMutation>,
        relationshipUpdates: List<RelationshipUpdatePatch>,
    ): UnderstandingPatchApplyResult = UnderstandingPatchApplyResult()

    companion object {
        const val DEFAULT_IMPORTANCE = 3
        const val MIN_IMPORTANCE = 1
        const val MAX_IMPORTANCE = 5
        const val MAX_KEYWORDS_CHARS = 120
        const val DEFAULT_HOT_MEMORY_SCAN_LIMIT = 50
    }
}
