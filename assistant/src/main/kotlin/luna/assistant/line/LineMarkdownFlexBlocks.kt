package luna.assistant.line

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak

/**
 * A top-level Markdown section rendered as zero or more Flex body components, carrying the
 * Markdown-stripped plain-text section it represents so packed bubbles can expose faithful
 * `altText` and fail-open `fallbackText`.
 */
internal sealed interface RenderedBlock {
    val plain: String

    /** Top-level Flex body components; must never contain empty text, span, or box contents. */
    fun components(): List<JsonObject>
}

/** Block with a fixed, pre-rendered component list (separators, blockquotes, HTML literals). */
internal class FixedBlock(
    private val blockComponents: List<JsonObject>,
    override val plain: String,
) : RenderedBlock {
    override fun components(): List<JsonObject> = blockComponents
}

/** Inline-styling properties applied to the whole text component of an [InlineBlock]. */
internal data class TextComponentStyle(
    val weight: String? = null,
    val color: String? = null,
    val size: String? = null,
)

/**
 * Block rendered from inline content: one wrapped text component carrying styled spans plus any
 * clickable link rows that follow the paragraph text.
 */
internal class InlineBlock(
    val spans: List<JsonObject>,
    val linkRows: List<JsonObject>,
    val textStyle: TextComponentStyle,
    override val plain: String,
) : RenderedBlock {
    override fun components(): List<JsonObject> {
        if (spans.isEmpty()) return linkRows
        val hasStyledSpan = spans.any { span -> span.keys.any { it != "text" && it != "type" } }
        val textComponent =
            buildJsonObject {
                put("type", "text")
                put("wrap", true)
                textStyle.weight?.let { put("weight", it) }
                textStyle.color?.let { put("color", it) }
                textStyle.size?.let { put("size", it) }
                if (hasStyledSpan) {
                    put("contents", JsonArray(spans))
                } else {
                    put("text", spans.joinToString("") { span -> span["text"]?.jsonPrimitive?.content.orEmpty() })
                }
            }
        return listOf(textComponent) + linkRows
    }
}

/**
 * Renders top-level CommonMark blocks into [RenderedBlock]s for [LineFlexPacking]. Block types
 * without a dedicated Flex mapping degrade to plain-text blocks so content is never dropped.
 */
internal object LineMarkdownFlexBlocks {
    private const val HEADING_COLOR = "#111827"
    private const val SEPARATOR_COLOR = "#E5E7EB"
    private const val MAX_LIST_DEPTH = 4
    private const val BULLET_MARKER = "\u2022"
    private const val HOLLOW_BULLET_MARKER = "\u25E6"
    private const val CODE_BACKGROUND_COLOR = "#F3F4F6"
    private const val CODE_HEADER_COLOR = "#6B7280"
    private const val CODE_TEXT_COLOR = "#111827"
    private const val QUOTE_BAR_COLOR = "#9CA3AF"
    private const val QUOTE_BAR_GLYPH = "\u258E"
    private const val MAX_INLINE_TABLE_COLUMNS = 3
    private const val TABLE_HEADER_COLOR = "#F3F4F6"
    private const val TABLE_CARD_COLOR = "#F9FAFB"
    private const val TABLE_KEY_COLOR = "#6B7280"
    private const val EMPTY_CELL_PLACEHOLDER = "\u2014"

    fun renderBlocks(document: Node): List<RenderedBlock> {
        val blocks = mutableListOf<RenderedBlock>()
        var child = document.firstChild
        while (child != null) {
            blocks.addAll(renderNode(child, 0))
            child = child.next
        }
        return blocks
    }

