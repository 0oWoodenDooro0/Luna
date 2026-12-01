package luna.factory.sim

import luna.factory.domain.BaseGridState
import luna.factory.domain.BaseStorage
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreType
import luna.factory.domain.OreVein
import luna.factory.domain.RoverState
import luna.factory.domain.SolarPanelState
import luna.factory.domain.Vec2
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Deterministic generator for initial player homesteads and ore vein placement. */
object HomesteadGenerator {
    private const val TWO_PI: Double = 2.0 * PI
    private const val MAX_PLACEMENT_ATTEMPTS: Int = 200

    fun create(
        id: HomesteadId,
        seed: Long = defaultSeed(id),
    ): HomesteadState {
        val random = Random(seed)
        val veins = mutableListOf<OreVein>()
        var seq = 1

        // Guarantee >= 2 nearby iron/copper veins within 20..50m of origin
        repeat(FactoryConstants.STARTER_NEARBY_VEIN_COUNT) { idx ->
            val ore = if (idx % 2 == 0) OreType.IRON else OreType.COPPER
            val pos =
                sampleAnnulusPosition(
                    random = random,
                    minRadius = FactoryConstants.STARTER_VEIN_MIN_DIST_M,
                    maxRadius = FactoryConstants.STARTER_VEIN_MAX_DIST_M,
                    existing = veins,
                )
            val reserves = randomReserves(random)
            veins.add(
                OreVein(
                    id = "vein-${seq++}",
                    position = pos,
                    oreType = ore,
                    remaining = reserves,
                    maxReserves = reserves,
                    scanned = false,
                ),
            )
        }

        // Fill remaining veins up to INITIAL_VEIN_COUNT across [-120, 120]^2
        while (veins.size < FactoryConstants.INITIAL_VEIN_COUNT) {
            val ore = randomOre(random)
            val pos = sampleMapPosition(random, veins)
            val reserves = randomReserves(random)
            veins.add(
                OreVein(
                    id = "vein-${seq++}",
                    position = pos,
                    oreType = ore,
                    remaining = reserves,
                    maxReserves = reserves,
                    scanned = false,
                ),
            )
        }

        return HomesteadState(
            id = id,
            gameMinutes = 0.0,
            lastRescanGameMinutes = 0.0,
            credits = 0L,
            rover = RoverState(),
            solarPanels = listOf(SolarPanelState(id = "${FactoryConstants.SOLAR_PANEL_ID_PREFIX}1")),
            grid = BaseGridState(),
            storage = BaseStorage(),
            veins = veins,
            nextVeinSeq = seq,
        )
    }

    internal fun sampleMapPosition(
        random: Random,
        existing: List<OreVein>,
    ): Vec2 {
        repeat(MAX_PLACEMENT_ATTEMPTS) {
            val x =
                round2(
                    random.nextDouble(
                        FactoryConstants.MAP_MIN + FactoryConstants.ROVER_INTERACT_RADIUS_M,
                        FactoryConstants.MAP_MAX - FactoryConstants.ROVER_INTERACT_RADIUS_M,
                    ),
                )
            val y =
                round2(
                    random.nextDouble(
                        FactoryConstants.MAP_MIN + FactoryConstants.ROVER_INTERACT_RADIUS_M,
                        FactoryConstants.MAP_MAX - FactoryConstants.ROVER_INTERACT_RADIUS_M,
                    ),
                )
            val candidate = Vec2(x, y)
            if (isValidVeinPosition(candidate, existing, FactoryConstants.OUTER_VEIN_MIN_DIST_M)) {
                return candidate
            }
        }
        // Deterministic fallback if crowded
        return Vec2(
            round2(random.nextDouble(FactoryConstants.MAP_MIN, FactoryConstants.MAP_MAX)),
            round2(random.nextDouble(FactoryConstants.MAP_MIN, FactoryConstants.MAP_MAX)),
        )
    }

    internal fun randomOre(random: Random): OreType {
        val entries = OreType.entries
        return entries[random.nextInt(entries.size)]
    }

    internal fun randomReserves(random: Random): Int =
        random.nextInt(
            FactoryConstants.VEIN_MIN_RESERVES,
            FactoryConstants.VEIN_MAX_RESERVES + 1,
        )

    private fun sampleAnnulusPosition(
        random: Random,
        minRadius: Double,
        maxRadius: Double,
        existing: List<OreVein>,
    ): Vec2 {
        repeat(MAX_PLACEMENT_ATTEMPTS) {
            val radius = random.nextDouble(minRadius, maxRadius)
            val angle = random.nextDouble(0.0, TWO_PI)
            val candidate = Vec2(round2(radius * cos(angle)), round2(radius * sin(angle)))
            if (isValidVeinPosition(candidate, existing, minRadius)) {
                return candidate
            }
        }
        val fallbackAngle = random.nextDouble(0.0, TWO_PI)
        val fallbackRadius = (minRadius + maxRadius) / 2.0
        return Vec2(round2(fallbackRadius * cos(fallbackAngle)), round2(fallbackRadius * sin(fallbackAngle)))
    }

    private fun isValidVeinPosition(
        candidate: Vec2,
        existing: List<OreVein>,
        minOriginDist: Double,
    ): Boolean {
        if (candidate.x !in FactoryConstants.MAP_MIN..FactoryConstants.MAP_MAX) return false
        if (candidate.y !in FactoryConstants.MAP_MIN..FactoryConstants.MAP_MAX) return false
        if (candidate.distanceTo(Vec2.ORIGIN) < minOriginDist) return false
        return existing.none { it.position.distanceTo(candidate) < FactoryConstants.MIN_VEIN_SEPARATION_M }
    }

    private fun round2(value: Double): Double = (value * 100.0).roundToInt() / 100.0

    private fun defaultSeed(id: HomesteadId): Long {
        var h = 1125899906842597L
        for (ch in id.guildId) h = 31L * h + ch.code
        for (ch in id.userId) h = 31L * h + ch.code
        return h
    }
}
