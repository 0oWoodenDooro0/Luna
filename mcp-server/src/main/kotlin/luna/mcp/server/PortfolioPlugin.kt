package luna.mcp.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import luna.portfolio.PortfolioDecimals
import luna.portfolio.PortfolioService
import luna.portfolio.PortfolioValidationException
import luna.portfolio.RecordTradeRequest
import luna.portfolio.StockMarket
import luna.portfolio.TradeQuery
import luna.portfolio.TradeSide
import luna.portfolio.UpdateTradeRequest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

/**
 * Built-in [McpServerPlugin] exposing US and Taiwan stock portfolio tools backed by [PortfolioService].
 */
class PortfolioPlugin(
    private val portfolioService: PortfolioService,
    private val timezone: ZoneId = ZoneId.of(McpServerConfig.DEFAULT_PORTFOLIO_TIMEZONE),
    private val allowedUserIds: Set<String> = emptySet(),
) : McpServerPlugin {
    override val name: String = "portfolio"

    override fun isEnabledFor(auth: McpAuthContext): Boolean {
        val ownerId = auth.ownerId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return allowedUserIds.isEmpty() || ownerId in allowedUserIds
    }

    private val recordTradeTool =
        createTool(
            name = TOOL_RECORD_TRADE,
            description =
                "Record a US or Taiwan (TW) stock BUY or SELL trade and return updated holding metrics " +
                    "(current shares, moving weighted average cost, total cost basis, realized PnL). " +
                    "Quantity must be in shares (股); for TW stocks in lots (張), multiply by 1000 before calling.",
            schema = PortfolioToolSchemas.recordTradeSchema(),
        ) { arguments, ownerId -> executeRecordTrade(arguments, ownerId) }

    private val listTradesTool =
        createTool(
            name = TOOL_LIST_TRADES,
            description = "List and filter recorded US/TW stock trades by market, symbol, side, or date range.",
            schema = PortfolioToolSchemas.listTradesSchema(),
        ) { arguments, ownerId -> executeListTrades(arguments, ownerId) }

    private val getHoldingTool =
        createTool(
            name = TOOL_GET_HOLDING,
            description =
                "Get detailed holding metrics for a single US or TW stock: current shares held, moving weighted " +
                    "average cost, remaining cost basis, cumulative realized PnL, fees/taxes, and trade replay history.",
            schema = PortfolioToolSchemas.getHoldingSchema(),
        ) { arguments, ownerId -> executeGetHolding(arguments, ownerId) }

    private val getSummaryTool =
        createTool(
            name = TOOL_GET_SUMMARY,
            description =
                "Get the stock portfolio summary across US and TW positions with current shares, average cost, " +
                    "cost basis, realized PnL, and totals grouped by market and currency.",
            schema = PortfolioToolSchemas.getSummarySchema(),
        ) { arguments, ownerId -> executeGetSummary(arguments, ownerId) }

    private val updateTradeTool =
        createTool(
            name = TOOL_UPDATE_TRADE,
            description = "Update an existing stock trade by ID and recalculate position metrics.",
            schema = PortfolioToolSchemas.updateTradeSchema(),
        ) { arguments, ownerId -> executeUpdateTrade(arguments, ownerId) }

    private val deleteTradeTool =
        createTool(
            name = TOOL_DELETE_TRADE,
            description = "Soft-delete an existing stock trade by ID and recalculate remaining holdings.",
            schema = PortfolioToolSchemas.deleteTradeSchema(),
        ) { arguments, ownerId -> executeDeleteTrade(arguments, ownerId) }

    override fun tools(): List<McpTool> =
        listOf(
            recordTradeTool,
            listTradesTool,
            getHoldingTool,
            getSummaryTool,
            updateTradeTool,
            deleteTradeTool,
        )

    private fun createTool(
        name: String,
        description: String,
        schema: JsonObject,
        block: suspend (JsonObject?, String) -> McpToolResult,
    ): McpTool =
        object : McpTool {
            override val name: String = name
            override val description: String = description
            override val inputSchema: JsonObject = schema

            override suspend fun execute(
                arguments: JsonObject?,
                auth: McpAuthContext,
            ): McpToolResult {
                if (!isEnabledFor(auth)) {
                    return McpToolResult.Text(
                        text = "Unauthorized: portfolio access is not permitted for this caller",
                        isError = true,
                    )
                }
                val ownerId = auth.ownerId!!.trim()
                return try {
                    block(arguments, ownerId)
                } catch (e: PortfolioValidationException) {
                    McpToolResult.Text(text = e.message ?: "Invalid portfolio arguments", isError = true)
                }
            }
        }

    private suspend fun executeRecordTrade(
        arguments: JsonObject?,
        ownerId: String,
    ): McpToolResult {
        val market = StockMarket.parse(requireScalarArg(arguments, "market"))
        val symbol = requireScalarArg(arguments, "symbol")
        val side = TradeSide.parse(requireScalarArg(arguments, "side"))
        val quantity = requireScalarArg(arguments, "quantity")
        val price = requireScalarArg(arguments, "price")
        val name = optionalScalarArg(arguments, "name")
        val currency = optionalScalarArg(arguments, "currency")
        val fee = optionalScalarArg(arguments, "fee")
        val tax = optionalScalarArg(arguments, "tax")
        val note = optionalScalarArg(arguments, "note")
        val tradedAt = optionalScalarArg(arguments, "traded_at")?.let { parseTimestamp(it, isRangeEnd = false) }

        val result =
            portfolioService.recordTrade(
                ownerId = ownerId,
                request =
                    RecordTradeRequest(
                        market = market,
                        symbol = symbol,
                        name = name,
                        side = side,
                        quantity = quantity,
                        price = price,
                        currency = currency,
                        fee = fee,
                        tax = tax,
                        note = note,
                        tradedAt = tradedAt,
                    ),
            )
        val payload =
            buildJsonObject {
                put("trade", PortfolioToolSchemas.tradeToJson(result.trade, timezone))
                put("position", PortfolioToolSchemas.positionToJson(result.position, timezone))
            }
        return McpToolResult.Text(text = payload.toString(), isError = false)
    }

    private suspend fun executeListTrades(
        arguments: JsonObject?,
        ownerId: String,
    ): McpToolResult {
        val market = optionalScalarArg(arguments, "market")?.let { StockMarket.parse(it) }
        val symbol = optionalScalarArg(arguments, "symbol")
        val side = optionalScalarArg(arguments, "side")?.let { TradeSide.parse(it) }
        val from = optionalScalarArg(arguments, "from")?.let { parseTimestamp(it, isRangeEnd = false) }
        val to = optionalScalarArg(arguments, "to")?.let { parseTimestamp(it, isRangeEnd = true) }
        validateDateRange(from, to)
        val limit = optionalIntArg(arguments, "limit") ?: TradeQuery.DEFAULT_LIMIT
        val offset = optionalIntArg(arguments, "offset") ?: 0
        val includeDeleted = optionalBooleanArg(arguments, "include_deleted") ?: false

        val trades =
            portfolioService.listTrades(
                ownerId = ownerId,
                query =
                    TradeQuery(
                        market = market,
                        symbol = symbol,
                        side = side,
                        fromEpochMs = from,
                        toEpochMs = to,
                        limit = limit,
                        offset = offset,
                        includeDeleted = includeDeleted,
                    ),
            )
        val payload =
            buildJsonObject {
                put("count", trades.size)
                put("trades", JsonArray(trades.map { PortfolioToolSchemas.tradeToJson(it, timezone) }))
            }
        return McpToolResult.Text(text = payload.toString(), isError = false)
    }

    private suspend fun executeGetHolding(
        arguments: JsonObject?,
        ownerId: String,
    ): McpToolResult {
        val market = StockMarket.parse(requireScalarArg(arguments, "market"))
        val symbol = PortfolioDecimals.normalizeSymbol(requireScalarArg(arguments, "symbol"))
        val includeTrades = optionalBooleanArg(arguments, "include_trades") ?: true

        val replay = portfolioService.getHolding(ownerId = ownerId, market = market, symbol = symbol)
        if (replay == null) {
            val payload =
                buildJsonObject {
                    put("found", false)
                    put("market", market.name)
                    put("symbol", symbol)
                    put("message", "No active trades found for ${market.name}:$symbol")
                }
            return McpToolResult.Text(text = payload.toString(), isError = false)
        }

        val payload =
            buildJsonObject {
                put("found", true)
                put("position", PortfolioToolSchemas.positionToJson(replay.position, timezone))
                if (includeTrades) {
                    put("trades", JsonArray(replay.entries.map { PortfolioToolSchemas.replayEntryToJson(it, timezone) }))
                }
            }
        return McpToolResult.Text(text = payload.toString(), isError = false)
    }

    private suspend fun executeGetSummary(
        arguments: JsonObject?,
        ownerId: String,
    ): McpToolResult {
        val market = optionalScalarArg(arguments, "market")?.let { StockMarket.parse(it) }
        val includeClosed = optionalBooleanArg(arguments, "include_closed") ?: false
        val summary =
            portfolioService.getSummary(
                ownerId = ownerId,
                market = market,
                includeClosed = includeClosed,
            )
        return McpToolResult.Text(
            text = PortfolioToolSchemas.summaryToJson(summary, timezone).toString(),
            isError = false,
        )
    }

    private suspend fun executeUpdateTrade(
        arguments: JsonObject?,
        ownerId: String,
    ): McpToolResult {
        val id = requireScalarArg(arguments, "id")
        val market = optionalScalarArg(arguments, "market")?.let { StockMarket.parse(it) }
        val symbol = optionalScalarArg(arguments, "symbol")
        val name = optionalScalarArg(arguments, "name")
        val clearName = optionalBooleanArg(arguments, "clear_name") ?: false
        val side = optionalScalarArg(arguments, "side")?.let { TradeSide.parse(it) }
        val quantity = optionalScalarArg(arguments, "quantity")
        val price = optionalScalarArg(arguments, "price")
        val currency = optionalScalarArg(arguments, "currency")
        val fee = optionalScalarArg(arguments, "fee")
        val tax = optionalScalarArg(arguments, "tax")
        val note = optionalScalarArg(arguments, "note")
        val clearNote = optionalBooleanArg(arguments, "clear_note") ?: false
        val tradedAt = optionalScalarArg(arguments, "traded_at")?.let { parseTimestamp(it, isRangeEnd = false) }

        val result =
            portfolioService.updateTrade(
                ownerId = ownerId,
                tradeId = id,
                request =
                    UpdateTradeRequest(
                        market = market,
                        symbol = symbol,
                        name = name,
                        clearName = clearName,
                        side = side,
                        quantity = quantity,
                        price = price,
                        currency = currency,
                        fee = fee,
                        tax = tax,
                        note = note,
                        clearNote = clearNote,
                        tradedAt = tradedAt,
                    ),
            ) ?: return McpToolResult.Text(text = "Portfolio trade '$id' not found", isError = true)

        val payload =
            buildJsonObject {
                put("trade", PortfolioToolSchemas.tradeToJson(result.trade, timezone))
                put("position", PortfolioToolSchemas.positionToJson(result.position, timezone))
            }
        return McpToolResult.Text(text = payload.toString(), isError = false)
    }

    private suspend fun executeDeleteTrade(
        arguments: JsonObject?,
        ownerId: String,
    ): McpToolResult {
        val id = requireScalarArg(arguments, "id")
        val result =
            portfolioService.deleteTrade(ownerId = ownerId, tradeId = id)
                ?: return McpToolResult.Text(text = "Portfolio trade '$id' not found", isError = true)
        return McpToolResult.Text(
            text = PortfolioToolSchemas.deleteResultToJson(result.trade, result.remainingPosition, timezone).toString(),
            isError = false,
        )
    }

    private fun validateDateRange(
        from: Long?,
        to: Long?,
    ) {
        if (from != null && to != null && from > to) {
            throw PortfolioValidationException("Invalid date range: 'from' must be before or equal to 'to'")
        }
    }

    private fun parseTimestamp(
        raw: String,
        isRangeEnd: Boolean,
    ): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw PortfolioValidationException("Timestamp must not be blank")
        }
        return tryParseLocalDate(trimmed, isRangeEnd)
            ?: tryParseOffsetOrInstant(trimmed)
            ?: tryParseLocalDateTime(trimmed)
            ?: throw PortfolioValidationException(
                "Invalid date/timestamp '$raw': expected YYYY-MM-DD or ISO-8601 datetime",
            )
    }

    private fun tryParseLocalDate(
        raw: String,
        isRangeEnd: Boolean,
    ): Long? =
        try {
            val date = LocalDate.parse(raw)
            if (isRangeEnd) {
                date
                    .plusDays(1)
                    .atStartOfDay(timezone)
                    .toInstant()
                    .toEpochMilli() - 1L
            } else {
                date.atStartOfDay(timezone).toInstant().toEpochMilli()
            }
        } catch (_: DateTimeParseException) {
            null
        }

    private fun tryParseOffsetOrInstant(raw: String): Long? =
        try {
            OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            try {
                Instant.parse(raw).toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
        }

    private fun tryParseLocalDateTime(raw: String): Long? =
        try {
            LocalDateTime
                .parse(raw)
                .atZone(timezone)
                .toInstant()
                .toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }

    private fun requireScalarArg(
        arguments: JsonObject?,
        key: String,
    ): String =
        optionalScalarArg(arguments, key)
            ?: throw PortfolioValidationException("Missing or blank required argument '$key'")

    private fun optionalScalarArg(
        arguments: JsonObject?,
        key: String,
    ): String? {
        val element = arguments?.get(key) ?: return null
        if (element is JsonNull) return null
        val primitive =
            element as? JsonPrimitive
                ?: throw PortfolioValidationException("Argument '$key' must be a scalar value")
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun optionalIntArg(
        arguments: JsonObject?,
        key: String,
    ): Int? {
        val element = arguments?.get(key) ?: return null
        if (element is JsonNull) return null
        val primitive =
            element as? JsonPrimitive
                ?: throw PortfolioValidationException("Argument '$key' must be an integer")
        return primitive.intOrNull
            ?: throw PortfolioValidationException("Argument '$key' must be an integer")
    }

    private fun optionalBooleanArg(
        arguments: JsonObject?,
        key: String,
    ): Boolean? {
        val element = arguments?.get(key) ?: return null
        if (element is JsonNull) return null
        val primitive =
            element as? JsonPrimitive
                ?: throw PortfolioValidationException("Argument '$key' must be a boolean")
        return primitive.booleanOrNull
            ?: throw PortfolioValidationException("Argument '$key' must be a boolean")
    }

    companion object {
        const val TOOL_RECORD_TRADE = "portfolio_record_trade"
        const val TOOL_LIST_TRADES = "portfolio_list_trades"
        const val TOOL_GET_HOLDING = "portfolio_get_holding"
        const val TOOL_GET_SUMMARY = "portfolio_get_summary"
        const val TOOL_UPDATE_TRADE = "portfolio_update_trade"
        const val TOOL_DELETE_TRADE = "portfolio_delete_trade"
    }
}
