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
import luna.factory.domain.WeeklyExchangeOrder
import luna.factory.lua.MachineExecutionState
import luna.factory.lua.MachineKind
import luna.factory.service.DashboardSnapshot
import luna.factory.service.FirmwareUpdateOutcome
import luna.factory.service.MachineRuntimeStatus
import luna.factory.service.StartHomesteadOutcome
import luna.factory.sim.PurchaseOutcome
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FactoryDashboardFormatterTest {
    @Test
    fun `dashboard embed renders emoji-free template, rover telemetry, machines, storage, and 6 weekly orders`() {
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
        val orders =
            listOf(
                WeeklyExchangeOrder(1, OreType.IRON, 15, 260L),
                WeeklyExchangeOrder(2, OreType.COPPER, 10, 210L),
                WeeklyExchangeOrder(3, OreType.COAL, 20, 300L),
                WeeklyExchangeOrder(4, OreType.QUARTZ, 8, 290L),
                WeeklyExchangeOrder(5, OreType.IRON, 25, 410L),
                WeeklyExchangeOrder(6, OreType.COPPER, 12, 240L),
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
                canDispatchRescue = true,
                weeklyDemand = WeeklyExchangeDemand("g1", 202648L, orders),
                machines =
                    listOf(
                        MachineRuntimeStatus("rover", MachineKind.ROVER, MachineExecutionState.WAITING_ACTION, null, 120),
                        MachineRuntimeStatus("solar-panel-1", MachineKind.SOLAR_PANEL, MachineExecutionState.ERROR, "line 3: bad arg", 45),
                    ),
            )

        val embed = EmbedBuilder()
        FactoryDashboardFormatter.populateDashboardEmbed(embed, snapshot)
        val request = embed.toRequest()

        assertEquals("Factory Game 基地儀表板", request.title.value)
        assertNull(request.footer.value, "Dashboard embed should omit footer")

        val fields = request.fields.value.orEmpty()
        assertEquals(
            listOf("基地電網與儲能", "探測車遙測 (rover)", "機器與韌體狀態", "基地倉庫 & 礦脈", "本週交易所 (Week 202648)"),
            fields.map { it.name },
        )

        val allText =
            buildString {
                append(request.description.value.orEmpty())
                fields.forEach { field ->
                    append('\n').append(field.name).append('\n').append(field.value)
                }
            }
        assertTrue(allText.contains("信用點數：**150 Cr**"), "Embed should show emoji-free credits")
        assertTrue(allText.contains("白天（太陽角度 75.0°）"), "Embed should show emoji-free day phase")
        assertTrue(allText.contains("95.0"), "Embed should show base battery Wh")
        assertTrue(allText.contains("12.5"), "Embed should show rover X position")
        assertFalse(allText.contains("可呼叫救援"), "Embed must not show manual rescue prompt")
        assertTrue(allText.contains("`rover` WAITING (120 chars)"), "Embed should show emoji-free WAITING badge")
        assertTrue(allText.contains("`solar-panel-1` ERROR (45 chars · 角度 60.0°) — `line 3: bad arg`"), "Embed should show solar-panel-1 error")
        assertTrue(allText.contains("#1 Iron Ore × 15 → **260 Cr**"), "Embed should show weekly order #1")
        assertTrue(allText.contains("#6 Copper Ore × 12 → **240 Cr**"), "Embed should show weekly order #6")
    }

    @Test
    fun `outcome formatters produce clear messages within discord 2000 char limit`() {
        val state = HomesteadState(HomesteadId("g1", "u1"), credits = 80L)
        val startNew = FactoryDashboardFormatter.formatStartOutcome(StartHomesteadOutcome(state, created = true))
        val startExisting = FactoryDashboardFormatter.formatStartOutcome(StartHomesteadOutcome(state, created = false))
        assertTrue(startNew.contains("已建立"), "New homestead message should indicate creation")
        assertTrue(startExisting.contains("已存在"), "Existing homestead message should indicate already exists")

        val buyOk = FactoryDashboardFormatter.formatPurchaseOutcome(PurchaseOutcome(ok = true, state = state, createdMachineId = "solar-panel-2"))
        assertTrue(buyOk.contains("solar-panel-2"), "Purchase success should show created machine ID")

        val fwFail = FactoryDashboardFormatter.formatFirmwareOutcome(FirmwareUpdateOutcome(ok = false, machineId = "rover", error = "line 2: syntax error"))
        assertTrue(fwFail.contains("line 2: syntax error"), "Firmware failure should surface syntax error")
        assertEquals(true, fwFail.length <= FactoryDashboardFormatter.DISCORD_MESSAGE_LIMIT, "Message must stay under 2000 chars")
    }
}
