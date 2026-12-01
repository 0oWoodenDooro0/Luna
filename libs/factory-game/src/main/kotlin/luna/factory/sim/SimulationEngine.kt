package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreVein
import luna.factory.domain.RoverState
import luna.factory.domain.RoverStatus
import luna.factory.domain.TimedActionResult
import luna.factory.domain.TimedActionState
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2
import kotlin.math.min

/** Result of advancing one simulation tick, including any completed Timed Hardware Actions. */
data class TickStepResult(
    val state: HomesteadState,
    val completedAction: TimedActionResult? = null,
    val completedStationAction: TimedActionResult? = null,
    val autoRescanTriggered: Boolean = false,
)

/** Pure deterministic simulation engine for Factory Game homesteads. */
object SimulationEngine {
    fun whPerMeter(throttle: Double): Double {
        val t = throttle.coerceIn(0.0, 1.0)
        return FactoryConstants.ROVER_BASE_WH_PER_M * (1.0 + FactoryConstants.ROVER_K_DRAG * t * t)
    }

    fun speedMPerMin(throttle: Double): Double = FactoryConstants.ROVER_V_MAX_M_PER_MIN * throttle.coerceIn(0.0, 1.0)

    fun totalSolarOutputWhPerMin(state: HomesteadState): Double {
        val sunAngle = DayNightCycle.sunAngleDegrees(state.gameMinutes)
        return state.solarPanels.sumOf { DayNightCycle.solarOutputWhPerMin(it.angleDegrees, sunAngle) }
    }

    fun netGridFlowWhPerMin(state: HomesteadState): Double = totalSolarOutputWhPerMin(state) - FactoryConstants.BASE_IDLE_DRAIN_WH_PER_MIN

    fun chargerTransferRateWhPerMin(state: HomesteadState): Double {
        val rover = state.rover
        if (rover.status == RoverStatus.STRANDED) return 0.0
        if (rover.position.distanceTo(Vec2.ORIGIN) > FactoryConstants.CHARGER_RADIUS_M) return 0.0
        if (rover.batteryWh >= FactoryConstants.ROVER_BATTERY_CAPACITY_WH) return 0.0
        if (state.grid.batteryWh <= 0.0) return 0.0
        return FactoryConstants.CHARGER_MAX_RATE_WH_PER_MIN
    }

    fun setRoverTarget(
        state: HomesteadState,
        x: Double,
        y: Double,
    ): HomesteadState {
        val clamped =
            Vec2(
                x.coerceIn(FactoryConstants.MAP_MIN, FactoryConstants.MAP_MAX),
                y.coerceIn(FactoryConstants.MAP_MIN, FactoryConstants.MAP_MAX),
            )
        return state.copy(rover = state.rover.copy(target = clamped))
    }

    fun setRoverThrottle(
        state: HomesteadState,
        throttle: Double,
    ): HomesteadState {
        if (state.rover.status == RoverStatus.STRANDED) return state
        val clamped = throttle.coerceIn(0.0, 1.0)
        return state.copy(rover = state.rover.copy(throttle = clamped))
    }

    fun setSolarPanelAngle(
        state: HomesteadState,
        panelId: String,
        degrees: Double,
    ): HomesteadState {
        val clamped = degrees.coerceIn(FactoryConstants.SOLAR_MIN_ANGLE_DEG, FactoryConstants.SOLAR_MAX_ANGLE_DEG)
        val updatedPanels =
            state.solarPanels.map { panel ->
                if (panel.id == panelId) panel.copy(angleDegrees = clamped) else panel
            }
        return state.copy(solarPanels = updatedPanels)
    }

