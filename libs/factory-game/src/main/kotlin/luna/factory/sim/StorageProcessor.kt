package luna.factory.sim

import luna.factory.domain.BaseStorage
import luna.factory.domain.FactoryConstants
import luna.factory.domain.OreType
import luna.factory.domain.StorageSlot
import kotlin.math.min

/** Pure operations on the 20-slot Base Storage. */
object StorageProcessor {
    /** Deposits up to [quantity] of [oreType] into existing partial stacks first, then empty slots. */
    fun deposit(
        storage: BaseStorage,
        oreType: OreType,
        quantity: Int,
    ): Pair<BaseStorage, Int> {
        if (quantity <= 0) return storage to 0
        var remaining = quantity
        val updated = storage.slots.toMutableList()

        // 1. Top up existing partial stacks of the same ore
        for (i in updated.indices) {
            if (remaining <= 0) break
            val slot = updated[i]
            if (slot.item == oreType && slot.freeSpace > 0) {
                val add = min(remaining, slot.freeSpace)
                updated[i] = slot.copy(count = slot.count + add)
                remaining -= add
            }
        }

        // 2. Fill empty slots
        for (i in updated.indices) {
            if (remaining <= 0) break
            val slot = updated[i]
            if (slot.isEmpty) {
                val add = min(remaining, FactoryConstants.STORAGE_SLOT_MAX_STACK)
                updated[i] = StorageSlot(item = oreType, count = add)
                remaining -= add
            }
        }

        val deposited = quantity - remaining
        return BaseStorage(updated) to deposited
    }

    /** Withdraws up to [quantity] of [oreType] from storage slots. */
    fun withdraw(
        storage: BaseStorage,
        oreType: OreType,
        quantity: Int,
    ): Pair<BaseStorage, Int> {
        if (quantity <= 0) return storage to 0
        var remaining = quantity
        val updated = storage.slots.toMutableList()

        for (i in updated.indices) {
            if (remaining <= 0) break
            val slot = updated[i]
            if (slot.item == oreType && slot.count > 0) {
                val take = min(remaining, slot.count)
                val left = slot.count - take
                updated[i] = if (left == 0) StorageSlot() else slot.copy(count = left)
                remaining -= take
            }
        }

        val withdrawn = quantity - remaining
        return BaseStorage(updated) to withdrawn
    }
}
