# Factory Game（行星開荒自動工廠）— Phase 1 架構與規格總覽

> 本文件定義 Luna 內建程式化自動工廠遊戲（`Factory Game`）的 Phase 1（MVP）世界觀、機器模組架構與 Luna 整合邊界。架構決策詳見 [ADR 0031](../adr/0031-plugin-interaction-seams-and-factory-game-architecture.md)。

---

## 1. Phase 1 核心循環（MVP）

Phase 1 收斂為**「單圖開荒探測車 × 追日太陽能 × 每週交易經濟閉環」**：

- **連續 2D 座標地圖**：範圍 `[-120, 120] × [-120, 120]`（非格狀），基地固定於 `(0, 0)`。
- **未知礦脈節點**：地圖預先散布礦脈座標（鐵、銅、煤、石英或空脈），初期僅可見座標、礦種未知，須由探測車開至半徑 `25m` 內掃描揭露。礦脈蘊藏量有限、開採完即枯竭，並可透過基地重探／週期補給發現新礦脈避免死局。
- **等長晝夜循環**：白天 `10 分鐘`（太陽角度自 `15°` 漸變至 `150°`）與黑夜 `10 分鐘`（無日照、太陽能發電歸零），每 `20 分鐘` 為 1 遊戲日。
- **全服共用每週交易所**：所有玩家共用同一張每週收購清單與價格，賣出當週收購礦物賺取信用點（`Cr`），並於商店擴充小型蓄電池與太陽能發電板。

---

## 2. 一機一檔韌體與模組化插件設計

1. **一機一檔空白韌體（`Machine Firmware`）**：
   - 每台可程式化機器（探測車、每一台太陽能發電板等）都綁定獨立的 Lua 腳本檔案，出廠為空白，須由玩家撰寫控制邏輯才會運作。
   - 購買第 2 台太陽能發電板時，同樣各自擁有獨立 Lua 檔（為 Phase 2 共用函式庫 `lib/` 鋪路）。
2. **模組化硬體插件命名空間（`Machine Module`）**：
   - 機器能力不以扁平方法直接掛在機器根物件上，而是透過安裝於機器上的**硬體插件命名空間**暴露（例如探測車的導航插件為 `rover.nav.setTarget(x, y)` 與 `rover.nav.setThrottle(0..1)`）。
3. **無顯式排程原語**：
   - 玩家 Lua 腳本**不暴露** `yield`、`wait`、`step` 或阻塞式 `moveTo`。
   - 引擎於底層透過 Lua 協程與指令步數鉤子（instruction-count hook）自動在 tick 邊界與硬體呼叫間交還控制權，防止無動作空轉死迴圈。

---

## 3. Luna 整合架構與記憶體限制

- **隔離子模組**：純 Kotlin 領域模型、模擬引擎、`MachineDocCatalog` 與獨立 SQLite（`./.data/factory-game.db`）位於 `:libs:factory-game`（零 Kord／零 Ktor 依賴）。
- **薄插件轉接層**：主專案 `FactoryGamePlugin`（`name = "factory-game"`，預設 `PLUGINS_FACTORY_GAME_ENABLED=false`）透過 `PluginContext.interactionRouter`、`pluginScope` 與 `dataDir` 掛載 `/factory` 指令（包含 `/factory docs <machine>`）。
- **容器記憶體預算**：Luna 正式容器（`Dockerfile`）限制為 `-Xmx384m -XX:+UseSerialGC`。進入 Phase 1 Lua 沙盒實作前，須先於 `:libs:factory-game` 完成 20 人 × 多台機器 coroutine 與空轉攔截的壓測驗證。

---

## 4. 機器與設施規格文件

| ID | 機器／設施 | 可程式化 | 文件連結 |
| --- | --- | --- | --- |
| `rover` | 探測車（Rover） | ✅ 一機一檔 | [rover.md](machines/rover.md) |
| `solar-panel` | 太陽能發電板（Solar Panel） | ✅ 每台獨立一檔 | [solar-panel.md](machines/solar-panel.md) |
| `small-battery` | 小型蓄電池（Small Battery） | ❌ 被動儲能設施 | [small-battery.md](machines/small-battery.md) |
| `charging-station` | 充電站與救援無人機（Charging Station） | ⚙️ 基地自動化／手動救援 | [charging-station.md](machines/charging-station.md) |
| `base-storage` | 基地倉庫（Base Storage） | ❌ 被動儲存設施 | [base-storage.md](machines/base-storage.md) |
| `exchange-shop` | 每週交易所與商店（Exchange & Shop） | ❌ 經濟設施 | [exchange-shop.md](machines/exchange-shop.md) |

> 在 Discord 中亦可使用 `/factory docs` 或 `/factory docs machine:<id>` 即時查閱對應機器摘要與 Lua 模組 API。

---

## 5. 後續里程碑（M2–M4，Phase 1 刻意延後）

- **M2**：農業車與生質發電、`/clone`（EmmyLua `.d.lua`）與 `/push` 熱更新、動態 PNG 地圖卡。
- **M3**：Phase 2 共用庫（`lib/` & `roles/`）→ Phase 3 集中式 KV/State DB；進階產線（鋸木／熔爐、序列組裝、電解增產）。
- **M4**：Phase 4 Event Bus（Pub-Sub）、核融合與全服共同目標「星際躍遷門」、B2B 跨基地交易、開源藍圖庫分潤。
