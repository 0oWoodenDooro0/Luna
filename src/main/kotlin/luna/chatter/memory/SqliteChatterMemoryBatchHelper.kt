package luna.chatter.memory

import kotlinx.coroutines.CancellationException
import org.slf4j.Logger
import java.sql.Connection
import java.util.concurrent.TimeUnit

/**
 * Coarse, single-transaction SQL assembly helpers backing [SqliteChatterMemoryStore] for
 * `Understanding Pre-Injection`, `Agentic Memory Retrieval`, and `Memory Distillation` Stage 3.
 */
internal object SqliteChatterMemoryBatchHelper {
    data class SearchConfig(
        val isVectorSearchEnabled: Boolean,
        val embeddingDimension: Int,
        val defaultRecencyExcludeMinutes: Int,
        val defaultScoreCutoff: Double,
        val heatPromotionConfig: HeatPromotionConfig,
    )

    data class UnderstandingCaps(
        val maxPerUser: Int,
        val maxPerGuild: Int,
    )

    data class HybridSearchParams(
        val guildId: String,
        val queryText: String,
        val queryEmbedding: FloatArray?,
        val scope: SearchScope,
        val targetUserId: String?,
        val limit: Int,
        val recencyExcludeMinutes: Int?,
        val maxUpdatedAtMs: Long?,
        val scoreCutoff: Double?,
        val updateLastAccessed: Boolean,
    )

    fun validateEmbeddingDimension(
        embedding: FloatArray?,
        expectedDimension: Int,
    ) {
        if (embedding != null) {
            require(embedding.size == expectedDimension) {
                "Expected $expectedDimension-dimensional queryEmbedding, got ${embedding.size}"
            }
        }
    }

    fun executeHybridSearch(
        conn: Connection,
        now: Long,
        config: SearchConfig,
        params: HybridSearchParams,
        onHeatUpdated: () -> Unit,
    ): List<ChatterMemorySearchHit> {
        if (params.limit <= 0) return emptyList()
        val scopeFilter = SqliteMemorySearchHelper.buildScopeFilter(params.scope, params.targetUserId) ?: return emptyList()
        val effectiveRecencyMinutes = (params.recencyExcludeMinutes ?: config.defaultRecencyExcludeMinutes).coerceAtLeast(0)
        val effectiveCutoff = (params.scoreCutoff ?: config.defaultScoreCutoff).coerceIn(0.0, 1.0)
        val maxUpdatedAt =
            when {
                params.recencyExcludeMinutes == 0 -> null
                params.maxUpdatedAtMs != null -> params.maxUpdatedAtMs
                effectiveRecencyMinutes > 0 -> now - TimeUnit.MINUTES.toMillis(effectiveRecencyMinutes.toLong())
                else -> null
            }

        val candidateLimit = maxOf(params.limit * 5, 40)
        val lexicalCandidates =
            SqliteMemorySearchHelper.searchLexical(
                conn = conn,
                guildId = params.guildId,
                scopeFilter = scopeFilter,
                now = now,
                maxUpdatedAt = maxUpdatedAt,
                queryText = params.queryText,
                limit = candidateLimit,
            )
        val vectorCandidates =
            if (config.isVectorSearchEnabled && params.queryEmbedding != null) {
                SqliteMemorySearchHelper.searchVector(
                    conn = conn,
                    guildId = params.guildId,
                    scopeFilter = scopeFilter,
                    now = now,
                    maxUpdatedAt = maxUpdatedAt,
                    queryEmbedding = params.queryEmbedding,
                    limit = candidateLimit,
                )
            } else {
                emptyList()
            }

        val fused =
            ChatterMemoryRrfRanker.fuseCandidatesWithRrf(
                lexicalCandidates = lexicalCandidates,
                vectorCandidates = vectorCandidates,
                scoreCutoff = effectiveCutoff,
                limit = params.limit,
                nowMs = now,
                heatPromotionConfig = config.heatPromotionConfig,
            )

        if (params.updateLastAccessed && fused.isNotEmpty()) {
            SqliteMemorySearchHelper.recordAccessAndHeat(
                conn = conn,
                records = fused.map { it.memory },
                now = now,
                heatConfig = config.heatPromotionConfig,
            )
            onHeatUpdated()
        }
        return fused
    }

