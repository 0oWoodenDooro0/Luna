package luna.factory.lua

import luna.factory.domain.BaseGridState
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreType
import luna.factory.domain.OreVein
import luna.factory.domain.RoverState
import luna.factory.domain.SolarPanelState
import luna.factory.domain.TimedActionResult
import luna.factory.domain.Vec2
import luna.factory.sim.DayNightCycle
import luna.factory.sim.SimulationEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class OfficialScriptsEndToEndTest {
    private val fixedNow: Instant = Instant.parse("2026-01-05T08:00:00Z")

    @Test
    fun `official rover and solar panel example scripts run end-to-end across multiple ticks`() {
        // Exact official example script from docs/factory-game/machines/rover.md
        val roverScript =
            """
            while true do
              local slot = rover.cargo.getSlot()
              local bat = rover.battery.getLevel()

              if slot.count >= slot.max or bat < 18 then
                rover.nav.setTarget(0, 0)
                rover.nav.setThrottle(0.35)
                if rover.nav.distanceTo(0, 0) <= 5 then
                  rover.nav.setThrottle(0)
                  if slot.count > 0 then rover.cargo.unload() end
                end
              else
                rover.nav.setTarget(35, 25)
                rover.nav.setThrottle(0.6)
                if rover.nav.distanceTo(35, 25) <= 25 then
                  rover.scanner.scan()
                end
                if rover.nav.distanceTo(35, 25) <= 5 then
                  rover.nav.setThrottle(0)
                  rover.drill.mine()
                end
              end
            end
            """.trimIndent()

        // Exact official example script from docs/factory-game/machines/solar-panel.md
        val solarScript =
            """
            while true do
              local sun = solar.sensor.getSunAngle()
              if sun ~= nil then
                solar.panel.setAngle(sun)
              else
                solar.panel.setAngle(15)
              end
            end
            """.trimIndent()

        val targetVein =
            OreVein(
                id = "vein-1",
                position = Vec2(35.0, 25.0),
                oreType = OreType.IRON,
                remaining = 30,
                maxReserves = 30,
                scanned = false,
            )
        val initialState =
            HomesteadState(
                id = HomesteadId("guild-1", "user-1"),
                gameMinutes = 0.0,
                rover = RoverState(position = Vec2.ORIGIN, batteryWh = 50.0),
                solarPanels = listOf(SolarPanelState(id = "solar-panel-1", firmware = solarScript)),
                grid = BaseGridState(batteryCount = 1, batteryWh = 50.0),
                veins = listOf(targetVein),
            )

        val ctx = MachineExecutionContext(initialState, fixedNow)
        MachineLuaRuntime(FactoryConstants.ROVER_MACHINE_ID, MachineKind.ROVER, roverScript).use { roverRuntime ->
            MachineLuaRuntime("solar-panel-1", MachineKind.SOLAR_PANEL, solarScript).use { solarRuntime ->
                var pendingRoverAction: TimedActionResult? = null
                var sawNightReset = false

                // Simulate 200 ticks (16.67 game minutes: covers full day + night transition + full mine/unload cycle)
                repeat(200) {
                    solarRuntime.step(ctx)
                    assertNull(solarRuntime.lastError, "Solar script errored: ${solarRuntime.lastError}")

                    roverRuntime.step(ctx, pendingRoverAction)
                    pendingRoverAction = null
                    assertNull(roverRuntime.lastError, "Rover script errored: ${roverRuntime.lastError}")

                    val sun = DayNightCycle.sunAngleDegrees(ctx.state.gameMinutes)
                    val panelAngle =
                        ctx.state.solarPanels
                            .first()
                            .angleDegrees
                    if (sun != null) {
                        assertEquals(sun, panelAngle, 1e-6, "Solar panel should track sun angle during day")
                    } else if (panelAngle == 15.0) {
                        sawNightReset = true
                    }

                    val stepResult = SimulationEngine.stepTick(ctx.state)
                    ctx.state = stepResult.state
                    pendingRoverAction = stepResult.completedAction
                }

                assertTrue(
                    ctx.state.veins
                        .first()
                        .scanned,
                    "Rover script should have scanned the vein at (35, 25)",
                )
                assertTrue(
                    ctx.state.storage.countOf(OreType.IRON) > 0,
                    "Rover script should have mined and unloaded iron ore into base storage",
                )
                assertTrue(sawNightReset, "Solar panel script should reset angle to 15 degrees at night")
            }
        }
    }
}
