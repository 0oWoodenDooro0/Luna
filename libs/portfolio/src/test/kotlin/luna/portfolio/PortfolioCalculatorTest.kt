package luna.portfolio

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PortfolioCalculatorTest {
    @Test
    fun `calculates TW stock buys and partial sell with moving weighted average fees and tax`() {
        val trades =
            listOf(
                trade(
                    id = "t1",
                    market = StockMarket.TW,
                    symbol = "2330",
                    name = "台積電",
                    side = TradeSide.BUY,
                    quantity = "1000",
                    price = "600",
                    currency = "TWD",
                    fee = "855",
                    tradedAt = 1_000L,
                    seq = 1L,
                ),
                trade(
                    id = "t2",
                    market = StockMarket.TW,
                    symbol = "2330",
                    side = TradeSide.BUY,
                    quantity = "500",
                    price = "660",
                    currency = "TWD",
                    fee = "470",
                    tradedAt = 2_000L,
                    seq = 2L,
                ),
                trade(
                    id = "t3",
                    market = StockMarket.TW,
                    symbol = "2330",
                    side = TradeSide.SELL,
                    quantity = "500",
                    price = "700",
                    currency = "TWD",
                    fee = "498",
                    tax = "1050",
                    tradedAt = 3_000L,
                    seq = 3L,
                ),
            )

        val replay = PortfolioCalculator.replayPosition(trades)
        val position = replay.position

        assertEquals(StockMarket.TW, position.market)
        assertEquals("2330", position.symbol)
        assertEquals("台積電", position.name)
        assertEquals("TWD", position.currency)
        assertEquals(BigDecimal("1000"), position.quantityHeld)
        assertEquals(BigDecimal("620.883333"), position.averageCost)
        assertEquals(BigDecimal("620883.33333333"), position.totalCost)
        assertEquals(BigDecimal("38010.33333333"), position.realizedPnl)
        assertEquals(BigDecimal("1500"), position.totalBoughtQuantity)
        assertEquals(BigDecimal("931325"), position.totalBoughtCost)
        assertEquals(BigDecimal("500"), position.totalSoldQuantity)
        assertEquals(BigDecimal("348452"), position.totalSoldNetProceeds)
        assertEquals(BigDecimal("1823"), position.totalFees)
        assertEquals(BigDecimal("1050"), position.totalTaxes)
        assertEquals(3, position.tradeCount)
        assertEquals(3_000L, position.lastTradedAt)

        val totalCostRemoved = replay.entries.fold(BigDecimal.ZERO) { acc, e -> acc.add(e.costBasisRemoved) }
        assertEquals(
            0,
            position.totalBoughtCost.compareTo(position.totalCost.add(totalCostRemoved)),
            "Total bought cost must equal remaining cost plus removed cost basis",
        )
    }

    @Test
    fun `handles US fractional shares full exit and re-entry while preserving cumulative realized pnl`() {
        val trades =
            listOf(
                trade(
                    id = "u1",
                    market = StockMarket.US,
                    symbol = "AAPL",
                    name = "Apple",
                    side = TradeSide.BUY,
                    quantity = "0.5",
                    price = "200",
                    currency = "USD",
                    tradedAt = 100L,
                    seq = 1L,
                ),
                trade(
                    id = "u2",
                    market = StockMarket.US,
                    symbol = "AAPL",
                    side = TradeSide.BUY,
                    quantity = "0.25",
                    price = "260",
                    currency = "USD",
                    tradedAt = 200L,
                    seq = 2L,
                ),
                trade(
                    id = "u3",
                    market = StockMarket.US,
                    symbol = "AAPL",
                    side = TradeSide.SELL,
                    quantity = "0.75",
                    price = "240",
                    currency = "USD",
                    tradedAt = 300L,
                    seq = 3L,
                ),
                trade(
                    id = "u4",
                    market = StockMarket.US,
                    symbol = "AAPL",
                    name = "Apple Inc.",
                    side = TradeSide.BUY,
                    quantity = "1.5",
                    price = "250",
                    currency = "USD",
                    tradedAt = 400L,
                    seq = 4L,
                ),
            )

        val replay = PortfolioCalculator.replayPosition(trades)
        val afterExit = replay.entries[2]
        assertEquals(BigDecimal.ZERO, afterExit.quantityAfter)
        assertEquals(BigDecimal.ZERO, afterExit.averageCostAfter)
        assertEquals(BigDecimal.ZERO, afterExit.totalCostAfter)
        assertEquals(BigDecimal("15"), afterExit.realizedPnl)

        val position = replay.position
        assertEquals("Apple Inc.", position.name)
        assertEquals(BigDecimal("1.5"), position.quantityHeld)
        assertEquals(BigDecimal("250"), position.averageCost)
        assertEquals(BigDecimal("375"), position.totalCost)
        assertEquals(BigDecimal("15"), position.realizedPnl)
    }

    @Test
    fun `preserves exact cost basis conservation across repeating decimal partial sells to zero`() {
        val trades =
            listOf(
                trade(id = "b1", side = TradeSide.BUY, quantity = "3", price = "100", fee = "1", tradedAt = 1L, seq = 1L),
                trade(id = "s1", side = TradeSide.SELL, quantity = "1", price = "110", tradedAt = 2L, seq = 2L),
                trade(id = "s2", side = TradeSide.SELL, quantity = "1", price = "120", tradedAt = 3L, seq = 3L),
                trade(id = "s3", side = TradeSide.SELL, quantity = "1", price = "130", tradedAt = 4L, seq = 4L),
            )

        val position = PortfolioCalculator.replayPosition(trades).position
        assertEquals(BigDecimal.ZERO, position.quantityHeld)
        assertEquals(BigDecimal.ZERO, position.averageCost)
        assertEquals(BigDecimal.ZERO, position.totalCost)
        assertEquals(BigDecimal("59"), position.realizedPnl)
    }

    @Test
    fun `replays backdated trades in chronological order regardless of input list order`() {
        val trades =
            listOf(
                trade(id = "late-sell", side = TradeSide.SELL, quantity = "5", price = "150", tradedAt = 300L, seq = 1L),
                trade(id = "early-buy", side = TradeSide.BUY, quantity = "10", price = "100", tradedAt = 100L, seq = 2L),
                trade(id = "mid-buy", side = TradeSide.BUY, quantity = "10", price = "120", tradedAt = 200L, seq = 3L),
            )

        val position = PortfolioCalculator.replayPosition(trades).position
        assertEquals(BigDecimal("15"), position.quantityHeld)
        assertEquals(BigDecimal("110"), position.averageCost)
        assertEquals(BigDecimal("1650"), position.totalCost)
        assertEquals(BigDecimal("200"), position.realizedPnl)
    }

    @Test
    fun `rejects overselling even when a later buy makes final net shares positive`() {
        val trades =
            listOf(
                trade(id = "b1", side = TradeSide.BUY, quantity = "5", price = "100", tradedAt = 100L, seq = 1L),
                trade(id = "s1", side = TradeSide.SELL, quantity = "8", price = "110", tradedAt = 200L, seq = 2L),
                trade(id = "b2", side = TradeSide.BUY, quantity = "10", price = "120", tradedAt = 300L, seq = 3L),
            )

        val ex = assertFailsWith<PortfolioValidationException> { PortfolioCalculator.replayPosition(trades) }
        assertTrue(ex.message!!.contains("Insufficient shares"), "Expected insufficient shares error, got: ${ex.message}")
    }

    @Test
    fun `rejects currency mismatch within the same position`() {
        val trades =
            listOf(
                trade(id = "b1", currency = "USD", side = TradeSide.BUY, quantity = "1", price = "100", tradedAt = 1L, seq = 1L),
                trade(id = "b2", currency = "TWD", side = TradeSide.BUY, quantity = "1", price = "3000", tradedAt = 2L, seq = 2L),
            )

        val ex = assertFailsWith<PortfolioValidationException> { PortfolioCalculator.replayPosition(trades) }
        assertTrue(ex.message!!.contains("Currency mismatch"), "Expected currency mismatch error, got: ${ex.message}")
    }

    private fun trade(
        id: String,
        market: StockMarket = StockMarket.US,
        symbol: String = "NVDA",
        name: String? = null,
        side: TradeSide,
        quantity: String,
        price: String,
        currency: String = market.defaultCurrency,
        fee: String = "0",
        tax: String = "0",
        tradedAt: Long,
        createdAt: Long = tradedAt,
        seq: Long = 0L,
    ): StockTrade =
        StockTrade(
            id = id,
            ownerId = "owner-1",
            market = market,
            symbol = symbol,
            name = name,
            side = side,
            quantity = BigDecimal(quantity),
            price = BigDecimal(price),
            currency = currency,
            fee = BigDecimal(fee),
            tax = BigDecimal(tax),
            tradedAt = tradedAt,
            createdAt = createdAt,
            updatedAt = createdAt,
            seq = seq,
        )
}
