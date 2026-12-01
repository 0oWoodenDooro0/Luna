package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.OreType
import luna.factory.domain.WeeklyExchangeDemand
import luna.factory.domain.WeeklyExchangeOrder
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

    private const val MIN_REWARD_MULTIPLIER: Double = 0.85
    private const val MAX_REWARD_MULTIPLIER: Double = 1.35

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
        val ores = OreType.entries
        val orders =
            (1..FactoryConstants.EXCHANGE_ORDER_COUNT).map { orderId ->
                val ore = ores[random.nextInt(ores.size)]
                val required =
                    random.nextInt(
                        FactoryConstants.EXCHANGE_ORDER_MIN_QUANTITY,
                        FactoryConstants.EXCHANGE_ORDER_MAX_QUANTITY + 1,
                    )
                val multiplier = random.nextDouble(MIN_REWARD_MULTIPLIER, MAX_REWARD_MULTIPLIER)
                val rewardCr = (ore.basePriceCr * required * multiplier).roundToLong().coerceAtLeast(1L)
                WeeklyExchangeOrder(
                    id = orderId,
                    ore = ore,
                    required = required,
                    rewardCr = rewardCr,
                )
            }
        return WeeklyExchangeDemand(guildId = guildId, week = week, orders = orders)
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
