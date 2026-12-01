package luna.factory.docs

/**
 * Structured specification and Lua hardware-module documentation for a Factory Game machine.
 */
data class MachineDoc(
    val id: String,
    val displayName: String,
    val aliases: List<String>,
    val programmable: Boolean,
    val summary: String,
    val specs: List<String>,
    val moduleApis: List<String>,
    val notes: List<String>,
    val docPath: String,
)

/**
 * Single-source-of-truth catalog of Phase 1 Factory Game machines and facilities,
 * backing Discord's `/factory docs <machine>` command and aligning with `docs/factory-game/machines/`.
 */
object MachineDocCatalog {
    const val DISCORD_MESSAGE_LIMIT: Int = 2000

    val all: List<MachineDoc> =
        listOf(
            MachineDoc(
                id = "rover",
                displayName = "探測車（Rover）",
                aliases = listOf("rover", "探測車", "車"),
                programmable = true,
                summary = "單台開荒探測車，具備模組化硬體插件與可調動能導航，負責探索掃描未知礦脈、開採並運回基地卸貨。",
                specs =
                    listOf(
                        "內建電池：`50 Wh`（歸零即於原地拋錨 `stranded`，所有動作鎖死）",
                        "貨艙容量：`1 格 × 10 個相同物品`（滿載或換礦種前須回 `(0, 0)` 卸貨）",
                        "掃描／互動半徑：掃描 `25m`（`4 Wh`）、開採／卸貨 `5m`（開採 `5 Wh`，產出 `4`）",
                        "動能曲線：`speed = 15 × t`、`whPerMeter = 0.2 × (1 + 1.5 × t²)`，`t ∈ [0, 1]` 越高越快但單位能耗越差",
                    ),
                moduleApis =
                    listOf(
                        "`rover.nav`: `setTarget(x, y)`, `setThrottle(0..1)`, `getPosition()`, `getTarget()`, `getThrottle()`, `distanceTo(x, y)`, `isMoving()`",
                        "`rover.scanner`: `scan()`, `getKnownVeins()`",
                        "`rover.drill`: `mine()`",
                        "`rover.cargo`: `getSlot()`, `unload()`",
                        "`rover.battery`: `getLevel()`, `getCapacity()`, `getStatus()`",
                    ),
                notes =
                    listOf(
                        "不提供 `yield`、`wait`、`step` 或阻塞式 `moveTo`；由模擬引擎每 tick 自動推進。",
                    ),
                docPath = "docs/factory-game/machines/rover.md",
            ),
            MachineDoc(
                id = "solar-panel",
                displayName = "太陽能發電板（Solar Panel）",
                aliases = listOf("solar-panel", "solar", "太陽能", "太陽能發電板", "太陽能板"),
                programmable = true,
                summary = "白天追日發電設施，每台發電板皆綁定獨立 Lua 韌體檔（一機一檔），須隨太陽角度動態調整傾角。",
                specs =
                    listOf(
                        "起始 `1` 台，商店加購 `120 Cr / 台`（每台獨立 Lua 檔）",
                        "滿載發電：`15 Wh/分`，角度範圍 `0°..180°`（預設 `90°`）",
                        "發電效率：`max(0, cos(panelAngle - sunAngle))`；黑夜 10 分鐘歸零",
                    ),
                moduleApis =
                    listOf(
                        "`solar.panel`: `setAngle(deg)`, `getAngle()`",
                        "`solar.sensor`: `isDay()`, `getSunAngle()`",
                        "`solar.power`: `getEfficiency()`, `getOutput()`",
                    ),
                notes =
                    listOf(
                        "購買多台時各自為獨立韌體檔，自然銜接後續 Phase 2 共用函式庫需求。",
                    ),
                docPath = "docs/factory-game/machines/solar-panel.md",
            ),
            MachineDoc(
                id = "small-battery",
                displayName = "小型蓄電池（Small Battery）",
                aliases = listOf("small-battery", "battery", "蓄電池", "小型蓄電池", "電池"),
                programmable = false,
                summary = "基地儲能設施，儲存日間太陽能多餘電力以支撐 10 分鐘黑夜待機、探測車充電與救援無人機。",
                specs =
                    listOf(
                        "起始 `1` 顆（初始 `50 Wh`），商店加購 `80 Cr / 顆`",
                        "單顆容量：`80 Wh`（總容量 = `batteryCount × 80 Wh`）",
                        "基地待機耗電：`2 Wh/分`（黑夜 10 分鐘至少耗 `20 Wh`）",
                    ),
                moduleApis =
                    listOf(
                        "`grid.battery`（唯讀遙測）: `getLevel()`, `getCapacity()`, `getUnitCount()`, `getNetFlow()`",
                    ),
                notes =
                    listOf(
                        "被動設施無獨立 Lua 檔；電量歸零時無法為探測車充電或派救援無人機。",
                    ),
                docPath = "docs/factory-game/machines/small-battery.md",
            ),
            MachineDoc(
                id = "charging-station",
                displayName = "充電站與救援無人機（Charging Station）",
                aliases = listOf("charging-station", "charger", "rescue", "充電站", "救援無人機"),
                programmable = false,
                summary = "位於基地 `(0, 0)` 的補給與救援設施，負責為回基地的探測車充電，以及拖吊野外拋錨的探測車。",
                specs =
                    listOf(
                        "自動充電：探測車位於 `(0, 0)` 半徑 `5m` 內時最高 `10 Wh/分` 自基地蓄電池補電",
                        "救援無人機：探測車 `stranded` 時消耗基地 `20 Wh`，連同貨物拖回 `(0, 0)` 並注入 `10 Wh`",
                    ),
                moduleApis =
                    listOf(
                        "`station.charger`: `isRoverInRange()`, `getTransferRate()`",
                        "`station.rescue`: `canDispatch()`, `dispatch()`",
                    ),
                notes =
                    listOf(
                        "基地電量不足 `20 Wh` 時救援無人機無法起飛，須等待白天太陽能補電。",
                    ),
                docPath = "docs/factory-game/machines/charging-station.md",
            ),
            MachineDoc(
                id = "base-storage",
                displayName = "基地倉庫（Base Storage）",
                aliases = listOf("base-storage", "storage", "倉庫", "基地倉庫"),
                programmable = false,
                summary = "位於基地 `(0, 0)` 的物資倉庫，接收探測車卸下的礦物並暫存非本週收購的礦產。",
                specs =
                    listOf(
                        "容量：`20 格 × 10 個相同物品`（不同礦種不可混放於同一格）",
                        "支援礦物：`iron`（鐵）、`copper`（銅）、`coal`（煤）、`quartz`（石英）",
                        "爆倉保護：無可用空格或未滿同礦格時卸貨會被阻擋，不靜默丟失物品",
                    ),
                moduleApis =
                    listOf(
                        "`base.storage`（唯讀遙測）: `getSlots()`, `count(item)`, `getFreeSlots()`",
                    ),
                notes =
                    listOf(
                        "被動設施無獨立 Lua 檔；請搭配每週交易所收購表控管囤貨空間。",
                    ),
                docPath = "docs/factory-game/machines/base-storage.md",
            ),
            MachineDoc(
                id = "exchange-shop",
                displayName = "每週交易所與商店（Exchange & Shop）",
                aliases = listOf("exchange-shop", "exchange", "shop", "交易所", "商店"),
                programmable = false,
                summary = "Phase 1 經濟閉環核心，提供全服共用每週礦物收購清單、礦脈枯竭重探補給與設施採購。",
                specs =
                    listOf(
                        "全服共用每週收購表：僅能賣出當週上榜礦物，未上榜礦物須囤貨等輪換",
                        "礦脈枯竭與重探：礦脈開採至 `0` 即枯竭，可透過區域重探生成新一批未知礦脈",
                        "商店商品：小型蓄電池 `80 Cr`（`battery`）、太陽能發電板 `120 Cr`（`solar`）",
                    ),
                moduleApis =
                    listOf(
                        "`market.exchange`（唯讀）: `getCurrentDemand()`",
                        "`market.shop`（唯讀）: `getCatalog()`",
                        "`market`: `getCredits()`",
                    ),
                notes =
                    listOf(
                        "交易與採購透過 Discord 指令操作，市場遙測可供機器動態切換開採目標。",
                    ),
                docPath = "docs/factory-game/machines/exchange-shop.md",
            ),
        )

