package luna.assistant.line

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.Document
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Renders a Personal Assistant Markdown reply into LINE-deliverable [LineOutboundMessage]s using
 * a hybrid policy: Markdown-free conversation stays native LINE `text` messages (preserving
 * native bubble ergonomics), while Markdown replies become light-themed `mega` Flex Bubble
 * message(s) split vertically under conservative per-bubble budgets.
 *
 * Every Flex path is fail-open: unexpected rendering errors, empty bubble sets, or bubbles that
 * still exceed [MAX_BUBBLE_JSON_BYTES] log `status=DEGRADED` and degrade to Markdown-stripped
 * plain-text chunks, so a user reply is never lost.
 */
object LineMarkdownFlexRenderer {
    /** Conservative UTF-8 byte cap per serialized Flex bubble, well under LINE's 30 KB limit. */
    const val MAX_BUBBLE_JSON_BYTES = 22_000

    /** Conservative cap on top-level body components packed into a single bubble. */
    const val MAX_COMPONENTS_PER_BUBBLE = 40

    private const val MAX_ALT_TEXT_LENGTH = 400
    private const val DEFAULT_ALT_TEXT = "Luna 助理回覆"

    private val parser: Parser =
        Parser
            .builder()
            .extensions(listOf(TablesExtension.create(), StrikethroughExtension.create()))
            .build()

    /**
     * Renders [markdown] into the LINE messages that should be delivered for one assistant reply.
     * Blank input renders nothing; Markdown-free input renders native text chunks; Markdown input
     * renders Flex bubbles with plain-text fail-open degradation.
     */
    fun render(markdown: String): List<LineOutboundMessage> {
        if (markdown.isBlank()) return emptyList()
        val parsed = runCatching { parser.parse(markdown) }
        val document = parsed.getOrNull()
        if (document == null) {
            log.warn("LINE markdown parse failed status=DEGRADED err={}", parsed.exceptionOrNull()?.message)
            return plainTextMessages(markdown)
        }
        if (isPlainOnly(document)) {
            return LineMessageChunker.chunk(markdown).map(LineOutboundMessage::Text)
        }
        return runCatching { renderFlex(document) }.getOrElse { cause ->
            log.warn("LINE markdown flex rendering failed status=DEGRADED err={}", cause.message, cause)
            plainTextMessages(LineMarkdownPlainText.documentToPlain(document))
        }
    }

    /** Strips Markdown syntax from [markdown] into clean readable plain text. */
    fun stripMarkdown(markdown: String): String {
        if (markdown.isBlank()) return ""
        val document = runCatching { parser.parse(markdown) }.getOrNull() ?: return markdown
        return LineMarkdownPlainText.documentToPlain(document)
    }

    /**
     * Builds a LINE `altText` preview from [plainText]: whitespace-collapsed, never blank
     * (defaults to [DEFAULT_ALT_TEXT]), and strictly at most 400 characters with a trailing `…`
     * when truncated.
     */
    fun buildAltText(plainText: String): String {
        val collapsed =
            plainText
                .replace(Regex("\\s+"), " ")
                .trim()
        if (collapsed.isEmpty()) return DEFAULT_ALT_TEXT
        return if (collapsed.length > MAX_ALT_TEXT_LENGTH) {
            collapsed.substring(0, MAX_ALT_TEXT_LENGTH - 1) + "…"
        } else {
            collapsed
        }
    }

    private fun plainTextMessages(plain: String): List<LineOutboundMessage> = LineMessageChunker.chunk(plain).map(LineOutboundMessage::Text)

    private fun isPlainOnly(node: Node): Boolean {
        if (node::class.java !in PLAIN_ONLY_NODE_TYPES) return false
        var child = node.firstChild
        while (child != null) {
            if (!isPlainOnly(child)) return false
            child = child.next
        }
        return true
    }

    private fun renderFlex(document: Node): List<LineOutboundMessage> {
        val blocks = LineMarkdownFlexBlocks.renderBlocks(document)
        if (blocks.isEmpty()) throw IllegalStateException("no renderable flex blocks")
        val bubbles = LineFlexPacking.pack(blocks, MAX_BUBBLE_JSON_BYTES, MAX_COMPONENTS_PER_BUBBLE)
        if (bubbles.isEmpty()) throw IllegalStateException("no flex bubbles could be formed")
        val messages = bubbles.map { buildFlexMessage(it) }
        messages.forEach { message ->
            val flex = message as LineOutboundMessage.Flex
            val bubbleBytes =
                flex.contents
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                    .size
            if (bubbleBytes > MAX_BUBBLE_JSON_BYTES) {
                throw IllegalStateException("flex bubble exceeds $MAX_BUBBLE_JSON_BYTES bytes ($bubbleBytes)")
            }
        }
        return messages
    }

    private fun buildFlexMessage(group: List<RenderedBlock>): LineOutboundMessage {
        val components = group.flatMap { it.components() }
        val bubble = LineFlexPacking.wrapBubble(components)
        val plain = group.joinToString("\n\n") { it.plain }.trim()
        val altText = buildAltText(plain)
        return LineOutboundMessage.Flex(
            altText = altText,
            contents = bubble,
            fallbackText = plain.ifBlank { altText },
        )
    }

    private val log: Logger = LoggerFactory.getLogger(LineMarkdownFlexRenderer::class.java)

    private val PLAIN_ONLY_NODE_TYPES =
        setOf(
            Document::class.java,
            Paragraph::class.java,
            Text::class.java,
            SoftLineBreak::class.java,
            HardLineBreak::class.java,
        )
}
