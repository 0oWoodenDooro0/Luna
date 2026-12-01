# package `station`

基地 `(0, 0)` 充電站與救援無人機控制套件。僅限 `station` 機器直接存取；其他機器可透過 `getComponent("station")` 唯讀查詢。

## Constants & Limits
- 充電站半徑：`5 m`（距 `(0, 0)`），單次充電耗時 `1 tick`（`5 秒`），最大傳輸速率 `10 Wh/min`
- 救援無人機：於探測車 `stranded` 且基地電量 `>= 20 Wh` 時可派出；扣除 `20 Wh` 並將探測車拖回 `(0, 0)`、注入 `10 Wh`

## Index
- `station.charger.charge() -> { status, transferred? }`
- `station.charger.isRoverInRange() -> boolean`
- `station.charger.getTransferRate() -> number`
- `station.rescue.dispatch() -> { status }`

## Functions

### `station.charger`
- `charge() -> { status: "ok" | "busy" | "no_rover_in_range" | "rover_stranded" | "rover_full" | "low_grid_battery", transferred?: number }` — 耗時 1 tick，從基地電網傳輸電力給 `5 m` 內的探測車（最高 `10 Wh/min`）；成功時回傳實際傳輸電量 `transferred`。
- `isRoverInRange() -> boolean` — 探測車是否位於 `5 m` 充電半徑內。
- `getTransferRate() -> number` — 目前實際充電傳輸速率（`Wh/min`）。

### `station.rescue`
- `dispatch() -> { status: "ok" | "rover_not_stranded" | "low_grid_battery" }` — 派出救援無人機拖回 `stranded` 探測車並注入 `10 Wh`（消耗基地 `20 Wh`）。