    fun loadPreInjectionState(
        conn: Connection,
        request: PreInjectionLoadRequest,
        now: Long,
        logger: Logger,
    ): PreInjectionState {
        val relationships =
            if (request.relationshipUserIds.isEmpty()) {
                emptyMap()
            } else {
                failOpen(emptyMap(), logger, "UnderstandingPreInjector failed open during UserRelationship lookup (guildId=${request.guildId})") {
                    SqliteUserRelationshipHelper.list(conn, request.guildId, request.relationshipUserIds, now)
                }
            }

        val userUnderstandings =
            request.speakers.associate { speaker ->
                speaker.userId to SqliteSocialUnderstandingHelper.listUser(conn, request.guildId, speaker.userId, speaker.understandingLimit)
            }
        val guildUnderstandings = SqliteSocialUnderstandingHelper.listGuild(conn, request.guildId, request.guildUnderstandingLimit)

        val userCoreFacts =
            request.speakers.associate { speaker ->
                val facts =
                    failOpen(emptyList(), logger, "UnderstandingPreInjector failed open during user ltm_facts lookup (guildId=${request.guildId})") {
                        SqliteLtmFactHelper.listUser(conn, request.guildId, speaker.userId, speaker.coreFactLimit)
                    }
                speaker.userId to facts
            }
        val guildCoreFacts =
            failOpen(emptyList(), logger, "UnderstandingPreInjector failed open during guild ltm_facts lookup (guildId=${request.guildId})") {
                SqliteLtmFactHelper.listGuild(conn, request.guildId, request.guildCoreFactLimit)
            }

        return PreInjectionState(
            relationships = relationships,
            userUnderstandings = userUnderstandings,
            userCoreFacts = userCoreFacts,
            guildUnderstandings = guildUnderstandings,
            guildCoreFacts = guildCoreFacts,
        )
    }

    fun touchPreInjected(
        conn: Connection,
        guildId: String,
        understandingIds: List<Long>,
        ltmFactIds: List<Long>,
        now: Long,
    ) {
        if (understandingIds.isNotEmpty()) {
            SqliteSocialUnderstandingHelper.touch(conn, guildId, understandingIds, now)
        }
        if (ltmFactIds.isNotEmpty()) {
            SqliteLtmFactHelper.touch(conn, guildId, ltmFactIds, now)
        }
    }

    fun retrieveForTool(
        conn: Connection,
        now: Long,
        config: SearchConfig,
        request: AgenticMemoryRetrievalRequest,
        onHeatUpdated: () -> Unit,
        logger: Logger,
    ): AgenticMemoryRetrievalResult {
        val hits =
            executeHybridSearch(
                conn = conn,
                now = now,
                config = config,
                params =
                    HybridSearchParams(
                        guildId = request.guildId,
                        queryText = request.queryText,
                        queryEmbedding = request.queryEmbedding,
                        scope = request.scope,
                        targetUserId = request.targetUserId,
                        limit = request.limit,
                        recencyExcludeMinutes = request.recencyExcludeMinutes,
                        maxUpdatedAtMs = request.maxUpdatedAtMs,
                        scoreCutoff = request.scoreCutoff,
                        updateLastAccessed = true,
                    ),
                onHeatUpdated = onHeatUpdated,
            )

        val targetUid = request.targetUserId?.takeIf { request.includeTargetUserContext && it.isNotBlank() }
        if (targetUid == null) {
            return AgenticMemoryRetrievalResult(hits = hits)
        }

        val userUnderstandings =
            failOpen(
                emptyList(),
                logger,
                "Social Understanding lookup failed open in search_long_term_memory (guildId=${request.guildId}, targetUserId=$targetUid)",
            ) {
                val loaded = SqliteSocialUnderstandingHelper.listUser(conn, request.guildId, targetUid, request.maxUserUnderstandings)
                if (loaded.isNotEmpty()) {
                    SqliteSocialUnderstandingHelper.touch(conn, request.guildId, loaded.map { it.id }, now)
                }
                loaded
            }

        val userLtmFacts =
            failOpen(
                emptyList(),
                logger,
                "Core Fact lookup failed open in search_long_term_memory (guildId=${request.guildId}, targetUserId=$targetUid)",
            ) {
                val loaded = SqliteLtmFactHelper.listUser(conn, request.guildId, targetUid, request.maxUserLtmFacts)
                if (loaded.isNotEmpty()) {
                    SqliteLtmFactHelper.touch(conn, request.guildId, loaded.map { it.id }, now)
                }
                loaded
            }

        return AgenticMemoryRetrievalResult(
            hits = hits,
            userUnderstandings = userUnderstandings,
            userLtmFacts = userLtmFacts,
        )
    }

