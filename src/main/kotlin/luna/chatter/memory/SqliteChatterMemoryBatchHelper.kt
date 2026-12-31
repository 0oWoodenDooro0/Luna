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
        val effectiveNow = request.nowMs ?: now
        val relationships =
            if (request.relationshipUserIds.isEmpty()) {
                emptyMap()
            } else {
                runCatching {
                    SqliteUserRelationshipHelper.list(conn, request.guildId, request.relationshipUserIds, effectiveNow)
                }.getOrElse { ex ->
                    if (ex is CancellationException) throw ex
                    logger.warn(
                        "UnderstandingPreInjector failed open during UserRelationship lookup (guildId={}): {}",
                        request.guildId,
                        ex.message,
                    )
                    emptyMap()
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
                    runCatching {
                        SqliteLtmFactHelper.listUser(conn, request.guildId, speaker.userId, speaker.coreFactLimit)
                    }.getOrElse { ex ->
                        if (ex is CancellationException) throw ex
                        logger.warn(
                            "UnderstandingPreInjector failed open during user ltm_facts lookup (guildId={}): {}",
                            request.guildId,
                            ex.message,
                        )
                        emptyList()
                    }
                speaker.userId to facts
            }
        val guildCoreFacts =
            runCatching {
                SqliteLtmFactHelper.listGuild(conn, request.guildId, request.guildCoreFactLimit)
            }.getOrElse { ex ->
                if (ex is CancellationException) throw ex
                logger.warn(
                    "UnderstandingPreInjector failed open during guild ltm_facts lookup (guildId={}): {}",
                    request.guildId,
                    ex.message,
                )
                emptyList()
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
            runCatching {
                val loaded = SqliteSocialUnderstandingHelper.listUser(conn, request.guildId, targetUid, request.maxUserUnderstandings)
                if (loaded.isNotEmpty()) {
                    SqliteSocialUnderstandingHelper.touch(conn, request.guildId, loaded.map { it.id }, now)
                }
                loaded
            }.getOrElse { ex ->
                if (ex is CancellationException) throw ex
                logger.warn(
                    "Social Understanding lookup failed open in search_long_term_memory (guildId={}, targetUserId={}): {}",
                    request.guildId,
                    targetUid,
                    ex.message,
                )
                emptyList()
            }

        val userLtmFacts =
            runCatching {
                val loaded = SqliteLtmFactHelper.listUser(conn, request.guildId, targetUid, request.maxUserLtmFacts)
                if (loaded.isNotEmpty()) {
                    SqliteLtmFactHelper.touch(conn, request.guildId, loaded.map { it.id }, now)
                }
                loaded
            }.getOrElse { ex ->
                if (ex is CancellationException) throw ex
                logger.warn(
                    "Core Fact lookup failed open in search_long_term_memory (guildId={}, targetUserId={}): {}",
                    request.guildId,
                    targetUid,
                    ex.message,
                )
                emptyList()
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
        logger: Logger,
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
                    logger.warn("Failed to load UserRelationships for guild {} (failing open): {}", guildId, ex.message)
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
        logger: Logger,
    ): UnderstandingPatchApplyResult {
        var understandingError: String? = null
        if (understandingMutations.isNotEmpty()) {
            runCatching {
                SqliteSocialUnderstandingHelper.applyMutations(
                    conn = conn,
                    mutations = understandingMutations,
                    now = now,
                    maxPerUser = caps.maxPerUser,
                    maxPerGuild = caps.maxPerGuild,
                )
            }.onFailure { ex ->
                if (ex is CancellationException) throw ex
                logger.warn("Failed to apply UnderstandingPatch mutations for guild {} (failing open): {}", guildId, ex.message)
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
                logger.warn(
                    "Failed to apply UserRelationship update for guild {} user {} (failing open): {}",
                    guildId,
                    update.userId,
                    ex.message,
                )
                relationshipErrors.add(ex.message ?: ex::class.simpleName ?: "unknown error")
            }
        }

        return UnderstandingPatchApplyResult(
            understandingError = understandingError,
            relationshipErrors = relationshipErrors,
        )
    }
}
