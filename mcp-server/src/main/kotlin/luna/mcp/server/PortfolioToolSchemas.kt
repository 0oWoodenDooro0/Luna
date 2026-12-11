package luna.mcp.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import luna.portfolio.MarketCurrencySummary
import luna.portfolio.PortfolioDecimals
import luna.portfolio.PortfolioSummary
import luna.portfolio.StockPosition
import luna.portfolio.StockTrade
import luna.portfolio.TradeReplayEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal object PortfolioToolSchemas {
    fun recordTradeSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("market") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("US"))
                        add(JsonPrimitive("TW"))
                    }
                    put("description", "Stock market: 'US' (United States) or 'TW' (Taiwan).")
                }
                putJsonObject("symbol") {
                    put("type", "string")
                    put("description", "Ticker symbol, e.g. 'AAPL', 'NVDA', '2330', '0050'. Normalized to uppercase.")
                }
                putJsonObject("name") {
                    put("type", "string")
                    put("description", "Optional human-readable stock name, e.g. '台積電' or 'Apple Inc.'.")
                }
                putJsonObject("side") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("BUY"))
                        add(JsonPrimitive("SELL"))
                    }
                    put("description", "Trade direction: 'BUY' or 'SELL'.")
                }
                putJsonObject("quantity") {
                    put("type", "string")
                    put(
                        "description",
                        "Share quantity as a positive decimal string or number (in shares / 股, supporting US fractional shares and TW odd lots; convert TW lots 張 by multiplying by 1000).",
                    )
                }
                putJsonObject("price") {
                    put("type", "string")
                    put("description", "Execution price per share as a positive decimal string or number.")
                }
                putJsonObject("currency") {
                    put("type", "string")
                    put("description", "Optional 3-letter ISO-4217 currency code. Defaults to 'USD' for US and 'TWD' for TW.")
                }
                putJsonObject("fee") {
                    put("type", "string")
                    put("description", "Optional brokerage commission fee (>= 0, default '0'). Included in cost basis and realized PnL.")
                }
                putJsonObject("tax") {
                    put("type", "string")
                    put("description", "Optional transaction tax (>= 0, default '0', e.g. Taiwan 證交稅). Included in cost basis and realized PnL.")
                }
                putJsonObject("note") {
                    put("type", "string")
                    put("description", "Optional free-form trade note (e.g. broker or thesis).")
                }
                putJsonObject("traded_at") {
                    put("type", "string")
                    put("description", "Optional trade date/time ('YYYY-MM-DD' or ISO-8601 datetime). Defaults to now.")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("market"))
                add(JsonPrimitive("symbol"))
                add(JsonPrimitive("side"))
                add(JsonPrimitive("quantity"))
                add(JsonPrimitive("price"))
            }
        }

    fun listTradesSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("market") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("US"))
                        add(JsonPrimitive("TW"))
                    }
                    put("description", "Optional market filter ('US' or 'TW').")
                }
                putJsonObject("symbol") {
                    put("type", "string")
                    put("description", "Optional exact ticker symbol filter (case-insensitive).")
                }
                putJsonObject("side") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("BUY"))
                        add(JsonPrimitive("SELL"))
                    }
                    put("description", "Optional trade side filter ('BUY' or 'SELL').")
                }
                putJsonObject("from") {
                    put("type", "string")
                    put("description", "Optional inclusive start date ('YYYY-MM-DD' or ISO-8601 datetime).")
                }
                putJsonObject("to") {
                    put("type", "string")
                    put("description", "Optional inclusive end date ('YYYY-MM-DD' or ISO-8601 datetime).")
                }
                putJsonObject("limit") {
                    put("type", "integer")
                    put("description", "Maximum trades to return (1..200, default 50).")
                }
                putJsonObject("offset") {
                    put("type", "integer")
                    put("description", "Pagination offset (>= 0, default 0).")
                }
                putJsonObject("include_deleted") {
                    put("type", "boolean")
                    put("description", "Include soft-deleted trades (default false).")
                }
            }
        }

    fun getHoldingSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("market") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("US"))
                        add(JsonPrimitive("TW"))
                    }
                    put("description", "Stock market ('US' or 'TW').")
                }
                putJsonObject("symbol") {
                    put("type", "string")
                    put("description", "Ticker symbol, e.g. 'AAPL' or '2330'.")
                }
                putJsonObject("include_trades") {
                    put("type", "boolean")
                    put("description", "Include chronological trade replay history with per-trade realized PnL (default true).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("market"))
                add(JsonPrimitive("symbol"))
            }
        }

    fun getSummarySchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("market") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("US"))
                        add(JsonPrimitive("TW"))
                    }
                    put("description", "Optional market filter ('US' or 'TW'). Omit to include both.")
                }
                putJsonObject("include_closed") {
                    put("type", "boolean")
                    put("description", "Include fully sold (zero-share) positions in the positions array (default false).")
                }
            }
        }

    fun updateTradeSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("id") {
                    put("type", "string")
                    put("description", "Trade ID to update.")
                }
                putJsonObject("market") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("US"))
                        add(JsonPrimitive("TW"))
                    }
                }
                putJsonObject("symbol") { put("type", "string") }
                putJsonObject("name") { put("type", "string") }
                putJsonObject("clear_name") { put("type", "boolean") }
                putJsonObject("side") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(JsonPrimitive("BUY"))
                        add(JsonPrimitive("SELL"))
                    }
                }
                putJsonObject("quantity") { put("type", "string") }
                putJsonObject("price") { put("type", "string") }
                putJsonObject("currency") { put("type", "string") }
                putJsonObject("fee") { put("type", "string") }
                putJsonObject("tax") { put("type", "string") }
                putJsonObject("note") { put("type", "string") }
                putJsonObject("clear_note") { put("type", "boolean") }
                putJsonObject("traded_at") { put("type", "string") }
            }
            putJsonArray("required") {
                add(JsonPrimitive("id"))
            }
        }

    fun deleteTradeSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("id") {
                    put("type", "string")
                    put("description", "Trade ID to soft-delete.")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("id"))
            }
        }

    fun tradeToJson(
        trade: StockTrade,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("id", trade.id)
            put("market", trade.market.name)
            put("symbol", trade.symbol)
            trade.name?.let { put("name", it) }
            put("side", trade.side.name)
            put("quantity", PortfolioDecimals.formatPlain(trade.quantity))
            put("price", PortfolioDecimals.formatPlain(trade.price))
            put("currency", trade.currency)
            put("fee", PortfolioDecimals.formatPlain(trade.fee))
            put("tax", PortfolioDecimals.formatPlain(trade.tax))
            trade.note?.let { put("note", it) }
            put("traded_at", formatEpoch(trade.tradedAt, timezone))
            put("traded_at_epoch_ms", trade.tradedAt)
            put("created_at", formatEpoch(trade.createdAt, timezone))
            put("updated_at", formatEpoch(trade.updatedAt, timezone))
            trade.deletedAt?.let { put("deleted_at", formatEpoch(it, timezone)) }
        }

    fun positionToJson(
        position: StockPosition,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("market", position.market.name)
            put("symbol", position.symbol)
            position.name?.let { put("name", it) }
            put("currency", position.currency)
            put("quantity_held", PortfolioDecimals.formatPlain(position.quantityHeld))
            put("average_cost", PortfolioDecimals.formatPlain(position.averageCost))
            put("total_cost", PortfolioDecimals.formatPlain(position.totalCost))
            put("realized_pnl", PortfolioDecimals.formatPlain(position.realizedPnl))
            put("total_bought_quantity", PortfolioDecimals.formatPlain(position.totalBoughtQuantity))
            put("total_bought_cost", PortfolioDecimals.formatPlain(position.totalBoughtCost))
            put("total_sold_quantity", PortfolioDecimals.formatPlain(position.totalSoldQuantity))
            put("total_sold_net_proceeds", PortfolioDecimals.formatPlain(position.totalSoldNetProceeds))
            put("total_fees", PortfolioDecimals.formatPlain(position.totalFees))
            put("total_taxes", PortfolioDecimals.formatPlain(position.totalTaxes))
            put("trade_count", position.tradeCount)
            put("last_traded_at", formatEpoch(position.lastTradedAt, timezone))
        }

    fun replayEntryToJson(
        entry: TradeReplayEntry,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("trade", tradeToJson(entry.trade, timezone))
            put("gross_amount", PortfolioDecimals.formatPlain(entry.grossAmount))
            put("net_cash_flow", PortfolioDecimals.formatPlain(entry.netCashFlow))
            put("cost_basis_removed", PortfolioDecimals.formatPlain(entry.costBasisRemoved))
            put("realized_pnl", PortfolioDecimals.formatPlain(entry.realizedPnl))
            put("quantity_after", PortfolioDecimals.formatPlain(entry.quantityAfter))
            put("average_cost_after", PortfolioDecimals.formatPlain(entry.averageCostAfter))
            put("total_cost_after", PortfolioDecimals.formatPlain(entry.totalCostAfter))
        }

    fun summaryToJson(
        summary: PortfolioSummary,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("positions", JsonArray(summary.positions.map { positionToJson(it, timezone) }))
            put("totals_by_market_currency", JsonArray(summary.totalsByMarketCurrency.map(::marketCurrencySummaryToJson)))
        }

    fun deleteResultToJson(
        trade: StockTrade,
        remainingPosition: StockPosition?,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("deleted", true)
            put("trade", tradeToJson(trade, timezone))
            put("remaining_position", remainingPosition?.let { positionToJson(it, timezone) } ?: JsonNull)
        }

    private fun marketCurrencySummaryToJson(summary: MarketCurrencySummary): JsonObject =
        buildJsonObject {
            put("market", summary.market.name)
            put("currency", summary.currency)
            put("open_position_count", summary.openPositionCount)
            put("closed_position_count", summary.closedPositionCount)
            put("total_cost_basis", PortfolioDecimals.formatPlain(summary.totalCostBasis))
            put("total_realized_pnl", PortfolioDecimals.formatPlain(summary.totalRealizedPnl))
            put("total_fees", PortfolioDecimals.formatPlain(summary.totalFees))
            put("total_taxes", PortfolioDecimals.formatPlain(summary.totalTaxes))
        }

    private fun formatEpoch(
        epochMs: Long,
        timezone: ZoneId,
    ): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(epochMs).atZone(timezone))
}
