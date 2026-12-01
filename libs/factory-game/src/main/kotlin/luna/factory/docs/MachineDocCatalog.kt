package luna.factory.docs

/**
 * Metadata descriptor for a Factory Game Lua package whose canonical documentation lives in
 * `docs/factory-game/packages/<id>.md` (bundled on the classpath at `factory-game/packages/<id>.md`).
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
 * Single-source-of-truth catalog of Factory Game Lua 5.4 basics and per-namespace package docs.
 * Reads canonical Markdown directly from bundled `docs/factory-game/` resources so repository
 * documentation and Discord's `/factory docs` never drift.
 */
object MachineDocCatalog {
    const val DISCORD_MESSAGE_LIMIT: Int = 2000
    private const val LUA_BASICS_RESOURCE_PATH: String = "factory-game/lua-basics.md"
    private const val LUA_BASICS_DOC_PATH: String = "docs/factory-game/lua-basics.md"
    private const val RESOURCE_DIR: String = "factory-game/packages"

    val all: List<MachineDoc> =
        listOf(
            MachineDoc(
                id = "rover",
                displayName = "package rover（探測車）",
                aliases = listOf("rover", "探測車", "車"),
                programmable = true,
                summary = "探測車導航、掃描、鑽探、貨艙與電源控制套件。",
                docPath = "docs/factory-game/packages/rover.md",
            ),
            MachineDoc(
                id = "solar",
                displayName = "package solar（太陽能板）",
                aliases = listOf("solar", "solar-panel", "太陽能", "太陽能發電板", "太陽能板"),
                programmable = true,
                summary = "太陽能面板角度控制、日照感測與發電遙測套件。",
                docPath = "docs/factory-game/packages/solar.md",
            ),
            MachineDoc(
                id = "grid",
                displayName = "package grid（基地電網）",
                aliases = listOf("grid", "small-battery", "battery", "蓄電池", "小型蓄電池", "電池", "電網"),
                programmable = false,
                summary = "基地蓄電池容量、電量與淨電力流唯讀遙測套件。",
                docPath = "docs/factory-game/packages/grid.md",
            ),
            MachineDoc(
                id = "station",
                displayName = "package station（充電站與救援）",
                aliases = listOf("station", "charging-station", "charger", "rescue", "充電站", "救援無人機"),
                programmable = false,
                summary = "基地充電站遙測與救援無人機派遣套件。",
                docPath = "docs/factory-game/packages/station.md",
            ),
            MachineDoc(
                id = "base",
                displayName = "package base（基地倉庫）",
                aliases = listOf("base", "base-storage", "storage", "倉庫", "基地倉庫"),
                programmable = false,
                summary = "基地 20 格倉庫庫存與空格唯讀遙測套件。",
                docPath = "docs/factory-game/packages/base.md",
            ),
            MachineDoc(
                id = "market",
                displayName = "package market（交易所與商店）",
                aliases = listOf("market", "exchange-shop", "exchange", "shop", "交易所", "商店"),
                programmable = false,
                summary = "本週 6 筆交易所訂單、商店目錄與信用點唯讀遙測套件。",
                docPath = "docs/factory-game/packages/market.md",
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

    fun loadLuaBasicsMarkdown(): String =
        loadBundledMarkdown(
            resourcePath = LUA_BASICS_RESOURCE_PATH,
            description = "Lua basics",
            expectedDocPath = LUA_BASICS_DOC_PATH,
        )

    fun formatLuaBasicsForDiscord(maxLength: Int = DISCORD_MESSAGE_LIMIT): String = truncate(loadLuaBasicsMarkdown(), maxLength)

    fun paginateLuaBasicsForDiscord(maxLength: Int = DISCORD_MESSAGE_LIMIT): List<String> = paginateMarkdown(loadLuaBasicsMarkdown(), maxLength)

    fun loadMarkdown(doc: MachineDoc): String =
        loadBundledMarkdown(
            resourcePath = "$RESOURCE_DIR/${doc.id}.md",
            description = "package",
            expectedDocPath = doc.docPath,
        )

    fun formatForDiscord(
        doc: MachineDoc,
        maxLength: Int = DISCORD_MESSAGE_LIMIT,
    ): String {
        val markdown = loadMarkdown(doc)
        return truncate(markdown, maxLength)
    }

    fun paginateForDiscord(
        doc: MachineDoc,
        maxLength: Int = DISCORD_MESSAGE_LIMIT,
    ): List<String> = paginateMarkdown(loadMarkdown(doc), maxLength)

    fun paginateMarkdown(
        markdown: String,
        maxLength: Int = DISCORD_MESSAGE_LIMIT,
    ): List<String> {
        require(maxLength >= 4) { "maxLength must be at least 4" }
        val trimmed = markdown.trim()
        if (trimmed.length <= maxLength) return listOf(trimmed)

        val blocks = splitMarkdownBlocks(trimmed)
        val pages = mutableListOf<String>()
        val current = StringBuilder()

        fun flushCurrent() {
            if (current.isNotEmpty()) {
                pages += current.toString().trimEnd()
                current.clear()
            }
        }

        for (block in blocks) {
            if (block.length > maxLength) {
                flushCurrent()
                pages += splitOversizedBlock(block, maxLength)
                continue
            }
            val separatorLen = if (current.isEmpty()) 0 else 2
            if (current.length + separatorLen + block.length > maxLength) {
                flushCurrent()
            }
            if (current.isNotEmpty()) {
                current.append("\n\n")
            }
            current.append(block)
        }
        flushCurrent()
        return pages
    }

    private fun splitMarkdownBlocks(markdown: String): List<String> {
        val blocks = mutableListOf<String>()
        val current = StringBuilder()
        var inFence = false

        for (line in markdown.lines()) {
            val isFenceToggle = line.trimStart().startsWith("```")
            if (!inFence && line.isBlank()) {
                if (current.isNotEmpty()) {
                    blocks += current.toString().trimEnd()
                    current.clear()
                }
                continue
            }
            if (current.isNotEmpty()) {
                current.append('\n')
            }
            current.append(line)
            if (isFenceToggle) {
                inFence = !inFence
            }
        }
        if (current.isNotEmpty()) {
            blocks += current.toString().trimEnd()
        }
        return blocks
    }

    private fun splitOversizedBlock(
        block: String,
        maxLength: Int,
    ): List<String> {
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun flush() {
            if (current.isNotEmpty()) {
                chunks += current.toString().trimEnd()
                current.clear()
            }
        }

        for (line in block.lines()) {
            if (line.length > maxLength) {
                flush()
                var offset = 0
                while (offset < line.length) {
                    val end = (offset + maxLength).coerceAtMost(line.length)
                    chunks += line.substring(offset, end)
                    offset = end
                }
                continue
            }
            val separatorLen = if (current.isEmpty()) 0 else 1
            if (current.length + separatorLen + line.length > maxLength) {
                flush()
            }
            if (current.isNotEmpty()) {
                current.append('\n')
            }
            current.append(line)
        }
        flush()
        return chunks
    }

    private fun loadBundledMarkdown(
        resourcePath: String,
        description: String,
        expectedDocPath: String,
    ): String {
        val stream =
            MachineDocCatalog::class.java.classLoader.getResourceAsStream(resourcePath)
                ?: error("Missing bundled $description documentation resource: $resourcePath (expected from $expectedDocPath)")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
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
