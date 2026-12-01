package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreVein
import kotlin.random.Random

/** Result of a manual or automatic Sector Rescan. */
data class RescanOutcome(
    val ok: Boolean,
    val state: HomesteadState,
    val prunedCount: Int = 0,
    val addedCount: Int = 0,
    val error: String? = null,
)

/** Handles 1-game-week automatic and empty-map manual Sector Rescan. */
object SectorRescanProcessor {
    fun performRescan(
        state: HomesteadState,
        seed: Long = state.gameMinutes.toLong() xor state.nextVeinSeq.toLong(),
    ): HomesteadState {
        val activeVeins = state.veins.filter { !it.isDepleted }.toMutableList()
        val random = Random(seed)
        var seq = state.nextVeinSeq

        while (activeVeins.size < FactoryConstants.INITIAL_VEIN_COUNT) {
            val ore = HomesteadGenerator.randomOre(random)
            val pos = HomesteadGenerator.sampleMapPosition(random, activeVeins)
            val reserves = HomesteadGenerator.randomReserves(random)
            activeVeins.add(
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

        return state.copy(
            veins = activeVeins,
            nextVeinSeq = seq,
            lastRescanGameMinutes = state.gameMinutes,
        )
    }

    fun manualRescan(
        state: HomesteadState,
        seed: Long = System.nanoTime(),
    ): RescanOutcome {
        val activeCount = state.veins.count { !it.isDepleted }
        if (activeCount > 0) {
            return RescanOutcome(
                ok = false,
                state = state,
                error = "Cannot trigger manual Sector Rescan while $activeCount active vein(s) remain",
            )
        }
        val depletedCount = state.veins.size
        val next = performRescan(state, seed)
        return RescanOutcome(
            ok = true,
            state = next,
            prunedCount = depletedCount,
            addedCount = next.veins.size,
        )
    }
}
