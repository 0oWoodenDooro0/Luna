package luna.portfolio

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal

class PortfolioRepository(
    private val sqlite: SqliteRuntime,
) {
    suspend fun insertValidated(
        trade: StockTrade,
        validate: (existingForSymbol: List<StockTrade>, candidate: StockTrade) -> StockPosition,
    ): Pair<StockTrade, StockPosition> =
        sqlite.write {
            val nextSeq = nextSequenceInternal()
            val candidate = trade.copy(seq = nextSeq)
            val existing = findActiveForSymbolInternal(candidate.ownerId, candidate.market, candidate.symbol)
            val position = validate(existing, candidate)

            PortfolioTradesTable.insert {
                it[id] = candidate.id
                it[ownerId] = candidate.ownerId
                it[market] = candidate.market.name
                it[symbol] = candidate.symbol
                it[name] = candidate.name
                it[side] = candidate.side.name
                it[quantity] = PortfolioDecimals.formatPlain(candidate.quantity)
                it[price] = PortfolioDecimals.formatPlain(candidate.price)
                it[currency] = candidate.currency
                it[fee] = PortfolioDecimals.formatPlain(candidate.fee)
                it[tax] = PortfolioDecimals.formatPlain(candidate.tax)
                it[note] = candidate.note
                it[tradedAt] = candidate.tradedAt
                it[createdAt] = candidate.createdAt
                it[updatedAt] = candidate.updatedAt
                it[deletedAt] = candidate.deletedAt
                it[seq] = candidate.seq
            }
            candidate to position
        }

    suspend fun updateValidated(
        ownerId: String,
        tradeId: String,
        transform: (existing: StockTrade) -> StockTrade,
        validateOldSymbol: (remainingOld: List<StockTrade>) -> Unit,
        validateTargetSymbol: (targetTrades: List<StockTrade>) -> StockPosition,
    ): Pair<StockTrade, StockPosition>? =
        sqlite.write {
            val existing = findActiveByIdInternal(ownerId, tradeId) ?: return@write null
            val updated = transform(existing)

            val movedSymbol = existing.market != updated.market || existing.symbol != updated.symbol
            val position =
                if (movedSymbol) {
                    val remainingOld =
                        findActiveForSymbolInternal(ownerId, existing.market, existing.symbol)
                            .filterNot { it.id == existing.id }
                    validateOldSymbol(remainingOld)

                    val targetTrades =
                        findActiveForSymbolInternal(ownerId, updated.market, updated.symbol) + updated
                    validateTargetSymbol(targetTrades)
                } else {
                    val replacedTrades =
                        findActiveForSymbolInternal(ownerId, updated.market, updated.symbol)
                            .map { if (it.id == existing.id) updated else it }
                    validateTargetSymbol(replacedTrades)
                }

            PortfolioTradesTable.update({
                (PortfolioTradesTable.id eq tradeId) and
                    (PortfolioTradesTable.ownerId eq ownerId) and
                    PortfolioTradesTable.deletedAt.isNull()
            }) {
                it[market] = updated.market.name
                it[symbol] = updated.symbol
                it[name] = updated.name
                it[side] = updated.side.name
                it[quantity] = PortfolioDecimals.formatPlain(updated.quantity)
                it[price] = PortfolioDecimals.formatPlain(updated.price)
                it[currency] = updated.currency
                it[fee] = PortfolioDecimals.formatPlain(updated.fee)
                it[tax] = PortfolioDecimals.formatPlain(updated.tax)
                it[note] = updated.note
                it[tradedAt] = updated.tradedAt
                it[updatedAt] = updated.updatedAt
            }

            updated to position
        }

    suspend fun softDeleteValidated(
        ownerId: String,
        tradeId: String,
        deletedAt: Long,
        updatedAt: Long,
        validateRemaining: (remainingTrades: List<StockTrade>) -> StockPosition?,
    ): Pair<StockTrade, StockPosition?>? =
        sqlite.write {
            val existing = findActiveByIdInternal(ownerId, tradeId) ?: return@write null
            val remaining =
                findActiveForSymbolInternal(ownerId, existing.market, existing.symbol)
                    .filterNot { it.id == existing.id }
            val remainingPosition = validateRemaining(remaining)

            PortfolioTradesTable.update({
                (PortfolioTradesTable.id eq tradeId) and
                    (PortfolioTradesTable.ownerId eq ownerId) and
                    PortfolioTradesTable.deletedAt.isNull()
            }) {
                it[PortfolioTradesTable.deletedAt] = deletedAt
                it[PortfolioTradesTable.updatedAt] = updatedAt
            }

            existing.copy(deletedAt = deletedAt, updatedAt = updatedAt) to remainingPosition
        }

    suspend fun list(
        ownerId: String,
        query: TradeQuery,
    ): List<StockTrade> {
        val clampedLimit = query.limit.coerceIn(1, TradeQuery.MAX_LIMIT)
        val clampedOffset = query.offset.coerceAtLeast(0).toLong()
        return sqlite.read {
            PortfolioTradesTable
                .selectAll()
                .where { buildQueryCondition(ownerId, query) }
                .orderBy(
                    PortfolioTradesTable.tradedAt to SortOrder.DESC,
                    PortfolioTradesTable.createdAt to SortOrder.DESC,
                    PortfolioTradesTable.seq to SortOrder.DESC,
                ).limit(clampedLimit)
                .offset(clampedOffset)
                .map { it.toStockTrade() }
        }
    }

    suspend fun listActiveForSymbol(
        ownerId: String,
        market: StockMarket,
        symbol: String,
    ): List<StockTrade> =
        sqlite.read {
            findActiveForSymbolInternal(ownerId, market, symbol)
        }

    suspend fun listAllActive(
        ownerId: String,
        market: StockMarket? = null,
    ): List<StockTrade> =
        sqlite.read {
            var condition: Op<Boolean> =
                (PortfolioTradesTable.ownerId eq ownerId) and PortfolioTradesTable.deletedAt.isNull()
            market?.let { condition = condition and (PortfolioTradesTable.market eq it.name) }
            PortfolioTradesTable
                .selectAll()
                .where { condition }
                .orderBy(
                    PortfolioTradesTable.tradedAt to SortOrder.ASC,
                    PortfolioTradesTable.createdAt to SortOrder.ASC,
                    PortfolioTradesTable.seq to SortOrder.ASC,
                ).map { it.toStockTrade() }
        }

    private fun nextSequenceInternal(): Long {
        val maxSeqExpr = PortfolioTradesTable.seq.max()
        val currentMax =
            PortfolioTradesTable
                .select(maxSeqExpr)
                .singleOrNull()
                ?.get(maxSeqExpr)
                ?: 0L
        return currentMax + 1L
    }

    private fun findActiveByIdInternal(
        ownerId: String,
        tradeId: String,
    ): StockTrade? =
        PortfolioTradesTable
            .selectAll()
            .where {
                (PortfolioTradesTable.id eq tradeId) and
                    (PortfolioTradesTable.ownerId eq ownerId) and
                    PortfolioTradesTable.deletedAt.isNull()
            }.singleOrNull()
            ?.toStockTrade()

    private fun findActiveForSymbolInternal(
        ownerId: String,
        market: StockMarket,
        symbol: String,
    ): List<StockTrade> =
        PortfolioTradesTable
            .selectAll()
            .where {
                (PortfolioTradesTable.ownerId eq ownerId) and
                    (PortfolioTradesTable.market eq market.name) and
                    (PortfolioTradesTable.symbol eq symbol) and
                    PortfolioTradesTable.deletedAt.isNull()
            }.orderBy(
                PortfolioTradesTable.tradedAt to SortOrder.ASC,
                PortfolioTradesTable.createdAt to SortOrder.ASC,
                PortfolioTradesTable.seq to SortOrder.ASC,
            ).map { it.toStockTrade() }

    private fun buildQueryCondition(
        ownerId: String,
        query: TradeQuery,
    ): Op<Boolean> {
        var condition: Op<Boolean> = PortfolioTradesTable.ownerId eq ownerId
        if (!query.includeDeleted) {
            condition = condition and PortfolioTradesTable.deletedAt.isNull()
        }
        query.market?.let { condition = condition and (PortfolioTradesTable.market eq it.name) }
        query.symbol?.let { condition = condition and (PortfolioTradesTable.symbol eq it) }
        query.side?.let { condition = condition and (PortfolioTradesTable.side eq it.name) }
        query.fromEpochMs?.let { condition = condition and (PortfolioTradesTable.tradedAt greaterEq it) }
        query.toEpochMs?.let { condition = condition and (PortfolioTradesTable.tradedAt lessEq it) }
        return condition
    }

    private fun ResultRow.toStockTrade(): StockTrade =
        StockTrade(
            id = this[PortfolioTradesTable.id],
            ownerId = this[PortfolioTradesTable.ownerId],
            market = StockMarket.parse(this[PortfolioTradesTable.market]),
            symbol = this[PortfolioTradesTable.symbol],
            name = this[PortfolioTradesTable.name],
            side = TradeSide.parse(this[PortfolioTradesTable.side]),
            quantity = PortfolioDecimals.normalizeDecimal(BigDecimal(this[PortfolioTradesTable.quantity])),
            price = PortfolioDecimals.normalizeDecimal(BigDecimal(this[PortfolioTradesTable.price])),
            currency = this[PortfolioTradesTable.currency],
            fee = PortfolioDecimals.normalizeDecimal(BigDecimal(this[PortfolioTradesTable.fee])),
            tax = PortfolioDecimals.normalizeDecimal(BigDecimal(this[PortfolioTradesTable.tax])),
            note = this[PortfolioTradesTable.note],
            tradedAt = this[PortfolioTradesTable.tradedAt],
            createdAt = this[PortfolioTradesTable.createdAt],
            updatedAt = this[PortfolioTradesTable.updatedAt],
            deletedAt = this[PortfolioTradesTable.deletedAt],
            seq = this[PortfolioTradesTable.seq],
        )
}
