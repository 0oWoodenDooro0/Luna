package luna.chatter.schedule

import java.time.LocalDate

/**
 * Persistence boundary for daily generated `Daily Schedule` plans and per-channel
 * `Catch-Up Watermark` records.
 */
interface DailyScheduleStore {
    suspend fun getSchedule(date: LocalDate): DailySchedule?

    suspend fun saveSchedule(schedule: DailySchedule)

    suspend fun getPreviousDaySummary(date: LocalDate): String?

    suspend fun recordPendingCatchUp(
        channelId: String,
        guildId: String,
        messageId: String,
        messageAtMillis: Long,
    ): CatchUpWatermark

    suspend fun getCatchUpWatermark(channelId: String): CatchUpWatermark?

    suspend fun listPendingCatchUps(): List<CatchUpWatermark>

    suspend fun clearCatchUpWatermark(channelId: String)

    suspend fun upsertCommitment(commitment: ScheduleCommitment)

    suspend fun cancelCommitment(id: String): Boolean

    suspend fun listCommitmentsForDate(date: LocalDate): List<ScheduleCommitment>

    suspend fun listUpcomingCommitments(
        fromDate: LocalDate,
        toDateInclusive: LocalDate,
    ): List<ScheduleCommitment>
}