    fun loadUnderstandingPatchState(
        conn: Connection,
        guildId: String,
        speakerIds: Collection<String>,
        now: Long,
    ): UnderstandingPatchState {
        val userUnderstandings = SqliteSocialUnderstandingHelper.listUsers(conn, guildId, speakerIds)
        val guildUnderstandings = SqliteSocialUnderstandingHelper.listGuild(conn, guildId, Int.MAX_VALUE)
        var relationshipLoadError: String? = null
        val userRelationships =
            if (speakerIds.isEmpty()) {
                emptyMap()
            } else {
                runCatching {
                    SqliteUserRelationshipHelper.list(conn, guildId, speakerIds, now)
                }.getOrElse { ex ->
                    if (ex is CancellationException) throw ex
                    relationshipLoadError = ex.message ?: ex::class.simpleName
                    emptyMap()
                }
            }
        return UnderstandingPatchState(
            userUnderstandings = userUnderstandings,
            guildUnderstandings = guildUnderstandings,
            userRelationships = userRelationships,
            relationshipLoadError = relationshipLoadError,
        )
    }

    fun applyUnderstandingAndRelationshipPatch(
        conn: Connection,
        guildId: String,
        understandingMutations: List<UnderstandingMutation>,
        relationshipUpdates: List<RelationshipUpdatePatch>,
        now: Long,
        caps: UnderstandingCaps,
    ): UnderstandingPatchApplyResult {
        var understandingError: String? = null
        if (understandingMutations.isNotEmpty()) {
            conn.createStatement().use { it.execute("SAVEPOINT sp_understanding_mutations") }
            runCatching {
                SqliteSocialUnderstandingHelper.applyMutations(
                    conn = conn,
                    mutations = understandingMutations,
                    now = now,
                    maxPerUser = caps.maxPerUser,
                    maxPerGuild = caps.maxPerGuild,
                )
            }.onSuccess {
                conn.createStatement().use { it.execute("RELEASE SAVEPOINT sp_understanding_mutations") }
            }.onFailure { ex ->
                runCatching {
                    conn.createStatement().use { stmt ->
                        stmt.execute("ROLLBACK TO SAVEPOINT sp_understanding_mutations")
                        stmt.execute("RELEASE SAVEPOINT sp_understanding_mutations")
                    }
                }
                if (ex is CancellationException) throw ex
                understandingError = ex.message ?: ex::class.simpleName
            }
        }

        val relationshipErrors = mutableListOf<String>()
        for (update in relationshipUpdates) {
            runCatching {
                SqliteUserRelationshipHelper.applyUpdate(
                    conn = conn,
                    guildId = guildId,
                    userId = update.userId,
                    affinityDelta = update.affinityDelta,
                    toneStyle = update.toneStyle,
                    now = now,
                )
            }.onFailure { ex ->
                if (ex is CancellationException) throw ex
                relationshipErrors.add("user=${update.userId}: ${ex.message ?: ex::class.simpleName ?: "unknown error"}")
            }
        }

        return UnderstandingPatchApplyResult(
            understandingError = understandingError,
            relationshipErrors = relationshipErrors,
        )
    }

    private inline fun <T> failOpen(
        defaultValue: T,
        logger: Logger,
        contextMessage: String,
        block: () -> T,
    ): T =
        runCatching(block).getOrElse { ex ->
            if (ex is CancellationException) throw ex
            logger.warn("{}: {}", contextMessage, ex.message)
            defaultValue
        }
}