    private fun renderNode(
        node: Node,
        listDepth: Int,
    ): List<RenderedBlock> =
        when (node) {
            is Heading -> {
                listOf(LineMarkdownFlexInline.inlineBlock(node, headingStyle(node.level)))
            }

            is Paragraph -> {
                listOf(paragraphBlock(node))
            }

            is ThematicBreak -> {
                listOf(
                    FixedBlock(
                        listOf(
                            buildJsonObject {
                                put("type", "separator")
                                put("color", SEPARATOR_COLOR)
                                put("margin", "md")
                            },
                        ),
                        plain = "",
                    ),
                )
            }

            is HtmlBlock -> {
                htmlBlock(node)
            }

            is BulletList -> {
                listBlocks(node, listDepth)
            }

            is OrderedList -> {
                listBlocks(node, listDepth)
            }

            is FencedCodeBlock -> {
                codeBlock(node.literal, languageOf(node.info))
            }

            is IndentedCodeBlock -> {
                codeBlock(node.literal, null)
            }

            is BlockQuote -> {
                blockQuoteBlock(node)
            }

            is TableBlock -> {
                tableBlocks(node)
            }

            else -> {
                plainFallbackBlocks(node)
            }
        }

    private fun listBlocks(
        list: ListBlock,
        listDepth: Int,
    ): List<RenderedBlock> {
        val items = mutableListOf<ListItem>()
        var child = list.firstChild
        while (child != null) {
            if (child is ListItem) items.add(child)
            child = child.next
        }
        if (listDepth >= MAX_LIST_DEPTH) {
            return items.flatMap { plainFallbackBlocks(it) }
        }
        val ordered = list as? OrderedList
        val startNumber = ordered?.startNumber ?: 1
        val delimiter = ordered?.markerDelimiter ?: "."
        return items.mapIndexed { index, item ->
            val marker =
                if (ordered != null) {
                    "${startNumber + index}$delimiter"
                } else {
                    if (listDepth % 2 == 0) BULLET_MARKER else HOLLOW_BULLET_MARKER
                }
            listItemBlock(marker, item, listDepth)
        }
    }

    private fun listItemBlock(
        marker: String,
        item: ListItem,
        listDepth: Int,
    ): RenderedBlock {
        val contentBlocks = mutableListOf<RenderedBlock>()
        var child = item.firstChild
        while (child != null) {
            contentBlocks.addAll(renderNode(child, listDepth + 1))
            child = child.next
        }
        val contentComponents = contentBlocks.flatMap { it.components() }
        val rowComponents =
            mutableListOf<JsonObject>(
                buildJsonObject {
                    put("type", "text")
                    put("text", marker)
                    put("flex", 0)
                },
            )
        if (contentComponents.isNotEmpty()) {
            rowComponents.add(
                buildJsonObject {
                    put("type", "box")
                    put("layout", "vertical")
                    put("flex", 1)
                    put("contents", JsonArray(contentComponents))
                },
            )
        }
        val row =
            buildJsonObject {
                put("type", "box")
                put("layout", "horizontal")
                put("contents", JsonArray(rowComponents))
            }
        val plain = (listOf(marker) + contentBlocks.map { it.plain }).joinToString(" ").trim()
        return FixedBlock(listOf(row), plain)
    }

    private fun languageOf(info: String?): String? =
        info
            ?.trim()
            ?.substringBefore(' ')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun codeBlock(
        literal: String,
        language: String?,
    ): List<RenderedBlock> {
        val code = literal.trim()
        if (code.isEmpty()) return emptyList()
        val cardContents = mutableListOf<JsonObject>()
        if (language != null) {
            cardContents.add(
                buildJsonObject {
                    put("type", "text")
                    put("text", language)
                    put("size", "xs")
                    put("color", CODE_HEADER_COLOR)
                    put("weight", "bold")
                },
            )
        }
        cardContents.add(
            buildJsonObject {
                put("type", "text")
                put("text", code)
                put("wrap", true)
                put("color", CODE_TEXT_COLOR)
            },
        )
        val card =
            buildJsonObject {
                put("type", "box")
                put("layout", "vertical")
                put("backgroundColor", CODE_BACKGROUND_COLOR)
                put("paddingAll", "12px")
                put("contents", JsonArray(cardContents))
            }
        return listOf(FixedBlock(listOf(card), plain = code))
    }

