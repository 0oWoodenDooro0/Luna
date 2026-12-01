# 充電站與救援無人機（Charging Station & Rescue Drone）

- **機器 ID**：`charging-station`
- **位置**：基地 `(0, 0)`
- **可程式化**：⚙️ 基地設施（自動充電＋手動／指令觸發救援無人機）

---

## 1. 充電站規格

| 規格項目 | 數值 | 說明 |
| --- | --- | --- |
| 有效充電半徑 | `5 m`（距基地 `(0, 0)`） | 探測車進入半徑內即自動自基地蓄電池取電 |
| 充電速率 | 最高 `10 Wh / 分` | 受基地蓄電池剩餘電量與探測車缺口上限約束 |
| 狀態轉換 | `charging` → `running` | 充電期間探測車狀態為 `charging`，充飽至 `50 Wh` 後恢復 `running` |

---

## 2. 救援無人機規格

| 規格項目 | 數值 | 說明 |
| --- | --- | --- |
| 觸發條件 | 探測車狀態為 `stranded`（野外電量歸零） | 探測車未拋錨時拒絕起飛 |
| 起飛耗電 | `20 Wh`（自基地蓄電池扣除） | 基地電量不足 `20 Wh` 時拒絕起飛，須等待白天太陽能補電 |
| 救援效果 | 拖回 `(0, 0)`、保留貨艙貨物、注入 `10 Wh` 應急電量 | 拖回後探測車狀態轉為 `charging` |

---

## 3. 模組 API（基地控制介面）

### `station.charger`（充電模組）
- `station.charger.isRoverInRange()` → `boolean`：探測車是否在 `5m` 充電範圍內。
- `station.charger.getTransferRate()` → `number`：目前實際充電速率（`Wh/分`）。

### `station.rescue`（救援無人機模組）
- `station.rescue.canDispatch()` → `boolean`：探測車是否拋錨且基地電量 `>= 20 Wh`。
- `station.rescue.dispatch()` → `{ ok: boolean, error?: string }`：派出救援無人機拖回探測車（亦可透過 Discord 控制台手動觸發）。
