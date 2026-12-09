package luna.chatter.memory

import kotlin.math.exp
import kotlin.math.ln

/**
 * Pure exponential-decay and ranking-boost math for `Memory Heat` on `Atomic Fact` records.
 */
object MemoryHeatCalculator {
    private const val MILLIS_PER_DAY = 86_400_000.0
    private val LN_2 = ln(2.0)
    private const val MAX_RANKING_BOOST = 0.15

    fun computeDecayedHeat(
        heatScore: Double,
        lastAccessedAtMs: Long,
        nowMs: Long,
        halfLifeDays: Double = HeatPromotionConfig.DEFAULT_DECAY_HALF_LIFE_DAYS,
    ): Double {
        if (!heatScore.isFinite() || heatScore <= 0.0) return 0.0
        if (!halfLifeDays.isFinite() || halfLifeDays <= 0.0) return heatScore
        val elapsedDays = maxOf(0.0, (nowMs - lastAccessedAtMs) / MILLIS_PER_DAY)
        if (elapsedDays == 0.0) return heatScore
        return heatScore * exp(-LN_2 * elapsedDays / halfLifeDays)
    }

    fun computeNextHeat(
        heatScore: Double,
        lastAccessedAtMs: Long,
        nowMs: Long,
        halfLifeDays: Double = HeatPromotionConfig.DEFAULT_DECAY_HALF_LIFE_DAYS,
        hitIncrement: Double = HeatPromotionConfig.DEFAULT_HIT_INCREMENT,
    ): Double =
        computeDecayedHeat(
            heatScore = heatScore,
            lastAccessedAtMs = lastAccessedAtMs,
            nowMs = nowMs,
            halfLifeDays = halfLifeDays,
        ) + hitIncrement.coerceAtLeast(0.0)

    fun computeRankingMultiplier(
        effectiveHeat: Double,
        promoteThreshold: Double = HeatPromotionConfig.DEFAULT_PROMOTE_THRESHOLD,
    ): Double {
        if (!effectiveHeat.isFinite() || effectiveHeat <= 0.0) return 1.0
        if (!promoteThreshold.isFinite() || promoteThreshold <= 0.0) return 1.0
        val normalized = (effectiveHeat / promoteThreshold).coerceIn(0.0, 1.0)
        return 1.0 + normalized * MAX_RANKING_BOOST
    }
}
