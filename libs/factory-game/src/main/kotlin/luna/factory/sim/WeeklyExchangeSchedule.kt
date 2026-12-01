package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.OreType
import luna.factory.domain.WeeklyExchangeDemand
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToLong
import kotlin.random.Random

/** Deterministic guild-scoped Weekly Exchange rotating every Monday 00:00 UTC+8. */
object WeeklyExchangeSchedule {
    private val UTC_PLUS_8: ZoneOffset = ZoneOffset.ofHours(FactoryConstants.EXCHANGE_UTC_OFFSET_HOURS)
    private val EPOCH_MONDAY =
        java.time.ZonedDateTime
            .of(2024, 1, 1, 0, 0, 0, 0, UTC_PLUS_8)

    private const val MIN_PRICE_MULTIPLIER: Double = 0.85
    private const val MAX_PRICE_MULTIPLIER: Double = 1.25

    fun weekIndex(now: Instant): Long {
        val zoned = now.atZone(UTC_PLUS_8)
        val mondayMidnight =
            zoned
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .truncatedTo(ChronoUnit.DAYS)
        return ChronoUnit.WEEKS.between(EPOCH_MONDAY, mondayMidnight)
    }

    fun demandFor(
        guildId: String,
        now: Instant,
    ): WeeklyExchangeDemand {
        val week = weekIndex(now)
        val seed = seedFor(guildId, week)
        val random = Random(seed)
        val selected = OreType.entries.shuffled(random).take(FactoryConstants.EXCHANGE_ORE_SELECTION_COUNT)
        val prices =
            selected.associateWith { ore ->
                val multiplier = random.nextDouble(MIN_PRICE_MULTIPLIER, MAX_PRICE_MULTIPLIER)
                (ore.basePriceCr * multiplier).roundToLong().coerceAtLeast(1L)
            }
        return WeeklyExchangeDemand(guildId = guildId, week = week, prices = prices)
    }

    private fun seedFor(
        guildId: String,
        week: Long,
    ): Long {
        var h = 6364136223846793005L xor week
        for (ch in guildId) h = 31L * h + ch.code
        return h
    }
}
