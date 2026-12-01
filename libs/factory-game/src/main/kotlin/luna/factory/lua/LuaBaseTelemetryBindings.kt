package luna.factory.lua

import luna.factory.domain.FactoryConstants
import luna.factory.domain.OreType
import luna.factory.domain.Vec2
import luna.factory.sim.EconomyProcessor
import luna.factory.sim.RoverActionProcessor
import luna.factory.sim.SimulationEngine
import luna.factory.sim.WeeklyExchangeSchedule
import party.iroiro.luajava.JFunction
import party.iroiro.luajava.Lua

/** Registers read-only base telemetry & station modules (`grid`, `station`, `base`, `market`). */
internal object LuaBaseTelemetryBindings {
    fun register(
        lua: Lua,
        kind: MachineKind,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        registerGrid(lua, ctxProvider)
        registerStation(lua, kind, ctxProvider)
        registerBaseStorage(lua, ctxProvider)
        registerMarket(lua, ctxProvider)
    }

    private fun registerGrid(
        lua: Lua,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 1) // grid
        lua.createTable(0, 4) // grid.battery
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getLevel",
            JFunction { l ->
                l.push(ctxProvider().state.grid.batteryWh)
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getCapacity",
            JFunction { l ->
                l.push(ctxProvider().state.grid.capacityWh)
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getUnitCount",
            JFunction { l ->
                l.push(
                    ctxProvider()
                        .state.grid.batteryCount
                        .toLong(),
                )
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getNetFlow",
            JFunction { l ->
                l.push(SimulationEngine.netGridFlowWhPerMin(ctxProvider().state))
                1
            },
        )
        lua.setField(-2, "battery")
        lua.setGlobal("grid")
    }

    private fun registerStation(
        lua: Lua,
        kind: MachineKind,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 2) // station

        lua.createTable(0, 2) // station.charger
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
        lua.setField(-2, "charger")

        lua.createTable(0, 2) // station.rescue
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "canDispatch",
            JFunction { l ->
                l.push(RoverActionProcessor.canDispatchRescue(ctxProvider().state))
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "dispatch",
            JFunction { l ->
                if (kind == MachineKind.ROVER) {
                    LuaStackHelpers.pushActionError(l, "Rescue drone must be dispatched from base")
                    return@JFunction 1
                }
                val ctx = ctxProvider()
                ctx.recordHardwareCall()
                val outcome = RoverActionProcessor.dispatchRescue(ctx.state)
                if (outcome.ok) {
                    ctx.state = outcome.state
                    l.createTable(0, 1)
                    l.push(true)
                    l.setField(-2, "ok")
                } else {
                    LuaStackHelpers.pushActionError(l, outcome.error ?: "Rescue dispatch failed")
                }
                1
            },
        )
        lua.setField(-2, "rescue")
        lua.setGlobal("station")
    }

    private fun registerBaseStorage(
        lua: Lua,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 1) // base
        lua.createTable(0, 3) // base.storage
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getSlots",
            JFunction { l ->
                val slots = ctxProvider().state.storage.slots
                l.createTable(slots.size, 0)
                slots.forEachIndexed { idx, slot ->
                    LuaStackHelpers.pushStorageSlot(l, slot)
                    l.rawSetI(-2, idx + 1)
                }
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "count",
            JFunction { l ->
                val itemId = if (l.isString(1)) l.toString(1) else null
                val ore = itemId?.let { OreType.fromId(it) }
                val count = if (ore != null) ctxProvider().state.storage.countOf(ore) else 0
                l.push(count.toLong())
                1
            },
        )
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getFreeSlots",
            JFunction { l ->
                l.push(
                    ctxProvider()
                        .state.storage.freeSlotCount
                        .toLong(),
                )
                1
            },
        )
        lua.setField(-2, "storage")
        lua.setGlobal("base")
    }

    private fun registerMarket(
        lua: Lua,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        lua.createTable(0, 3) // market

        lua.createTable(0, 1) // market.exchange
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getCurrentDemand",
            JFunction { l ->
                val ctx = ctxProvider()
                val demand = WeeklyExchangeSchedule.demandFor(ctx.state.id.guildId, ctx.now)
                LuaStackHelpers.pushWeeklyDemand(l, demand)
                1
            },
        )
        lua.setField(-2, "exchange")

        lua.createTable(0, 1) // market.shop
        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getCatalog",
            JFunction { l ->
                val catalog = EconomyProcessor.shopCatalog()
                l.createTable(catalog.size, 0)
                catalog.forEachIndexed { idx, item ->
                    LuaStackHelpers.pushShopItem(l, item)
                    l.rawSetI(-2, idx + 1)
                }
                1
            },
        )
        lua.setField(-2, "shop")

        LuaStackHelpers.registerFunction(
            lua,
            -1,
            "getCredits",
            JFunction { l ->
                l.push(ctxProvider().state.credits)
                1
            },
        )
        lua.setGlobal("market")
    }
}
