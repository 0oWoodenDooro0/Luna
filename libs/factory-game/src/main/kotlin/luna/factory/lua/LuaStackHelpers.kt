package luna.factory.lua

import luna.factory.domain.ActionStatus
import luna.factory.domain.OreVein
import luna.factory.domain.ShopItem
import luna.factory.domain.StorageSlot
import luna.factory.domain.TimedActionResult
import luna.factory.domain.Vec2
import luna.factory.domain.WeeklyExchangeDemand
import party.iroiro.luajava.JFunction
import party.iroiro.luajava.Lua

/** Stack marshalling helpers for converting Factory Game domain objects to Lua tables. */
internal object LuaStackHelpers {
    fun registerFunction(
        lua: Lua,
        tableIndex: Int,
        name: String,
        fn: JFunction,
    ) {
        val absTableIndex = if (tableIndex < 0) lua.top + tableIndex + 1 else tableIndex
        pushWrappedApiFunction(lua, fn)
        lua.setField(absTableIndex, name)
    }

    fun registerGlobalFunction(
        lua: Lua,
        name: String,
        fn: JFunction,
    ) {
        pushWrappedApiFunction(lua, fn)
        lua.setGlobal(name)
    }

    private fun pushWrappedApiFunction(
        lua: Lua,
        fn: JFunction,
    ) {
        lua.getField(lua.luaNatives.getRegistryIndex(), LuaSandbox.HOST_HARNESS_REGISTRY_KEY)
        lua.getField(-1, "wrapApi")
        lua.remove(-2)
        lua.push(fn)
        lua.pCall(1, 1)
    }

    fun pushVec2(
        lua: Lua,
        vec: Vec2,
    ) {
        lua.createTable(0, 2)
        lua.push(vec.x)
        lua.setField(-2, "x")
        lua.push(vec.y)
        lua.setField(-2, "y")
    }

    fun pushVein(
        lua: Lua,
        vein: OreVein,
    ) {
        lua.createTable(0, 6)
        lua.push(vein.id)
        lua.setField(-2, "id")
        lua.push(vein.position.x)
        lua.setField(-2, "x")
        lua.push(vein.position.y)
        lua.setField(-2, "y")
        lua.push(vein.scanned)
        lua.setField(-2, "scanned")
        if (vein.scanned) {
            lua.push(vein.oreType.id)
            lua.setField(-2, "type")
            lua.push(vein.remaining.toLong())
            lua.setField(-2, "remaining")
        }
    }

    fun pushStorageSlot(
        lua: Lua,
        slot: StorageSlot,
    ) {
        lua.createTable(0, 2)
        if (slot.item != null && slot.count > 0) {
            lua.push(slot.item.id)
            lua.setField(-2, "item")
        }
        lua.push(slot.count.toLong())
        lua.setField(-2, "count")
    }

    fun pushShopItem(
        lua: Lua,
        item: ShopItem,
    ) {
        lua.createTable(0, 3)
        lua.push(item.sku)
        lua.setField(-2, "sku")
        lua.push(item.name)
        lua.setField(-2, "name")
        lua.push(item.price)
        lua.setField(-2, "price")
    }

    fun pushWeeklyDemand(
        lua: Lua,
        demand: WeeklyExchangeDemand,
    ) {
        lua.createTable(0, 2)
        lua.push(demand.week)
        lua.setField(-2, "week")
        lua.createTable(demand.orders.size, 0)
        demand.orders.forEachIndexed { idx, order ->
            lua.createTable(0, 4)
            lua.push(order.id.toLong())
            lua.setField(-2, "id")
            lua.push(order.ore.id)
            lua.setField(-2, "ore")
            lua.push(order.required.toLong())
            lua.setField(-2, "required")
            lua.push(order.rewardCr)
            lua.setField(-2, "reward")
            lua.rawSetI(-2, idx + 1)
        }
        lua.setField(-2, "orders")
    }

    fun pushActionStatus(
        lua: Lua,
        status: ActionStatus,
        includeEmptyRevealed: Boolean = false,
    ) {
        lua.createTable(0, 2)
        lua.push(status.code)
        lua.setField(-2, "status")
        if (includeEmptyRevealed) {
            lua.createTable(0, 0)
            lua.setField(-2, "revealed")
        }
    }

    fun pushTimedActionResult(
        lua: Lua,
        result: TimedActionResult,
    ) {
        when (result) {
            is TimedActionResult.ScanCompleted -> {
                lua.createTable(0, 2)
                lua.push(result.status.code)
                lua.setField(-2, "status")
                lua.createTable(result.revealed.size, 0)
                result.revealed.forEachIndexed { idx, vein ->
                    pushVein(lua, vein)
                    lua.rawSetI(-2, idx + 1)
                }
                lua.setField(-2, "revealed")
            }

            is TimedActionResult.MineCompleted -> {
                lua.createTable(0, 3)
                lua.push(result.status.code)
                lua.setField(-2, "status")
                if (result.item != null) {
                    lua.push(result.item.id)
                    lua.setField(-2, "item")
                }
                lua.push(result.mined.toLong())
                lua.setField(-2, "mined")
            }

            is TimedActionResult.UnloadCompleted -> {
                lua.createTable(0, 2)
                lua.push(result.status.code)
                lua.setField(-2, "status")
                lua.push(result.unloaded.toLong())
                lua.setField(-2, "unloaded")
            }

            is TimedActionResult.ChargeCompleted -> {
                lua.createTable(0, 2)
                lua.push(result.status.code)
                lua.setField(-2, "status")
                lua.push(result.transferred)
                lua.setField(-2, "transferred")
            }
        }
    }

    fun requireString(
        lua: Lua,
        index: Int,
        argName: String,
    ): String {
        if (lua.type(index) != Lua.LuaType.STRING) {
            lua.error("Expected string for '$argName'")
        }
        return lua.toString(index) ?: ""
    }

    fun requireFiniteNumber(
        lua: Lua,
        index: Int,
        argName: String,
    ): Double {
        if (lua.type(index) != Lua.LuaType.NUMBER) {
            lua.error("Expected finite number for '$argName'")
        }
        val value = lua.toNumber(index)
        if (!value.isFinite()) {
            lua.error("Expected finite number for '$argName'")
        }
        return value
    }
}
