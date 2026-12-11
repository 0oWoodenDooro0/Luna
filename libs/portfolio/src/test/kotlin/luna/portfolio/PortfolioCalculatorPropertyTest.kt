package luna.portfolio

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Exhaustive bounded explicit-state model checker for [PortfolioCalculator] (up to [MAX_DEPTH] trades).
 *
 * Verifies all six formal properties directly against production [PortfolioCalculator.replayPosition]:
 * 1. State domain & exact decimal normalization
 * 2. Transitions (fractional shares, repeating-decimal divisors, fees, taxes, profit/loss sells)
 * 3. Preconditions & explicit throw refusals (zero/negative inputs, overselling, currency mismatch)
 * 4. Per-field postconditions on every BUY and SELL transition
 * 5. Global accounting invariants (non-negativity, cost-basis conservation, PnL conservation, permutation invariance)
 * 6. Liveness (every open position can close cleanly to exact zero quantity and zero remaining cost basis)
 */
class PortfolioCalculatorPropertyTest {
    private data class CandidateAction(
        val side: TradeSide,
        val quantity: BigDecimal,
        val price: BigDecimal,
        val fee: BigDecimal,
        val tax: BigDecimal,
        val currency: String = "USD",
    )

    private val validActions =
        listOf(
            CandidateAction(TradeSide.BUY, BigDecimal("0.4"), BigDecimal("10.00000001"), BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.BUY, BigDecimal("1"), BigDecimal("15"), BigDecimal("1"), BigDecimal.ZERO),
            CandidateAction(TradeSide.BUY, BigDecimal("3"), BigDecimal("10"), BigDecimal("1"), BigDecimal("1")),
            CandidateAction(TradeSide.SELL, BigDecimal("0.4"), BigDecimal("12"), BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.SELL, BigDecimal("1"), BigDecimal("20"), BigDecimal("1"), BigDecimal("1")),
            CandidateAction(TradeSide.SELL, BigDecimal("3"), BigDecimal("8"), BigDecimal.ZERO, BigDecimal("1")),
        )

