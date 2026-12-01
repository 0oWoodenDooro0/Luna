package luna.factory.docs

/**
 * Metadata descriptor for a Factory Game machine whose canonical specification lives in
 * `docs/factory-game/machines/<id>.md` (bundled on the classpath at `factory-game/machines/<id>.md`).
 */
data class MachineDoc(
    val id: String,
    val displayName: String,
    val aliases: List<String>,
    val programmable: Boolean,
    val summary: String,
    val docPath: String,
)

/**
 * Single-source-of-truth catalog of Phase 1 Factory Game machines and facilities.
 * Reads canonical Markdown directly from bundled `docs/factory-game/machines/<id>.md` resources
 * so repository documentation and Discord's `/factory docs <machine>` never drift.
 */
object MachineDocCatalog {
    const val DISCORD_MESSAGE_LIMIT: Int = 2000
    private const val RESOURCE_DIR: String = "factory-game/machines"

    val all: List<MachineDoc> =
        listOf(
            MachineDoc(
                id = "rover",
                displayName = "探測車（Rover）",
                aliases = listOf("rover", "探測車", "車"),
                programmable = true,
                summary = "單台開荒探測車，具備模組化硬體插件與可調動能導航（`rover.nav`）。",
                docPath = "docs/factory-game/machines/rover.md",
            ),
            MachineDoc(
                id = "solar-panel",
                displayName = "太陽能發電板（Solar Panel）",
                aliases = listOf("solar-panel", "solar", "太陽能", "太陽能發電板", "太陽能板"),
                programmable = true,
                summary = "白天追日發電設施，每台發電板各自綁定獨立 Lua 韌體檔（一機一檔）。",
                docPath = "docs/factory-game/machines/solar-panel.md",
            ),
            MachineDoc(
                id = "small-battery",
                displayName = "小型蓄電池（Small Battery）",
                aliases = listOf("small-battery", "battery", "蓄電池", "小型蓄電池", "電池"),
                programmable = false,
                summary = "基地儲能設施，支撐黑夜待機、探測車充電與救援無人機。",
                docPath = "docs/factory-game/machines/small-battery.md",
            ),
            MachineDoc(
                id = "charging-station",
                displayName = "充電站與救援無人機（Charging Station）",
                aliases = listOf("charging-station", "charger", "rescue", "充電站", "救援無人機"),
                programmable = false,
                summary = "基地 `(0, 0)` 自動充電站與野外拋錨拖吊救援無人機。",
                docPath = "docs/factory-game/machines/charging-station.md",
            ),
            MachineDoc(
                id = "base-storage",
                displayName = "基地倉庫（Base Storage）",
                aliases = listOf("base-storage", "storage", "倉庫", "基地倉庫"),
                programmable = false,
                summary = "基地 `20 格 × 10` 同礦堆疊倉庫與爆倉保護機制。",
                docPath = "docs/factory-game/machines/base-storage.md",
            ),
            MachineDoc(
                id = "exchange-shop",
                displayName = "每週交易所與商店（Exchange & Shop）",
                aliases = listOf("exchange-shop", "exchange", "shop", "交易所", "商店"),
                programmable = false,
                summary = "全服共用每週收購清單、礦脈重探補給與設施採購商店。",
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

    fun loadMarkdown(doc: MachineDoc): String {
        val resourcePath = "$RESOURCE_DIR/${doc.id}.md"
        val stream =
            MachineDocCatalog::class.java.classLoader.getResourceAsStream(resourcePath)
                ?: error("Missing bundled machine documentation resource: $resourcePath (expected from ${doc.docPath})")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
    }

    fun formatForDiscord(
        doc: MachineDoc,
        maxLength: Int = DISCORD_MESSAGE_LIMIT,
    ): String {
        val markdown = loadMarkdown(doc)
        return truncate(markdown, maxLength)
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
