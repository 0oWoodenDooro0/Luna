# package `solar`

太陽能發電板控制與日照遙測套件。每台僅限自身機器直接存取；其他機器可透過 `getComponent("solar-panel-<n>")` 唯讀查詢。
太陽能發電板要與太陽角度相同才能達到最高發電效率。

## Constants & Limits
- 滿載發電：`15 Wh/min`
- 可調角度：`0° .. 180°`
- 晝夜循環：白天（太陽 `15°..150°`）、黑夜（發電歸零）

## Index
- `solar.panel.setAngle(degrees)`
- `solar.panel.getAngle() -> number`
- `solar.sensor.isDay() -> boolean`
- `solar.sensor.getSunAngle() -> number | nil`
- `solar.power.getEfficiency() -> number`
- `solar.power.getOutput() -> number`

## Functions

### `solar.panel`
- `setAngle(degrees: number)` — 設定面板仰角並夾限於 `[0, 180]`。
- `getAngle() -> number` — 取得目前面板角度。

### `solar.sensor`
- `isDay() -> boolean` — 目前是否處於白天。
- `getSunAngle() -> number | nil` — 白天回傳太陽角度，黑夜回傳 `nil`。

### `solar.power`
- `getEfficiency() -> number` — 目前發電效率（`0.0..1.0`）。
- `getOutput() -> number` — 目前實際發電速率（`Wh/min`）。
