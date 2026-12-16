package luna.assistant.line

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.HtmlInline
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text

/** Immutable inline styling accumulated while traversing CommonMark inline children. */
internal data class InlineStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val link: Boolean = false,
)

/**
 * Traverses CommonMark inline nodes into LINE Flex `span` objects, tracking nested styles
 * immutably so combinations like `***bold italic***` preserve every active style. Never emits a
 * span with empty text.
 */
internal object LineMarkdownFlexInline {
    private const val CODE_COLOR = "#B42318"

    fun inlineBlock(
        node: Node,
        textStyle: TextComponentStyle,
    ): InlineBlock {
        val spans = mutableListOf<JsonObject>()
        val linkRows = mutableListOf<JsonObject>()
        renderInline(node, InlineStyle(), spans, linkRows)
        return InlineBlock(
            spans = spans,
            linkRows = linkRows,
            textStyle = textStyle,
            plain = LineMarkdownPlainText.nodeToPlain(node),
        )
    }

    private fun renderInline(
        node: Node,
        style: InlineStyle,
        out: MutableList<JsonObject>,
        linkRows: MutableList<JsonObject>,
    ) {
        var child = node.firstChild
        while (child != null) {
            when (child) {
                is Text -> addSpan(out, child.literal, style)

                is SoftLineBreak,
                is HardLineBreak,
                -> addSpan(out, "\n", style)

                is StrongEmphasis -> renderInline(child, style.copy(bold = true), out, linkRows)

                is Emphasis -> renderInline(child, style.copy(italic = true), out, linkRows)

                is Strikethrough -> renderInline(child, style.copy(strike = true), out, linkRows)

                is Code -> codeSpan(child.literal)?.let { out.add(it) }

                is Link -> linkNode(child, style, out, linkRows)

                is HtmlInline -> addSpan(out, child.literal, style)

                else -> renderInline(child, style, out, linkRows)
            }
            child = child.next
        }
    }

    private fun linkNode(
        link: Link,
        style: InlineStyle,
        out: MutableList<JsonObject>,
        linkRows: MutableList<JsonObject>,
    ) {
        val uri = LineMarkdownLinks.safeUri(link.destination)
        if (uri == null) {
            // Unsafe scheme: degrade to plain label text with no action.
            renderInline(link, style, out, linkRows)
            return
        }
        renderInline(link, style.copy(link = true), out, linkRows)
        val label = LineMarkdownPlainText.nodeToPlain(link)
        linkRows.add(
            buildJsonObject {
                put("type", "text")
                put("text", LineMarkdownLinks.displayLabel(label, uri))
                put("wrap", true)
                put("color", LineMarkdownLinks.LINK_COLOR)
                put("decoration", "underline")
                put("action", LineMarkdownLinks.uriAction(uri))
            },
        )
    }

    private fun addSpan(
        out: MutableList<JsonObject>,
        literal: String,
        style: InlineStyle,
    ) {
        spanFor(literal, style)?.let { out.add(it) }
    }

    private fun spanFor(
        literal: String,
        style: InlineStyle,
    ): JsonObject? {
        if (literal.isEmpty()) return null
        return buildJsonObject {
            put("text", literal)
            if (style.bold) put("weight", "bold")
            if (style.italic) put("style", "italic")
            if (style.link) {
                put("color", LineMarkdownLinks.LINK_COLOR)
                put("decoration", "underline")
            } else if (style.strike) {
                put("decoration", "line-through")
            }
        }
    }

    private fun codeSpan(literal: String): JsonObject? {
        if (literal.isEmpty()) return null
        return buildJsonObject {
            put("text", literal)
            put("color", CODE_COLOR)
            put("weight", "bold")
        }
    }
}
