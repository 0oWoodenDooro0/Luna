package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.ShopItem
import luna.factory.domain.ShopSku
import luna.factory.domain.SolarPanelState

/** Outcome of a Shop purchase. */
data class PurchaseOutcome(
    val ok: Boolean,
    val state: HomesteadState,
    val createdMachineId: String? = null,
    val error: String? = null,
)

/** Handles Shop catalog and equipment purchases. */
object EconomyProcessor {
    fun shopCatalog(): List<ShopItem> =
        ShopSku.entries.map { sku ->
            ShopItem(sku = sku.sku, name = sku.displayName, price = sku.priceCr)
        }

    fun buyShopItem(
        state: HomesteadState,
        sku: ShopSku,
    ): PurchaseOutcome {
        if (state.credits < sku.priceCr) {
            return PurchaseOutcome(
                ok = false,
                state = state,
                error = "Insufficient credits (have ${state.credits} Cr, need ${sku.priceCr} Cr)",
            )
        }

        return when (sku) {
            ShopSku.BATTERY -> {
                val nextState =
                    state.copy(
                        credits = state.credits - sku.priceCr,
                        grid = state.grid.copy(batteryCount = state.grid.batteryCount + 1),
                    )
                PurchaseOutcome(ok = true, state = nextState)
            }

            ShopSku.SOLAR -> {
                val nextIndex = state.solarPanels.size + 1
                val newId = "${FactoryConstants.SOLAR_PANEL_ID_PREFIX}$nextIndex"
                val newPanel = SolarPanelState(id = newId)
                val nextState =
                    state.copy(
                        credits = state.credits - sku.priceCr,
                        solarPanels = state.solarPanels + newPanel,
                    )
                PurchaseOutcome(ok = true, state = nextState, createdMachineId = newId)
            }
        }
    }
}
