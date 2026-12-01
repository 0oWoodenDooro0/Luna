# 探測車（Rover）

- **機器 ID**：`rover`
- **起始數量**：1 台（初始位於基地 `(0, 0)`）
- **可程式化**：✅ 一機一檔獨立 Lua 韌體

---

## 1. 硬體規格與限制

| 規格項目 | 數值 | 說明 |
| --- | --- | --- |
| 內建電池容量 | `50 Wh` | 歸零時於原地進入**拋錨（`stranded`）**狀態，所有動作鎖死 |
| 單格貨艙容量 | `1 格 × 10 個相同物品` | 僅能裝載單一礦種；換礦或裝滿時開採會被阻擋，須回 `(0, 0)` 卸貨 |
| 掃描半徑 | `25 m` | 進入未知礦脈 `25m` 內執行掃描即可揭露礦種與剩餘蘊藏量 |
| 互動／開採半徑 | `5 m` | 開採礦脈或於基地 `(0, 0)` 卸貨／充電的有效距離 |
| 掃描耗電／耗時 | `4 Wh / 次`，耗時 `5 秒`（1 tick） | 呼叫 `rover.scanner.scan()`，期間暫停移動並自動等待完成 |
| 開採耗電／產量／耗時 | `5 Wh / 次`，每次 `4` 單位，耗時 `10 秒`（2 ticks） | 呼叫 `rover.drill.mine()`，受貨艙剩餘空間與礦脈蘊藏量上限約束 |
| 卸貨耗時 | `0 Wh`，耗時 `5 秒`（1 tick） | 呼叫 `rover.cargo.unload()`，須位於基地 `5m` 內 |

---

## 2. 導航動能與能耗曲線（`rover.nav`）

探測車透過內建**導航插件（`rover.nav`）**設定目標座標與動能輸出 `throttle ∈ [0.0, 1.0]`：

- **移動速度**：`speed(t) = V_MAX × t`（基準 `V_MAX = 15 m/min`）
- **單位距離耗電（超線性衰減）**：`whPerMeter(t) = BASE_WH_PER_M × (1 + K_DRAG × t²)`
  - 基準參數：`BASE_WH_PER_M = 0.2 Wh/m`，`K_DRAG = 1.5`
  - `throttle = 0.0`：停車待機，移動速度 `0 m/min`，移動耗電 `0 Wh`
  - `throttle = 0.3`：低速巡航（`4.5 m/min`），約 `0.227 Wh/m`（最省電）
  - `throttle = 0.5`：均衡巡航（`7.5 m/min`），約 `0.275 Wh/m`
  - `throttle = 1.0`：全速衝刺（`15.0 m/min`），約 `0.500 Wh/m`（速度最快但單位距離耗電為低速的 2 倍以上）
- **拋錨保護與風險**：每 tick 依當前 `throttle` 朝 `target` 前進；若途中電量耗盡，探測車停於耗盡處並鎖定為 `stranded`，須動用基地救援無人機拖回。

---

## 3. 已安裝硬體插件（Lua `Machine Module` API）

> **注意**：探測車腳本**不提供** `yield`、`wait`、`step` 或阻塞式 `moveTo`。請透過插件 API 持續設定狀態，由模擬引擎於每個 tick 自動推進。

### `rover.nav`（導航插件）
- `rover.nav.setTarget(x, y)`：設定目標 2D 座標（不阻塞）。
- `rover.nav.setThrottle(throttle)`：設定動能輸出 `0.0..1.0`（超出範圍自動夾限至 `[0, 1]`；`0` 表示停止）。
- `rover.nav.getPosition()` → `{ x: number, y: number }`：取得目前座標。
- `rover.nav.getTarget()` → `{ x: number, y: number } | nil`：取得目前目標座標。
- `rover.nav.getThrottle()` → `number`：取得目前動能設定。
- `rover.nav.distanceTo(x, y)` → `number`：計算與指定座標的歐氏距離（公尺）。
- `rover.nav.isMoving()` → `boolean`：是否正朝目標移動中。

### `rover.scanner`（掃描插件）
- `rover.scanner.scan()` → `{ ok: boolean, revealed: table, error?: string }`：消耗 `4 Wh` 掃描半徑 `25m` 內的未知礦脈。
- `rover.scanner.getKnownVeins()` → `table[]`：回傳所有礦脈清單（未掃描者 `scanned = false`、`type = nil`）。

### `rover.drill`（鑽探插件）
- `rover.drill.mine()` → `{ ok: boolean, item?: string, mined?: number, error?: string }`：消耗 `5 Wh` 開採 `5m` 內已掃描且未枯竭的礦脈。

### `rover.cargo`（貨艙插件）
- `rover.cargo.getSlot()` → `{ item: string | nil, count: number, max: number }`：查詢單格貨艙狀態。
- `rover.cargo.unload()` → `{ ok: boolean, unloaded?: number, error?: string }`：位於基地 `5m` 內時將貨物卸入基地倉庫。

### `rover.battery`（電源插件）
- `rover.battery.getLevel()` → `number`：剩餘電量（`Wh`）。
- `rover.battery.getCapacity()` → `number`：最大電量（`50 Wh`）。
- `rover.battery.getStatus()` → `"running" | "charging" | "stranded"`：電源與運作狀態。

---

## 4. 最小 Lua 韌體範例

```lua
-- 省電巡航前往 (35, 25)，掃描並開採，低電或滿載時降速返航
while true do
  local slot = rover.cargo.getSlot()
  local bat = rover.battery.getLevel()

  if slot.count >= slot.max or bat < 18 then
    rover.nav.setTarget(0, 0)
    rover.nav.setThrottle(0.35) -- 省電模式返航
    if rover.nav.distanceTo(0, 0) <= 5 then
      rover.nav.setThrottle(0)
      if slot.count > 0 then rover.cargo.unload() end
    end
  else
    rover.nav.setTarget(35, 25)
    rover.nav.setThrottle(0.6)
    if rover.nav.distanceTo(35, 25) <= 25 then
      rover.scanner.scan()
    end
    if rover.nav.distanceTo(35, 25) <= 5 then
      rover.nav.setThrottle(0)
      rover.drill.mine()
    end
  end
end
```
