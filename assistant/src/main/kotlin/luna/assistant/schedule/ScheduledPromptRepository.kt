package luna.assistant.schedule

/**
 * Thrown when creating or resuming a [ScheduledPrompt] would exceed the per-principal active cap.
 */
class ActiveScheduleCapExceededException(
    message: String,
) : IllegalStateException(message)

/**
 * Principal-scoped persistence boundary for [ScheduledPrompt] records and atomic due-job claiming.
 */
interface ScheduledPromptRepository {
    suspend fun create(draft: ScheduledPromptDraft): ScheduledPrompt

    suspend fun listByPrincipal(assistantUserId: String): List<ScheduledPrompt>

    suspend fun findById(
        assistantUserId: String,
        id: String,
    ): ScheduledPrompt?

    suspend fun update(
        assistantUserId: String,
        id: String,
        update: ScheduledPromptUpdate,
    ): ScheduledPrompt?

    suspend fun delete(
        assistantUserId: String,
        id: String,
    ): Boolean

    suspend fun claimDuePrompts(
        nowMs: Long,
        limit: Int = DEFAULT_CLAIM_LIMIT,
    ): List<DueScheduledPromptClaim>

    suspend fun recordSuccess(
        id: String,
        runAtMs: Long,
    )

    suspend fun recordSilentSkip(
        id: String,
        runAtMs: Long,
    )

    suspend fun recordFailure(
        id: String,
        runAtMs: Long,
        errorMessage: String,
    ): ScheduleFailureOutcome

    /**
     * Records a manual (user-triggered) run failure (`lastRunAt`, `lastStatus`, `lastError`)
     * without modifying `status`, `nextRunAt`, or `consecutiveFailures` (never auto-pauses).
     */
    suspend fun recordManualFailure(
        id: String,
        runAtMs: Long,
        errorMessage: String,
    )

    companion object {
        const val DEFAULT_MAX_ACTIVE_PER_PRINCIPAL = 10
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 5
        const val DEFAULT_CLAIM_LIMIT = 20
        const val MAX_CLAIM_LIMIT = 100
        const val MAX_TITLE_LENGTH = 120
        const val MAX_ERROR_LENGTH = 1_000
    }
}
