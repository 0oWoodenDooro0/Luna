# package `rover`

探測車硬體控制與遙測套件。僅限 `rover` 機器直接存取；其他機器可透過 `getComponent("rover")` 唯讀查詢（不提供 `yield`、`wait`、`step` 或 `moveTo`）。

## Constants & Limits
- 電池容量：`50 Wh`（歸零進入 `stranded`，所有動作鎖死）
- 貨艙容量：`1 格 × 10`（單一礦種）
- 掃描半徑：`25 m`（`4 Wh` / 1 tick）｜開採半徑：`5 m`（`5 Wh` / 2 ticks / 每次最多 `4` 單位）｜卸貨半徑：`5 m`（`0 Wh` / 1 tick）
- 移動速度：`0 .. 15 m/min`（`throttle ∈ [0.0, 1.0]`；動能越高，移動越快但單位距離耗電越高）

## Index
- `rover.nav.setTarget(x, y)`
- `rover.nav.setThrottle(throttle)`
- `rover.nav.getPosition() -> { x, y }`
- `rover.nav.getTarget() -> { x, y } | nil`
- `rover.nav.getThrottle() -> number`
- `rover.nav.distanceTo(x, y) -> number`
- `rover.nav.isMoving() -> boolean`
- `rover.scanner.scan() -> { status, revealed }`
- `rover.scanner.getKnownVeins() -> Vein[]`
- `rover.drill.mine() -> { status, item?, mined? }`
- `rover.cargo.getSlot() -> { item, count, max }`
- `rover.cargo.unload() -> { status, unloaded? }`
- `rover.battery.getLevel() -> number`
- `rover.battery.getCapacity() -> number`
- `rover.battery.getStatus() -> "running" | "charging" | "stranded"`

## Functions

### `rover.nav`
- `setTarget(x: number, y: number)` — 設定目標 2D 座標（非阻塞）。
- `setThrottle(throttle: number)` — 設定動能輸出並夾限於 `[0.0, 1.0]`；`0` 表示停止。
- `getPosition() -> { x: number, y: number }` — 取得目前座標。
- `getTarget() -> { x: number, y: number } | nil` — 取得目前目標座標。
- `getThrottle() -> number` — 取得目前動能設定。
- `distanceTo(x: number, y: number) -> number` — 計算距指定座標的歐氏距離（公尺）。
- `isMoving() -> boolean` — 是否正朝目標移動中。

### `rover.scanner`
- `scan() -> { status: "ok" | "stranded" | "busy" | "low_battery", revealed: Vein[] }` — 耗電 `4 Wh`、耗時 1 tick，掃描 `25 m` 內未知礦脈。
- `getKnownVeins() -> { id: string, x: number, y: number, scanned: boolean, type?: string, remaining?: number }[]` — 取得全圖礦脈清單（未掃描者不含 `type` 與 `remaining`）。

### `rover.drill`
- `mine() -> { status: "ok" | "stranded" | "busy" | "low_battery" | "no_vein" | "out_of_range" | "vein_unscanned" | "cargo_full" | "cargo_mismatch", item?: string, mined?: number }` — 耗電 `5 Wh`、耗時 2 ticks，開採 `5 m` 內已掃描且未枯竭礦脈（最多 `4` 單位）。

### `rover.cargo`
- `getSlot() -> { item: string | nil, count: number, max: number }` — 查詢單格貨艙狀態。
- `unload() -> { status: "ok" | "stranded" | "busy" | "out_of_range" | "cargo_empty" | "storage_full", unloaded?: number }` — 耗時 1 tick，於 `(0, 0)` 半徑 `5 m` 內卸貨至基地倉庫。

### `rover.battery`
- `getLevel() -> number` — 剩餘電量（`Wh`）。
- `getCapacity() -> number` — 最大電量（`50 Wh`）。
- `getStatus() -> "running" | "charging" | "stranded"` — 電源與運作狀態。
