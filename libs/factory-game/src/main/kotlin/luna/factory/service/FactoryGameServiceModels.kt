package luna.factory.service

import luna.factory.domain.HomesteadState
import luna.factory.domain.WeeklyExchangeDemand
import luna.factory.lua.MachineExecutionState
import luna.factory.lua.MachineKind

/** Outcome of `FactoryGameService.startHomestead`. */
data class StartHomesteadOutcome(
    val state: HomesteadState,
    val created: Boolean,
)

/** Outcome of `FactoryGameService.updateFirmware`. */
data class FirmwareUpdateOutcome(
    val ok: Boolean,
    val machineId: String,
    val error: String? = null,
)

/** Runtime health & execution telemetry for one programmable machine. */
data class MachineRuntimeStatus(
    val machineId: String,
    val kind: MachineKind,
    val status: MachineExecutionState,
    val lastError: String? = null,
    val firmwareLength: Int = 0,
)

/** Read-only dashboard snapshot assembled for Discord `/factory dashboard` rendering. */
data class DashboardSnapshot(
    val state: HomesteadState,
    val dayNumber: Int,
    val cycleMinute: Double,
    val isDay: Boolean,
    val sunAngleDegrees: Double?,
    val totalSolarOutputWhPerMin: Double,
    val netGridFlowWhPerMin: Double,
    val chargerTransferRateWhPerMin: Double,
    val canDispatchRescue: Boolean,
    val weeklyDemand: WeeklyExchangeDemand,
    val machines: List<MachineRuntimeStatus>,
)
