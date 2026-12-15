package luna.assistant.memory

import luna.assistant.db.AssistantMessagesTable
import luna.assistant.db.AssistantSummariesTable
import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Statement
import java.sql.Types
import java.util.UUID

/**
 * SQLite-backed [ConversationRepository] persisting `Personal Assistant` transcripts and
 * `Rolling Context Summary` records, strictly partitioned by `assistantUserId` and kept in sync
 * with `assistant_messages_fts` for full-text `history_search` tool retrieval.
 */
class SqliteConversationRepository(
    private val sqlite: SqliteRuntime,
) : ConversationRepository {
    override suspend fun appendMessage(
        assistantUserId: String,
        turn: ConversationTurnDraft,
    ): Long {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        val normalizedChannel = requireNonBlank(turn.channel, "channel")
        val normalizedSessionId = requireNonBlank(turn.sessionId, "sessionId")
        val normalizedContent = turn.content.trim()
        require(normalizedContent.isNotEmpty() || turn.hasImage) {
            "content must not be blank unless the turn carries an image placeholder"
        }
        val resolvedEstimatedTokens =
            if (turn.estimatedTokens > 0) {
                turn.estimatedTokens
            } else {
                TokenEstimator.estimateTurn(
                    content = normalizedContent,
                    imageCount = if (turn.hasImage) 1 else 0,
                )
            }
        val truncatedTrace = turn.toolTrace?.trim()?.take(MAX_TOOL_TRACE_CHARS)

        return sqlite.write {
            val connection = jdbcConnection()
            val messageId =
                insertMessageRow(
                    connection,
                    normalizedUserId,
                    normalizedChannel,
                    turn,
                    normalizedContent,
                    resolvedEstimatedTokens,
                    truncatedTrace,
                    normalizedSessionId,
                )
            insertMessageFtsRow(connection, messageId, normalizedUserId, normalizedContent)
            messageId
        }
    }

    override suspend fun updateCalibratedTokens(
        assistantUserId: String,
        messageId: Long,
        actualTokens: Int,
    ) {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        require(messageId > 0) { "messageId must be positive, got $messageId" }
        sqlite.write {
            AssistantMessagesTable.update(
                where = {
                    (AssistantMessagesTable.assistantUserId eq normalizedUserId) and
                        (AssistantMessagesTable.id eq messageId)
                },
            ) {
                it[calibratedTokens] = actualTokens.coerceAtLeast(0)
            }
        }
    }

    override suspend fun getRecentUncompressed(
        assistantUserId: String,
        limit: Int,
    ): List<ConversationRecord> {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        if (limit <= 0) return emptyList()
        return sqlite.read {
            AssistantMessagesTable
                .selectAll()
                .where {
                    (AssistantMessagesTable.assistantUserId eq normalizedUserId) and
                        (AssistantMessagesTable.summarized eq false)
                }.orderBy(AssistantMessagesTable.id to SortOrder.DESC)
                .limit(limit.coerceAtMost(MAX_HISTORY_LIMIT))
                .map { it.toConversationRecord() }
                .reversed()
        }
    }

    override suspend fun listHistory(
        assistantUserId: String,
        limit: Int,
    ): List<ConversationRecord> {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        if (limit <= 0) return emptyList()
        return sqlite.read {
            AssistantMessagesTable
                .selectAll()
                .where { AssistantMessagesTable.assistantUserId eq normalizedUserId }
                .orderBy(AssistantMessagesTable.id to SortOrder.DESC)
                .limit(limit.coerceAtMost(MAX_HISTORY_LIMIT))
                .map { it.toConversationRecord() }
        }
    }

    override suspend fun searchHistory(
        assistantUserId: String,
        query: String,
        limit: Int,
    ): List<ConversationRecord> {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        if (limit <= 0) return emptyList()
        val tokens = FtsQuerySanitizer.tokens(query)
        if (tokens.isEmpty()) return emptyList()

        val ftsHits =
            sqlite.read {
                jdbcConnection()
                    .prepareStatement(SEARCH_FTS_SQL)
                    .use { ps ->
                        ps.setString(1, FtsQuerySanitizer.matchExpression(tokens))
                        ps.setString(2, normalizedUserId)
                        ps.setInt(3, limit.coerceAtMost(MAX_HISTORY_LIMIT))
                        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(readConversationRecord(rs)) } }
                    }
            }
        if (ftsHits.isNotEmpty()) return ftsHits

        return sqlite.read { likeFallbackSearch(jdbcConnection(), normalizedUserId, tokens, limit.coerceAtMost(MAX_HISTORY_LIMIT)) }
    }

    override suspend fun getLatestSummary(assistantUserId: String): AssistantSummaryRecord? {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        return sqlite.read {
            AssistantSummariesTable
                .selectAll()
                .where { AssistantSummariesTable.assistantUserId eq normalizedUserId }
                .orderBy(
                    AssistantSummariesTable.coveredUntilMessageId to SortOrder.DESC,
                    AssistantSummariesTable.updatedAt to SortOrder.DESC,
                ).limit(1)
                .singleOrNull()
                ?.let { row ->
                    AssistantSummaryRecord(
                        id = row[AssistantSummariesTable.id],
                        assistantUserId = row[AssistantSummariesTable.assistantUserId],
                        summaryText = row[AssistantSummariesTable.summaryText],
                        tokenCount = row[AssistantSummariesTable.tokenCount],
                        coveredUntilMessageId = row[AssistantSummariesTable.coveredUntilMessageId],
                        updatedAt = row[AssistantSummariesTable.updatedAt],
                    )
                }
        }
    }

    override suspend fun saveSummary(
        assistantUserId: String,
        summaryText: String,
        tokenCount: Int,
        coveredUntilMessageId: Long,
    ): AssistantSummaryRecord {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        val normalizedText = requireNonBlank(summaryText, "summaryText")
        require(tokenCount >= 0) { "tokenCount must be >= 0, got $tokenCount" }
        require(coveredUntilMessageId >= 0) { "coveredUntilMessageId must be >= 0, got $coveredUntilMessageId" }
        return sqlite.write {
            val summaryId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            AssistantSummariesTable.insert {
                it[AssistantSummariesTable.id] = summaryId
                it[AssistantSummariesTable.assistantUserId] = normalizedUserId
                it[AssistantSummariesTable.summaryText] = normalizedText
                it[AssistantSummariesTable.tokenCount] = tokenCount
                it[AssistantSummariesTable.coveredUntilMessageId] = coveredUntilMessageId
                it[updatedAt] = now
            }
            AssistantSummaryRecord(
                id = summaryId,
                assistantUserId = normalizedUserId,
                summaryText = normalizedText,
                tokenCount = tokenCount,
                coveredUntilMessageId = coveredUntilMessageId,
                updatedAt = now,
            )
        }
    }

    override suspend fun markMessagesSummarized(
        assistantUserId: String,
        upToMessageId: Long,
    ): Int {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        require(upToMessageId >= 0) { "upToMessageId must be >= 0, got $upToMessageId" }
        return sqlite.write {
            AssistantMessagesTable.update(
                where = {
                    (AssistantMessagesTable.assistantUserId eq normalizedUserId) and
                        (AssistantMessagesTable.id lessEq upToMessageId) and
                        (AssistantMessagesTable.summarized eq false)
                },
            ) {
                it[summarized] = true
            }
        }
    }

    override suspend fun getLastMessageTimestamp(assistantUserId: String): Long? {
        val normalizedUserId = requireNonBlank(assistantUserId, "assistantUserId")
        return sqlite.read {
            jdbcConnection()
                .prepareStatement(
                    "SELECT MAX(created_at) FROM assistant_messages WHERE assistant_user_id = ?",
                ).use { ps ->
                    ps.setString(1, normalizedUserId)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            val value = rs.getLong(1)
                            if (rs.wasNull()) null else value
                        }
                    }
                }
        }
    }

    private fun insertMessageRow(
        connection: java.sql.Connection,
        userId: String,
        channel: String,
        turn: ConversationTurnDraft,
        content: String,
        estimatedTokens: Int,
        toolTrace: String?,
        sessionId: String,
    ): Long =
        connection
            .prepareStatement(INSERT_MESSAGE_SQL, Statement.RETURN_GENERATED_KEYS)
            .use { ps ->
                ps.setString(1, userId)
                ps.setString(2, channel)
                ps.setString(3, turn.role.wireName)
                ps.setString(4, content)
                if (toolTrace == null) {
                    ps.setNull(5, Types.VARCHAR)
                } else {
                    ps.setString(5, toolTrace)
                }
                ps.setBoolean(6, turn.hasImage)
                ps.setInt(7, estimatedTokens)
                ps.setString(8, sessionId)
                ps.setLong(9, turn.createdAt)
                ps.executeUpdate()
                ps.generatedKeys.use { keys ->
                    require(keys.next()) { "SQLite did not return a generated key for assistant_messages" }
                    keys.getLong(1)
                }
            }

    private fun insertMessageFtsRow(
        connection: java.sql.Connection,
        messageId: Long,
        userId: String,
        content: String,
    ) {
        connection
            .prepareStatement(INSERT_FTS_SQL)
            .use { ps ->
                ps.setString(1, messageId.toString())
                ps.setString(2, userId)
                ps.setString(3, content)
                ps.executeUpdate()
            }
    }

    private fun likeFallbackSearch(
        connection: java.sql.Connection,
        userId: String,
        tokens: List<String>,
        limit: Int,
    ): List<ConversationRecord> {
        val likeClauses = tokens.joinToString(" AND ") { "content LIKE ? ESCAPE '\\'" }
        val sql =
            """
            SELECT id, role, content, tool_trace, has_image, estimated_tokens, calibrated_tokens, summarized, session_id, created_at
            FROM assistant_messages
            WHERE assistant_user_id = ? AND ($likeClauses)
            ORDER BY id DESC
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
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(readConversationRecord(rs)) } }
            }
    }

    private fun readConversationRecord(rs: java.sql.ResultSet): ConversationRecord {
        val calibrated = rs.getInt("calibrated_tokens")
        return ConversationRecord(
            id = rs.getLong("id"),
            role = MessageRole.fromWireName(rs.getString("role")) ?: MessageRole.USER,
            content = rs.getString("content"),
            toolTrace = rs.getString("tool_trace"),
            hasImage = rs.getBoolean("has_image"),
            estimatedTokens = rs.getInt("estimated_tokens"),
            calibratedTokens = if (rs.wasNull()) null else calibrated,
            summarized = rs.getBoolean("summarized"),
            sessionId = rs.getString("session_id"),
            createdAt = rs.getLong("created_at"),
        )
    }

    private fun ResultRow.toConversationRecord(): ConversationRecord =
        ConversationRecord(
            id = this[AssistantMessagesTable.id],
            role = MessageRole.fromWireName(this[AssistantMessagesTable.role]) ?: MessageRole.USER,
            content = this[AssistantMessagesTable.content],
            toolTrace = this[AssistantMessagesTable.toolTrace],
            hasImage = this[AssistantMessagesTable.hasImage],
            estimatedTokens = this[AssistantMessagesTable.estimatedTokens],
            calibratedTokens = this[AssistantMessagesTable.calibratedTokens],
            summarized = this[AssistantMessagesTable.summarized],
            sessionId = this[AssistantMessagesTable.sessionId],
            createdAt = this[AssistantMessagesTable.createdAt],
        )

    companion object {
        /** Compact tool traces are truncated to this many characters before persistence. */
        const val MAX_TOOL_TRACE_CHARS = 500

        /** Upper bound applied to history/search/list limits. */
        const val MAX_HISTORY_LIMIT = 500

        private val INSERT_MESSAGE_SQL =
            """
            INSERT INTO assistant_messages
                (assistant_user_id, channel, role, content, tool_trace, has_image, estimated_tokens, calibrated_tokens, summarized, session_id, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, NULL, 0, ?, ?)
            """.trimIndent()

        private const val INSERT_FTS_SQL =
            "INSERT INTO assistant_messages_fts (message_id, assistant_user_id, content) VALUES (?, ?, ?)"

        private val SEARCH_FTS_SQL =
            """
            SELECT m.id, m.role, m.content, m.tool_trace, m.has_image, m.estimated_tokens, m.calibrated_tokens, m.summarized, m.session_id, m.created_at
            FROM assistant_messages_fts f
            JOIN assistant_messages m ON m.id = CAST(f.message_id AS INTEGER)
            WHERE assistant_messages_fts MATCH ? AND f.assistant_user_id = ?
            ORDER BY bm25(assistant_messages_fts), m.id DESC
            LIMIT ?
            """.trimIndent()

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
