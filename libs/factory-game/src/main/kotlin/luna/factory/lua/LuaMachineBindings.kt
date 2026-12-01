package luna.factory.lua

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.Vec2
import luna.factory.sim.DayNightCycle
import luna.factory.sim.RoverActionProcessor
import luna.factory.sim.SimulationEngine
import party.iroiro.luajava.JFunction
import party.iroiro.luajava.Lua
import party.iroiro.luajava.lua54.Lua54

/** Registers programmable machine-scoped namespaces (`rover.*`, `solar.*`, or `station.*`). */
internal object LuaMachineBindings {
    fun registerRover(
        lua: Lua54,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 5) // rover
        registerRoverNav(lua, ctxProvider)
        registerRoverScanner(lua, ctxProvider)
        registerRoverDrill(lua, ctxProvider)
        registerRoverCargo(lua, ctxProvider)
        registerRoverBattery(lua, ctxProvider)
        lua.setGlobal("rover")
    }

    fun registerStation(
        lua: Lua54,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 2) // station

        lua.createTable(0, 3) // station.charger
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "isRoverInRange",
            JFunction { l ->
                val dist =
                    ctxProvider()
                        .state.rover.position
                        .distanceTo(Vec2.ORIGIN)
                l.push(dist <= FactoryConstants.CHARGER_RADIUS_M)
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getTransferRate",
            JFunction { l ->
                l.push(SimulationEngine.chargerTransferRateWhPerMin(ctxProvider().state))
                1
            },
        )
        pushWrappedTimedAction(lua) { l ->
            val ctx = ctxProvider()
            ctx.recordHardwareCall()
            val outcome = RoverActionProcessor.startCharge(ctx.state)
            if (outcome.ok) {
                ctx.state = outcome.state
                l.pushNil()
            } else {
                LuaStackHelpers.pushActionStatus(l, outcome.status)
            }
            1
        }
        lua.setField(-2, "charge")
        lua.setField(-2, "charger")

        lua.createTable(0, 1) // station.rescue
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "dispatch",
            JFunction { l ->
                val ctx = ctxProvider()
                ctx.recordHardwareCall()
                val outcome = RoverActionProcessor.dispatchRescue(ctx.state)
                if (outcome.ok) {
                    ctx.state = outcome.state
                }
                LuaStackHelpers.pushActionStatus(l, outcome.status)
                1
            },
        )
        lua.setField(-2, "rescue")
        lua.setGlobal("station")
    }

    fun registerSolarPanel(
        lua: Lua54,
        panelId: String,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 3) // solar

        lua.createTable(0, 2) // solar.panel
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "setAngle",
            JFunction { l ->
                val degrees = LuaStackHelpers.requireFiniteNumber(l, 1, "degrees")
                val ctx = ctxProvider()
                ctx.recordHardwareCall()
                ctx.state = SimulationEngine.setSolarPanelAngle(ctx.state, panelId, degrees)
                0
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getAngle",
            JFunction { l ->
                l.push(panelAngle(ctxProvider().state, panelId))
                1
            },
        )
        lua.setField(-2, "panel")

        lua.createTable(0, 2) // solar.sensor
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "isDay",
            JFunction { l ->
                l.push(DayNightCycle.isDay(ctxProvider().state.gameMinutes))
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getSunAngle",
            JFunction { l ->
                val angle = DayNightCycle.sunAngleDegrees(ctxProvider().state.gameMinutes)
                if (angle != null) l.push(angle) else l.pushNil()
                1
            },
        )
        lua.setField(-2, "sensor")

        lua.createTable(0, 2) // solar.power
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getEfficiency",
            JFunction { l ->
                val state = ctxProvider().state
                val sunAngle = DayNightCycle.sunAngleDegrees(state.gameMinutes)
                l.push(DayNightCycle.solarEfficiency(panelAngle(state, panelId), sunAngle))
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getOutput",
            JFunction { l ->
                val state = ctxProvider().state
                val sunAngle = DayNightCycle.sunAngleDegrees(state.gameMinutes)
                l.push(DayNightCycle.solarOutputWhPerMin(panelAngle(state, panelId), sunAngle))
                1
            },
        )
        lua.setField(-2, "power")
        lua.setGlobal("solar")
    }

    private fun registerRoverNav(
        lua: Lua54,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 7) // rover.nav
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "setTarget",
            JFunction { l ->
                val x = LuaStackHelpers.requireFiniteNumber(l, 1, "x")
                val y = LuaStackHelpers.requireFiniteNumber(l, 2, "y")
                val ctx = ctxProvider()
                ctx.recordHardwareCall()
                ctx.state = SimulationEngine.setRoverTarget(ctx.state, x, y)
                0
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "setThrottle",
            JFunction { l ->
                val throttle = LuaStackHelpers.requireFiniteNumber(l, 1, "throttle")
                val ctx = ctxProvider()
                ctx.recordHardwareCall()
                ctx.state = SimulationEngine.setRoverThrottle(ctx.state, throttle)
                0
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getPosition",
            JFunction { l ->
                LuaStackHelpers.pushVec2(l, ctxProvider().state.rover.position)
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getTarget",
            JFunction { l ->
                val target = ctxProvider().state.rover.target
                if (target != null) LuaStackHelpers.pushVec2(l, target) else l.pushNil()
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getThrottle",
            JFunction { l ->
                l.push(ctxProvider().state.rover.throttle)
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "distanceTo",
            JFunction { l ->
                val x = LuaStackHelpers.requireFiniteNumber(l, 1, "x")
                val y = LuaStackHelpers.requireFiniteNumber(l, 2, "y")
                l.push(
                    ctxProvider()
                        .state.rover.position
                        .distanceTo(Vec2(x, y)),
                )
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "isMoving",
            JFunction { l ->
                l.push(ctxProvider().state.rover.isMoving)
                1
            },
        )
        lua.setField(-2, "nav")
    }

    private fun registerRoverScanner(
        lua: Lua54,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 2) // rover.scanner
        pushWrappedTimedAction(lua) { l ->
            val ctx = ctxProvider()
            ctx.recordHardwareCall()
            val outcome = RoverActionProcessor.startScan(ctx.state)
            if (outcome.ok) {
                ctx.state = outcome.state
                l.pushNil()
            } else {
                LuaStackHelpers.pushActionStatus(l, outcome.status, includeEmptyRevealed = true)
            }
            1
        }
        lua.setField(-2, "scan")

        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getKnownVeins",
            JFunction { l ->
                val veins = ctxProvider().state.veins
                l.createTable(veins.size, 0)
                veins.forEachIndexed { idx, vein ->
                    LuaStackHelpers.pushVein(l, vein)
                    l.rawSetI(-2, idx + 1)
                }
                1
            },
        )
        lua.setField(-2, "scanner")
    }

    private fun registerRoverDrill(
        lua: Lua54,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 1) // rover.drill
        pushWrappedTimedAction(lua) { l ->
            val ctx = ctxProvider()
            ctx.recordHardwareCall()
            val outcome = RoverActionProcessor.startMine(ctx.state)
            if (outcome.ok) {
                ctx.state = outcome.state
                l.pushNil()
            } else {
                LuaStackHelpers.pushActionStatus(l, outcome.status)
            }
            1
        }
        lua.setField(-2, "mine")
        lua.setField(-2, "drill")
    }

    private fun registerRoverCargo(
        lua: Lua54,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 2) // rover.cargo
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getSlot",
            JFunction { l ->
                val cargo = ctxProvider().state.rover.cargo
                l.createTable(0, 3)
                if (cargo.item != null && cargo.count > 0) {
                    l.push(cargo.item.id)
                    l.setField(-2, "item")
                }
                l.push(cargo.count.toLong())
                l.setField(-2, "count")
                l.push(cargo.max.toLong())
                l.setField(-2, "max")
                1
            },
        )
        pushWrappedTimedAction(lua) { l ->
            val ctx = ctxProvider()
            ctx.recordHardwareCall()
            val outcome = RoverActionProcessor.startUnload(ctx.state)
            if (outcome.ok) {
                ctx.state = outcome.state
                l.pushNil()
            } else {
                LuaStackHelpers.pushActionStatus(l, outcome.status)
            }
            1
        }
        lua.setField(-2, "unload")
        lua.setField(-2, "cargo")
    }

    private fun registerRoverBattery(
        lua: Lua54,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 3) // rover.battery
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getLevel",
            JFunction { l ->
                l.push(ctxProvider().state.rover.batteryWh)
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getCapacity",
            JFunction { l ->
                l.push(FactoryConstants.ROVER_BATTERY_CAPACITY_WH)
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getStatus",
            JFunction { l ->
                l.push(
                    ctxProvider()
                        .state.rover.status.id,
                )
                1
            },
        )
        lua.setField(-2, "battery")
    }

    /**
     * Wraps a host precondition/start `JFunction` using the privileged Lua-side `wrapAction`
     * stored in the registry, so valid actions yield cleanly from Lua without crossing a C-call boundary.
     */
    private fun pushWrappedTimedAction(
        lua: Lua54,
        startFn: JFunction,
    ) {
        lua.getField(lua.luaNatives.getRegistryIndex(), LuaSandbox.HOST_HARNESS_REGISTRY_KEY)
        lua.getField(-1, "wrapAction")
        lua.remove(-2) // pop harness table, leaving wrapAction on stack
        lua.push(startFn)
        lua.pCall(1, 1)
    }

    private fun panelAngle(
        state: HomesteadState,
        panelId: String,
    ): Double =
        state.solarPanels
            .firstOrNull { it.id == panelId }
            ?.angleDegrees
            ?: FactoryConstants.SOLAR_DEFAULT_ANGLE_DEG
}
