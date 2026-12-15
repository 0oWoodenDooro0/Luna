package luna.assistant.memory

import luna.assistant.db.AssistantDatabase
import luna.assistant.db.PersonalMemoriesTable
import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.Statement
import java.util.UUID

/**
 * SQLite-backed [PersonalMemoryStore] with strictly principal-scoped CRUD, FTS5 BM25 search,
 * optional `sqlite-vec` cosine retrieval fused via [MemoryRrfMerger], and fail-open degradation
 * (FTS5-only, then LIKE) whenever vector search is unavailable or errors.
 */
class SqlitePersonalMemoryStore(
    private val database: AssistantDatabase,
) : PersonalMemoryStore {
    private val sqlite: SqliteRuntime
        get() = database.sqlite

    override suspend fun saveMemory(
        assistantUserId: String,
        draft: PersonalMemoryDraft,
        embedding: FloatArray?,
    ): PersonalMemoryRecord {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        val normalizedCategory = requireNonBlank(draft.category, "category")
        val normalizedContent = requireNonBlank(draft.content, "content")
        val normalizedSource = requireNonBlank(draft.source, "source")
        val clampedImportance = draft.importance.coerceIn(MIN_IMPORTANCE, MAX_IMPORTANCE)

        return sqlite.write {
            val existing =
                PersonalMemoriesTable
                    .selectAll()
                    .where {
                        (PersonalMemoriesTable.assistantUserId eq normalizedUserId) and
                            (PersonalMemoriesTable.category eq normalizedCategory) and
                            (PersonalMemoriesTable.content eq normalizedContent) and
                            PersonalMemoriesTable.deletedAt.isNull()
                    }.limit(1)
                    .singleOrNull()

            if (existing != null) {
                upsertExistingMemory(existing[PersonalMemoriesTable.id], normalizedUserId, clampedImportance, embedding)
            } else {
                insertNewMemory(normalizedUserId, normalizedCategory, normalizedContent, normalizedSource, clampedImportance, embedding)
            }
        }
    }

    override suspend fun listMemories(
        assistantUserId: String,
        limit: Int,
    ): List<PersonalMemoryRecord> {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        if (limit <= 0) return emptyList()
        return sqlite.read {
            PersonalMemoriesTable
                .selectAll()
                .where {
                    (PersonalMemoriesTable.assistantUserId eq normalizedUserId) and
                        PersonalMemoriesTable.deletedAt.isNull()
                }.orderBy(
                    PersonalMemoriesTable.importance to SortOrder.DESC,
                    PersonalMemoriesTable.updatedAt to SortOrder.DESC,
                ).limit(limit.coerceAtMost(MAX_LIST_LIMIT))
                .map { it.toPersonalMemoryRecord() }
        }
    }

    override suspend fun forgetMemory(
        assistantUserId: String,
        memoryId: String,
    ): Boolean {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        val normalizedMemoryId = requireNonBlank(memoryId, "memoryId")
        return sqlite.write {
            val deletedRows =
                PersonalMemoriesTable.update(
                    where = {
                        (PersonalMemoriesTable.id eq normalizedMemoryId) and
                            (PersonalMemoriesTable.assistantUserId eq normalizedUserId) and
                            PersonalMemoriesTable.deletedAt.isNull()
                    },
                ) {
                    it[deletedAt] = System.currentTimeMillis()
                }
            if (deletedRows == 0) return@write false

            jdbcConnection().prepareStatement(DELETE_MEMORY_FTS_SQL).use { ps ->
                ps.setString(1, normalizedMemoryId)
                ps.executeUpdate()
            }
            if (database.isVectorSearchAvailable) {
                runCatching {
                    jdbcConnection().prepareStatement(DELETE_MEMORY_VEC_SQL).use { ps ->
                        ps.setString(1, normalizedMemoryId)
                        ps.executeUpdate()
                    }
                }.onFailure { error ->
                    logger.warn(
                        "status=DEGRADED vec0 delete failed for memoryId={}: {}",
                        normalizedMemoryId,
                        error.message,
                    )
                }
            }
            true
        }
    }

    override suspend fun searchMemories(
        assistantUserId: String,
        query: String,
        limit: Int,
        queryEmbedding: FloatArray?,
    ): List<PersonalMemoryHit> {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        if (limit <= 0) return emptyList()
        val tokens = FtsQuerySanitizer.tokens(query)
        if (tokens.isEmpty()) return emptyList()
        val effectiveLimit = limit.coerceAtMost(MAX_SEARCH_LIMIT)
        val fusionLimit = (limit * 2).coerceAtMost(MAX_FUSION_CANDIDATES)

        val ftsHits =
            sqlite.read {
                ftsSearch(jdbcConnection(), normalizedUserId, tokens, fusionLimit).mapIndexed { index, record ->
                    PersonalMemoryHit(record, 1.0 / (MemoryRrfMerger.RRF_K + index + 1))
                }
            }

        val vecHits =
            if (database.isVectorSearchAvailable && queryEmbedding != null) {
                sqlite.read {
                    runCatching { vecSearch(jdbcConnection(), normalizedUserId, queryEmbedding, fusionLimit) }
                        .onFailure { error ->
                            logger.warn(
                                "status=DEGRADED vec0 search failed for assistantUserId={}; falling back to FTS5-only: {}",
                                normalizedUserId,
                                error.message,
                            )
                        }.getOrDefault(emptyList())
                        .mapIndexed { index, record ->
                            PersonalMemoryHit(record, 1.0 / (MemoryRrfMerger.RRF_K + index + 1))
                        }
                }
            } else {
                emptyList()
            }

        if (ftsHits.isEmpty() && vecHits.isEmpty()) {
            return sqlite.read { likeFallbackSearch(jdbcConnection(), normalizedUserId, tokens, effectiveLimit) }
        }
        if (vecHits.isEmpty()) return ftsHits.take(effectiveLimit)
        return MemoryRrfMerger.merge(ftsHits, vecHits, effectiveLimit)
    }

    private fun JdbcTransaction.insertNewMemory(
        userId: String,
        category: String,
        content: String,
        source: String,
        importance: Int,
        embedding: FloatArray?,
    ): PersonalMemoryRecord {
        val memoryId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        PersonalMemoriesTable.insert {
            it[PersonalMemoriesTable.id] = memoryId
            it[PersonalMemoriesTable.assistantUserId] = userId
            it[PersonalMemoriesTable.category] = category
            it[PersonalMemoriesTable.content] = content
            it[PersonalMemoriesTable.memorySource] = source
            it[PersonalMemoriesTable.importance] = importance
            it[createdAt] = now
            it[updatedAt] = now
        }
        syncFtsRow(jdbcConnection(), memoryId, userId, category, content)
        upsertVecRow(jdbcConnection(), memoryId, userId, embedding)
        return PersonalMemoryRecord(
            id = memoryId,
            assistantUserId = userId,
            category = category,
            content = content,
            source = source,
            importance = importance,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun JdbcTransaction.upsertExistingMemory(
        memoryId: String,
        userId: String,
        importance: Int,
        embedding: FloatArray?,
    ): PersonalMemoryRecord {
        val now = System.currentTimeMillis()
        PersonalMemoriesTable.update(
            where = {
                (PersonalMemoriesTable.id eq memoryId) and
                    (PersonalMemoriesTable.assistantUserId eq userId)
            },
        ) {
            it[PersonalMemoriesTable.importance] = importance
            it[updatedAt] = now
        }
        upsertVecRow(jdbcConnection(), memoryId, userId, embedding)
        return PersonalMemoriesTable
            .selectAll()
            .where { PersonalMemoriesTable.id eq memoryId }
            .limit(1)
            .singleOrNull()
            ?.toPersonalMemoryRecord()
            ?: error("Persisted memory $memoryId disappeared mid-upsert")
    }

    private fun syncFtsRow(
        connection: java.sql.Connection,
        memoryId: String,
        userId: String,
        category: String,
        content: String,
    ) {
        connection.prepareStatement(DELETE_MEMORY_FTS_SQL).use { ps ->
            ps.setString(1, memoryId)
            ps.executeUpdate()
        }
        connection.prepareStatement(INSERT_MEMORY_FTS_SQL).use { ps ->
            ps.setString(1, memoryId)
            ps.setString(2, userId)
            ps.setString(3, category)
            ps.setString(4, content)
            ps.executeUpdate()
        }
    }

    private fun upsertVecRow(
        connection: java.sql.Connection,
        memoryId: String,
        userId: String,
        embedding: FloatArray?,
    ) {
        if (embedding == null || !database.isVectorSearchAvailable) return
        runCatching {
            connection.prepareStatement(UPSERT_MEMORY_VEC_SQL).use { ps ->
                ps.setString(1, memoryId)
                ps.setString(2, userId)
                ps.setBytes(3, floatArrayToLittleEndianBytes(embedding))
                ps.executeUpdate()
            }
        }.onFailure { error ->
            logger.warn(
                "status=DEGRADED vec0 upsert failed for memoryId={}; memory remains FTS5-only: {}",
                memoryId,
                error.message,
            )
        }
    }

    private fun ftsSearch(
        connection: java.sql.Connection,
        userId: String,
        tokens: List<String>,
        limit: Int,
    ): List<PersonalMemoryRecord> =
        connection.prepareStatement(SEARCH_MEMORY_FTS_SQL).use { ps ->
            ps.setString(1, FtsQuerySanitizer.matchExpression(tokens))
            ps.setString(2, userId)
            ps.setInt(3, limit)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(readMemoryRecord(rs)) } }
        }

    private fun vecSearch(
        connection: java.sql.Connection,
        userId: String,
        queryEmbedding: FloatArray,
        limit: Int,
    ): List<PersonalMemoryRecord> =
        connection.prepareStatement(SEARCH_MEMORY_VEC_SQL).use { ps ->
            ps.setBytes(1, floatArrayToLittleEndianBytes(queryEmbedding))
            ps.setInt(2, limit)
            ps.setString(3, userId)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(readMemoryRecord(rs)) } }
        }

    private fun likeFallbackSearch(
        connection: java.sql.Connection,
        userId: String,
        tokens: List<String>,
        limit: Int,
    ): List<PersonalMemoryHit> {
        val likeClauses = tokens.joinToString(" AND ") { "content LIKE ? ESCAPE '\\'" }
        val sql =
            """
            SELECT id, assistant_user_id, category, content, source, importance, created_at, updated_at
            FROM personal_memories
            WHERE assistant_user_id = ? AND deleted_at IS NULL AND ($likeClauses)
            ORDER BY importance DESC, updated_at DESC
            LIMIT ?
            """.trimIndent()
        return connection
            .prepareStatement(sql)
            .use { ps ->
                ps.setString(1, userId)
                var index = 2
                for (token in tokens) {
                    ps.setString(index++, "%${FtsQuerySanitizer.escapeLikePattern(token)}%")
                }
                ps.setInt(index, limit)
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(PersonalMemoryHit(readMemoryRecord(rs), score = 0.0))
                        }
                    }
                }
            }
    }

    private fun readMemoryRecord(rs: java.sql.ResultSet): PersonalMemoryRecord =
        PersonalMemoryRecord(
            id = rs.getString("id"),
            assistantUserId = rs.getString("assistant_user_id"),
            category = rs.getString("category"),
            content = rs.getString("content"),
            source = rs.getString("source"),
            importance = rs.getInt("importance"),
            createdAt = rs.getLong("created_at"),
            updatedAt = rs.getLong("updated_at"),
        )

    private fun ResultRow.toPersonalMemoryRecord(): PersonalMemoryRecord =
        PersonalMemoryRecord(
            id = this[PersonalMemoriesTable.id],
            assistantUserId = this[PersonalMemoriesTable.assistantUserId],
            category = this[PersonalMemoriesTable.category],
            content = this[PersonalMemoriesTable.content],
            source = this[PersonalMemoriesTable.memorySource],
            importance = this[PersonalMemoriesTable.importance],
            createdAt = this[PersonalMemoriesTable.createdAt],
            updatedAt = this[PersonalMemoriesTable.updatedAt],
        )

    private fun floatArrayToLittleEndianBytes(values: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (value in values) buffer.putFloat(value)
        return buffer.array()
    }

    companion object {
        const val MIN_IMPORTANCE = 1
        const val MAX_IMPORTANCE = 10
        const val MAX_LIST_LIMIT = 200
        const val MAX_SEARCH_LIMIT = 100
        const val MAX_FUSION_CANDIDATES = 100

        private const val DELETE_MEMORY_FTS_SQL = "DELETE FROM personal_memories_fts WHERE memory_id = ?"
        private const val INSERT_MEMORY_FTS_SQL =
            "INSERT INTO personal_memories_fts (memory_id, assistant_user_id, category, content) VALUES (?, ?, ?, ?)"
        private const val DELETE_MEMORY_VEC_SQL = "DELETE FROM personal_memories_vec WHERE memory_id = ?"
        private const val UPSERT_MEMORY_VEC_SQL =
            "INSERT OR REPLACE INTO personal_memories_vec (memory_id, assistant_user_id, embedding) VALUES (?, ?, ?)"

        private val SEARCH_MEMORY_FTS_SQL =
            """
            SELECT m.id, m.assistant_user_id, m.category, m.content, m.source, m.importance, m.created_at, m.updated_at
            FROM personal_memories_fts f
            JOIN personal_memories m ON m.id = f.memory_id
            WHERE personal_memories_fts MATCH ? AND f.assistant_user_id = ? AND m.deleted_at IS NULL
            ORDER BY bm25(personal_memories_fts), m.updated_at DESC
            LIMIT ?
            """.trimIndent()

        private val SEARCH_MEMORY_VEC_SQL =
            """
            SELECT m.id, m.assistant_user_id, m.category, m.content, m.source, m.importance, m.created_at, m.updated_at
            FROM personal_memories_vec v
            JOIN personal_memories m ON m.id = v.memory_id
            WHERE v.embedding MATCH ? AND v.k = ? AND v.assistant_user_id = ? AND m.deleted_at IS NULL
            """.trimIndent()

        private val logger = LoggerFactory.getLogger(SqlitePersonalMemoryStore::class.java)

        private fun requireNonBlank(
            value: String,
            field: String,
        ): String {
            val trimmed = value.trim()
            require(trimmed.isNotEmpty()) { "$field must not be blank" }
            return trimmed
        }
    }
}
