package luna.factory.domain

/** State of an individual programmable Solar Panel (`solar-panel-1`, `solar-panel-2`, ...). */
data class SolarPanelState(
    val id: String,
    val angleDegrees: Double = FactoryConstants.SOLAR_DEFAULT_ANGLE_DEG,
    val firmware: String = "",
)

/** State of the singleton programmable Charging & Rescue Station (`station`). */
data class StationState(
    val activeAction: TimedActionState? = null,
    val firmware: String = "",
)

/** State of a finite mineral vein on the homestead 2D map. */
data class OreVein(
    val id: String,
    val position: Vec2,
    val oreType: OreType,
    val remaining: Int,
    val maxReserves: Int,
    val scanned: Boolean = false,
) {
    val isDepleted: Boolean get() = remaining <= 0
}

/** Single slot in the 20-slot Base Storage (`10` max stack of one ore). */
data class StorageSlot(
    val item: OreType? = null,
    val count: Int = 0,
) {
    val isEmpty: Boolean get() = item == null || count <= 0
    val freeSpace: Int get() = (FactoryConstants.STORAGE_SLOT_MAX_STACK - count).coerceAtLeast(0)
}

/** 20-slot Base Storage at `(0, 0)`. */
data class BaseStorage(
    val slots: List<StorageSlot> = List(FactoryConstants.STORAGE_SLOT_COUNT) { StorageSlot() },
) {
    init {
        require(slots.size == FactoryConstants.STORAGE_SLOT_COUNT) {
            "BaseStorage must have exactly ${FactoryConstants.STORAGE_SLOT_COUNT} slots, got ${slots.size}"
        }
    }

    val freeSlotCount: Int get() = slots.count { it.isEmpty }

    fun countOf(oreType: OreType): Int = slots.filter { it.item == oreType }.sumOf { it.count }

    fun availableSpaceFor(oreType: OreType): Int =
        slots.sumOf { slot ->
            when {
                slot.isEmpty -> FactoryConstants.STORAGE_SLOT_MAX_STACK
                slot.item == oreType -> slot.freeSpace
                else -> 0
            }
        }
}

/** Base battery grid state. */
data class BaseGridState(
    val batteryCount: Int = 1,
    val batteryWh: Double = FactoryConstants.SMALL_BATTERY_INITIAL_WH,
) {
    val capacityWh: Double get() = batteryCount * FactoryConstants.SMALL_BATTERY_CAPACITY_WH
}

/** Shop SKU identifiers for Phase 1. */
enum class ShopSku(
    val sku: String,
    val displayName: String,
    val priceCr: Long,
) {
    BATTERY("battery", "Small Battery", FactoryConstants.SHOP_BATTERY_PRICE_CR),
    SOLAR("solar", "Solar Panel", FactoryConstants.SHOP_SOLAR_PRICE_CR),
    ;

    companion object {
        private val bySku: Map<String, ShopSku> = entries.associateBy { it.sku }

        fun fromSku(sku: String): ShopSku? = bySku[sku.lowercase()]
    }
}

/** Shop catalog item exposed to `market.shop.getCatalog()`. */
data class ShopItem(
    val sku: String,
    val name: String,
    val price: Long,
)

/** Single randomized weekly exchange fulfillment order. */
data class WeeklyExchangeOrder(
    val id: Int,
    val ore: OreType,
    val required: Int,
    val rewardCr: Long,
)

/** Guild-scoped weekly exchange order board. */
data class WeeklyExchangeDemand(
    val guildId: String,
    val week: Long,
    val orders: List<WeeklyExchangeOrder>,
)