    fun stepTick(
        state: HomesteadState,
        dtMinutes: Double = FactoryConstants.TICK_MINUTES,
    ): TickStepResult {
        // 1. Solar generation & base idle drain
        val solarOutput = totalSolarOutputWhPerMin(state)
        val netFlow = solarOutput - FactoryConstants.BASE_IDLE_DRAIN_WH_PER_MIN
        var baseBatteryWh = (state.grid.batteryWh + netFlow * dtMinutes).coerceIn(0.0, state.grid.capacityWh)

        // 2. Rover timed action OR movement
        var rover = state.rover
        var veins = state.veins
        var storage = state.storage
        var completedAction: TimedActionResult? = null

        val activeAction = rover.activeAction
        if (activeAction != null) {
            val nextTicks = activeAction.remainingTicks - 1
            if (nextTicks <= 0) {
                val resolved = resolveCompletedAction(rover, activeAction, veins, storage)
                rover = resolved.rover
                veins = resolved.veins
                storage = resolved.storage
                completedAction = resolved.result
            } else {
                rover = rover.copy(activeAction = activeAction.copy(remainingTicks = nextTicks))
            }
        } else {
            rover = advanceRoverMovement(rover, dtMinutes)
        }

        // 3. Explicit Charging Station action (passive auto-charging removed per ADR 0033)
        var station = state.station
        var completedStationAction: TimedActionResult? = null
        val stationAction = station.activeAction
        if (stationAction != null) {
            val nextTicks = stationAction.remainingTicks - 1
            if (nextTicks <= 0) {
                val resolvedCharge = resolveStationCharge(rover, baseBatteryWh, dtMinutes)
                rover = resolvedCharge.rover
                baseBatteryWh = resolvedCharge.baseBatteryWh
                station = station.copy(activeAction = null)
                completedStationAction = resolvedCharge.result
            } else {
                station = station.copy(activeAction = stationAction.copy(remainingTicks = nextTicks))
            }
        }

        if (rover.activeAction == null && rover.batteryWh <= 0.0 && rover.status != RoverStatus.STRANDED) {
            rover =
                rover.copy(
                    batteryWh = 0.0,
                    throttle = 0.0,
                    target = null,
                    status = RoverStatus.STRANDED,
                )
        }

        val nextGameMinutes = state.gameMinutes + dtMinutes
        var nextState =
            state.copy(
                gameMinutes = nextGameMinutes,
                rover = rover,
                station = station,
                grid = state.grid.copy(batteryWh = baseBatteryWh),
                storage = storage,
                veins = veins,
            )

        // 4. Automatic 1-game-week (140 min) Sector Rescan
        var autoRescanTriggered = false
        if (nextGameMinutes - nextState.lastRescanGameMinutes >= FactoryConstants.SECTOR_RESCAN_INTERVAL_MINUTES) {
            nextState = SectorRescanProcessor.performRescan(nextState)
            autoRescanTriggered = true
        }

        return TickStepResult(
            state = nextState,
            completedAction = completedAction,
            completedStationAction = completedStationAction,
            autoRescanTriggered = autoRescanTriggered,
        )
    }

    private fun advanceRoverMovement(
        rover: RoverState,
        dtMinutes: Double,
    ): RoverState {
        if (rover.status == RoverStatus.STRANDED) return rover
        val target = rover.target ?: return rover
        val throttle = rover.throttle.coerceIn(0.0, 1.0)
        if (throttle <= 0.0) return rover

        val dist = rover.position.distanceTo(target)
        if (dist <= 1e-9) return rover

        val maxDist = speedMPerMin(throttle) * dtMinutes
        val stepDist = min(dist, maxDist)
        val energyPerMeter = whPerMeter(throttle)
        val neededWh = stepDist * energyPerMeter

        val dx = (target.x - rover.position.x) / dist
        val dy = (target.y - rover.position.y) / dist

        return if (neededWh >= rover.batteryWh - 1e-9 && rover.batteryWh > 0.0) {
            val actualDist = min(stepDist, rover.batteryWh / energyPerMeter)
            val newPos = Vec2(rover.position.x + dx * actualDist, rover.position.y + dy * actualDist)
            rover.copy(
                position = newPos,
                batteryWh = 0.0,
                throttle = 0.0,
                target = null,
                status = RoverStatus.STRANDED,
                activeAction = null,
            )
        } else if (rover.batteryWh <= 0.0) {
            rover.copy(
                batteryWh = 0.0,
                throttle = 0.0,
                target = null,
                status = RoverStatus.STRANDED,
                activeAction = null,
            )
        } else {
            val newPos =
                if (stepDist >= dist - 1e-9) {
                    target
                } else {
                    Vec2(rover.position.x + dx * stepDist, rover.position.y + dy * stepDist)
                }
            rover.copy(
                position = newPos,
                batteryWh = rover.batteryWh - neededWh,
            )
        }
    }

    private data class ResolvedCharge(
        val rover: RoverState,
        val baseBatteryWh: Double,
        val result: TimedActionResult.ChargeCompleted,
    )

    private fun resolveStationCharge(
        rover: RoverState,
        baseBatteryWh: Double,
        dtMinutes: Double,
    ): ResolvedCharge =
        when {
            rover.status == RoverStatus.STRANDED -> {
                ResolvedCharge(
                    rover = rover,
                    baseBatteryWh = baseBatteryWh,
                    result = TimedActionResult.ChargeCompleted(status = "rover_stranded"),
                )
            }

            rover.position.distanceTo(Vec2.ORIGIN) > FactoryConstants.CHARGER_RADIUS_M -> {
                ResolvedCharge(
                    rover = rover,
                    baseBatteryWh = baseBatteryWh,
                    result = TimedActionResult.ChargeCompleted(status = "no_rover_in_range"),
                )
            }

            rover.batteryWh >= FactoryConstants.ROVER_BATTERY_CAPACITY_WH - 1e-9 -> {
                ResolvedCharge(
                    rover = rover,
                    baseBatteryWh = baseBatteryWh,
                    result = TimedActionResult.ChargeCompleted(status = "rover_full"),
                )
            }

            baseBatteryWh <= 0.0 -> {
                ResolvedCharge(
                    rover = rover,
                    baseBatteryWh = baseBatteryWh,
                    result = TimedActionResult.ChargeCompleted(status = "low_grid_battery"),
                )
            }

            else -> {
                val deficit = (FactoryConstants.ROVER_BATTERY_CAPACITY_WH - rover.batteryWh).coerceAtLeast(0.0)
                val maxTransfer = FactoryConstants.CHARGER_MAX_RATE_WH_PER_MIN * dtMinutes
                val transfer = min(deficit, min(maxTransfer, baseBatteryWh))
                val nextBaseBattery = baseBatteryWh - transfer
                val nextRoverBattery =
                    (rover.batteryWh + transfer).coerceAtMost(FactoryConstants.ROVER_BATTERY_CAPACITY_WH)
                ResolvedCharge(
                    rover = rover.copy(batteryWh = nextRoverBattery, status = RoverStatus.RUNNING),
                    baseBatteryWh = nextBaseBattery,
                    result = TimedActionResult.ChargeCompleted(status = ActionStartOutcome.STATUS_OK, transferred = transfer),
                )
            }
        }

