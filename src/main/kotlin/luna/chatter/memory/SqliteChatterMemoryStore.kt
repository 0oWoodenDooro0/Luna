package luna.chatter.memory

import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.Statement
import java.time.Clock
import java.util.concurrent.TimeUnit

/**
 * SQLite-backed hybrid (`sqlite-vec` cosine + `FTS5 trigram` / `LIKE` fallback) implementation
 * of [ChatterMemoryStore] with guild isolation, recency exclusion, and per-guild LRU eviction.
 */
class SqliteChatterMemoryStore(
    private val sqlite: SqliteRuntime,
    private val clock: Clock = Clock.systemUTC(),
    private val defaultRecencyExcludeMinutes: Int = DEFAULT_RECENCY_EXCLUDE_MINUTES,
    private val defaultScoreCutoff: Double = DEFAULT_SCORE_CUTOFF,
    private val maxPerUser: Int = DEFAULT_MAX_PER_USER,
    private val maxPerGuild: Int = DEFAULT_MAX_PER_GUILD,
    private val embeddingDimension: Int = DEFAULT_EMBEDDING_DIMENSION,
    private val maxUnderstandingsPerUser: Int = DEFAULT_MAX_UNDERSTANDINGS_PER_USER,
    private val maxUnderstandingsPerGuild: Int = DEFAULT_MAX_UNDERSTANDINGS_PER_GUILD,
    private val heatPromotionConfig: HeatPromotionConfig = HeatPromotionConfig(),
) : ChatterMemoryStore {
    private val logger = LoggerFactory.getLogger(SqliteChatterMemoryStore::class.java)

    override val isVectorSearchEnabled: Boolean

    init {
        require(defaultRecencyExcludeMinutes >= 0) { "defaultRecencyExcludeMinutes must be >= 0" }
        require(defaultScoreCutoff in 0.0..1.0) { "defaultScoreCutoff must be in 0.0..1.0" }
        require(maxPerUser >= 1) { "maxPerUser must be >= 1" }
        require(maxPerGuild >= 1) { "maxPerGuild must be >= 1" }
        require(embeddingDimension >= 1) { "embeddingDimension must be >= 1" }
        require(maxUnderstandingsPerUser >= 1) { "maxUnderstandingsPerUser must be >= 1" }
        require(maxUnderstandingsPerGuild >= 1) { "maxUnderstandingsPerGuild must be >= 1" }

        isVectorSearchEnabled =
            sqlite.writeBlocking {
                val conn = jdbcConnection()
                val migrated = ChatterMemorySchemaMigrator.initializeAndMigrateBaseSchema(conn)
                val vecEnabled = ChatterMemorySchemaMigrator.initializeVectorSchemaFailOpen(conn, embeddingDimension, logger)
                if (migrated) {
                    evictAllGuildOverflowAfterMigration(conn, vecEnabled)
                }
                vecEnabled
            }
    }

    override suspend fun getCursor(channelId: String): ChatterMemoryCursor? =
        sqlite.read {
            val conn = jdbcConnection()
            conn
                .prepareStatement(
                    """
                    SELECT channel_id, guild_id, last_summarized_message_id, updated_at
                    FROM chatter_memory_cursors
                    WHERE channel_id = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, channelId)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) {
                            ChatterMemoryCursor(
                                channelId = rs.getString("channel_id"),
                                guildId = rs.getString("guild_id"),
                                lastSummarizedMessageId = rs.getString("last_summarized_message_id"),
                                updatedAt = rs.getLong("updated_at"),
                            )
                        } else {
                            null
                        }
                    }
                }
        }

    override suspend fun upsertCursor(
        channelId: String,
        guildId: String,
        lastSummarizedMessageId: String,
    ): ChatterMemoryCursor =
        sqlite.write {
            val now = clock.millis()
            val cursor =
                ChatterMemoryCursor(
                    channelId = channelId,
                    guildId = guildId,
                    lastSummarizedMessageId = lastSummarizedMessageId,
                    updatedAt = now,
                )
            upsertCursorInternal(jdbcConnection(), cursor)
            cursor
        }

    override suspend fun insertMemory(
        guildId: String,
        scope: MemoryScope,
        targetUserId: String?,
        content: String,
        embedding: FloatArray?,
        expiresAt: Long?,
        importance: Int,
        keywords: String,
    ): ChatterMemoryRecord =
        sqlite.write {
            insertMemoryInternal(
                conn = jdbcConnection(),
                guildId = guildId,
                scope = scope,
                targetUserId = targetUserId,
                content = content,
                embedding = embedding,
                expiresAt = expiresAt,
                importance = importance,
                keywords = keywords,
                now = clock.millis(),
            )
        }

    override suspend fun updateMemory(
        id: Long,
        guildId: String,
        content: String,
        embedding: FloatArray?,
        expiresAt: Long?,
        importance: Int,
        keywords: String,
    ): Boolean =
        sqlite.write {
            updateMemoryInternal(
                conn = jdbcConnection(),
                id = id,
                guildId = guildId,
                content = content,
                embedding = embedding,
                expiresAt = expiresAt,
                importance = importance,
                keywords = keywords,
                now = clock.millis(),
            )
        }

    override suspend fun deleteMemory(
        id: Long,
        guildId: String,
    ): Boolean =
        sqlite.write {
            deleteMemoryInternal(jdbcConnection(), id = id, guildId = guildId)
        }

    override suspend fun applyReconciliation(
        mutations: List<MemoryMutation>,
        cursorUpdate: ChatterMemoryCursor?,
    ) {
        sqlite.write {
            val conn = jdbcConnection()
            val now = clock.millis()
            for (mutation in mutations) {
                when (mutation) {
                    is MemoryMutation.Insert -> {
                        insertMemoryInternal(
                            conn = conn,
                            guildId = mutation.guildId,
                            scope = mutation.scope,
                            targetUserId = mutation.targetUserId,
                            content = mutation.content,
                            embedding = mutation.embedding,
                            expiresAt = mutation.expiresAt,
                            importance = mutation.importance,
                            keywords = mutation.keywords,
                            now = now,
                        )
                    }

                    is MemoryMutation.Update -> {
                        updateMemoryInternal(
                            conn = conn,
                            id = mutation.id,
                            guildId = mutation.guildId,
                            content = mutation.content,
                            embedding = mutation.embedding,
                            expiresAt = mutation.expiresAt,
                            importance = mutation.importance,
                            keywords = mutation.keywords,
                            now = now,
                        )
                    }

                    is MemoryMutation.Delete -> {
                        deleteMemoryInternal(
                            conn = conn,
                            id = mutation.id,
                            guildId = mutation.guildId,
                        )
                    }
                }
            }
            if (cursorUpdate != null) {
                upsertCursorInternal(conn, cursorUpdate)
            }
        }
    }

    override suspend fun listUserMemories(
        guildId: String,
        userId: String,
    ): List<ChatterMemoryRecord> =
        sqlite.read {
            val conn = jdbcConnection()
            val now = clock.millis()
            conn
                .prepareStatement(
                    """
                    SELECT id, guild_id, scope, target_user_id, content, created_at, updated_at, last_accessed_at, expires_at, importance, keywords, heat_score
                    FROM chatter_memories
                    WHERE guild_id = ? AND scope = 'user' AND target_user_id = ?
                      AND (expires_at IS NULL OR expires_at > ?)
                    ORDER BY updated_at DESC, id DESC
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, guildId)
                    ps.setString(2, userId)
                    ps.setLong(3, now)
                    ps.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(SqliteMemorySearchHelper.readMemoryRecord(rs))
                            }
                        }
                    }
                }
        }

    override suspend fun deleteOwnedUserMemory(
        id: Long,
        guildId: String,
        userId: String,
    ): Boolean =
        sqlite.write {
            val conn = jdbcConnection()
            val deleted =
                conn
                    .prepareStatement(
                        """
                        DELETE FROM chatter_memories
                        WHERE id = ? AND guild_id = ? AND scope = 'user' AND target_user_id = ?
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setLong(1, id)
                        ps.setString(2, guildId)
                        ps.setString(3, userId)
                        ps.executeUpdate() > 0
                    }
            if (deleted && isVectorSearchEnabled) {
                SqliteMemorySearchHelper.deleteVectorRow(conn, id)
            }
            deleted
        }

    override suspend fun deleteAllOwnedUserMemories(
        guildId: String,
        userId: String,
    ): Int =
        deleteMemoriesWhere("guild_id = ? AND scope = 'user' AND target_user_id = ?") { ps ->
            ps.setString(1, guildId)
            ps.setString(2, userId)
        }

    override suspend fun purgeExpiredMemories(nowMs: Long): Int =
        deleteMemoriesWhere("expires_at IS NOT NULL AND expires_at <= ?") { ps ->
            ps.setLong(1, nowMs)
        }

    private suspend fun deleteMemoriesWhere(
        whereClause: String,
        bindParams: (java.sql.PreparedStatement) -> Unit,
    ): Int =
        sqlite.write {
            val conn = jdbcConnection()
            val targetIds =
                conn.prepareStatement("SELECT id FROM chatter_memories WHERE $whereClause").use { ps ->
                    bindParams(ps)
                    ps.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getLong(1)) }
                    }
                }
            if (targetIds.isEmpty()) return@write 0

            val deletedCount =
                conn.prepareStatement("DELETE FROM chatter_memories WHERE $whereClause").use { ps ->
                    bindParams(ps)
                    ps.executeUpdate()
                }
            if (isVectorSearchEnabled) {
                targetIds.forEach { SqliteMemorySearchHelper.deleteVectorRow(conn, it) }
            }
            deletedCount
        }

    override suspend fun search(
        guildId: String,
        queryText: String,
        queryEmbedding: FloatArray?,
        scope: SearchScope,
        targetUserId: String?,
        limit: Int,
        recencyExcludeMinutes: Int?,
        maxUpdatedAtMs: Long?,
        scoreCutoff: Double?,
        updateLastAccessed: Boolean,
    ): List<ChatterMemorySearchHit> {
        if (limit <= 0) return emptyList()
        if (queryEmbedding != null) {
            require(queryEmbedding.size == embeddingDimension) {
                "Expected $embeddingDimension-dimensional queryEmbedding, got ${queryEmbedding.size}"
            }
        }

        val scopeFilter = SqliteMemorySearchHelper.buildScopeFilter(scope = scope, targetUserId = targetUserId) ?: return emptyList()
        val effectiveRecencyMinutes = (recencyExcludeMinutes ?: defaultRecencyExcludeMinutes).coerceAtLeast(0)
        val effectiveCutoff = (scoreCutoff ?: defaultScoreCutoff).coerceIn(0.0, 1.0)

        val executeSearch: JdbcTransaction.() -> List<ChatterMemorySearchHit> = {
            val conn = jdbcConnection()
            val now = clock.millis()
            val maxUpdatedAt =
                when {
                    recencyExcludeMinutes == 0 -> null
                    maxUpdatedAtMs != null -> maxUpdatedAtMs
                    effectiveRecencyMinutes > 0 -> now - TimeUnit.MINUTES.toMillis(effectiveRecencyMinutes.toLong())
                    else -> null
                }

            val candidateLimit = maxOf(limit * 5, 40)
            val lexicalCandidates =
                SqliteMemorySearchHelper.searchLexical(
                    conn = conn,
                    guildId = guildId,
                    scopeFilter = scopeFilter,
                    now = now,
                    maxUpdatedAt = maxUpdatedAt,
                    queryText = queryText,
                    limit = candidateLimit,
                )
            val vectorCandidates =
                if (isVectorSearchEnabled && queryEmbedding != null) {
                    SqliteMemorySearchHelper.searchVector(
                        conn = conn,
                        guildId = guildId,
                        scopeFilter = scopeFilter,
                        now = now,
                        maxUpdatedAt = maxUpdatedAt,
                        queryEmbedding = queryEmbedding,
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
                    limit = limit,
                    nowMs = now,
                    heatPromotionConfig = heatPromotionConfig,
                )

            if (updateLastAccessed && fused.isNotEmpty()) {
                SqliteMemorySearchHelper.recordAccessAndHeat(
                    conn = conn,
                    records = fused.map { it.memory },
                    now = now,
                    heatConfig = heatPromotionConfig,
                )
            }
            fused
        }
        return if (updateLastAccessed) sqlite.write(executeSearch) else sqlite.read(executeSearch)
    }

    override suspend fun insertUnderstanding(
        guildId: String,
        scope: MemoryScope,
        targetUserId: String?,
        subject: String,
        content: String,
    ): SocialUnderstandingRecord =
        sqlite.write {
            SqliteSocialUnderstandingHelper.insert(
                conn = jdbcConnection(),
                guildId = guildId,
                scope = scope,
                targetUserId = targetUserId,
                subject = subject,
                content = content,
                now = clock.millis(),
                maxPerUser = maxUnderstandingsPerUser,
                maxPerGuild = maxUnderstandingsPerGuild,
            )
        }

    override suspend fun updateUnderstanding(
        id: Long,
        guildId: String,
        subject: String,
        content: String,
    ): Boolean =
        sqlite.write {
            SqliteSocialUnderstandingHelper.update(
                conn = jdbcConnection(),
                id = id,
                guildId = guildId,
                subject = subject,
                content = content,
                now = clock.millis(),
            )
        }

    override suspend fun reaffirmUnderstanding(
        id: Long,
        guildId: String,
    ): Boolean =
        sqlite.write {
            SqliteSocialUnderstandingHelper.reaffirm(
                conn = jdbcConnection(),
                id = id,
                guildId = guildId,
                now = clock.millis(),
            )
        }

    override suspend fun deleteUnderstanding(
        id: Long,
        guildId: String,
    ): Boolean =
        sqlite.write {
            SqliteSocialUnderstandingHelper.delete(jdbcConnection(), id = id, guildId = guildId)
        }

    override suspend fun deleteOwnedUserUnderstanding(
        id: Long,
        guildId: String,
        userId: String,
    ): Boolean =
        sqlite.write {
            SqliteSocialUnderstandingHelper.deleteOwnedUser(
                conn = jdbcConnection(),
                id = id,
                guildId = guildId,
                userId = userId,
            )
        }

    override suspend fun deleteAllOwnedUserUnderstandings(
        guildId: String,
        userId: String,
    ): Int =
        sqlite.write {
            SqliteSocialUnderstandingHelper.deleteAllOwnedUser(
                conn = jdbcConnection(),
                guildId = guildId,
                userId = userId,
            )
        }

    override suspend fun listUserUnderstandings(
        guildId: String,
        userId: String,
        limit: Int,
    ): List<SocialUnderstandingRecord> =
        sqlite.read {
            SqliteSocialUnderstandingHelper.listUser(
                conn = jdbcConnection(),
                guildId = guildId,
                userId = userId,
                limit = limit,
            )
        }

    override suspend fun listGuildUnderstandings(
        guildId: String,
        limit: Int,
    ): List<SocialUnderstandingRecord> =
        sqlite.read {
            SqliteSocialUnderstandingHelper.listGuild(
                conn = jdbcConnection(),
                guildId = guildId,
                limit = limit,
            )
        }

    override suspend fun touchUnderstandings(
        guildId: String,
        ids: List<Long>,
    ) {
        if (ids.isEmpty()) return
        sqlite.write {
            SqliteSocialUnderstandingHelper.touch(
                conn = jdbcConnection(),
                guildId = guildId,
                ids = ids,
                now = clock.millis(),
            )
        }
    }

    override suspend fun applyUnderstandingMutations(mutations: List<UnderstandingMutation>) {
        if (mutations.isEmpty()) return
        sqlite.write {
            SqliteSocialUnderstandingHelper.applyMutations(
                conn = jdbcConnection(),
                mutations = mutations,
                now = clock.millis(),
                maxPerUser = maxUnderstandingsPerUser,
                maxPerGuild = maxUnderstandingsPerGuild,
            )
        }
    }

    override suspend fun getUserRelationship(
        guildId: String,
        userId: String,
        now: Long?,
    ): UserRelationship = SqliteUserRelationshipHelper.getFailOpen(sqlite, guildId, userId, now ?: clock.millis(), logger)

    override suspend fun listUserRelationships(
        guildId: String,
        userIds: Collection<String>,
        now: Long?,
    ): Map<String, UserRelationship> = SqliteUserRelationshipHelper.listFailOpen(sqlite, guildId, userIds, now ?: clock.millis(), logger)

    override suspend fun applyRelationshipUpdate(
        guildId: String,
        userId: String,
        affinityDelta: Int,
        toneStyle: String?,
        now: Long?,
    ): UserRelationship = SqliteUserRelationshipHelper.applyUpdateTx(sqlite, guildId, userId, affinityDelta, toneStyle, now ?: clock.millis())

    override suspend fun deleteUserRelationship(
        guildId: String,
        userId: String,
    ): Boolean = SqliteUserRelationshipHelper.deleteTx(sqlite, guildId, userId)

    override suspend fun findHotMemories(
        nowMs: Long,
        limit: Int,
    ): List<ChatterMemoryRecord> =
        sqlite.read {
            SqliteMemorySearchHelper.findHotMemories(jdbcConnection(), nowMs, heatPromotionConfig, limit)
        }

    override suspend fun insertLtmFact(
        guildId: String,
        scope: MemoryScope,
        targetUserId: String?,
        content: String,
    ): LtmFactRecord =
        sqlite.write {
            val maxCap = if (scope == MemoryScope.USER) heatPromotionConfig.maxLtmFactsPerUser else heatPromotionConfig.maxLtmFactsPerGuild
            SqliteLtmFactHelper.insert(jdbcConnection(), guildId, scope, targetUserId, content, clock.millis(), maxCap)
        }

    override suspend fun listUserLtmFacts(
        guildId: String,
        userId: String,
        limit: Int,
    ): List<LtmFactRecord> = sqlite.read { SqliteLtmFactHelper.listUser(jdbcConnection(), guildId, userId, limit) }

    override suspend fun listGuildLtmFacts(
        guildId: String,
        limit: Int,
    ): List<LtmFactRecord> = sqlite.read { SqliteLtmFactHelper.listGuild(jdbcConnection(), guildId, limit) }

    override suspend fun touchLtmFacts(
        guildId: String,
        ids: List<Long>,
    ) {
        if (ids.isEmpty()) return
        sqlite.write { SqliteLtmFactHelper.touch(jdbcConnection(), guildId, ids, clock.millis()) }
    }

    override suspend fun deleteOwnedUserLtmFact(
        id: Long,
        guildId: String,
        userId: String,
    ): Boolean = sqlite.write { SqliteLtmFactHelper.deleteOwnedUser(jdbcConnection(), id, guildId, userId) }

    override suspend fun deleteAllOwnedUserLtmFacts(
        guildId: String,
        userId: String,
    ): Int = sqlite.write { SqliteLtmFactHelper.deleteAllOwnedUser(jdbcConnection(), guildId, userId) }

    override suspend fun applyHeatPromotion(
        mutations: List<LtmFactMutation>,
        promotedMemoryIds: List<Long>,
        guildId: String,
    ) {
        if (mutations.isEmpty() && promotedMemoryIds.isEmpty()) return
        sqlite.write {
            val conn = jdbcConnection()
            val now = clock.millis()
            if (mutations.isNotEmpty()) {
                SqliteLtmFactHelper.applyMutations(conn, mutations, now, heatPromotionConfig)
            }
            for (memoryId in promotedMemoryIds) {
                deleteMemoryInternal(conn, id = memoryId, guildId = guildId)
            }
        }
    }

    private fun evictAllGuildOverflowAfterMigration(
        conn: Connection,
        vecEnabled: Boolean,
    ) {
        if (vecEnabled) {
            conn.createStatement().use { stmt ->
                stmt.execute("DELETE FROM chatter_memories_vec WHERE memory_id NOT IN (SELECT id FROM chatter_memories);")
            }
        }
        val guildIds =
            conn
                .prepareStatement("SELECT DISTINCT guild_id FROM chatter_memories WHERE scope = 'guild'")
                .use { ps ->
                    ps.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(rs.getString("guild_id"))
                            }
                        }
                    }
                }
        for (guildId in guildIds) {
            SqliteMemorySearchHelper.evictLruOverflow(conn, guildId, MemoryScope.GUILD, null, maxPerGuild, vecEnabled)
        }
    }

    private fun upsertCursorInternal(
        conn: Connection,
        cursor: ChatterMemoryCursor,
    ) {
        conn
            .prepareStatement(
                """
                INSERT INTO chatter_memory_cursors(channel_id, guild_id, last_summarized_message_id, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(channel_id) DO UPDATE SET
                    guild_id = excluded.guild_id,
                    last_summarized_message_id = excluded.last_summarized_message_id,
                    updated_at = excluded.updated_at
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, cursor.channelId)
                ps.setString(2, cursor.guildId)
                ps.setString(3, cursor.lastSummarizedMessageId)
                ps.setLong(4, cursor.updatedAt)
                ps.executeUpdate()
            }
    }

    private fun insertMemoryInternal(
        conn: Connection,
        guildId: String,
        scope: MemoryScope,
        targetUserId: String?,
        content: String,
        embedding: FloatArray?,
        expiresAt: Long?,
        importance: Int,
        keywords: String,
        now: Long,
    ): ChatterMemoryRecord {
        val effectiveTargetUserId =
            if (scope == MemoryScope.USER) {
                require(!targetUserId.isNullOrBlank()) { "targetUserId is required for USER scope memories" }
                targetUserId
            } else {
                null
            }
        if (embedding != null) {
            require(embedding.size == embeddingDimension) {
                "Expected $embeddingDimension-dimensional embedding, got ${embedding.size}"
            }
        }

        val cleanContent = content.trim()
        require(cleanContent.isNotEmpty()) { "Memory content must not be blank" }
        val cleanImportance = sanitizeImportance(importance)
        val cleanKeywords = sanitizeKeywords(keywords)

        val insertedId =
            conn
                .prepareStatement(
                    """
                    INSERT INTO chatter_memories(
                        guild_id, scope, target_user_id, content, created_at, updated_at, last_accessed_at, expires_at, importance, keywords
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    Statement.RETURN_GENERATED_KEYS,
                ).use { ps ->
                    ps.setString(1, guildId)
                    ps.setString(2, scope.dbValue)
                    ps.setString(3, effectiveTargetUserId)
                    ps.setString(4, cleanContent)
                    ps.setLong(5, now)
                    ps.setLong(6, now)
                    ps.setLong(7, now)
                    if (expiresAt != null) {
                        ps.setLong(8, expiresAt)
                    } else {
                        ps.setNull(8, java.sql.Types.INTEGER)
                    }
                    ps.setInt(9, cleanImportance)
                    ps.setString(10, cleanKeywords)
                    ps.executeUpdate()
                    ps.generatedKeys.use { keys ->
                        check(keys.next()) { "SQLite did not return generated row ID for chatter_memories insert" }
                        keys.getLong(1)
                    }
                }

        if (isVectorSearchEnabled && embedding != null) {
            SqliteMemorySearchHelper.insertVectorRow(conn, insertedId, embedding)
        }

        val cap = if (scope == MemoryScope.USER) maxPerUser else maxPerGuild
        SqliteMemorySearchHelper.evictLruOverflow(conn, guildId, scope, effectiveTargetUserId, cap, isVectorSearchEnabled)

        return ChatterMemoryRecord(
            id = insertedId,
            guildId = guildId,
            scope = scope,
            targetUserId = effectiveTargetUserId,
            content = cleanContent,
            createdAt = now,
            updatedAt = now,
            lastAccessedAt = now,
            expiresAt = expiresAt,
            importance = cleanImportance,
            keywords = cleanKeywords,
        )
    }

    private fun updateMemoryInternal(
        conn: Connection,
        id: Long,
        guildId: String,
        content: String,
        embedding: FloatArray?,
        expiresAt: Long?,
        importance: Int,
        keywords: String,
        now: Long,
    ): Boolean {
        if (embedding != null) {
            require(embedding.size == embeddingDimension) {
                "Expected $embeddingDimension-dimensional embedding, got ${embedding.size}"
            }
        }
        val cleanContent = content.trim()
        require(cleanContent.isNotEmpty()) { "Memory content must not be blank" }
        val cleanImportance = sanitizeImportance(importance)
        val cleanKeywords = sanitizeKeywords(keywords)

        val updated =
            conn
                .prepareStatement(
                    """
                    UPDATE chatter_memories
                    SET content = ?, updated_at = ?, last_accessed_at = ?, expires_at = ?, importance = ?, keywords = ?
                    WHERE id = ? AND guild_id = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, cleanContent)
                    ps.setLong(2, now)
                    ps.setLong(3, now)
                    if (expiresAt != null) {
                        ps.setLong(4, expiresAt)
                    } else {
                        ps.setNull(4, java.sql.Types.INTEGER)
                    }
                    ps.setInt(5, cleanImportance)
                    ps.setString(6, cleanKeywords)
                    ps.setLong(7, id)
                    ps.setString(8, guildId)
                    ps.executeUpdate() > 0
                }
        if (updated && isVectorSearchEnabled && embedding != null) {
            SqliteMemorySearchHelper.deleteVectorRow(conn, id)
            SqliteMemorySearchHelper.insertVectorRow(conn, id, embedding)
        }
        return updated
    }

    private fun deleteMemoryInternal(
        conn: Connection,
        id: Long,
        guildId: String,
        vecEnabled: Boolean = isVectorSearchEnabled,
    ): Boolean {
        val deleted =
            conn
                .prepareStatement(
                    """
                    DELETE FROM chatter_memories
                    WHERE id = ? AND guild_id = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setLong(1, id)
                    ps.setString(2, guildId)
                    ps.executeUpdate() > 0
                }
        if (deleted && vecEnabled) {
            SqliteMemorySearchHelper.deleteVectorRow(conn, id)
        }
        return deleted
    }

    internal data class VectorCandidate(
        val record: ChatterMemoryRecord,
        val cosineSimilarity: Double,
    )

    companion object {
        const val DEFAULT_RECENCY_EXCLUDE_MINUTES = 10
        const val DEFAULT_SCORE_CUTOFF = 0.55
        const val DEFAULT_MAX_PER_USER = 100
        const val DEFAULT_MAX_PER_GUILD = 300
        const val DEFAULT_EMBEDDING_DIMENSION = 768
        const val DEFAULT_MAX_UNDERSTANDINGS_PER_USER = 15
        const val DEFAULT_MAX_UNDERSTANDINGS_PER_GUILD = 20
        private val WHITESPACE_REGEX = Regex("""\s+""")

        internal fun sanitizeImportance(importance: Int): Int = importance.coerceIn(ChatterMemoryStore.MIN_IMPORTANCE, ChatterMemoryStore.MAX_IMPORTANCE)

        internal fun sanitizeKeywords(keywords: String): String {
            val normalized = keywords.trim().replace(WHITESPACE_REGEX, " ")
            if (normalized.isEmpty()) return ""
            return normalized.take(ChatterMemoryStore.MAX_KEYWORDS_CHARS).trim()
        }

        internal fun isVectorDimensionCompatible(
            existingTableSql: String,
            expectedDimension: Int,
            logger: org.slf4j.Logger,
        ): Boolean = ChatterMemorySchemaMigrator.isVectorDimensionCompatible(existingTableSql, expectedDimension, logger)

        internal fun buildVectorSearchSql(
            scopeClause: String,
            hasRecencyFilter: Boolean,
        ): String = SqliteMemorySearchHelper.buildVectorSearchSql(scopeClause, hasRecencyFilter)
    }
}