    fun findByIdOrAlias(query: String): MachineDoc? {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return null
        return all.firstOrNull { doc ->
            doc.id.lowercase() == normalized ||
                doc.displayName.lowercase() == normalized ||
                doc.aliases.any { it.lowercase() == normalized }
        }
    }

    fun formatForDiscord(
        doc: MachineDoc,
        maxLength: Int = DISCORD_MESSAGE_LIMIT,
    ): String {
        val programmableBadge = if (doc.programmable) "✅ 可程式化（一機一檔 Lua）" else "⚙️ 基地設施"
        val raw =
            buildString {
                appendLine("## ${doc.displayName} (`${doc.id}`)")
                appendLine("$programmableBadge · `${doc.docPath}`")
                appendLine()
                appendLine(doc.summary)
                appendLine()
                appendLine("**規格**")
                doc.specs.forEach { appendLine("- $it") }
                appendLine()
                appendLine("**Lua 模組 API**")
                doc.moduleApis.forEach { appendLine("- $it") }
                if (doc.notes.isNotEmpty()) {
                    appendLine()
                    appendLine("**注意事項**")
                    doc.notes.forEach { appendLine("- $it") }
                }
            }.trimEnd()
        return truncate(raw, maxLength)
    }

    fun listOverviewForDiscord(maxLength: Int = DISCORD_MESSAGE_LIMIT): String {
        val raw =
            buildString {
                appendLine("## Factory Game — Phase 1 機器文件清單")
                appendLine("使用 `/factory docs machine:<名稱>` 查看單一機器的詳細規格與 Lua 模組 API：")
                appendLine()
                all.forEach { doc ->
                    val tag = if (doc.programmable) "Lua" else "設施"
                    appendLine("- **`${doc.id}`** — ${doc.displayName}（$tag）：${doc.summary}")
                }
            }.trimEnd()
        return truncate(raw, maxLength)
    }

    private fun truncate(
        text: String,
        maxLength: Int,
    ): String {
        require(maxLength >= 4) { "maxLength must be at least 4" }
        if (text.length <= maxLength) return text
        return text.take(maxLength - 3) + "..."
    }
}
