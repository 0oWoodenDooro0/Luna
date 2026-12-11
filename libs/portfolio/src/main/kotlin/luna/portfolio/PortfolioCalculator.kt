package luna.portfolio

import java.math.BigDecimal
import java.math.RoundingMode

data class PositionReplayResult(
    val position: StockPosition,
    val entries: List<TradeReplayEntry>,
)

object PortfolioCalculator {
    const val COST_CALC_SCALE = 8
    const val AVERAGE_COST_SCALE = 6

    private val CHRONOLOGICAL_COMPARATOR: Comparator<StockTrade> =
        compareBy<StockTrade>({ it.tradedAt }, { it.createdAt }, { it.seq }, { it.id })

    fun replayPosition(trades: List<StockTrade>): PositionReplayResult {
        if (trades.isEmpty()) {
            throw PortfolioValidationException("Cannot replay an empty trade list")
        }

        val sorted = trades.sortedWith(CHRONOLOGICAL_COMPARATOR)
        val first = sorted.first()
        val market = first.market
        val symbol = first.symbol
        val currency = first.currency

        var latestName: String? = null
        var quantityHeld = BigDecimal.ZERO
        var totalCost = BigDecimal.ZERO
        var cumulativeRealizedPnl = BigDecimal.ZERO
        var totalBoughtQuantity = BigDecimal.ZERO
        var totalBoughtCost = BigDecimal.ZERO
        var totalSoldQuantity = BigDecimal.ZERO
        var totalSoldNetProceeds = BigDecimal.ZERO
        var totalFees = BigDecimal.ZERO
        var totalTaxes = BigDecimal.ZERO
        var lastTradedAt = first.tradedAt

        val replayEntries = ArrayList<TradeReplayEntry>(sorted.size)

        for (trade in sorted) {
            validateTradeCompatibility(trade, market, symbol, currency)
            validateTradeAmounts(trade)

            if (!trade.name.isNullOrBlank()) {
                latestName = trade.name.trim()
            }
            lastTradedAt = trade.tradedAt
            totalFees = PortfolioDecimals.normalizeDecimal(totalFees.add(trade.fee))
            totalTaxes = PortfolioDecimals.normalizeDecimal(totalTaxes.add(trade.tax))

            val grossAmount = PortfolioDecimals.normalizeDecimal(trade.quantity.multiply(trade.price))

            when (trade.side) {
                TradeSide.BUY -> {
                    val buyTotalCost = PortfolioDecimals.normalizeDecimal(grossAmount.add(trade.fee).add(trade.tax))
                    quantityHeld = PortfolioDecimals.normalizeDecimal(quantityHeld.add(trade.quantity))
                    totalCost = PortfolioDecimals.normalizeDecimal(totalCost.add(buyTotalCost))
                    totalBoughtQuantity = PortfolioDecimals.normalizeDecimal(totalBoughtQuantity.add(trade.quantity))
                    totalBoughtCost = PortfolioDecimals.normalizeDecimal(totalBoughtCost.add(buyTotalCost))
                    val avgAfter = computeAverageCost(totalCost, quantityHeld)

                    replayEntries.add(
                        TradeReplayEntry(
                            trade = trade,
                            grossAmount = grossAmount,
                            netCashFlow = PortfolioDecimals.normalizeDecimal(buyTotalCost.negate()),
                            costBasisRemoved = BigDecimal.ZERO,
                            realizedPnl = BigDecimal.ZERO,
                            quantityAfter = quantityHeld,
                            averageCostAfter = avgAfter,
                            totalCostAfter = totalCost,
                        ),
                    )
                }

                TradeSide.SELL -> {
                    if (trade.quantity.compareTo(quantityHeld) > 0) {
                        throw PortfolioValidationException(
                            "Insufficient shares to sell ${PortfolioDecimals.formatPlain(trade.quantity)} of " +
                                "${market.name}:$symbol (held ${PortfolioDecimals.formatPlain(quantityHeld)} at trade ${trade.id})",
                        )
                    }

                    val costRemoved =
                        if (trade.quantity.compareTo(quantityHeld) == 0) {
                            totalCost
                        } else {
                            val rawRemoved =
                                totalCost
                                    .multiply(trade.quantity)
                                    .divide(quantityHeld, COST_CALC_SCALE, RoundingMode.HALF_UP)
                            PortfolioDecimals.normalizeDecimal(rawRemoved.min(totalCost).max(BigDecimal.ZERO))
                        }

                    val netProceeds = PortfolioDecimals.normalizeDecimal(grossAmount.subtract(trade.fee).subtract(trade.tax))
                    val tradeRealizedPnl = PortfolioDecimals.normalizeDecimal(netProceeds.subtract(costRemoved))

                    quantityHeld = PortfolioDecimals.normalizeDecimal(quantityHeld.subtract(trade.quantity))
                    totalCost =
                        if (quantityHeld.compareTo(BigDecimal.ZERO) == 0) {
                            BigDecimal.ZERO
                        } else {
                            PortfolioDecimals.normalizeDecimal(totalCost.subtract(costRemoved))
                        }
                    cumulativeRealizedPnl = PortfolioDecimals.normalizeDecimal(cumulativeRealizedPnl.add(tradeRealizedPnl))
                    totalSoldQuantity = PortfolioDecimals.normalizeDecimal(totalSoldQuantity.add(trade.quantity))
                    totalSoldNetProceeds = PortfolioDecimals.normalizeDecimal(totalSoldNetProceeds.add(netProceeds))

                    val avgAfter = computeAverageCost(totalCost, quantityHeld)

                    replayEntries.add(
                        TradeReplayEntry(
                            trade = trade,
                            grossAmount = grossAmount,
                            netCashFlow = netProceeds,
                            costBasisRemoved = costRemoved,
                            realizedPnl = tradeRealizedPnl,
                            quantityAfter = quantityHeld,
                            averageCostAfter = avgAfter,
                            totalCostAfter = totalCost,
                        ),
                    )
                }
            }
        }

        val position =
            StockPosition(
                market = market,
                symbol = symbol,
                name = latestName,
                currency = currency,
                quantityHeld = quantityHeld,
                averageCost = computeAverageCost(totalCost, quantityHeld),
                totalCost = totalCost,
                realizedPnl = cumulativeRealizedPnl,
                totalBoughtQuantity = totalBoughtQuantity,
                totalBoughtCost = totalBoughtCost,
                totalSoldQuantity = totalSoldQuantity,
                totalSoldNetProceeds = totalSoldNetProceeds,
                totalFees = totalFees,
                totalTaxes = totalTaxes,
                tradeCount = sorted.size,
                lastTradedAt = lastTradedAt,
            )

        return PositionReplayResult(position = position, entries = replayEntries)
    }

