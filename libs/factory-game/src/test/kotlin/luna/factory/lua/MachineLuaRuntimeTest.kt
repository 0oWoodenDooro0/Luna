package luna.factory.lua

import luna.factory.domain.BaseGridState
import luna.factory.domain.CargoSlot
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreType
import luna.factory.domain.OreVein
import luna.factory.domain.RoverState
import luna.factory.domain.RoverStatus
import luna.factory.domain.SolarPanelState
import luna.factory.domain.TimedActionResult
import luna.factory.domain.Vec2
import luna.factory.sim.SimulationEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class MachineLuaRuntimeTest {
    private val fixedNow: Instant = Instant.parse("2026-01-05T08:00:00Z")

    private fun testState(
        rover: RoverState = RoverState(),
        veins: List<OreVein> = emptyList(),
        grid: BaseGridState = BaseGridState(),
        credits: Long = 100L,
        solarPanels: List<SolarPanelState> = listOf(SolarPanelState(id = "solar-panel-1")),
    ): HomesteadState =
        HomesteadState(
            id = HomesteadId("guild-1", "user-1"),
            gameMinutes = 5.0,
            credits = credits,
            rover = rover,
            solarPanels = solarPanels,
            grid = grid,
            veins = veins,
        )

    @Test
    fun `preempts tight while true busy loop at instruction budget and marks throttled`() {
        val ctx = MachineExecutionContext(testState(), fixedNow)
        MachineLuaRuntime(
            machineId = FactoryConstants.ROVER_MACHINE_ID,
            kind = MachineKind.ROVER,
            firmware = "while true do end",
        ).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Throttled loop must not set an error: ${runtime.lastError}")
            assertEquals(MachineExecutionState.THROTTLED, runtime.status)

            // Continues running cleanly on subsequent ticks without crashing
            runtime.step(ctx)
            assertEquals(MachineExecutionState.THROTTLED, runtime.status)
        }
    }

    @Test
    fun `pcall cannot bypass instruction budget preemption`() {
        val ctx = MachineExecutionContext(testState(), fixedNow)
        MachineLuaRuntime(
            machineId = FactoryConstants.ROVER_MACHINE_ID,
            kind = MachineKind.ROVER,
            firmware = "while true do pcall(function() while true do end end) end",
        ).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Adversarial pcall busy loop must throttle, not error: ${runtime.lastError}")
            assertEquals(MachineExecutionState.THROTTLED, runtime.status)
        }
    }

    @Test
    fun `while true loop preserves local variables across preempted ticks`() {
        val ctx = MachineExecutionContext(testState(), fixedNow)
        val script =
            """
            local step = 1
            while true do
                rover.nav.setTarget(step, 0)
                if step < 2 then
                    step = 2
                end
            end
            """.trimIndent()
        MachineLuaRuntime(
            machineId = FactoryConstants.ROVER_MACHINE_ID,
            kind = MachineKind.ROVER,
            firmware = script,
        ).use { runtime ->
            runtime.step(ctx)
            assertEquals(MachineExecutionState.RUNNING, runtime.status)
            assertEquals(Vec2(2.0, 0.0), ctx.state.rover.target)

            runtime.step(ctx)
            assertEquals(MachineExecutionState.RUNNING, runtime.status)
            assertEquals(Vec2(2.0, 0.0), ctx.state.rover.target)
        }
    }

    @Test
    fun `isolates runtime error to failing machine without throwing`() {
        val ctx = MachineExecutionContext(testState(), fixedNow)
        MachineLuaRuntime(
            machineId = FactoryConstants.ROVER_MACHINE_ID,
            kind = MachineKind.ROVER,
            firmware = "local x = nil\nreturn x + 1",
        ).use { runtime ->
            runtime.step(ctx)
            assertEquals(MachineExecutionState.ERROR, runtime.status)
            assertNotNull(runtime.lastError, "Runtime error must record diagnostic message")
        }
    }

    @Test
    fun `timed hardware actions fail immediately without yielding on invalid preconditions`() {
        val state =
            testState(
                rover = RoverState(position = Vec2(50.0, 50.0), batteryWh = 50.0),
            )
        val ctx = MachineExecutionContext(state, fixedNow)
        val script =
            """
            local m = rover.drill.mine()
            local u = rover.cargo.unload()
            if m.status == "no_vein" and u.status == "out_of_range" and m.ok == nil and m.error == nil then
                rover.nav.setTarget(10, 20)
            end
            """.trimIndent()

        MachineLuaRuntime(
            machineId = FactoryConstants.ROVER_MACHINE_ID,
            kind = MachineKind.ROVER,
            firmware = script,
        ).use { runtime ->
            runtime.step(ctx)
            assertEquals(Vec2(10.0, 20.0), ctx.state.rover.target)
            assertEquals(50.0, ctx.state.rover.batteryWh, 1e-9)
            assertNull(ctx.state.rover.activeAction, "Invalid actions must not start activeAction")
        }
    }

    @Test
    fun `timed hardware actions yield transparently for scan 1 tick, mine 2 ticks, and unload 1 tick`() {
        val vein =
            OreVein(
                id = "vein-1",
                position = Vec2(3.0, 0.0),
                oreType = OreType.IRON,
                remaining = 20,
                maxReserves = 20,
                scanned = false,
            )
        val state = testState(rover = RoverState(position = Vec2.ORIGIN, batteryWh = 50.0), veins = listOf(vein))
        val ctx = MachineExecutionContext(state, fixedNow)
        val script =
            """
            local s = rover.scanner.scan()
            if s.status == "ok" and s.ok == nil and #s.revealed == 1 then
                local m = rover.drill.mine()
                if m.status == "ok" and m.mined == 4 and m.item == "iron" then
                    local u = rover.cargo.unload()
                    if u.status == "ok" and u.unloaded == 4 then
                        rover.nav.setTarget(42, 42)
                    end
                end
            end
            """.trimIndent()

        MachineLuaRuntime(
            machineId = FactoryConstants.ROVER_MACHINE_ID,
            kind = MachineKind.ROVER,
            firmware = script,
        ).use { runtime ->
            var pendingResult: TimedActionResult? = null

            // Tick 1: starts scan (1 tick), yields
            runtime.step(ctx, pendingResult)
            assertEquals(MachineExecutionState.WAITING_ACTION, runtime.status)
            assertNotNull(ctx.state.rover.activeAction, "Scan should be active")
            val tick1 = SimulationEngine.stepTick(ctx.state)
            ctx.state = tick1.state
            pendingResult = tick1.completedRoverAction
            assertTrue(pendingResult is TimedActionResult.ScanCompleted, "Scan should finish after 1 tick")

            // Tick 2: resumes scan, starts mine (2 ticks), yields
            runtime.step(ctx, pendingResult)
            pendingResult = null
            assertEquals(MachineExecutionState.WAITING_ACTION, runtime.status)
            val tick2 = SimulationEngine.stepTick(ctx.state)
            ctx.state = tick2.state
            assertNull(tick2.completedRoverAction, "Mine must still be in progress after 1 tick")

            // Tick 3: mine still waiting, finishes on 2nd tick
            runtime.step(ctx, null)
            assertEquals(MachineExecutionState.WAITING_ACTION, runtime.status)
            val tick3 = SimulationEngine.stepTick(ctx.state)
            ctx.state = tick3.state
            pendingResult = tick3.completedRoverAction
            assertTrue(pendingResult is TimedActionResult.MineCompleted, "Mine should finish after 2 ticks")

            // Tick 4: resumes mine, starts unload (1 tick), yields
            runtime.step(ctx, pendingResult)
            pendingResult = null
            assertEquals(MachineExecutionState.WAITING_ACTION, runtime.status)
            val tick4 = SimulationEngine.stepTick(ctx.state)
            ctx.state = tick4.state
            pendingResult = tick4.completedRoverAction
            assertTrue(pendingResult is TimedActionResult.UnloadCompleted, "Unload should finish after 1 tick")

            // Tick 5: resumes unload, sets target (42, 42), finishes script
            runtime.step(ctx, pendingResult)
            assertEquals(Vec2(42.0, 42.0), ctx.state.rover.target)
            assertEquals(4, ctx.state.storage.countOf(OreType.IRON))
        }
    }

    @Test
    fun `exposes read-only base telemetry, market, and solar modules`() {
        val state =
            testState(
                rover = RoverState(position = Vec2(40.0, 0.0), batteryWh = 0.0, status = RoverStatus.STRANDED, cargo = CargoSlot(OreType.IRON, 2)),
                grid = BaseGridState(batteryCount = 2, batteryWh = 60.0),
                credits = 250L,
            )
        val ctx = MachineExecutionContext(state, fixedNow)
        val script =
            """
            assert(grid == nil)
            assert(base == nil)
            assert(market == nil)
            assert(station == nil)
            assert(rover == nil)

            local gridProxy = getComponent("grid")
            local baseProxy = getComponent("base")
            local marketProxy = getComponent("market")
            local stationProxy = getComponent("station")

            assert(gridProxy.battery.getCapacity() == 160)
            assert(gridProxy.battery.getUnitCount() == 2)
            assert(gridProxy.battery.getLevel() == 60)
            assert(type(gridProxy.battery.getNetFlow()) == "number")
            assert(baseProxy.storage.getFreeSlots() == 20)
            assert(#baseProxy.storage.getSlots() == 20)
            assert(baseProxy.storage.count("iron") == 0)
            assert(marketProxy.getCredits() == 250)
            local demand = marketProxy.exchange.getCurrentDemand()
            assert(type(demand.week) == "number")
            assert(#demand.orders == 6)
            assert(demand.orders[1].id == 1)
            assert(type(demand.orders[1].ore) == "string")
            assert(demand.orders[1].required >= 5 and demand.orders[1].required <= 30)
            assert(demand.orders[1].reward > 0)
            local catalog = marketProxy.shop.getCatalog()
            assert(#catalog == 2)
            assert(stationProxy.charger.isRoverInRange() == false)
            assert(stationProxy.charger.charge == nil)
            assert(stationProxy.rescue == nil)
            assert(solar.sensor.isDay() == true)
            local sun = solar.sensor.getSunAngle()
            solar.panel.setAngle(sun)
            assert(solar.power.getEfficiency() > 0.99)
            assert(solar.power.getOutput() > 14.9)
            """.trimIndent()

        MachineLuaRuntime(
            machineId = "solar-panel-1",
            kind = MachineKind.SOLAR_PANEL,
            firmware = script,
        ).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Telemetry script failed: ${runtime.lastError}")
        }
    }

    @Test
    fun `station runtime executes charger charge across 1 tick and rescue dispatch without canDispatch`() {
        val state =
            testState(
                rover = RoverState(position = Vec2(40.0, 0.0), batteryWh = 0.0, status = RoverStatus.STRANDED),
                grid = BaseGridState(batteryCount = 2, batteryWh = 60.0),
            )
        val ctx = MachineExecutionContext(state, fixedNow)
        val script =
            """
            assert(station.rescue.canDispatch == nil)
            local rescueRes = station.rescue.dispatch()
            assert(rescueRes.status == "ok" and rescueRes.ok == nil)
            local notStrandedRes = station.rescue.dispatch()
            assert(notStrandedRes.status == "rover_not_stranded")
            local chargeRes = station.charger.charge()
            assert(chargeRes.status == "ok" and chargeRes.transferred > 0)
            """.trimIndent()

        MachineLuaRuntime(
            machineId = FactoryConstants.STATION_MACHINE_ID,
            kind = MachineKind.STATION,
            firmware = script,
        ).use { runtime ->
            // Tick 1: rescues rover, starts 1-tick charge(), yields
            runtime.step(ctx)
            assertNull(runtime.lastError, "Station script failed on tick 1: ${runtime.lastError}")
            assertEquals(MachineExecutionState.WAITING_ACTION, runtime.status)
            assertEquals(RoverStatus.RUNNING, ctx.state.rover.status)
            assertEquals(Vec2.ORIGIN, ctx.state.rover.position)
            assertNotNull(ctx.state.station.activeAction)

            val tick1 = SimulationEngine.stepTick(ctx.state)
            ctx.state = tick1.state
            assertTrue(
                tick1.completedStationAction is TimedActionResult.ChargeCompleted,
                "Station charge should complete after 1 tick",
            )

            // Tick 2: resumes with ChargeCompleted and finishes script cleanly
            runtime.step(ctx, tick1.completedStationAction)
            assertNull(runtime.lastError, "Station script failed on tick 2: ${runtime.lastError}")
            assertEquals(MachineExecutionState.IDLE, runtime.status)
            assertTrue(
                ctx.state.rover.batteryWh > FactoryConstants.RESCUE_INJECT_WH,
                "Rover battery should increase after station.charger.charge()",
            )
        }
    }

    @Test
    fun `stranded rover coroutine is frozen and cannot self-dispatch rescue`() {
        val strandedState =
            testState(
                rover = RoverState(position = Vec2(40.0, 0.0), batteryWh = 0.0, status = RoverStatus.STRANDED),
                grid = BaseGridState(batteryCount = 2, batteryWh = 60.0),
            )
        val strandedCtx = MachineExecutionContext(strandedState, fixedNow)
        val roverScript =
            """
            while true do
                rover.nav.setTarget(10, 20)
            end
            """.trimIndent()

        MachineLuaRuntime(
            machineId = "rover",
            kind = MachineKind.ROVER,
            firmware = roverScript,
        ).use { runtime ->
            // While STRANDED, stepping the rover runtime must be a no-op
            runtime.step(strandedCtx)
            assertNull(strandedCtx.state.rover.target)
            assertEquals(RoverStatus.STRANDED, strandedCtx.state.rover.status)
            assertEquals(60.0, strandedCtx.state.grid.batteryWh, 1e-9)
            assertEquals(0, strandedCtx.hardwareCallCount)
        }

        // Even while RUNNING, a ROVER script cannot access station.rescue or station.charger.charge
        val runningState =
            testState(
                rover = RoverState(position = Vec2(40.0, 0.0), batteryWh = 20.0, status = RoverStatus.RUNNING),
                grid = BaseGridState(batteryCount = 2, batteryWh = 60.0),
            )
        val runningCtx = MachineExecutionContext(runningState, fixedNow)
        val selfRescueScript =
            """
            assert(station == nil)
            local st = getComponent("station")
            assert(st.rescue == nil)
            assert(st.charger.charge == nil)
            rover.nav.setTarget(12, 34)
            """.trimIndent()

        MachineLuaRuntime(
            machineId = "rover",
            kind = MachineKind.ROVER,
            firmware = selfRescueScript,
        ).use { runtime ->
            runtime.step(runningCtx)
            assertNull(runtime.lastError, "Rover self-rescue rejection check failed: ${runtime.lastError}")
            assertEquals(Vec2(12.0, 34.0), runningCtx.state.rover.target)
            assertEquals(60.0, runningCtx.state.grid.batteryWh, 1e-9)
        }
    }

    @Test
    fun `enforces strict per-machine global isolation and getComponent lookup`() {
        val state =
            testState(
                solarPanels =
                    listOf(
                        SolarPanelState(id = "solar-panel-1", angleDegrees = 42.0),
                        SolarPanelState(id = "solar-panel-2", angleDegrees = 88.0),
                    ),
            )
        val ctx = MachineExecutionContext(state, fixedNow)

        val roverCheck =
            """
            assert(rover ~= nil and type(getComponent) == "function")
            assert(solar == nil and station == nil and grid == nil and base == nil and market == nil)
            assert(getComponent("unknown") == nil)
            assert(getComponent("solar-panel-99") == nil)
            assert(getComponent("") == nil)
            assert(getComponent("solar-panel-1").panel.getAngle() == 42)
            assert(getComponent("solar-panel-2").panel.getAngle() == 88)
            assert(getComponent("station").charger.isRoverInRange() == true)
            assert(getComponent("rover").battery.getLevel() == 50)
            """.trimIndent()

        MachineLuaRuntime("rover", MachineKind.ROVER, roverCheck).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Rover isolation check failed: ${runtime.lastError}")
        }

        val solarCheck =
            """
            assert(solar ~= nil and type(getComponent) == "function")
            assert(rover == nil and station == nil and grid == nil and base == nil and market == nil)
            assert(getComponent("rover").battery.getCapacity() == 50)
            assert(getComponent("solar-panel-2").panel.getAngle() == 88)
            """.trimIndent()

        MachineLuaRuntime("solar-panel-1", MachineKind.SOLAR_PANEL, solarCheck).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Solar isolation check failed: ${runtime.lastError}")
        }

        val stationCheck =
            """
            assert(station ~= nil and type(getComponent) == "function")
            assert(rover == nil and solar == nil and grid == nil and base == nil and market == nil)
            assert(getComponent("rover").nav.getThrottle() == 0)
            assert(getComponent("grid").battery.getLevel() == 50)
            assert(getComponent("base").storage.getFreeSlots() == 20)
            assert(getComponent("market").getCredits() == 100)
            assert(getComponent("solar-panel-1").panel.getAngle() == 42)
            """.trimIndent()

        MachineLuaRuntime(FactoryConstants.STATION_MACHINE_ID, MachineKind.STATION, stationCheck).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Station isolation check failed: ${runtime.lastError}")
        }
    }

    @Test
    fun `getComponent returns read-only proxies whose actions and setters error when called`() {
        val state =
            testState(
                rover = RoverState(position = Vec2(1.0, 2.0), target = Vec2(3.0, 4.0), throttle = 0.5, batteryWh = 30.0),
                solarPanels = listOf(SolarPanelState(id = "solar-panel-1", angleDegrees = 45.0)),
            )
        val ctx = MachineExecutionContext(state, fixedNow)

        val script =
            """
            local r = getComponent("rover")
            assert(r.nav.setTarget == nil)
            assert(r.nav.setThrottle == nil)
            assert(r.nav.clearTarget == nil)
            assert(r.scanner.scan == nil)
            assert(r.drill == nil)
            assert(r.cargo.unload == nil)
            assert(r.nav.getPosition().x == 1)
            assert(r.nav.getTarget().y == 4)
            assert(r.nav.getThrottle() == 0.5)
            assert(r.nav.distanceTo(1, 2) == 0)
            assert(r.nav.isMoving() == true)
            assert(#r.scanner.getKnownVeins() == 0)
            assert(r.cargo.getSlot().count == 0)
            assert(r.battery.getLevel() == 30)
            assert(r.battery.getCapacity() == 50)
            assert(r.battery.getStatus() == "running")

            assert(not pcall(function() r.nav.setTarget(10, 20) end))
            assert(not pcall(function() r.nav.setThrottle(1.0) end))
            assert(not pcall(function() r.nav.clearTarget() end))
            assert(not pcall(function() r.scanner.scan() end))
            assert(not pcall(function() r.drill.mine() end))
            assert(not pcall(function() r.cargo.unload() end))

            local sp = getComponent("solar-panel-1")
            assert(sp.panel.setAngle == nil)
            assert(sp.panel.getAngle() == 45)
            assert(type(sp.sensor.isDay()) == "boolean")
            assert(sp.sensor.getSunAngle() ~= nil)
            assert(type(sp.power.getEfficiency()) == "number")
            assert(type(sp.power.getOutput()) == "number")
            assert(not pcall(function() sp.panel.setAngle(90) end))

            local st = getComponent("station")
            assert(st.charger.charge == nil)
            assert(st.rescue == nil)
            assert(st.charger.isRoverInRange() == true)
            assert(type(st.charger.getTransferRate()) == "number")
            assert(not pcall(function() st.charger.charge() end))
            assert(not pcall(function() st.rescue.dispatch() end))
            """.trimIndent()

        MachineLuaRuntime("solar-panel-1", MachineKind.SOLAR_PANEL, script).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Read-only proxy check failed: ${runtime.lastError}")
        }
    }

    @Test
    fun `getters and setters raise Lua TypeError on invalid argument types`() {
        val ctx = MachineExecutionContext(testState(), fixedNow)

        val solarTypeChecks =
            """
            assert(not pcall(function() getComponent() end))
            assert(not pcall(function() getComponent(nil) end))
            assert(not pcall(function() getComponent(123) end))
            assert(not pcall(function() getComponent(true) end))
            assert(not pcall(function() getComponent({}) end))

            local b = getComponent("base")
            assert(not pcall(function() b.storage.count() end))
            assert(not pcall(function() b.storage.count(nil) end))
            assert(not pcall(function() b.storage.count(123) end))
            assert(not pcall(function() b.storage.count({}) end))

            assert(not pcall(function() solar.panel.setAngle() end))
            assert(not pcall(function() solar.panel.setAngle(nil) end))
            assert(not pcall(function() solar.panel.setAngle("45") end))
            assert(not pcall(function() solar.panel.setAngle(0/0) end))
            assert(not pcall(function() solar.panel.setAngle(1/0) end))
            """.trimIndent()

        MachineLuaRuntime("solar-panel-1", MachineKind.SOLAR_PANEL, solarTypeChecks).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Solar/getComponent/count TypeError check failed: ${runtime.lastError}")
        }

        val roverTypeChecks =
            """
            assert(not pcall(function() rover.nav.setTarget("10", 20) end))
            assert(not pcall(function() rover.nav.setTarget(10, "20") end))
            assert(not pcall(function() rover.nav.setTarget(nil, 20) end))
            assert(not pcall(function() rover.nav.setTarget(10, 0/0) end))
            assert(not pcall(function() rover.nav.setThrottle("0.5") end))
            assert(not pcall(function() rover.nav.setThrottle(nil) end))
            assert(not pcall(function() rover.nav.setThrottle(1/0) end))
            assert(not pcall(function() rover.nav.distanceTo("0", 0) end))
            assert(not pcall(function() rover.nav.distanceTo(0, nil) end))
            assert(not pcall(function() rover.nav.distanceTo(0/0, 0) end))
            """.trimIndent()

        MachineLuaRuntime("rover", MachineKind.ROVER, roverTypeChecks).use { runtime ->
            runtime.step(ctx)
            assertNull(runtime.lastError, "Rover TypeError check failed: ${runtime.lastError}")
        }

        // Uncaught TypeError must transition machine to ERROR with diagnostic message
        MachineLuaRuntime("rover", MachineKind.ROVER, "getComponent(42)").use { runtime ->
            runtime.step(ctx)
            assertEquals(MachineExecutionState.ERROR, runtime.status)
            assertNotNull(runtime.lastError, "Uncaught TypeError must record lastError")
        }
    }
}
