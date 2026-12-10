package luna.chatter

import luna.chatter.schedule.AvailabilityState
import luna.chatter.schedule.DailySchedule
import luna.chatter.schedule.DailyScheduleProvider
import luna.chatter.schedule.ScheduleBlock
import luna.chatter.schedule.ScheduleCommitment
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * Four daily circadian windows for Luna's in-memory persona state and participation threshold offset.
 */
enum class CircadianPeriod(
    val label: String,
    val thresholdOffset: Double,
    val promptCue: String,
) {
    LATE_NIGHT(
        label = "深夜",
        thresholdOffset = 0.08,
        promptCue = "現在是深夜時段，有點想睡、語氣偏輕柔安靜，懶得打長文，但看到在意的話題還是會簡短溫和地搭個幾句",
    ),
    MORNING(
        label = "早晨",
        thresholdOffset = 0.02,
        promptCue = "現在是早上時段，剛起床還在慢慢開機、步調比較悠閒，話不算多但保持溫柔親切的語氣，像剛滑開 Discord 看看大家近況的樣子",
    ),
    DAYTIME(
        label = "白晝",
        thresholdOffset = 0.0,
        promptCue = "現在是下午白晝時段，精神在線、心情平穩，對大家的話題有好奇心，能自然接話並順手幫忙",
    ),
    EVENING(
        label = "夜晚",
        thresholdOffset = -0.02,
        promptCue = "現在是晚上到凌晨初段，是一天中最放鬆自在的群聊時段，很樂意陪大家輕鬆聊天，語氣溫暖親切又好相處",
    ),
    ;

    companion object {
        fun fromHour(hour: Int): CircadianPeriod =
            when (hour) {
                in 1..5 -> LATE_NIGHT
                in 6..11 -> MORNING
                in 12..17 -> DAYTIME
                else -> EVENING
            }
    }
}

/**
 * Transient in-memory mood/energy states shifting every 2–4 hours (`-0.08` to `+0.12` threshold offset).
 */
enum class PersonaMood(
    val label: String,
    val thresholdOffset: Double,
    val promptCue: String,
) {
    ENERGETIC(
        label = "ENERGETIC",
        thresholdOffset = -0.08,
        promptCue = "精神很好、心情愉快，互動比較輕快熱絡，很樂意接話陪伴或順手幫大家出主意",
    ),
    CHATTY(
        label = "CHATTY",
        thresholdOffset = -0.04,
        promptCue = "很有興致跟群友聊天互動，語氣溫暖親近，看到有共鳴的話題會自然多搭一兩句",
    ),
    STEADY(
        label = "STEADY",
        thresholdOffset = 0.0,
        promptCue = "狀態自在平穩，維持溫柔自然的群友節奏，依與對方的記憶自然互動",
    ),
    MELLOW(
        label = "MELLOW",
        thresholdOffset = 0.04,
        promptCue = "心情放鬆慢半拍，語氣特別柔和隨性，讓人覺得很舒服好相處",
    ),
    TIRED(
        label = "TIRED",
        thresholdOffset = 0.08,
        promptCue = "精神有點消耗、打字比較精簡省力，語氣偏安靜溫和，但遇到朋友聊天或求助還是會用心回應",
    ),
    LOW_BATTERY(
        label = "LOW_BATTERY",
        thresholdOffset = 0.12,
        promptCue = "電量偏低、比較想安靜潛水放空，回覆簡短輕柔，但只要話題有共鳴或朋友需要幫忙還是會溫和搭腔",
    ),
}

/**
 * Snapshot of Luna's active persona state and effective participation threshold at evaluation time.
 */
data class PersonaState(
    val driftEnabled: Boolean,
    val timezone: String,
    val localTime: ZonedDateTime,
    val formattedWeekday: String,
    val formattedTime: String,
    val circadianPeriod: CircadianPeriod?,
    val mood: PersonaMood?,
    val baseThreshold: Double,
    val effectiveThreshold: Double,
    val scheduleBlock: ScheduleBlock? = null,
    val dailySchedule: DailySchedule? = null,
    val upcomingCommitments: List<ScheduleCommitment> = emptyList(),
)