    private val invalidBoundaryActions =
        listOf(
            CandidateAction(TradeSide.BUY, BigDecimal.ZERO, BigDecimal("10"), BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.BUY, BigDecimal("-1"), BigDecimal("10"), BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.BUY, BigDecimal("1"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.BUY, BigDecimal("1"), BigDecimal("10"), BigDecimal("-1"), BigDecimal.ZERO),
            CandidateAction(TradeSide.BUY, BigDecimal("1"), BigDecimal("10"), BigDecimal.ZERO, BigDecimal("-1")),
            CandidateAction(TradeSide.SELL, BigDecimal.ZERO, BigDecimal("10"), BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.SELL, BigDecimal("-0.5"), BigDecimal("10"), BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.SELL, BigDecimal("1"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO),
            CandidateAction(TradeSide.SELL, BigDecimal("1"), BigDecimal("10"), BigDecimal("-1"), BigDecimal.ZERO),
            CandidateAction(TradeSide.SELL, BigDecimal("1"), BigDecimal("10"), BigDecimal.ZERO, BigDecimal("-1")),
        )

    @Test
    fun `exhaustively verifies six properties over all reachable bounded trade sequences`() {
        var statesExplored = 0
        var validTransitionsChecked = 0
        var refusalsChecked = 0
        var livenessChecks = 0

        data class Node(
            val trades: List<StockTrade>,
            val replay: PositionReplayResult?,
        )

        val queue = ArrayDeque<Node>()
        queue.add(Node(trades = emptyList(), replay = null))

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            statesExplored++

            val prevPosition = node.replay?.position
            val prevQty = prevPosition?.quantityHeld ?: BigDecimal.ZERO

            if (node.replay != null) {
                assertGlobalInvariants(node.trades, node.replay)
                if (prevQty.compareTo(BigDecimal.ZERO) > 0) {
                    assertLivenessCanCloseCleanly(node.trades, prevPosition!!)
                    livenessChecks++
                }
            }

            if (node.trades.size >= MAX_DEPTH) continue

            val nextStep = node.trades.size + 1L
            // Check invalid boundary refusals at every non-terminal state
            for (bad in invalidBoundaryActions) {
                val badTrade = toTrade(bad, nextStep)
                assertFailsWith<PortfolioValidationException>(
                    "Expected refusal for invalid action $bad after trace ${traceSummary(node.trades)}",
                ) {
                    PortfolioCalculator.replayPosition(node.trades + badTrade)
                }
                refusalsChecked++
            }
            if (node.trades.isNotEmpty()) {
                val mismatchTrade =
                    toTrade(
                        CandidateAction(
                            TradeSide.BUY,
                            BigDecimal("1"),
                            BigDecimal("10"),
                            BigDecimal.ZERO,
                            BigDecimal.ZERO,
                            currency = "TWD",
                        ),
                        nextStep,
                    )
                assertFailsWith<PortfolioValidationException>(
                    "Expected currency mismatch refusal after trace ${traceSummary(node.trades)}",
                ) {
                    PortfolioCalculator.replayPosition(node.trades + mismatchTrade)
                }
                refusalsChecked++
            }

            // Explore all candidate BUY / SELL transitions
            for (action in validActions) {
                val nextTrade = toTrade(action, nextStep)
                val nextTrades = node.trades + nextTrade
                val shouldRefuse = action.side == TradeSide.SELL && action.quantity.compareTo(prevQty) > 0

                if (shouldRefuse) {
                    assertFailsWith<PortfolioValidationException>(
                        "Expected oversell refusal for $action (held=$prevQty) after trace ${traceSummary(node.trades)}",
                    ) {
                        PortfolioCalculator.replayPosition(nextTrades)
                    }
                    refusalsChecked++
                } else {
                    val nextReplay = PortfolioCalculator.replayPosition(nextTrades)
                    assertStepPostconditions(prevPosition, action, nextReplay, nextTrades)
                    validTransitionsChecked++
                    queue.add(Node(trades = nextTrades, replay = nextReplay))
                }
            }
        }

        assertTrue(statesExplored > 500, "Expected exhaustive exploration of >500 states, got $statesExplored")
        assertTrue(validTransitionsChecked > 500, "Expected >500 valid transitions checked, got $validTransitionsChecked")
        assertTrue(refusalsChecked > 1000, "Expected >1000 refusal checks, got $refusalsChecked")
        assertTrue(livenessChecks > 400, "Expected >400 liveness closure checks, got $livenessChecks")
        println(
            "PROPERTY_CHECK_SUMMARY: level=exhaustive maxDepth=$MAX_DEPTH " +
                "statesExplored=$statesExplored validTransitions=$validTransitionsChecked " +
                "refusals=$refusalsChecked livenessChecks=$livenessChecks",
        )
    }

    private fun assertGlobalInvariants(
        trades: List<StockTrade>,
        replay: PositionReplayResult,
    ) {
        val pos = replay.position
        val ctx = "trace=${traceSummary(trades)}"
        assertTrue(pos.quantityHeld.compareTo(BigDecimal.ZERO) >= 0, "quantityHeld must be >= 0 ($ctx)")
        assertTrue(pos.totalCost.compareTo(BigDecimal.ZERO) >= 0, "totalCost must be >= 0 ($ctx)")
        assertTrue(pos.averageCost.compareTo(BigDecimal.ZERO) >= 0, "averageCost must be >= 0 ($ctx)")

        if (pos.quantityHeld.compareTo(BigDecimal.ZERO) == 0) {
            assertEquals(0, pos.totalCost.compareTo(BigDecimal.ZERO), "Closed position must have totalCost == 0 ($ctx)")
            assertEquals(0, pos.averageCost.compareTo(BigDecimal.ZERO), "Closed position must have averageCost == 0 ($ctx)")
            assertEquals(
                0,
                pos.realizedPnl.compareTo(pos.totalSoldNetProceeds.subtract(pos.totalBoughtCost)),
                "Closed position realizedPnl must equal totalSoldNetProceeds - totalBoughtCost ($ctx)",
            )
        } else {
            assertTrue(pos.totalCost.compareTo(BigDecimal.ZERO) > 0, "Open position must have totalCost > 0 ($ctx)")
            assertTrue(pos.averageCost.compareTo(BigDecimal.ZERO) > 0, "Open position must have averageCost > 0 ($ctx)")
        }

        // Exact Share Conservation
        assertEquals(
            0,
            pos.quantityHeld.compareTo(pos.totalBoughtQuantity.subtract(pos.totalSoldQuantity)),
            "Share conservation violated ($ctx)",
        )

        // Exact Cost Basis Conservation
        val totalCostRemoved = replay.entries.fold(BigDecimal.ZERO) { acc, e -> acc.add(e.costBasisRemoved) }
        assertEquals(
            0,
            pos.totalBoughtCost.compareTo(pos.totalCost.add(totalCostRemoved)),
            "Cost basis conservation violated ($ctx)",
        )

        // Exact Realized PnL Conservation
        assertEquals(
            0,
            pos.realizedPnl.compareTo(pos.totalSoldNetProceeds.subtract(totalCostRemoved)),
            "Realized PnL conservation violated ($ctx)",
        )

        // Chronological permutation invariance
        val reversedPosition = PortfolioCalculator.replayPosition(trades.reversed()).position
        assertEquals(pos, reversedPosition, "Chronological replay must be invariant to input list permutation ($ctx)")
    }

    private fun assertStepPostconditions(
        prev: StockPosition?,
        action: CandidateAction,
        nextReplay: PositionReplayResult,
        trades: List<StockTrade>,
    ) {
        val next = nextReplay.position
        val lastEntry = nextReplay.entries.last()
        val ctx = "trace=${traceSummary(trades)}"

        val prevQty = prev?.quantityHeld ?: BigDecimal.ZERO
        val prevCost = prev?.totalCost ?: BigDecimal.ZERO
        val prevPnl = prev?.realizedPnl ?: BigDecimal.ZERO
        val prevBoughtQty = prev?.totalBoughtQuantity ?: BigDecimal.ZERO
        val prevBoughtCost = prev?.totalBoughtCost ?: BigDecimal.ZERO
        val prevSoldQty = prev?.totalSoldQuantity ?: BigDecimal.ZERO
        val prevSoldProceeds = prev?.totalSoldNetProceeds ?: BigDecimal.ZERO
        val prevFees = prev?.totalFees ?: BigDecimal.ZERO
        val prevTaxes = prev?.totalTaxes ?: BigDecimal.ZERO
        val prevCount = prev?.tradeCount ?: 0

        assertEquals(prevCount + 1, next.tradeCount, "tradeCount postcondition ($ctx)")
        assertEquals(0, next.totalFees.compareTo(prevFees.add(action.fee)), "totalFees postcondition ($ctx)")
        assertEquals(0, next.totalTaxes.compareTo(prevTaxes.add(action.tax)), "totalTaxes postcondition ($ctx)")

        val gross = action.quantity.multiply(action.price)
        when (action.side) {
            TradeSide.BUY -> {
                val buyCost = gross.add(action.fee).add(action.tax)
                assertEquals(0, next.quantityHeld.compareTo(prevQty.add(action.quantity)), "BUY qty postcondition ($ctx)")
                assertEquals(0, next.totalCost.compareTo(prevCost.add(buyCost)), "BUY totalCost postcondition ($ctx)")
                assertEquals(0, next.realizedPnl.compareTo(prevPnl), "BUY realizedPnl must remain unchanged ($ctx)")
                assertEquals(0, next.totalBoughtQuantity.compareTo(prevBoughtQty.add(action.quantity)), "BUY boughtQty ($ctx)")
                assertEquals(0, next.totalBoughtCost.compareTo(prevBoughtCost.add(buyCost)), "BUY boughtCost ($ctx)")
                assertEquals(0, next.totalSoldQuantity.compareTo(prevSoldQty), "BUY soldQty unchanged ($ctx)")
                assertEquals(0, next.totalSoldNetProceeds.compareTo(prevSoldProceeds), "BUY soldProceeds unchanged ($ctx)")
                assertEquals(0, lastEntry.costBasisRemoved.compareTo(BigDecimal.ZERO), "BUY costBasisRemoved == 0 ($ctx)")
                assertEquals(0, lastEntry.realizedPnl.compareTo(BigDecimal.ZERO), "BUY entry realizedPnl == 0 ($ctx)")
            }

            TradeSide.SELL -> {
                val netProceeds = gross.subtract(action.fee).subtract(action.tax)
                val expectedQty = prevQty.subtract(action.quantity)
                assertEquals(0, next.quantityHeld.compareTo(expectedQty), "SELL qty postcondition ($ctx)")
                assertEquals(0, next.totalBoughtQuantity.compareTo(prevBoughtQty), "SELL boughtQty unchanged ($ctx)")
                assertEquals(0, next.totalBoughtCost.compareTo(prevBoughtCost), "SELL boughtCost unchanged ($ctx)")
                assertEquals(0, next.totalSoldQuantity.compareTo(prevSoldQty.add(action.quantity)), "SELL soldQty ($ctx)")
                assertEquals(0, next.totalSoldNetProceeds.compareTo(prevSoldProceeds.add(netProceeds)), "SELL proceeds ($ctx)")
                assertTrue(lastEntry.costBasisRemoved.compareTo(BigDecimal.ZERO) >= 0, "SELL costRemoved >= 0 ($ctx)")
                assertTrue(lastEntry.costBasisRemoved.compareTo(prevCost) <= 0, "SELL costRemoved <= prevCost ($ctx)")
                if (expectedQty.compareTo(BigDecimal.ZERO) == 0) {
                    assertEquals(0, lastEntry.costBasisRemoved.compareTo(prevCost), "Full exit must remove exact prevCost ($ctx)")
                    assertEquals(0, next.totalCost.compareTo(BigDecimal.ZERO), "Full exit totalCost == 0 ($ctx)")
                    assertEquals(0, next.averageCost.compareTo(BigDecimal.ZERO), "Full exit averageCost == 0 ($ctx)")
                } else {
                    assertEquals(
                        0,
                        next.totalCost.compareTo(prevCost.subtract(lastEntry.costBasisRemoved)),
                        "Partial sell totalCost postcondition ($ctx)",
                    )
                }
                val expectedTradePnl = netProceeds.subtract(lastEntry.costBasisRemoved)
                assertEquals(0, lastEntry.realizedPnl.compareTo(expectedTradePnl), "SELL entry realizedPnl ($ctx)")
                assertEquals(0, next.realizedPnl.compareTo(prevPnl.add(expectedTradePnl)), "SELL cumulative PnL ($ctx)")
            }
        }
    }

    private fun assertLivenessCanCloseCleanly(
        trades: List<StockTrade>,
        openPos: StockPosition,
    ) {
        val closeTrade =
            toTrade(
                CandidateAction(
                    side = TradeSide.SELL,
                    quantity = openPos.quantityHeld,
                    price = BigDecimal("10"),
                    fee = BigDecimal.ZERO,
                    tax = BigDecimal.ZERO,
                ),
                step = trades.size + 1L,
            )
        val closed = PortfolioCalculator.replayPosition(trades + closeTrade).position
        assertEquals(0, closed.quantityHeld.compareTo(BigDecimal.ZERO), "Liveness: full close must reach zero quantity")
        assertEquals(0, closed.totalCost.compareTo(BigDecimal.ZERO), "Liveness: full close must reach zero cost basis")
        assertEquals(0, closed.averageCost.compareTo(BigDecimal.ZERO), "Liveness: full close must reach zero average cost")
    }

    private fun toTrade(
        action: CandidateAction,
        step: Long,
    ): StockTrade =
        StockTrade(
            id = "t-$step",
            ownerId = "model-owner",
            market = StockMarket.US,
            symbol = "MODEL",
            side = action.side,
            quantity = action.quantity,
            price = action.price,
            currency = action.currency,
            fee = action.fee,
            tax = action.tax,
            tradedAt = step * 1_000L,
            createdAt = step * 1_000L,
            updatedAt = step * 1_000L,
            seq = step,
        )

    private fun traceSummary(trades: List<StockTrade>): String =
        trades.joinToString(" -> ") { "${it.side}(q=${it.quantity},p=${it.price},f=${it.fee},t=${it.tax})" }

    companion object {
        private const val MAX_DEPTH = 5
    }
}
