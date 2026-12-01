# package `base`

基地倉庫（Base Storage）唯讀庫存遙測套件（透過 `getComponent("base")` 取得）。

## Constants & Limits
- 儲存格數：`20` 格，單格堆疊上限 `10` 個相同礦物（不混放）
- 爆倉保護：無同礦未滿格且無空格時，`rover.cargo.unload()` 回傳 `status = "storage_full"` 並保留於貨艙
- 支援礦物 ID：`iron`（鐵礦）、`copper`（銅礦）、`coal`（煤礦）、`quartz`（石英）

## Index
- `base.storage.getSlots() -> Slot[]`
- `base.storage.count(item) -> number`
- `base.storage.getFreeSlots() -> number`

## Functions

### `base.storage`
- `getSlots() -> { item: string | nil, count: number }[]` — 回傳 20 格完整快照（索引 `1..20`）。
- `count(item: string) -> number` — 計算指定礦物 ID（如 `"iron"`）在倉庫中的總數量；未知 ID 回傳 `0`。
- `getFreeSlots() -> number` — 回傳目前完全空白的格數。