    private data class ResolvedAction(
        val rover: RoverState,
        val veins: List<OreVein>,
        val storage: luna.factory.domain.BaseStorage,
        val result: TimedActionResult,
    )

    private fun resolveCompletedAction(
        rover: RoverState,
        action: TimedActionState,
        veins: List<OreVein>,
        storage: luna.factory.domain.BaseStorage,
    ): ResolvedAction =
        when (action.type) {
            TimedActionType.SCAN -> {
                val newlyRevealed = mutableListOf<OreVein>()
                val updatedVeins =
                    veins.map { vein ->
                        if (!vein.scanned &&
                            vein.position.distanceTo(rover.position) <= FactoryConstants.ROVER_SCAN_RADIUS_M
                        ) {
                            val revealed = vein.copy(scanned = true)
                            newlyRevealed.add(revealed)
                            revealed
                        } else {
                            vein
                        }
                    }
                ResolvedAction(
                    rover = rover.copy(activeAction = null),
                    veins = updatedVeins,
                    storage = storage,
                    result = TimedActionResult.ScanCompleted(status = ActionStartOutcome.STATUS_OK, revealed = newlyRevealed),
                )
            }

            TimedActionType.MINE -> {
                val veinId = action.targetVeinId
                val vein = veins.firstOrNull { it.id == veinId && it.scanned && !it.isDepleted }
                if (vein == null) {
                    ResolvedAction(
                        rover = rover.copy(activeAction = null),
                        veins = veins,
                        storage = storage,
                        result = TimedActionResult.MineCompleted(status = "no_vein"),
                    )
                } else {
                    val freeCargo = rover.cargo.freeSpace
                    val mined = min(FactoryConstants.ROVER_MINE_YIELD, min(vein.remaining, freeCargo))
                    val updatedVeins =
                        veins.map { v ->
                            if (v.id == vein.id) v.copy(remaining = v.remaining - mined) else v
                        }
                    val updatedCargo =
                        if (mined > 0) {
                            rover.cargo.copy(item = vein.oreType, count = rover.cargo.count + mined)
                        } else {
                            rover.cargo
                        }
                    ResolvedAction(
                        rover = rover.copy(cargo = updatedCargo, activeAction = null),
                        veins = updatedVeins,
                        storage = storage,
                        result = TimedActionResult.MineCompleted(status = ActionStartOutcome.STATUS_OK, item = vein.oreType, mined = mined),
                    )
                }
            }

            TimedActionType.UNLOAD -> {
                val cargoItem = rover.cargo.item
                val cargoCount = rover.cargo.count
                if (cargoItem == null || cargoCount <= 0) {
                    ResolvedAction(
                        rover = rover.copy(activeAction = null),
                        veins = veins,
                        storage = storage,
                        result = TimedActionResult.UnloadCompleted(status = "cargo_empty"),
                    )
                } else {
                    val (nextStorage, deposited) = StorageProcessor.deposit(storage, cargoItem, cargoCount)
                    val remainingCargo = cargoCount - deposited
                    val nextCargo =
                        if (remainingCargo <= 0) {
                            rover.cargo.copy(item = null, count = 0)
                        } else {
                            rover.cargo.copy(count = remainingCargo)
                        }
                    ResolvedAction(
                        rover = rover.copy(cargo = nextCargo, activeAction = null),
                        veins = veins,
                        storage = nextStorage,
                        result =
                            if (deposited > 0) {
                                TimedActionResult.UnloadCompleted(status = ActionStartOutcome.STATUS_OK, unloaded = deposited)
                            } else {
                                TimedActionResult.UnloadCompleted(status = "storage_full")
                            },
                    )
                }
            }

            TimedActionType.CHARGE -> {
                error("TimedActionType.CHARGE must be resolved via station.activeAction")
            }
        }
}
