package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.RoverStatus
import luna.factory.domain.TimedActionState
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2

/** Outcome of starting a Timed Hardware Action or dispatching the Rescue Drone. */
data class ActionStartOutcome(
    val ok: Boolean,
    val state: HomesteadState,
    val error: String? = null,
)

/** Immediate precondition validation & initiation for Rover hardware actions and Rescue Drone. */
object RoverActionProcessor {
    fun startScan(state: HomesteadState): ActionStartOutcome {
        val rover = state.rover
        val guardError = commonActionGuard(rover.status, rover.activeAction, rover.batteryWh, TimedActionType.SCAN)
        if (guardError != null) return ActionStartOutcome(ok = false, state = state, error = guardError)

        val hasUnscannedInRange =
            state.veins.any { vein ->
                !vein.scanned &&
                    !vein.isDepleted &&
                    vein.position.distanceTo(rover.position) <= FactoryConstants.ROVER_SCAN_RADIUS_M
            }
        if (!hasUnscannedInRange) {
            return ActionStartOutcome(
                ok = false,
                state = state,
                error = "No unscanned vein within ${FactoryConstants.ROVER_SCAN_RADIUS_M}m",
            )
        }

        val updatedRover =
            rover.copy(
                batteryWh = rover.batteryWh - TimedActionType.SCAN.energyCostWh,
                activeAction =
                    TimedActionState(
                        type = TimedActionType.SCAN,
                        remainingTicks = TimedActionType.SCAN.durationTicks,
                    ),
            )
        return ActionStartOutcome(ok = true, state = state.copy(rover = updatedRover))
    }

    fun startMine(state: HomesteadState): ActionStartOutcome {
        val rover = state.rover
        val guardError = commonActionGuard(rover.status, rover.activeAction, rover.batteryWh, TimedActionType.MINE)
        if (guardError != null) return ActionStartOutcome(ok = false, state = state, error = guardError)
        if (rover.cargo.isFull) {
            return ActionStartOutcome(ok = false, state = state, error = "Rover cargo is full")
        }

        val nearbyScanned =
            state.veins
                .filter { vein ->
                    vein.scanned &&
                        !vein.isDepleted &&
                        vein.position.distanceTo(rover.position) <= FactoryConstants.ROVER_INTERACT_RADIUS_M
                }.sortedBy { it.position.distanceTo(rover.position) }

        if (nearbyScanned.isEmpty()) {
            return ActionStartOutcome(
                ok = false,
                state = state,
                error = "No scanned non-depleted vein within ${FactoryConstants.ROVER_INTERACT_RADIUS_M}m",
            )
        }

        val currentOre = rover.cargo.item
        val targetVein =
            if (currentOre != null) {
                nearbyScanned.firstOrNull { it.oreType == currentOre }
                    ?: return ActionStartOutcome(
                        ok = false,
                        state = state,
                        error = "Cargo holds ${currentOre.id}; unload before mining a different ore",
                    )
            } else {
                nearbyScanned.first()
            }

        val updatedRover =
            rover.copy(
                batteryWh = rover.batteryWh - TimedActionType.MINE.energyCostWh,
                activeAction =
                    TimedActionState(
                        type = TimedActionType.MINE,
                        remainingTicks = TimedActionType.MINE.durationTicks,
                        targetVeinId = targetVein.id,
                    ),
            )
        return ActionStartOutcome(ok = true, state = state.copy(rover = updatedRover))
    }

    fun startUnload(state: HomesteadState): ActionStartOutcome {
        val rover = state.rover
        val guardError = commonActionGuard(rover.status, rover.activeAction, rover.batteryWh, TimedActionType.UNLOAD)
        if (guardError != null) return ActionStartOutcome(ok = false, state = state, error = guardError)

        if (rover.position.distanceTo(Vec2.ORIGIN) > FactoryConstants.ROVER_INTERACT_RADIUS_M) {
            return ActionStartOutcome(
                ok = false,
                state = state,
                error = "Rover must be within ${FactoryConstants.ROVER_INTERACT_RADIUS_M}m of base (0, 0) to unload",
            )
        }

        val cargoOre = rover.cargo.item
        if (cargoOre == null || rover.cargo.isEmpty) {
            return ActionStartOutcome(ok = false, state = state, error = "Cargo is empty")
        }

        if (state.storage.availableSpaceFor(cargoOre) <= 0) {
            return ActionStartOutcome(ok = false, state = state, error = "Base storage is full for ${cargoOre.id}")
        }

        val updatedRover =
            rover.copy(
                activeAction =
                    TimedActionState(
                        type = TimedActionType.UNLOAD,
                        remainingTicks = TimedActionType.UNLOAD.durationTicks,
                    ),
            )
        return ActionStartOutcome(ok = true, state = state.copy(rover = updatedRover))
    }

    fun canDispatchRescue(state: HomesteadState): Boolean =
        state.rover.status == RoverStatus.STRANDED &&
            state.grid.batteryWh >= FactoryConstants.RESCUE_COST_WH

    fun dispatchRescue(state: HomesteadState): ActionStartOutcome {
        if (state.rover.status != RoverStatus.STRANDED) {
            return ActionStartOutcome(ok = false, state = state, error = "Rover is not stranded")
        }
        if (state.grid.batteryWh < FactoryConstants.RESCUE_COST_WH) {
            return ActionStartOutcome(
                ok = false,
                state = state,
                error = "Base battery insufficient for rescue (requires ${FactoryConstants.RESCUE_COST_WH} Wh)",
            )
        }

        val nextGrid = state.grid.copy(batteryWh = state.grid.batteryWh - FactoryConstants.RESCUE_COST_WH)
        val nextRover =
            state.rover.copy(
                position = Vec2.ORIGIN,
                target = null,
                throttle = 0.0,
                batteryWh = FactoryConstants.RESCUE_INJECT_WH,
                status = RoverStatus.CHARGING,
                activeAction = null,
            )
        return ActionStartOutcome(
            ok = true,
            state = state.copy(grid = nextGrid, rover = nextRover),
        )
    }

    private fun commonActionGuard(
        status: RoverStatus,
        activeAction: TimedActionState?,
        batteryWh: Double,
        actionType: TimedActionType,
    ): String? =
        when {
            status == RoverStatus.STRANDED -> {
                "Rover is stranded"
            }

            activeAction != null -> {
                "Rover is already executing ${activeAction.type.id}"
            }

            batteryWh < actionType.energyCostWh -> {
                "Insufficient rover battery (requires ${actionType.energyCostWh} Wh)"
            }

            else -> {
                null
            }
        }
}
