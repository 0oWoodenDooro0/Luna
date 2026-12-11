package luna.portfolio

import java.time.Clock
import java.util.UUID

data class RecordTradeResult(
    val trade: StockTrade,
    val position: StockPosition,
)

data class UpdateTradeResult(
    val trade: StockTrade,
    val position: StockPosition,
)

data class DeleteTradeResult(
    val trade: StockTrade,
    val remainingPosition: StockPosition?,
)

class PortfolioService(
    private val repository: PortfolioRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun recordTrade(
        ownerId: String,
        request: RecordTradeRequest,
    ): RecordTradeResult {
        val normalizedOwnerId = normalizeRequired(ownerId, "Owner ID")
        val normalizedSymbol = PortfolioDecimals.normalizeSymbol(request.symbol)
        val currency = request.currency?.let { PortfolioDecimals.normalizeCurrency(it) } ?: request.market.defaultCurrency
        val quantity = PortfolioDecimals.parsePositiveDecimal(request.quantity, "quantity")
        val price = PortfolioDecimals.parsePositiveDecimal(request.price, "price")
        val fee = PortfolioDecimals.parseNonNegativeDecimal(request.fee, "fee")
        val tax = PortfolioDecimals.parseNonNegativeDecimal(request.tax, "tax")
        val name = normalizeOptionalText(request.name)
        val note = normalizeOptionalText(request.note)

        val now = clock.millis()
        val tradedAt = request.tradedAt ?: now
        val draft =
            StockTrade(
                id = UUID.randomUUID().toString(),
                ownerId = normalizedOwnerId,
                market = request.market,
                symbol = normalizedSymbol,
                name = name,
                side = request.side,
                quantity = quantity,
                price = price,
                currency = currency,
                fee = fee,
                tax = tax,
                note = note,
                tradedAt = tradedAt,
                createdAt = now,
                updatedAt = now,
            )

        val (savedTrade, position) =
            repository.insertValidated(draft) { existing, candidate ->
                PortfolioCalculator.replayPosition(existing + candidate).position
            }
        return RecordTradeResult(trade = savedTrade, position = position)
    }

    suspend fun listTrades(
        ownerId: String,
        query: TradeQuery = TradeQuery(),
    ): List<StockTrade> {
        val normalizedOwnerId = normalizeRequired(ownerId, "Owner ID")
        val normalizedQuery =
            query.copy(
                symbol = query.symbol?.let { PortfolioDecimals.normalizeSymbol(it) },
            )
        return repository.list(normalizedOwnerId, normalizedQuery)
    }

    suspend fun getHolding(
        ownerId: String,
        market: StockMarket,
        symbol: String,
    ): PositionReplayResult? {
        val normalizedOwnerId = normalizeRequired(ownerId, "Owner ID")
        val normalizedSymbol = PortfolioDecimals.normalizeSymbol(symbol)
        val activeTrades = repository.listActiveForSymbol(normalizedOwnerId, market, normalizedSymbol)
        if (activeTrades.isEmpty()) return null
        return PortfolioCalculator.replayPosition(activeTrades)
    }

    suspend fun getSummary(
        ownerId: String,
        market: StockMarket? = null,
        includeClosed: Boolean = false,
    ): PortfolioSummary {
        val normalizedOwnerId = normalizeRequired(ownerId, "Owner ID")
        val activeTrades = repository.listAllActive(normalizedOwnerId, market)
        return PortfolioCalculator.buildSummary(activeTrades, includeClosed = includeClosed)
    }

    suspend fun updateTrade(
        ownerId: String,
        tradeId: String,
        request: UpdateTradeRequest,
    ): UpdateTradeResult? {
        val normalizedOwnerId = normalizeRequired(ownerId, "Owner ID")
        val normalizedTradeId = normalizeRequired(tradeId, "Trade ID")
        val parsedSymbol = request.symbol?.let { PortfolioDecimals.normalizeSymbol(it) }
        val parsedCurrency = request.currency?.let { PortfolioDecimals.normalizeCurrency(it) }
        val parsedQuantity = request.quantity?.let { PortfolioDecimals.parsePositiveDecimal(it, "quantity") }
        val parsedPrice = request.price?.let { PortfolioDecimals.parsePositiveDecimal(it, "price") }
        val parsedFee = request.fee?.let { PortfolioDecimals.parseNonNegativeDecimal(it, "fee") }
        val parsedTax = request.tax?.let { PortfolioDecimals.parseNonNegativeDecimal(it, "tax") }
        val now = clock.millis()

        val result =
            repository.updateValidated(
                ownerId = normalizedOwnerId,
                tradeId = normalizedTradeId,
                transform = { existing ->
                    val nextMarket = request.market ?: existing.market
                    val nextCurrency =
                        when {
                            parsedCurrency != null -> parsedCurrency
                            request.market != null && request.market != existing.market -> nextMarket.defaultCurrency
                            else -> existing.currency
                        }
                    val nextName =
                        when {
                            request.clearName -> null
                            request.name != null -> normalizeOptionalText(request.name)
                            else -> existing.name
                        }
                    val nextNote =
                        when {
                            request.clearNote -> null
                            request.note != null -> normalizeOptionalText(request.note)
                            else -> existing.note
                        }
                    existing.copy(
                        market = nextMarket,
                        symbol = parsedSymbol ?: existing.symbol,
                        name = nextName,
                        side = request.side ?: existing.side,
                        quantity = parsedQuantity ?: existing.quantity,
                        price = parsedPrice ?: existing.price,
                        currency = nextCurrency,
                        fee = parsedFee ?: existing.fee,
                        tax = parsedTax ?: existing.tax,
                        note = nextNote,
                        tradedAt = request.tradedAt ?: existing.tradedAt,
                        updatedAt = now,
                    )
                },
                validateOldSymbol = { remainingOld ->
                    if (remainingOld.isNotEmpty()) {
                        PortfolioCalculator.replayPosition(remainingOld)
                    }
                },
                validateTargetSymbol = { targetTrades ->
                    PortfolioCalculator.replayPosition(targetTrades).position
                },
            ) ?: return null

        return UpdateTradeResult(trade = result.first, position = result.second)
    }

    suspend fun deleteTrade(
        ownerId: String,
        tradeId: String,
    ): DeleteTradeResult? {
        val normalizedOwnerId = normalizeRequired(ownerId, "Owner ID")
        val normalizedTradeId = normalizeRequired(tradeId, "Trade ID")
        val now = clock.millis()

        val result =
            repository.softDeleteValidated(
                ownerId = normalizedOwnerId,
                tradeId = normalizedTradeId,
                deletedAt = now,
                updatedAt = now,
                validateRemaining = { remaining ->
                    if (remaining.isEmpty()) {
                        null
                    } else {
                        PortfolioCalculator.replayPosition(remaining).position
                    }
                },
            ) ?: return null

        return DeleteTradeResult(trade = result.first, remainingPosition = result.second)
    }

    private fun normalizeRequired(
        raw: String,
        fieldName: String,
    ): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw PortfolioValidationException("$fieldName must not be blank")
        }
        return trimmed
    }

    private fun normalizeOptionalText(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }
}
