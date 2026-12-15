package luna.assistant.memory

/**
 * Persistence boundary for `Personal Assistant` conversation transcripts and `Rolling Context
 * Summary` records. Every query and write is strictly scoped by `assistantUserId`; no method
 * may read or mutate another [Assistant Principal]'s history.
 */
interface ConversationRepository {
    /**
     * Persists one turn and syncs `assistant_messages_fts`. Returns the generated message id.
     *
     * @throws IllegalArgumentException when [assistantUserId], the turn channel, or session id
     * is blank, or when content is blank without an image placeholder.
     */
    suspend fun appendMessage(
        assistantUserId: String,
        turn: ConversationTurnDraft,
    ): Long

    /**
     * Stores the real Gemini `usage` prompt token count for [messageId] within [assistantUserId].
     */
    suspend fun updateCalibratedTokens(
        assistantUserId: String,
        messageId: Long,
        actualTokens: Int,
    )

    /**
     * Returns up to [limit] most recent unsummarized turns in chronological order (oldest first),
     * the working window for `Token-Budgeted Context Assembly`.
     */
    suspend fun getRecentUncompressed(
        assistantUserId: String,
        limit: Int,
    ): List<ConversationRecord>

    /**
     * Returns up to [limit] most recent turns (summarized or not) in reverse-chronological order
     * for `history_search` tool retrieval.
     */
    suspend fun listHistory(
        assistantUserId: String,
        limit: Int,
    ): List<ConversationRecord>

    /**
     * Full-text search over the principal's transcript via `assistant_messages_fts` with LIKE
     * fallback, newest first. Blank queries return an empty list.
     */
    suspend fun searchHistory(
        assistantUserId: String,
        query: String,
        limit: Int,
    ): List<ConversationRecord>

    /**
     * Returns the latest `Rolling Context Summary` for the principal, or `null` when none exists.
     */
    suspend fun getLatestSummary(assistantUserId: String): AssistantSummaryRecord?

    /**
     * Persists a new `Rolling Context Summary` covering turns up to [coveredUntilMessageId].
     */
    suspend fun saveSummary(
        assistantUserId: String,
        summaryText: String,
        tokenCount: Int,
        coveredUntilMessageId: Long,
    ): AssistantSummaryRecord

    /**
     * Marks all of the principal's messages with id `<= upToMessageId` as summarized.
     * Returns the number of rows flipped.
     */
    suspend fun markMessagesSummarized(
        assistantUserId: String,
        upToMessageId: Long,
    ): Int

    /**
     * Returns the newest `createdAt` epoch millis across the principal's messages, or `null`
     * when the transcript is empty.
     */
    suspend fun getLastMessageTimestamp(assistantUserId: String): Long?
}
