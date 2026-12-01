package luna.factory.lua

import luna.factory.domain.FactoryConstants
import luna.factory.domain.OreType
import luna.factory.sim.EconomyProcessor
import luna.factory.sim.SimulationEngine
import luna.factory.sim.WeeklyExchangeSchedule
import party.iroiro.luajava.JFunction
import party.iroiro.luajava.Lua

/** Registers global `getComponent(id)` returning read-only `Component Proxy` tables. */
internal object LuaBaseTelemetryBindings {
    fun registerGetComponent(
        lua: Lua,
        ctxProvider: () -> MachineExecutionContext,
    ) {
        LuaStackHelpers.registerGlobalFunction(
            lua,
            "getComponent",
            JFunction { l ->
                val id = LuaStackHelpers.requireString(l, 1, "id")
                when (id) {
                    FactoryConstants.ROVER_MACHINE_ID -> {
                        LuaMachineBindings.pushRoverTable(l, ctxProvider, readOnly = true)
                    }

                    FactoryConstants.STATION_MACHINE_ID -> {
                        LuaMachineBindings.pushStationTable(l, ctxProvider, readOnly = true)
                    }

                    "grid" -> {
                        pushGridTable(l, ctxProvider)
                    }

                    "base" -> {
                        pushBaseTable(l, ctxProvider)
                    }

                    "market" -> {
                        pushMarketTable(l, ctxProvider)
                    }

                    else -> {
                        val hasPanel = ctxProvider().state.solarPanels.any { it.id == id }
                        if (hasPanel) {
                            LuaMachineBindings.pushSolarPanelTable(l, id, ctxProvider, readOnly = true)
                        } else {
                            l.pushNil()
                        }
                    }
                }
                1
            },
        )
    }

    private fun pushGridTable(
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
    }

    private fun pushBaseTable(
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
                val itemId = LuaStackHelpers.requireString(l, 1, "item")
                val ore = OreType.fromId(itemId)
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
    }

    private fun pushMarketTable(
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
    }
}
