package luna.factory.domain

import kotlin.math.hypot

/** Continuous 2D coordinate in meters on the homestead map. */
data class Vec2(
    val x: Double,
    val y: Double,
) {
    fun distanceTo(other: Vec2): Double = hypot(other.x - x, other.y - y)

    fun distanceTo(
        targetX: Double,
        targetY: Double,
    ): Double = hypot(targetX - x, targetY - y)

    companion object {
        val ORIGIN: Vec2 = Vec2(0.0, 0.0)
    }
}
