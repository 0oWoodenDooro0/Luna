# Stock Portfolio Tracking MCP Plugin

Status: accepted

## Context
`Decoupled MCP Server` (`:mcp-server`, ADR 0030) exposes pluggable capability modules via `McpServerPlugin` backed by `:libs:sqlite` (`SqliteRuntime`, ADR 0036). To let external AI agents record and query personal US (`US`) and Taiwan (`TW`) equity trades—returning current share counts, moving weighted average cost, cost basis, and realized profit or loss—we need a dedicated, precision-safe stock portfolio capability that stays decoupled from Discord/Kord and preserves financial history across MCP client revocations.

## Decision
1. **Dedicated `:libs:portfolio` Module and `PortfolioPlugin`**:
   - Place domain models, exact decimal math, chronological position replay, and SQLite persistence in a new framework-independent library module `:libs:portfolio` (zero Ktor and zero Kord dependencies), depending only on `:libs:sqlite`.
   - Expose portfolio capabilities through `PortfolioPlugin` in `:mcp-server` using the `McpServerPlugin` seam, gated by `MCP_PORTFOLIO_ENABLED` (default `false`, opt-in via `:libs:config`).

2. **Isolated `Portfolio Store` (`portfolio.db`) & Durable Owner Identity**:
   - Persist `Stock Trade` records in an isolated SQLite WAL database (`./.data/portfolio.db`, configurable via `MCP_PORTFOLIO_DB_PATH`) managed by `SqliteRuntime` and shut down cleanly alongside `ledger.db` and `mcp.db` in `McpServerMain`.
   - Key records strictly by durable `owner_id` (`McpAuthContext.ownerId`) with an optional `MCP_PORTFOLIO_ALLOWED_USER_IDS` allowlist, matching `LedgerPlugin` so MCP client revocation never destroys trade history.

3. **Market, Share Units, Exact Decimal Precision, and Currency Grouping**:
   - Require `market` (`US` or `TW`) and `symbol` (trimmed and uppercased, e.g., `AAPL`, `NVDA`, `2330`, `0050`), with optional `name` and `note`.
   - Store quantities strictly in **shares** (`股`) using exact `BigDecimal` arithmetic (persisted as normalized plain decimal strings in SQLite, never IEEE-754 floating point), supporting US fractional shares and TW odd lots (`零股`). MCP tool descriptions instruct AI agents to convert TW lots (`張`) by multiplying by `1000` before invocation.
   - Default currency by market (`US -> USD`, `TW -> TWD`), overridable with a valid 3-letter ISO-4217 code. All active trades for the same `(owner_id, market, symbol)` must use a consistent currency so cost basis is never mixed across currencies. Portfolio summaries group totals by `(market, currency)` without external live quote or exchange-rate API calls.

4. **Moving Weighted Average Cost Basis, Chronological Replay, and Long-Only Oversell Guard**:
   - Compute every `Stock Position` deterministically by replaying active (non-deleted) `Stock Trade` records for `(owner_id, market, symbol)` ordered by `(traded_at ASC, created_at ASC, seq ASC, id ASC)`:
     - **`BUY`**: `totalCost += quantity * price + fee + tax`; `quantityHeld += quantity`; `averageCost = totalCost / quantityHeld`.
     - **`SELL`**: `costRemoved = (totalCost * sellQuantity) / quantityHeld` (exact exhaustion resets `totalCost = 0` and `averageCost = 0` when `remainingQuantity == 0`); `netProceeds = sellQuantity * price - fee - tax`; `realizedPnl += netProceeds - costRemoved`; `totalCost -= costRemoved`; `quantityHeld -= sellQuantity`.
   - Validate every `recordTrade`, `updateTrade`, and `deleteTrade` mutation against the full chronological replay of the affected ticker (and both old and new tickers if `market`/`symbol` changes) **inside the serialized SQLite write transaction**, rejecting any change that would cause a negative share balance at any point in time (long-only).
   - Support soft delete (`deleted_at`) so accidental LLM deletions remain auditable and recoverable.

5. **MCP Tool Surface**:
   - Expose six tools: `portfolio_record_trade`, `portfolio_list_trades`, `portfolio_update_trade`, `portfolio_delete_trade`, `portfolio_get_holding`, and `portfolio_get_summary`.
   - Interpret calendar date boundaries and format timestamps in `MCP_PORTFOLIO_TIMEZONE` (default `Asia/Taipei`).

## Considered Options & Deferred Scope
- **FIFO vs. Moving Weighted Average**: Moving weighted average was chosen for v1 to match standard Taiwan brokerage reporting and intuitive single average-cost queries; raw trade logs preserve all data needed to support FIFO views in the future.
- **Storing Trades Inside `ledger.db`**: Rejected so equity portfolio backups, retention, and schema evolution remain independent of everyday expense bookkeeping.
- **Short Selling, Cash Dividends, Stock Splits / Stock Dividends, Multi-Broker Separate Cost Bases, and Live Market Quotes / FX**: Explicitly deferred out of v1 to keep natural-language AI agent logging concise and deterministic.