    fun buildSummary(
        allTrades: List<StockTrade>,
        includeClosed: Boolean = false,
    ): PortfolioSummary {
        val allPositions =
            allTrades
                .groupBy { it.market to it.symbol }
                .values
                .map { replayPosition(it).position }
                .sortedWith(compareBy<StockPosition>({ it.market.name }, { it.symbol }))

        val totalsByMarketCurrency =
            allPositions
                .groupBy { it.market to it.currency }
                .map { (key, positions) ->
                    val (market, currency) = key
                    val openCount = positions.count { it.quantityHeld.compareTo(BigDecimal.ZERO) > 0 }
                    val closedCount = positions.size - openCount
                    MarketCurrencySummary(
                        market = market,
                        currency = currency,
                        openPositionCount = openCount,
                        closedPositionCount = closedCount,
                        totalCostBasis = sumDecimals(positions.map { it.totalCost }),
                        totalRealizedPnl = sumDecimals(positions.map { it.realizedPnl }),
                        totalFees = sumDecimals(positions.map { it.totalFees }),
                        totalTaxes = sumDecimals(positions.map { it.totalTaxes }),
                    )
                }.sortedWith(compareBy<MarketCurrencySummary>({ it.market.name }, { it.currency }))

        val visiblePositions =
            if (includeClosed) {
                allPositions
            } else {
                allPositions.filter { it.quantityHeld.compareTo(BigDecimal.ZERO) > 0 }
            }

        return PortfolioSummary(
            positions = visiblePositions,
            totalsByMarketCurrency = totalsByMarketCurrency,
        )
    }

    private fun computeAverageCost(
        totalCost: BigDecimal,
        quantityHeld: BigDecimal,
    ): BigDecimal {
        if (quantityHeld.compareTo(BigDecimal.ZERO) == 0) return BigDecimal.ZERO
        return PortfolioDecimals.normalizeDecimal(
            totalCost.divide(quantityHeld, AVERAGE_COST_SCALE, RoundingMode.HALF_UP),
        )
    }

    private fun validateTradeCompatibility(
        trade: StockTrade,
        expectedMarket: StockMarket,
        expectedSymbol: String,
        expectedCurrency: String,
    ) {
        if (trade.market != expectedMarket || trade.symbol != expectedSymbol) {
            throw PortfolioValidationException(
                "Trade ${trade.id} belongs to ${trade.market.name}:${trade.symbol}, " +
                    "expected ${expectedMarket.name}:$expectedSymbol",
            )
        }
        if (trade.currency != expectedCurrency) {
            throw PortfolioValidationException(
                "Currency mismatch for ${expectedMarket.name}:$expectedSymbol: " +
                    "existing active trades use $expectedCurrency, cannot mix with ${trade.currency}",
            )
        }
    }

    private fun validateTradeAmounts(trade: StockTrade) {
        if (trade.quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw PortfolioValidationException("Trade ${trade.id} quantity must be greater than 0")
        }
        if (trade.price.compareTo(BigDecimal.ZERO) <= 0) {
            throw PortfolioValidationException("Trade ${trade.id} price must be greater than 0")
        }
        if (trade.fee.compareTo(BigDecimal.ZERO) < 0) {
            throw PortfolioValidationException("Trade ${trade.id} fee must be greater than or equal to 0")
        }
        if (trade.tax.compareTo(BigDecimal.ZERO) < 0) {
            throw PortfolioValidationException("Trade ${trade.id} tax must be greater than or equal to 0")
        }
    }

    private fun sumDecimals(values: List<BigDecimal>): BigDecimal =
        PortfolioDecimals.normalizeDecimal(
            values.fold(BigDecimal.ZERO) { acc, v -> acc.add(v) },
        )
}
