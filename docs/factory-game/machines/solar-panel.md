# 太陽能發電板（Solar Panel）

- **機器 ID**：`solar-panel`
- **起始數量**：1 台（可於商店以 `120 Cr` 加購）
- **可程式化**：✅ **每台太陽能發電板各自擁有獨立 Lua 韌體檔**（貫徹一機一檔原則）

---

## 1. 硬體規格與發電公式

| 規格項目 | 數值 | 說明 |
| --- | --- | --- |
| 單台滿載發電 | `15 Wh / 分` | 面板角度完全對準太陽角度時達 100% 效率 |
| 可調角度範圍 | `0° .. 180°` | 初始預設 `90°` |
| 晝夜特性 | 白天 `10 分鐘`（太陽 `15°..150°`）、黑夜 `10 分鐘` | 黑夜期間太陽位於地平線下，發電量固定為 `0 Wh/分` |
| 效率公式 | `max(0, cos(panelAngle - sunAngle))` | 偏角越大效率越低，須持續追日調整 |

> **多台設計說明**：購買第 2 台（含以上）太陽能發電板時，系統會建立新的獨立機器（如 `solar-panel-2`）與空白 Lua 檔，不自動共享第 1 台的腳本。此設計在 Phase 1 保持規則一致，並在 Phase 2 自然引導玩家使用共用庫（`lib/` & `roles/`）管理多機陣列。

---

## 2. 已安裝硬體插件（Lua `Machine Module` API）

### `solar.panel`（面板致動插件）
- `solar.panel.setAngle(degrees)`：設定面板角度（自動夾限於 `0..180`）。
- `solar.panel.getAngle()` → `number`：取得目前面板角度。

### `solar.sensor`（日照感測插件）
- `solar.sensor.isDay()` → `boolean`：目前是否為白天。
- `solar.sensor.getSunAngle()` → `number | nil`：白天回傳太陽角度（度），黑夜回傳 `nil`。

### `solar.power`（發電遙測插件）
- `solar.power.getEfficiency()` → `number`：目前發電效率（`0.0..1.0`）。
- `solar.power.getOutput()` → `number`：目前實際發電速率（`Wh/分`）。

---

## 3. 最小 Lua 韌體範例

```lua
-- 單台太陽能發電板自動追日，黑夜歸位等待黎明
while true do
  local sun = solar.sensor.getSunAngle()
  if sun ~= nil then
    solar.panel.setAngle(sun)
  else
    solar.panel.setAngle(15) -- 預先對準黎明升起角度
  end
end
```
