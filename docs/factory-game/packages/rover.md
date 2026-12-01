# package `rover`

開荒探測車硬體控制與遙測套件（綁定於 `rover` 機器的獨立 Lua 韌體；不提供 `yield`、`wait`、`step` 或阻塞式 `moveTo`）。

## Constants & Limits
- 電池容量：`50 Wh`（歸零進入 `stranded`，所有動作鎖死）
- 貨艙容量：`1 格 × 10`（單一礦種）
- 掃描半徑：`25 m`（`4 Wh` / 1 tick）｜開採半徑：`5 m`（`5 Wh` / 2 ticks / 每次 `4` 單位）｜卸貨半徑：`5 m`（`0 Wh` / 1 tick）
- 移動公式：`speed(t) = 15 * t` m/min；`whPerMeter(t) = 0.2 * (1 + 1.5 * t^2)`（`t ∈ [0, 1]`）

## Index
- `rover.nav.setTarget(x, y)`
- `rover.nav.setThrottle(throttle)`
- `rover.nav.getPosition() -> { x, y }`
- `rover.nav.getTarget() -> { x, y } | nil`
- `rover.nav.getThrottle() -> number`
- `rover.nav.distanceTo(x, y) -> number`
- `rover.nav.isMoving() -> boolean`
- `rover.scanner.scan() -> { ok, revealed, error? }`
- `rover.scanner.getKnownVeins() -> Vein[]`
- `rover.drill.mine() -> { ok, item?, mined?, error? }`
- `rover.cargo.getSlot() -> { item, count, max }`
- `rover.cargo.unload() -> { ok, unloaded?, error? }`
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
- `scan() -> { ok: boolean, revealed: Vein[], error?: string }` — 耗電 `4 Wh`、耗時 1 tick，掃描 `25 m` 內未知礦脈。電量不足時立即回傳 `ok = false`。
- `getKnownVeins() -> { id: string, x: number, y: number, scanned: boolean, type?: string, remaining?: number }[]` — 取得全圖礦脈清單（未掃描者不含 `type` 與 `remaining`）。

### `rover.drill`
- `mine() -> { ok: boolean, item?: string, mined?: number, error?: string }` — 耗電 `5 Wh`、耗時 2 ticks，開採 `5 m` 內已掃描且未枯竭礦脈（最多 `4` 單位）。超出範圍、未掃描、貨艙滿或礦種不同時立即回傳 `ok = false`。

### `rover.cargo`
- `getSlot() -> { item: string | nil, count: number, max: number }` — 查詢單格貨艙狀態。
- `unload() -> { ok: boolean, unloaded?: number, error?: string }` — 耗時 1 tick，於 `(0, 0)` 半徑 `5 m` 內卸貨至基地倉庫。距離過遠、貨艙空或倉庫爆倉時回傳 `ok = false`。

### `rover.battery`
- `getLevel() -> number` — 剩餘電量（`Wh`）。
- `getCapacity() -> number` — 最大電量（`50 Wh`）。
- `getStatus() -> "running" | "charging" | "stranded"` — 電源與運作狀態。

## Example
```lua
while true do
  local slot = rover.cargo.getSlot()
  local bat = rover.battery.getLevel()
  if slot.count >= slot.max or bat < 18 then
    rover.nav.setTarget(0, 0)
    rover.nav.setThrottle(0.35)
    if rover.nav.distanceTo(0, 0) <= 5 then
      rover.nav.setThrottle(0)
      if slot.count > 0 then rover.cargo.unload() end
    end
  else
    rover.nav.setTarget(35, 25)
    rover.nav.setThrottle(0.6)
    if rover.nav.distanceTo(35, 25) <= 25 then rover.scanner.scan() end
    if rover.nav.distanceTo(35, 25) <= 5 then
      rover.nav.setThrottle(0)
      rover.drill.mine()
    end
  end
end
```
