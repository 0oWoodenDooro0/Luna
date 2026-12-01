# package `grid`

基地電網與小型蓄電池（Small Battery）唯讀遙測套件（所有可程式化機器皆可存取）。

## Constants & Limits
- 單座蓄電池容量：`80 Wh`（總容量 = `unitCount * 80 Wh`，開局 1 座、初始 `50 Wh`）
- 基地待機耗電：`2 Wh/min`（10 分鐘黑夜至少消耗 `20 Wh`）
- 商店售價：`80 Cr` / 座

## Index
- `grid.battery.getLevel() -> number`
- `grid.battery.getCapacity() -> number`
- `grid.battery.getUnitCount() -> number`
- `grid.battery.getNetFlow() -> number`

## Functions

### `grid.battery`
- `getLevel() -> number` — 目前基地蓄電池總電量（`Wh`）。
- `getCapacity() -> number` — 目前基地總儲電上限（`Wh`）。
- `getUnitCount() -> number` — 已安裝的小型蓄電池數量。
- `getNetFlow() -> number` — 目前淨電力流（`總太陽能發電 - 基地待機耗電`，`Wh/min`）。
