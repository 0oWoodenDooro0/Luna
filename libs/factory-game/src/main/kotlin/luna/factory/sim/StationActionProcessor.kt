package luna.factory.sim

import luna.factory.domain.ActionStatus
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.RoverState
import luna.factory.domain.RoverStatus
import luna.factory.domain.TimedActionState
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2

/** Immediate precondition validation & initiation for Station hardware actions (charge, rescue). */
object StationActionProcessor {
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
}
