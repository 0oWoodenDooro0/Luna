# package `station`

基地 `(0, 0)` 充電站與救援無人機套件（所有可程式化機器皆可讀取遙測；救援派遣僅限基地端機器呼叫）。

## Constants & Limits
- 充電站半徑：`5 m`（距 `(0, 0)`），最大傳輸速率 `10 Wh/min`
- 救援無人機：僅於探測車 `stranded` 且基地電量 `>= 20 Wh` 時可起飛；扣除 `20 Wh` 並將探測車拖回 `(0, 0)`、注入 `10 Wh`（保留貨艙）

## Index
- `station.charger.isRoverInRange() -> boolean`
- `station.charger.getTransferRate() -> number`
- `station.rescue.canDispatch() -> boolean`
- `station.rescue.dispatch() -> { ok, error? }`

## Functions

### `station.charger`
- `isRoverInRange() -> boolean` — 探測車是否位於 `5 m` 充電半徑內。
- `getTransferRate() -> number` — 目前實際充電傳輸速率（`Wh/min`）。

### `station.rescue`
- `canDispatch() -> boolean` — 探測車是否處於 `stranded` 且基地電量 `>= 20 Wh`。
- `dispatch() -> { ok: boolean, error?: string }` — 派出救援無人機拖回探測車。不可由 `rover` 自行呼叫；條件不符時回傳 `ok = false` 與 `error`。
