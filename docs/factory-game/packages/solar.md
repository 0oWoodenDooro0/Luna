# package `solar`

太陽能發電板控制與日照遙測套件（每台 `solar-panel-<n>` 各自綁定獨立 Lua 韌體，一機一檔）。

## Constants & Limits
- 滿載發電：`15 Wh/min`（效率公式 `max(0, cos(panelAngle - sunAngle))`）
- 可調角度：`0° .. 180°`（預設 `90°`）
- 晝夜循環：白天 `10 min`（太陽 `15°..150°`）、黑夜 `10 min`（發電歸零）
- 商店售價：`120 Cr`（新增獨立 `solar-panel-<n>` 與空白韌體）

## Index
- `solar.panel.setAngle(degrees)`
- `solar.panel.getAngle() -> number`
- `solar.sensor.isDay() -> boolean`
- `solar.sensor.getSunAngle() -> number | nil`
- `solar.power.getEfficiency() -> number`
- `solar.power.getOutput() -> number`

## Functions

### `solar.panel`
- `setAngle(degrees: number)` — 設定面板仰角並夾限於 `[0, 180]`（非阻塞）。
- `getAngle() -> number` — 取得目前面板角度（度）。

### `solar.sensor`
- `isDay() -> boolean` — 目前是否處於白天。
- `getSunAngle() -> number | nil` — 白天回傳太陽角度（`15..150`），黑夜回傳 `nil`。

### `solar.power`
- `getEfficiency() -> number` — 目前發電效率（`0.0..1.0`）。
- `getOutput() -> number` — 目前實際發電速率（`Wh/min`）。

## Example
```lua
while true do
  local sun = solar.sensor.getSunAngle()
  if sun ~= nil then
    solar.panel.setAngle(sun)
  else
    solar.panel.setAngle(15)
  end
end
```
