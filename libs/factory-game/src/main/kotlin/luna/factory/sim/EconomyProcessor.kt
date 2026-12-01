package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreType
import luna.factory.domain.ShopItem
import luna.factory.domain.ShopSku
import luna.factory.domain.SolarPanelState
import java.time.Instant

/** Outcome of a Weekly Exchange trade. */
data class TradeOutcome(
    val ok: Boolean,
    val state: HomesteadState,
    val soldQuantity: Int = 0,
    val earnedCredits: Long = 0L,
    val error: String? = null,
)

/** Outcome of a Shop purchase. */
data class PurchaseOutcome(
    val ok: Boolean,
    val state: HomesteadState,
    val createdMachineId: String? = null,
    val error: String? = null,
)

/** Handles Weekly Exchange ore sales and Shop purchases. */
object EconomyProcessor {
    fun shopCatalog(): List<ShopItem> =
        ShopSku.entries.map { sku ->
            ShopItem(sku = sku.sku, name = sku.displayName, price = sku.priceCr)
        }

    fun tradeOre(
        state: HomesteadState,
        oreType: OreType,
        quantity: Int,
        now: Instant,
    ): TradeOutcome {
        if (quantity <= 0) {
            return TradeOutcome(ok = false, state = state, error = "Trade quantity must be positive")
        }
        val demand = WeeklyExchangeSchedule.demandFor(state.id.guildId, now)
        val unitPrice =
            demand.prices[oreType]
                ?: return TradeOutcome(
                    ok = false,
                    state = state,
                    error = "${oreType.id} is not listed on this week's exchange",
                )

        val available = state.storage.countOf(oreType)
        if (available < quantity) {
            return TradeOutcome(
                ok = false,
                state = state,
                error = "Insufficient ${oreType.id} in storage (have $available, requested $quantity)",
            )
        }

        val (nextStorage, withdrawn) = StorageProcessor.withdraw(state.storage, oreType, quantity)
        val earned = withdrawn.toLong() * unitPrice
        val nextState = state.copy(storage = nextStorage, credits = state.credits + earned)
        return TradeOutcome(
            ok = true,
            state = nextState,
            soldQuantity = withdrawn,
            earnedCredits = earned,
        )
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
