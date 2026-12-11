package luna.portfolio

import kotlinx.coroutines.test.runTest
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertFailsWith

class PortfolioServiceTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var dbPath: Path
    private lateinit var sqlite: SqliteRuntime
    private lateinit var service: PortfolioService
    private val fixedInstant = Instant.parse("2026-12-11T02:00:00Z")
    private val fixedClock = Clock.fixed(fixedInstant, ZoneOffset.UTC)

    @BeforeEach
    fun setUp() {
        dbPath = tempDir.resolve("portfolio.db")
        sqlite = PortfolioDatabase.connect(dbPath.toString())
        service = PortfolioService(PortfolioRepository(sqlite), fixedClock)
    }

    @AfterEach
    fun tearDown() {
        sqlite.close()
    }

    @Test
    fun `connect configures SQLite WAL mode and busy_timeout`() =
        runTest {
            val runtime = PortfolioDatabase.connect(dbPath.toString())
            runtime.use { opened ->
                var journalMode = ""
                var busyTimeout = -1
                opened.read {
                    exec("PRAGMA journal_mode;") { rs ->
                        if (rs.next()) journalMode = rs.getString(1)
                    }
                    exec("PRAGMA busy_timeout;") { rs ->
                        if (rs.next()) busyTimeout = rs.getInt(1)
                    }
                }
                assertEquals("wal", journalMode.lowercase())
                assertEquals(5000, busyTimeout)
            }
            assertTrue(runtime.isClosed, "PortfolioDatabase runtime should be closed after use block exits")
        }

    @Test
    fun `records US and TW trades and summarizes holdings grouped by market and currency`() =
        runTest {
            val twBuy =
                service.recordTrade(
                    ownerId = "user-1",
                    request =
                        RecordTradeRequest(
                            market = StockMarket.TW,
                            symbol = "2330",
                            name = "台積電",
                            side = TradeSide.BUY,
                            quantity = "1000",
                            price = "600",
                            fee = "855",
                            note = "Core holding",
                            tradedAt = 1_000L,
                        ),
                )
            assertEquals("TWD", twBuy.trade.currency)
            assertEquals(BigDecimal("1000"), twBuy.position.quantityHeld)
            assertEquals(BigDecimal("600.855"), twBuy.position.averageCost)

            val usBuy =
                service.recordTrade(
                    ownerId = "user-1",
                    request =
                        RecordTradeRequest(
                            market = StockMarket.US,
                            symbol = " aapl ",
                            name = "Apple",
                            side = TradeSide.BUY,
                            quantity = "2.5",
                            price = "200",
                            tradedAt = 2_000L,
                        ),
                )
            assertEquals("AAPL", usBuy.trade.symbol)
            assertEquals("USD", usBuy.trade.currency)
            assertEquals(BigDecimal("2.5"), usBuy.position.quantityHeld)
            assertEquals(BigDecimal("500"), usBuy.position.totalCost)

            val usSell =
                service.recordTrade(
                    ownerId = "user-1",
                    request =
                        RecordTradeRequest(
                            market = StockMarket.US,
                            symbol = "AAPL",
                            side = TradeSide.SELL,
                            quantity = "1.0",
                            price = "240",
                            fee = "1",
                            tradedAt = 3_000L,
                        ),
                )
            assertEquals(BigDecimal("1.5"), usSell.position.quantityHeld)
            assertEquals(BigDecimal("200"), usSell.position.averageCost)
            assertEquals(BigDecimal("300"), usSell.position.totalCost)
            assertEquals(BigDecimal("39"), usSell.position.realizedPnl)

            val summary = service.getSummary(ownerId = "user-1")
            assertEquals(2, summary.positions.size)
            assertEquals(2, summary.totalsByMarketCurrency.size)

            val twTotals = summary.totalsByMarketCurrency.first { it.market == StockMarket.TW }
            assertEquals("TWD", twTotals.currency)
            assertEquals(1, twTotals.openPositionCount)
            assertEquals(0, twTotals.closedPositionCount)
            assertEquals(BigDecimal("600855"), twTotals.totalCostBasis)

            val usTotals = summary.totalsByMarketCurrency.first { it.market == StockMarket.US }
            assertEquals("USD", usTotals.currency)
            assertEquals(1, usTotals.openPositionCount)
            assertEquals(BigDecimal("300"), usTotals.totalCostBasis)
            assertEquals(BigDecimal("39"), usTotals.totalRealizedPnl)

            val twOnly = service.getSummary(ownerId = "user-1", market = StockMarket.TW)
            assertEquals(1, twOnly.positions.size)
            assertEquals("2330", twOnly.positions.single().symbol)
        }

    @Test
    fun `isolates trades and positions strictly by ownerId`() =
        runTest {
            val created =
                service.recordTrade(
                    ownerId = "owner-a",
                    request =
                        RecordTradeRequest(
                            market = StockMarket.US,
                            symbol = "NVDA",
                            side = TradeSide.BUY,
                            quantity = "5",
                            price = "100",
                            tradedAt = 1_000L,
                        ),
                )

            assertNull(service.getHolding("owner-b", StockMarket.US, "NVDA"))
            assertTrue(service.listTrades("owner-b").isEmpty(), "owner-b must not see owner-a trades")
            assertNull(service.updateTrade("owner-b", created.trade.id, UpdateTradeRequest(price = "120")))
            assertNull(service.deleteTrade("owner-b", created.trade.id))
            assertNotNull(service.getHolding("owner-a", StockMarket.US, "NVDA"))
        }

    @Test
    fun `rejects overselling on record update and delete without mutating stored data`() =
        runTest {
            assertFailsWith<PortfolioValidationException> {
                service.recordTrade(
                    ownerId = "user-1",
                    request =
                        RecordTradeRequest(
                            market = StockMarket.US,
                            symbol = "TSLA",
                            side = TradeSide.SELL,
                            quantity = "1",
                            price = "200",
                            tradedAt = 1_000L,
                        ),
                )
            }

            val buy =
                service
                    .recordTrade(
                        ownerId = "user-1",
                        request =
                            RecordTradeRequest(
                                market = StockMarket.US,
                                symbol = "TSLA",
                                side = TradeSide.BUY,
                                quantity = "10",
                                price = "200",
                                tradedAt = 1_000L,
                            ),
                    ).trade
            service.recordTrade(
                ownerId = "user-1",
                request =
                    RecordTradeRequest(
                        market = StockMarket.US,
                        symbol = "TSLA",
                        side = TradeSide.SELL,
                        quantity = "6",
                        price = "220",
                        tradedAt = 2_000L,
                    ),
            )

            assertFailsWith<PortfolioValidationException> {
                service.updateTrade("user-1", buy.id, UpdateTradeRequest(quantity = "5"))
            }
            assertFailsWith<PortfolioValidationException> {
                service.updateTrade("user-1", buy.id, UpdateTradeRequest(tradedAt = 3_000L))
            }
            assertFailsWith<PortfolioValidationException> {
                service.updateTrade("user-1", buy.id, UpdateTradeRequest(symbol = "MSFT"))
            }
            assertFailsWith<PortfolioValidationException> {
                service.deleteTrade("user-1", buy.id)
            }

            val holding = service.getHolding("user-1", StockMarket.US, "TSLA")
            assertNotNull(holding)
            assertEquals(BigDecimal("4"), holding!!.position.quantityHeld)
            assertEquals(BigDecimal("200"), holding.position.averageCost)
        }

    @Test
    fun `rejects currency mismatch for existing symbol`() =
        runTest {
            service.recordTrade(
                ownerId = "user-1",
                request =
                    RecordTradeRequest(
                        market = StockMarket.US,
                        symbol = "MSFT",
                        side = TradeSide.BUY,
                        quantity = "2",
                        price = "400",
                        currency = "USD",
                        tradedAt = 1_000L,
                    ),
            )

            assertFailsWith<PortfolioValidationException> {
                service.recordTrade(
                    ownerId = "user-1",
                    request =
                        RecordTradeRequest(
                            market = StockMarket.US,
                            symbol = "MSFT",
                            side = TradeSide.BUY,
                            quantity = "1",
                            price = "12000",
                            currency = "TWD",
                            tradedAt = 2_000L,
                        ),
                )
            }
        }

    @Test
    fun `supports updateTrade clear flags symbol migration soft delete and closed position visibility`() =
        runTest {
            val buy =
                service
                    .recordTrade(
                        ownerId = "user-1",
                        request =
                            RecordTradeRequest(
                                market = StockMarket.TW,
                                symbol = "0050",
                                name = "台灣50",
                                side = TradeSide.BUY,
                                quantity = "100",
                                price = "150",
                                note = "initial note",
                                tradedAt = 1_000L,
                            ),
                    ).trade

            val updated =
                service.updateTrade(
                    ownerId = "user-1",
                    tradeId = buy.id,
                    request =
                        UpdateTradeRequest(
                            price = "160",
                            fee = "20",
                            clearNote = true,
                        ),
                )
            assertNotNull(updated)
            assertNull(updated!!.trade.note)
            assertEquals(BigDecimal("160.2"), updated.position.averageCost)

            val sell =
                service
                    .recordTrade(
                        ownerId = "user-1",
                        request =
                            RecordTradeRequest(
                                market = StockMarket.TW,
                                symbol = "0050",
                                side = TradeSide.SELL,
                                quantity = "100",
                                price = "180",
                                fee = "20",
                                tax = "18",
                                tradedAt = 2_000L,
                            ),
                    ).trade

            val openOnly = service.getSummary("user-1", includeClosed = false)
            assertTrue(openOnly.positions.isEmpty(), "Closed position should be excluded when includeClosed=false")
            assertEquals(1, openOnly.totalsByMarketCurrency.single().closedPositionCount)

            val withClosed = service.getSummary("user-1", includeClosed = true)
            assertEquals(1, withClosed.positions.size)
            assertEquals(BigDecimal.ZERO, withClosed.positions.single().quantityHeld)
            assertEquals(BigDecimal("1942"), withClosed.positions.single().realizedPnl)

            val deletedSell = service.deleteTrade("user-1", sell.id)
            assertNotNull(deletedSell)
            assertNotNull(deletedSell!!.trade.deletedAt)
            assertEquals(BigDecimal("100"), deletedSell.remainingPosition?.quantityHeld)

            val deletedBuy = service.deleteTrade("user-1", buy.id)
            assertNotNull(deletedBuy)
            assertNull(deletedBuy!!.remainingPosition)
            assertNull(service.getHolding("user-1", StockMarket.TW, "0050"))
            assertTrue(service.listTrades("user-1").isEmpty(), "Soft-deleted trades should be hidden by default")
            assertEquals(2, service.listTrades("user-1", TradeQuery(includeDeleted = true)).size)
        }

    @Test
    fun `filters and paginates listTrades accurately`() =
        runTest {
            service.recordTrade(
                "user-1",
                RecordTradeRequest(StockMarket.US, "AAPL", side = TradeSide.BUY, quantity = "1", price = "100", tradedAt = 100L),
            )
            service.recordTrade(
                "user-1",
                RecordTradeRequest(StockMarket.US, "AAPL", side = TradeSide.SELL, quantity = "1", price = "120", tradedAt = 200L),
            )
            service.recordTrade(
                "user-1",
                RecordTradeRequest(StockMarket.TW, "2330", side = TradeSide.BUY, quantity = "100", price = "600", tradedAt = 300L),
            )

            val usSells =
                service.listTrades(
                    "user-1",
                    TradeQuery(market = StockMarket.US, symbol = "aapl", side = TradeSide.SELL),
                )
            assertEquals(1, usSells.size)
            assertEquals(200L, usSells.single().tradedAt)

            val ranged = service.listTrades("user-1", TradeQuery(fromEpochMs = 150L, toEpochMs = 250L))
            assertEquals(1, ranged.size)
            assertEquals(200L, ranged.single().tradedAt)

            val paged = service.listTrades("user-1", TradeQuery(limit = 2, offset = 1))
            assertEquals(2, paged.size)
            assertEquals(200L, paged[0].tradedAt)
            assertEquals(100L, paged[1].tradedAt)
        }
}
