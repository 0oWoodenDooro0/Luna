package luna.portfolio

import java.math.BigDecimal

class PortfolioValidationException(
    message: String,
) : IllegalArgumentException(message)

enum class StockMarket(
    val defaultCurrency: String,
) {
    US("USD"),
    TW("TWD"),
    ;

    companion object {
        fun parse(raw: String): StockMarket {
            val normalized = raw.trim().uppercase()
            return entries.firstOrNull { it.name == normalized }
                ?: throw PortfolioValidationException("Invalid market '$raw': expected one of US, TW")
        }
    }
}

enum class TradeSide {
    BUY,
    SELL,
    ;

    companion object {
        fun parse(raw: String): TradeSide {
            val normalized = raw.trim().uppercase()
            return entries.firstOrNull { it.name == normalized }
                ?: throw PortfolioValidationException("Invalid trade side '$raw': expected one of BUY, SELL")
        }
    }
}

data class StockTrade(
    val id: String,
    val ownerId: String,
    val market: StockMarket,
    val symbol: String,
    val name: String? = null,
    val side: TradeSide,
    val quantity: BigDecimal,
    val price: BigDecimal,
    val currency: String,
    val fee: BigDecimal = BigDecimal.ZERO,
    val tax: BigDecimal = BigDecimal.ZERO,
    val note: String? = null,
    val tradedAt: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long? = null,
    val seq: Long = 0L,
)

data class TradeReplayEntry(
    val trade: StockTrade,
    val grossAmount: BigDecimal,
    val netCashFlow: BigDecimal,
    val costBasisRemoved: BigDecimal,
    val realizedPnl: BigDecimal,
    val quantityAfter: BigDecimal,
    val averageCostAfter: BigDecimal,
    val totalCostAfter: BigDecimal,
)

data class StockPosition(
    val market: StockMarket,
    val symbol: String,
    val name: String?,
    val currency: String,
    val quantityHeld: BigDecimal,
    val averageCost: BigDecimal,
    val totalCost: BigDecimal,
    val realizedPnl: BigDecimal,
    val totalBoughtQuantity: BigDecimal,
    val totalBoughtCost: BigDecimal,
    val totalSoldQuantity: BigDecimal,
    val totalSoldNetProceeds: BigDecimal,
    val totalFees: BigDecimal,
    val totalTaxes: BigDecimal,
    val tradeCount: Int,
    val lastTradedAt: Long,
)

data class MarketCurrencySummary(
    val market: StockMarket,
    val currency: String,
    val openPositionCount: Int,
    val closedPositionCount: Int,
    val totalCostBasis: BigDecimal,
    val totalRealizedPnl: BigDecimal,
    val totalFees: BigDecimal,
    val totalTaxes: BigDecimal,
)

data class PortfolioSummary(
    val positions: List<StockPosition>,
    val totalsByMarketCurrency: List<MarketCurrencySummary>,
)

data class RecordTradeRequest(
    val market: StockMarket,
    val symbol: String,
    val name: String? = null,
    val side: TradeSide,
    val quantity: String,
    val price: String,
    val currency: String? = null,
    val fee: String? = null,
    val tax: String? = null,
    val note: String? = null,
    val tradedAt: Long? = null,
)

data class UpdateTradeRequest(
    val market: StockMarket? = null,
    val symbol: String? = null,
    val name: String? = null,
    val clearName: Boolean = false,
    val side: TradeSide? = null,
    val quantity: String? = null,
    val price: String? = null,
    val currency: String? = null,
    val fee: String? = null,
    val tax: String? = null,
    val note: String? = null,
    val clearNote: Boolean = false,
    val tradedAt: Long? = null,
)

data class TradeQuery(
    val market: StockMarket? = null,
    val symbol: String? = null,
    val side: TradeSide? = null,
    val fromEpochMs: Long? = null,
    val toEpochMs: Long? = null,
    val limit: Int = DEFAULT_LIMIT,
    val offset: Int = 0,
    val includeDeleted: Boolean = false,
) {
    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
    }
}
