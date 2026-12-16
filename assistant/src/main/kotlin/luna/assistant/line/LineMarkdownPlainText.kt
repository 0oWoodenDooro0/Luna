package luna.assistant.line

import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Document
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak

/**
 * Strips Markdown syntax from a parsed CommonMark AST into clean, readable plain text without
 * raw `**`, `#`, or `~~` noise. Used for Flex `altText`/`fallbackText` previews and for the
 * fail-open plain-text delivery path, so user replies are never lost when Flex rendering or
 * delivery degrades.
 */
internal object LineMarkdownPlainText {
    fun documentToPlain(document: Node): String =
        renderChildren(document, depth = 0)
            .trim()
            .replace(Regex("\n{3,}"), "\n\n")

    fun nodeToPlain(node: Node): String {
        val rendered =
            when (node) {
                is Text,
                is Code,
                is HtmlInline,
                is HtmlBlock,
                is FencedCodeBlock,
                is IndentedCodeBlock,
                -> renderNode(node, 0)

                else -> renderChildren(node, 0)
            }
        return rendered.trim()
    }

    private fun renderChildren(
        node: Node,
        depth: Int,
    ): String {
        val builder = StringBuilder()
        var child = node.firstChild
        while (child != null) {
            builder.append(renderNode(child, depth))
            child = child.next
        }
        return builder.toString()
    }

    private fun renderNode(
        node: Node,
        depth: Int,
    ): String =
        when (node) {
            is Document,
            is Paragraph,
            is Heading,
            -> {
                "${renderChildren(node, depth)}\n\n"
            }

            is Text -> {
                node.literal
            }

            is SoftLineBreak,
            is HardLineBreak,
            -> {
                "\n"
            }

            is StrongEmphasis,
            is Emphasis,
            is Strikethrough,
            -> {
                renderChildren(node, depth)
            }

            is Code -> {
                node.literal
            }

            is Link -> {
                val label = renderChildren(node, depth).trim()
                val destination = node.destination.trim()
                when {
                    label.isEmpty() -> destination
                    destination.isEmpty() -> label
                    else -> "$label ($destination)"
                }
            }

            is Image -> {
                val alt = renderChildren(node, depth).trim()
                alt.ifEmpty { node.destination.trim() }
            }

            is HtmlInline -> {
                node.literal
            }

            is HtmlBlock -> {
                node.literal
            }

            is BulletList -> {
                renderList(node, depth, ordered = false)
            }

            is OrderedList -> {
                renderList(node, depth, ordered = true)
            }

            is ListItem -> {
                val body = renderChildren(node, depth + 1).trim()
                if (body.isEmpty()) "" else "${"  ".repeat(depth)}$body\n"
            }

            is TableBlock -> {
                renderTable(node)
            }

            is TableRow -> {
                renderTableRow(node, depth)
            }

            is FencedCodeBlock -> {
                "${node.literal}\n\n"
            }

            is IndentedCodeBlock -> {
                "${node.literal}\n\n"
            }

            is ThematicBreak -> {
                "\n"
            }

            else -> {
                renderChildren(node, depth)
            }
        }

    private fun renderList(
        list: Node,
        depth: Int,
        ordered: Boolean,
    ): String {
        val builder = StringBuilder()
        var item = list.firstChild
        var number = if (ordered && list is OrderedList) list.markerStartNumber ?: 1 else 1
        while (item != null) {
            if (item is ListItem) {
                val marker = if (ordered) "$number. " else "- "
                val body = renderChildren(item, depth + 1).trim()
                if (body.isNotEmpty()) {
                    builder
                        .append("  ".repeat(depth))
                        .append(marker)
                        .append(body)
                        .append('\n')
                }
                number++
            }
            item = item.next
        }
        return builder.append('\n').toString()
    }

    private fun renderTable(table: TableBlock): String {
        val builder = StringBuilder()
        appendTableRows(table, builder)
        return builder.append('\n').toString()
    }

    /** GFM tables wrap rows in `TableHead`/`TableBody` containers, so rows are collected recursively. */
    private fun appendTableRows(
        node: Node,
        builder: StringBuilder,
    ) {
        var child = node.firstChild
        while (child != null) {
            if (child is TableRow) {
                builder.append(renderTableRow(child, 0)).append('\n')
            } else {
                appendTableRows(child, builder)
            }
            child = child.next
        }
    }

    private fun renderTableRow(
        row: TableRow,
        depth: Int,
    ): String {
        val cells = mutableListOf<String>()
        var child = row.firstChild
        while (child != null) {
            cells.add(renderChildren(child, depth).trim())
            child = child.next
        }
        return cells.joinToString(" | ")
    }
}
