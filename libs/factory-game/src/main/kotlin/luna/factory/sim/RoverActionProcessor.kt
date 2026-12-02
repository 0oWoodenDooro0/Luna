package luna.factory.sim

import luna.factory.domain.ActionStatus
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.RoverState
import luna.factory.domain.RoverStatus
import luna.factory.domain.TimedActionState
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2

/** Outcome of starting a Timed Hardware Action or dispatching the Rescue Drone. */
data class ActionStartOutcome(
    val status: ActionStatus,
    val state: HomesteadState,
) {
    val ok: Boolean get() = status == ActionStatus.OK
}

/** Immediate precondition validation & initiation for Rover and Station hardware actions. */
object RoverActionProcessor {
    fun startScan(state: HomesteadState): ActionStartOutcome {
        val rover = state.rover
        val guardStatus = commonActionGuard(rover.status, rover.activeAction, rover.batteryWh, TimedActionType.SCAN)
        if (guardStatus != null) return ActionStartOutcome(status = guardStatus, state = state)

        val hasUnscannedInRange =
            state.veins.any { vein ->
                !vein.scanned &&
                    !vein.isDepleted &&
                    vein.position.distanceTo(rover.position) <= FactoryConstants.ROVER_SCAN_RADIUS_M
            }
        if (!hasUnscannedInRange) {
            return ActionStartOutcome(status = ActionStatus.NO_VEIN, state = state)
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
        return ActionStartOutcome(status = ActionStatus.OK, state = state.copy(rover = updatedRover))
    }

    fun startMine(state: HomesteadState): ActionStartOutcome {
        val rover = state.rover
        val guardStatus = commonActionGuard(rover.status, rover.activeAction, rover.batteryWh, TimedActionType.MINE)
        if (guardStatus != null) return ActionStartOutcome(status = guardStatus, state = state)
        if (rover.cargo.isFull) {
            return ActionStartOutcome(status = ActionStatus.CARGO_FULL, state = state)
        }

        val nearbyVeins =
            state.veins
                .filter { vein ->
                    !vein.isDepleted &&
                        vein.position.distanceTo(rover.position) <= FactoryConstants.ROVER_INTERACT_RADIUS_M
                }.sortedBy { it.position.distanceTo(rover.position) }

        if (nearbyVeins.isEmpty()) {
            return ActionStartOutcome(status = ActionStatus.NO_VEIN, state = state)
        }

        val nearbyScanned = nearbyVeins.filter { it.scanned }
        if (nearbyScanned.isEmpty()) {
            return ActionStartOutcome(status = ActionStatus.VEIN_UNSCANNED, state = state)
        }

        val currentOre = rover.cargo.item
        val targetVein =
            if (currentOre != null) {
                nearbyScanned.firstOrNull { it.oreType == currentOre }
                    ?: return ActionStartOutcome(status = ActionStatus.CARGO_MISMATCH, state = state)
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
        return ActionStartOutcome(status = ActionStatus.OK, state = state.copy(rover = updatedRover))
    }

    fun startUnload(state: HomesteadState): ActionStartOutcome {
        val rover = state.rover
        val guardStatus = commonActionGuard(rover.status, rover.activeAction, rover.batteryWh, TimedActionType.UNLOAD)
        if (guardStatus != null) return ActionStartOutcome(status = guardStatus, state = state)

        if (rover.position.distanceTo(Vec2.ORIGIN) > FactoryConstants.ROVER_INTERACT_RADIUS_M) {
            return ActionStartOutcome(status = ActionStatus.OUT_OF_RANGE, state = state)
        }

        val cargoOre = rover.cargo.item
        if (cargoOre == null || rover.cargo.isEmpty) {
            return ActionStartOutcome(status = ActionStatus.CARGO_EMPTY, state = state)
        }

        if (state.storage.availableSpaceFor(cargoOre) <= 0) {
            return ActionStartOutcome(status = ActionStatus.STORAGE_FULL, state = state)
        }

        val updatedRover =
            rover.copy(
                activeAction =
                    TimedActionState(
                        type = TimedActionType.UNLOAD,
                        remainingTicks = TimedActionType.UNLOAD.durationTicks,
                    ),
            )
        return ActionStartOutcome(status = ActionStatus.OK, state = state.copy(rover = updatedRover))
    }

    fun chargePreconditionFailure(
        rover: RoverState,
        baseBatteryWh: Double,
    ): ActionStatus? =
        when {
            rover.status == RoverStatus.STRANDED -> ActionStatus.ROVER_STRANDED
            rover.position.distanceTo(Vec2.ORIGIN) > FactoryConstants.CHARGER_RADIUS_M -> ActionStatus.NO_ROVER_IN_RANGE
            rover.batteryWh >= FactoryConstants.ROVER_BATTERY_CAPACITY_WH - 1e-9 -> ActionStatus.ROVER_FULL
            baseBatteryWh <= 0.0 -> ActionStatus.LOW_GRID_BATTERY
            else -> null
        }

    fun startCharge(state: HomesteadState): ActionStartOutcome {
        if (state.station.activeAction != null) {
            return ActionStartOutcome(status = ActionStatus.BUSY, state = state)
        }
        val failure = chargePreconditionFailure(state.rover, state.grid.batteryWh)
        if (failure != null) {
            return ActionStartOutcome(status = failure, state = state)
        }

        val updatedStation =
            state.station.copy(
                activeAction =
                    TimedActionState(
                        type = TimedActionType.CHARGE,
                        remainingTicks = TimedActionType.CHARGE.durationTicks,
                    ),
            )
        return ActionStartOutcome(
            status = ActionStatus.OK,
            state = state.copy(station = updatedStation),
        )
    }

    fun dispatchRescue(state: HomesteadState): ActionStartOutcome {
        if (state.rover.status != RoverStatus.STRANDED) {
            return ActionStartOutcome(status = ActionStatus.ROVER_NOT_STRANDED, state = state)
        }
        if (state.grid.batteryWh < FactoryConstants.RESCUE_COST_WH) {
            return ActionStartOutcome(status = ActionStatus.LOW_GRID_BATTERY, state = state)
        }

        val nextGrid = state.grid.copy(batteryWh = state.grid.batteryWh - FactoryConstants.RESCUE_COST_WH)
        val nextRover =
            state.rover.copy(
                position = Vec2.ORIGIN,
                target = null,
                throttle = 0.0,
                batteryWh = FactoryConstants.RESCUE_INJECT_WH,
                status = RoverStatus.RUNNING,
                activeAction = null,
            )
        return ActionStartOutcome(
            status = ActionStatus.OK,
            state = state.copy(grid = nextGrid, rover = nextRover),
        )
    }

    private fun commonActionGuard(
        status: RoverStatus,
        activeAction: TimedActionState?,
        batteryWh: Double,
        actionType: TimedActionType,
    ): ActionStatus? =
        when {
            status == RoverStatus.STRANDED -> ActionStatus.STRANDED
            activeAction != null -> ActionStatus.BUSY
            batteryWh < actionType.energyCostWh -> ActionStatus.LOW_BATTERY
            else -> null
        }
}