    private fun blockQuoteBlock(quote: BlockQuote): List<RenderedBlock> {
        val contentBlocks = mutableListOf<RenderedBlock>()
        var child = quote.firstChild
        while (child != null) {
            contentBlocks.addAll(renderNode(child, 0))
            child = child.next
        }
        val contentComponents = contentBlocks.flatMap { it.components() }
        if (contentComponents.isEmpty()) return emptyList()
        val bar =
            buildJsonObject {
                put("type", "text")
                put("text", QUOTE_BAR_GLYPH)
                put("color", QUOTE_BAR_COLOR)
                put("flex", 0)
            }
        val contentBox =
            buildJsonObject {
                put("type", "box")
                put("layout", "vertical")
                put("flex", 1)
                put("contents", JsonArray(contentComponents))
            }
        val row =
            buildJsonObject {
                put("type", "box")
                put("layout", "horizontal")
                put("contents", JsonArray(listOf(bar, contentBox)))
            }
        val plain = contentBlocks.joinToString("\n\n") { it.plain }.trim()
        return listOf(FixedBlock(listOf(row), plain))
    }

    private fun tableBlocks(table: TableBlock): List<RenderedBlock> {
        val rows = mutableListOf<TableRow>()
        collectRows(table, rows)
        if (rows.isEmpty()) return emptyList()
        val columnCount = rows.maxOf { cellsOf(it).size }
        return if (columnCount <= MAX_INLINE_TABLE_COLUMNS) {
            rows.map { tableRowBlock(it) }
        } else {
            val headers = cellsOf(rows.first()).map { LineMarkdownPlainText.nodeToPlain(it) }
            rows.drop(1).flatMap { keyValueCard(it, headers) }
        }
    }

    /** GFM tables wrap rows in `TableHead`/`TableBody` containers, so rows are collected recursively. */
    private fun collectRows(
        node: Node,
        out: MutableList<TableRow>,
    ) {
        var child = node.firstChild
        while (child != null) {
            if (child is TableRow) out.add(child) else collectRows(child, out)
            child = child.next
        }
    }

    private fun cellsOf(row: TableRow): List<TableCell> {
        val cells = mutableListOf<TableCell>()
        var child = row.firstChild
        while (child != null) {
            if (child is TableCell) cells.add(child)
            child = child.next
        }
        return cells
    }

    private fun tableRowBlock(row: TableRow): RenderedBlock {
        val cells = cellsOf(row)
        val isHeader = cells.firstOrNull()?.isHeader == true
        val cellComponents =
            cells.map { cell ->
                val cellStyle = TextComponentStyle(weight = if (isHeader) "bold" else null)
                val align = flexAlignmentOf(cell.alignment)
                val contents =
                    LineMarkdownFlexInline
                        .inlineBlock(cell, cellStyle)
                        .components()
                        .map { aligned(it, align) }
                        .ifEmpty { listOf(placeholderCellComponent(isHeader, align)) }
                buildJsonObject {
                    put("type", "box")
                    put("layout", "vertical")
                    put("flex", 1)
                    put("contents", JsonArray(contents))
                }
            }
        val rowBox =
            buildJsonObject {
                put("type", "box")
                put("layout", "horizontal")
                if (isHeader) put("backgroundColor", TABLE_HEADER_COLOR)
                put("contents", JsonArray(cellComponents))
            }
        val plain = cells.joinToString(" | ") { LineMarkdownPlainText.nodeToPlain(it) }
        return FixedBlock(listOf(rowBox), plain)
    }

    /** LINE Flex `align` value for a GFM column alignment; columns without one keep the default. */
    private fun flexAlignmentOf(alignment: TableCell.Alignment?): String? =
        when (alignment) {
            TableCell.Alignment.LEFT -> "start"
            TableCell.Alignment.CENTER -> "center"
            TableCell.Alignment.RIGHT -> "end"
            null -> null
        }

    /** Blank cells still need a visible component: LINE rejects boxes with empty contents. */
    private fun placeholderCellComponent(
        isHeader: Boolean,
        align: String?,
    ): JsonObject =
        aligned(
            buildJsonObject {
                put("type", "text")
                put("text", EMPTY_CELL_PLACEHOLDER)
                put("wrap", true)
                if (isHeader) put("weight", "bold")
            },
            align,
        )