/**
 * Provider seam supplying current [PersonaState] for Chatter participation evaluation and prompt building.
 */
interface PersonaStateProvider {
    suspend fun currentState(baseThreshold: Double = ChatterConfig.DEFAULT_DECISION_THRESHOLD): PersonaState
}

/**
 * In-memory `Circadian Persona Drift` provider parameterized by an injectable [Clock] and `CHATTER_TIMEZONE`.
 *
 * Maps local time into four circadian windows (`01:00–05:59` +0.08, `06:00–11:59` +0.02,
 * `12:00–17:59` 0.0, `18:00–00:59` -0.02), re-rolls transient mood/energy every `2–4` hours
 * (`-0.08` to `+0.12` offset) without database persistence, and clamps `effectiveThreshold`
 * strictly to `[0.05, 0.98]` when enabled.
 */
class CircadianPersonaDrift(
    timezone: String = DEFAULT_TIMEZONE,
    val enabled: Boolean = DEFAULT_DRIFT_ENABLED,
    private val clock: Clock = Clock.systemUTC(),
    private val random: Random = Random.Default,
    private val scheduleProvider: DailyScheduleProvider? = null,
) : PersonaStateProvider {
    val zoneId: ZoneId = resolveZoneId(timezone)
    val resolvedTimezone: String = zoneId.id

    private val lock = Any()
    private var currentMood: PersonaMood? = null
    private var moodExpiresAt: Instant? = null

    override suspend fun currentState(baseThreshold: Double): PersonaState {
        val now = clock.instant()
        val localTime = now.atZone(zoneId)
        val formattedWeekday = formatWeekday(localTime.dayOfWeek)
        val formattedTime = TIME_FORMATTER.format(localTime)

        val activeScheduleProvider = scheduleProvider?.takeIf { it.isEnabled() }
        val activeSchedule = activeScheduleProvider?.currentSchedule()
        val activeBlock = activeScheduleProvider?.currentBlock()
        val upcomingCommitments = activeScheduleProvider?.upcomingCommitments() ?: emptyList()

        if (!enabled) {
            if (activeBlock != null) {
                val scheduleOffset = scheduleThresholdOffset(activeBlock.availability)
                return PersonaState(
                    driftEnabled = false,
                    timezone = resolvedTimezone,
                    localTime = localTime,
                    formattedWeekday = formattedWeekday,
                    formattedTime = formattedTime,
                    circadianPeriod = null,
                    mood = null,
                    baseThreshold = baseThreshold,
                    effectiveThreshold = computeEffectiveThreshold(baseThreshold, scheduleOffset, 0.0),
                    scheduleBlock = activeBlock,
                    dailySchedule = activeSchedule,
                    upcomingCommitments = upcomingCommitments,
                )
            }
            return PersonaState(
                driftEnabled = false,
                timezone = resolvedTimezone,
                localTime = localTime,
                formattedWeekday = formattedWeekday,
                formattedTime = formattedTime,
                circadianPeriod = null,
                mood = null,
                baseThreshold = baseThreshold,
                effectiveThreshold = baseThreshold,
                upcomingCommitments = upcomingCommitments,
            )
        }

        val mood = resolveOrRollMood(now)

        if (activeBlock != null) {
            val scheduleOffset = scheduleThresholdOffset(activeBlock.availability)
            val effectiveThreshold = computeEffectiveThreshold(baseThreshold, scheduleOffset, mood.thresholdOffset)
            return PersonaState(
                driftEnabled = true,
                timezone = resolvedTimezone,
                localTime = localTime,
                formattedWeekday = formattedWeekday,
                formattedTime = formattedTime,
                circadianPeriod = null,
                mood = mood,
                baseThreshold = baseThreshold,
                effectiveThreshold = effectiveThreshold,
                scheduleBlock = activeBlock,
                dailySchedule = activeSchedule,
                upcomingCommitments = upcomingCommitments,
            )
        }

        val period = CircadianPeriod.fromHour(localTime.hour)
        val effectiveThreshold = computeEffectiveThreshold(baseThreshold, period.thresholdOffset, mood.thresholdOffset)

        return PersonaState(
            driftEnabled = true,
            timezone = resolvedTimezone,
            localTime = localTime,
            formattedWeekday = formattedWeekday,
            formattedTime = formattedTime,
            circadianPeriod = period,
            mood = mood,
            baseThreshold = baseThreshold,
            effectiveThreshold = effectiveThreshold,
            upcomingCommitments = upcomingCommitments,
        )
    }

    private fun resolveOrRollMood(now: Instant): PersonaMood =
        synchronized(lock) {
            val activeMood = currentMood
            val expiresAt = moodExpiresAt
            if (activeMood != null && expiresAt != null && now.isBefore(expiresAt)) {
                return activeMood
            }

            val candidates =
                if (activeMood == null) {
                    PersonaMood.entries
                } else {
                    PersonaMood.entries.filter { it != activeMood }.ifEmpty { PersonaMood.entries }
                }
            val nextMood = candidates[random.nextInt(candidates.size)]
            val durationMillis = random.nextLong(MIN_MOOD_INTERVAL_MILLIS, MAX_MOOD_INTERVAL_MILLIS + 1L)

            currentMood = nextMood
            moodExpiresAt = now.plusMillis(durationMillis)
            nextMood
        }

    companion object {
        private val logger = LoggerFactory.getLogger(CircadianPersonaDrift::class.java)

        const val DEFAULT_TIMEZONE = "Asia/Taipei"
        const val DEFAULT_DRIFT_ENABLED = true
        const val BREAK_THRESHOLD_OFFSET = 0.06
        const val MIN_EFFECTIVE_THRESHOLD = 0.05
        const val MAX_EFFECTIVE_THRESHOLD = 0.98
        const val MIN_MOOD_INTERVAL_HOURS = 2L
        const val MAX_MOOD_INTERVAL_HOURS = 4L
        const val MIN_MOOD_INTERVAL_MILLIS = MIN_MOOD_INTERVAL_HOURS * 3_600_000L
        const val MAX_MOOD_INTERVAL_MILLIS = MAX_MOOD_INTERVAL_HOURS * 3_600_000L

        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        fun resolveZoneId(rawTimezone: String?): ZoneId {
            val trimmed = rawTimezone?.trim()?.ifBlank { null } ?: return ZoneId.of(DEFAULT_TIMEZONE)
            return try {
                ZoneId.of(trimmed)
            } catch (e: Exception) {
                logger.warn(
                    "Invalid CHATTER_TIMEZONE '{}'; falling back to default '{}': {}",
                    trimmed,
                    DEFAULT_TIMEZONE,
                    e.message,
                )
                ZoneId.of(DEFAULT_TIMEZONE)
            }
        }

        internal fun scheduleThresholdOffset(availability: AvailabilityState): Double =
            when (availability) {
                AvailabilityState.BREAK -> BREAK_THRESHOLD_OFFSET

                AvailabilityState.AVAILABLE,
                AvailabilityState.BUSY,
                AvailabilityState.SLEEPING,
                -> 0.0
            }

        internal fun computeEffectiveThreshold(
            baseThreshold: Double,
            periodOffset: Double,
            moodOffset: Double,
        ): Double {
            if (baseThreshold.isNaN() || baseThreshold.isInfinite()) {
                return ChatterConfig.DEFAULT_DECISION_THRESHOLD
            }
            val sum =
                BigDecimal
                    .valueOf(baseThreshold)
                    .add(BigDecimal.valueOf(periodOffset))
                    .add(BigDecimal.valueOf(moodOffset))
                    .toDouble()
            return sum.coerceIn(MIN_EFFECTIVE_THRESHOLD, MAX_EFFECTIVE_THRESHOLD)
        }

        internal fun formatWeekday(dayOfWeek: DayOfWeek): String =
            when (dayOfWeek) {
                DayOfWeek.MONDAY -> "星期一"
                DayOfWeek.TUESDAY -> "星期二"
                DayOfWeek.WEDNESDAY -> "星期三"
                DayOfWeek.THURSDAY -> "星期四"
                DayOfWeek.FRIDAY -> "星期五"
                DayOfWeek.SATURDAY -> "星期六"
                DayOfWeek.SUNDAY -> "星期日"
            }
    }
}
