package luna.factory

import dev.kord.rest.builder.message.EmbedBuilder
import luna.factory.domain.BaseGridState
import luna.factory.domain.BaseStorage
import luna.factory.domain.CargoSlot
import luna.factory.domain.HomesteadId
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreType
import luna.factory.domain.OreVein
import luna.factory.domain.RoverState
import luna.factory.domain.RoverStatus
import luna.factory.domain.SolarPanelState
import luna.factory.domain.StorageSlot
import luna.factory.domain.TimedActionState
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2
import luna.factory.domain.WeeklyExchangeDemand
import luna.factory.lua.MachineExecutionState
import luna.factory.lua.MachineKind
import luna.factory.service.DashboardSnapshot
import luna.factory.service.FirmwareUpdateOutcome
import luna.factory.service.MachineRuntimeStatus
import luna.factory.service.StartHomesteadOutcome
import luna.factory.sim.ActionStartOutcome
import luna.factory.sim.PurchaseOutcome
import luna.factory.sim.RescanOutcome
import luna.factory.sim.TradeOutcome
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FactoryDashboardFormatterTest {
    @Test
    fun `dashboard embed renders day-night, grid flow, rover telemetry, machines, storage, and weekly prices`() {
        val state =
            HomesteadState(
                id = HomesteadId("g1", "u1"),
                gameMinutes = 4.5,
                credits = 150L,
                rover =
                    RoverState(
                        position = Vec2(12.5, -8.0),
                        batteryWh = 34.2,
                        status = RoverStatus.RUNNING,
                        cargo = CargoSlot(item = OreType.IRON, count = 4),
                        activeAction = TimedActionState(TimedActionType.MINE, remainingTicks = 2, targetVeinId = "v1"),
                    ),
                solarPanels = listOf(SolarPanelState(id = "solar-panel-1", angleDegrees = 60.0)),
                grid = BaseGridState(batteryCount = 2, batteryWh = 95.0),
                storage =
                    BaseStorage(
                        List(20) { idx ->
                            if (idx == 0) StorageSlot(OreType.IRON, 6) else StorageSlot()
                        },
                    ),
                veins =
                    listOf(
                        OreVein("v1", Vec2(12.0, -8.0), OreType.IRON, remaining = 20, maxReserves = 30, scanned = true),
                        OreVein("v2", Vec2(40.0, 20.0), OreType.COPPER, remaining = 0, maxReserves = 25, scanned = true),
                    ),
            )
        val snapshot =
            DashboardSnapshot(
                state = state,
                dayNumber = 1,
                cycleMinute = 4.5,
                isDay = true,
                sunAngleDegrees = 75.0,
                totalSolarOutputWhPerMin = 12.4,
                netGridFlowWhPerMin = 10.4,
                chargerTransferRateWhPerMin = 0.0,
                canDispatchRescue = false,
                weeklyDemand = WeeklyExchangeDemand("g1", 202648L, mapOf(OreType.IRON to 22L, OreType.COPPER to 18L, OreType.QUARTZ to 40L)),
                machines =
                    listOf(
                        MachineRuntimeStatus("rover", MachineKind.ROVER, MachineExecutionState.WAITING_ACTION, null, 120),
                        MachineRuntimeStatus("solar-panel-1", MachineKind.SOLAR_PANEL, MachineExecutionState.ERROR, "line 3: bad arg", 45),
                    ),
            )

        val embed = EmbedBuilder()
        FactoryDashboardFormatter.populateDashboardEmbed(embed, snapshot)
        val request = embed.toRequest()

        assertTrue(request.title.value?.contains("Factory") == true, "Embed title should mention Factory")
        val allText =
            buildString {
                append(request.description.value.orEmpty())
                request.fields.value.orEmpty().forEach { field ->
                    append('\n').append(field.name).append('\n').append(field.value)
                }
            }
        assertTrue(allText.contains("150"), "Embed should show credits")
        assertTrue(allText.contains("75.0"), "Embed should show sun angle")
        assertTrue(allText.contains("95.0"), "Embed should show base battery Wh")
        assertTrue(allText.contains("12.5"), "Embed should show rover X position")
        assertTrue(allText.contains("solar-panel-1"), "Embed should show solar-panel-1 status")
        assertTrue(allText.contains("line 3: bad arg"), "Embed should show firmware error")
        assertTrue(allText.contains("Iron"), "Embed should show storage/weekly exchange ore")
        assertTrue(allText.contains("22"), "Embed should show weekly exchange price")
    }

    @Test
    fun `outcome formatters produce clear messages within discord 2000 char limit`() {
        val state = HomesteadState(HomesteadId("g1", "u1"), credits = 80L)
        val startNew = FactoryDashboardFormatter.formatStartOutcome(StartHomesteadOutcome(state, created = true))
        val startExisting = FactoryDashboardFormatter.formatStartOutcome(StartHomesteadOutcome(state, created = false))
        assertTrue(startNew.contains("已建立"), "New homestead message should indicate creation")
        assertTrue(startExisting.contains("已存在"), "Existing homestead message should indicate already exists")

        val tradeFail = FactoryDashboardFormatter.formatTradeOutcome(TradeOutcome(ok = false, state = state, error = "Not in demand"))
        assertTrue(tradeFail.contains("Not in demand"), "Trade failure should surface error")

        val buyOk = FactoryDashboardFormatter.formatPurchaseOutcome(PurchaseOutcome(ok = true, state = state, createdMachineId = "solar-panel-2"))
        assertTrue(buyOk.contains("solar-panel-2"), "Purchase success should show created machine ID")

        val rescueFail = FactoryDashboardFormatter.formatRescueOutcome(ActionStartOutcome(ok = false, state = state, error = "Rover not stranded"))
        assertTrue(rescueFail.contains("Rover not stranded"), "Rescue failure should surface error")

        val rescanOk = FactoryDashboardFormatter.formatRescanOutcome(RescanOutcome(ok = true, state = state, prunedCount = 12, addedCount = 12))
        assertTrue(rescanOk.contains("12"), "Rescan success should report added veins")

        val fwFail = FactoryDashboardFormatter.formatFirmwareOutcome(FirmwareUpdateOutcome(ok = false, machineId = "rover", error = "line 2: syntax error"))
        assertTrue(fwFail.contains("line 2: syntax error"), "Firmware failure should surface syntax error")
        assertEquals(true, fwFail.length <= FactoryDashboardFormatter.DISCORD_MESSAGE_LIMIT, "Message must stay under 2000 chars")
    }
}