    private fun aligned(
        component: JsonObject,
        align: String?,
    ): JsonObject {
        if (align == null) return component
        return buildJsonObject {
            component.forEach { (key, value) -> put(key, value) }
            put("align", align)
        }
    }

    private fun keyValueCard(
        row: TableRow,
        headers: List<String>,
    ): List<RenderedBlock> {
        val cells = cellsOf(row)
        if (cells.isEmpty()) return emptyList()
        val cardContents =
            cells.mapIndexed { index, cell ->
                val key = headers.getOrNull(index).orEmpty().ifBlank { "欄位${index + 1}" }
                val value = LineMarkdownPlainText.nodeToPlain(cell).ifBlank { EMPTY_CELL_PLACEHOLDER }
                buildJsonObject {
                    put("type", "text")
                    put("wrap", true)
                    put(
                        "contents",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("type", "span")
                                    put("text", key)
                                    put("weight", "bold")
                                    put("color", TABLE_KEY_COLOR)
                                },
                                buildJsonObject {
                                    put("type", "span")
                                    put("text", "：$value")
                                },
                            ),
                        ),
                    )
                }
            }
        val card =
            buildJsonObject {
                put("type", "box")
                put("layout", "vertical")
                put("backgroundColor", TABLE_CARD_COLOR)
                put("paddingAll", "12px")
                put("spacing", "sm")
                put("contents", JsonArray(cardContents))
            }
        val plain =
            cells
                .mapIndexed { index, cell ->
                    val key = headers.getOrNull(index).orEmpty()
                    val value = LineMarkdownPlainText.nodeToPlain(cell)
                    if (key.isEmpty()) value else "$key：$value"
                }.joinToString("\n")
        return listOf(FixedBlock(listOf(card), plain))
    }

    private fun paragraphBlock(paragraph: Paragraph): RenderedBlock {
        val link = standaloneLink(paragraph)
        if (link != null) {
            val uri = LineMarkdownLinks.safeUri(link.destination)
            if (uri != null) return standaloneLinkBlock(link, uri)
        }
        return LineMarkdownFlexInline.inlineBlock(paragraph, TextComponentStyle())
    }

    /** Returns the paragraph's only [Link] when it carries no other visible content. */
    private fun standaloneLink(paragraph: Paragraph): Link? {
        var link: Link? = null
        var child = paragraph.firstChild
        while (child != null) {
            when (child) {
                is Link -> if (link != null) return null else link = child
                is Text -> if (child.literal.isNotBlank()) return null
                else -> return null
            }
            child = child.next
        }
        return link
    }

    private fun standaloneLinkBlock(
        link: Link,
        uri: String,
    ): RenderedBlock {
        val label = LineMarkdownPlainText.nodeToPlain(link).ifBlank { uri }
        return FixedBlock(listOf(LineMarkdownLinks.linkComponent(label, uri)), plain = label)
    }

    private fun headingStyle(level: Int): TextComponentStyle {
        val size =
            when (level) {
                1 -> "xl"
                2 -> "lg"
                3 -> "md"
                else -> "sm"
            }
        return TextComponentStyle(weight = "bold", color = HEADING_COLOR, size = size)
    }

    private fun htmlBlock(node: HtmlBlock): List<RenderedBlock> {
        val literal = node.literal.trim()
        if (literal.isEmpty()) return emptyList()
        return listOf(
            FixedBlock(
                listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", literal)
                        put("wrap", true)
                    },
                ),
                plain = literal,
            ),
        )
    }

    private fun plainFallbackBlocks(node: Node): List<RenderedBlock> {
        val plain = LineMarkdownPlainText.nodeToPlain(node)
        if (plain.isBlank()) return emptyList()
        return LineMessageChunker
            .chunk(plain, PLAIN_FALLBACK_CHUNK_CHARS)
            .map { LineFlexPacking.plainTextBlock(it) }
    }

    private const val PLAIN_FALLBACK_CHUNK_CHARS = 3_000
}
