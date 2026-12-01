package luna.factory.sim

import luna.factory.domain.FactoryConstants
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max

/** Deterministic 20-minute day/night cycle and solar irradiance math. */
object DayNightCycle {
    fun dayNumber(gameMinutes: Double): Int = floor(gameMinutes / FactoryConstants.FULL_CYCLE_MINUTES).toInt() + 1

    fun cycleMinute(gameMinutes: Double): Double {
        val mod = gameMinutes % FactoryConstants.FULL_CYCLE_MINUTES
        return if (mod < 0.0) mod + FactoryConstants.FULL_CYCLE_MINUTES else mod
    }

    fun isDay(gameMinutes: Double): Boolean = cycleMinute(gameMinutes) < FactoryConstants.DAY_DURATION_MINUTES

    fun sunAngleDegrees(gameMinutes: Double): Double? {
        val t = cycleMinute(gameMinutes)
        if (t >= FactoryConstants.DAY_DURATION_MINUTES) return null
        val fraction = t / FactoryConstants.DAY_DURATION_MINUTES
        return FactoryConstants.SUN_MIN_ANGLE_DEG +
            fraction * (FactoryConstants.SUN_MAX_ANGLE_DEG - FactoryConstants.SUN_MIN_ANGLE_DEG)
    }

    fun solarEfficiency(
        panelAngleDegrees: Double,
        sunAngleDegrees: Double?,
    ): Double {
        if (sunAngleDegrees == null) return 0.0
        val diffRadians = Math.toRadians(panelAngleDegrees - sunAngleDegrees)
        return max(0.0, cos(diffRadians))
    }

    fun solarOutputWhPerMin(
        panelAngleDegrees: Double,
        sunAngleDegrees: Double?,
    ): Double = FactoryConstants.SOLAR_MAX_OUTPUT_WH_PER_MIN * solarEfficiency(panelAngleDegrees, sunAngleDegrees)
}
