# package `market`

本週交易所（Weekly Exchange）與商店（Shop）唯讀市場遙測套件（所有可程式化機器皆可存取）。

## Constants & Limits
- 每週交易所：同 Discord 伺服器共用，每週一 `00:00 UTC+8` 輪替，隨機產生 `6` 筆礦石訂單（單筆需求 `5..30` 個與隨機信用點獎勵）
- 訂單交付：保留給後續程式化控制介面，目前僅提供唯讀查詢
- 商店 SKU：`battery`（小型蓄電池，`80 Cr`）、`solar`（太陽能發電板，`120 Cr`）

## Index
- `market.exchange.getCurrentDemand() -> { week, orders }`
- `market.shop.getCatalog() -> ShopItem[]`
- `market.getCredits() -> number`

## Functions

### `market.exchange`
- `getCurrentDemand() -> { week: number, orders: { id: number, ore: string, required: number, reward: number }[] }` — 取得本週週次與 `6` 筆隨機訂單清單（索引 `1..6`）。

### `market.shop`
- `getCatalog() -> { sku: string, name: string, price: number }[]` — 取得商店商品目錄。

### `market`
- `getCredits() -> number` — 取得目前基地信用點餘額（`Cr`）。
