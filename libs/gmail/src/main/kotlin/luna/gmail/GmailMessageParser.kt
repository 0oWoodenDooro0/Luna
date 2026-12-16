package luna.gmail

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.nio.charset.StandardCharsets
import java.util.Base64

/** Cap on a single rendered message body, in characters. */
const val MAX_MESSAGE_BODY_CHARS = 8_000

/** Cap on the combined rendered thread text, in characters. */
const val MAX_THREAD_TEXT_CHARS = 24_000

/** Opening delimiter of an Untrusted Email Content boundary. */
const val UNTRUSTED_EMAIL_CONTENT_OPEN = "<<<UNTRUSTED_EMAIL_CONTENT>>>"

/** Closing delimiter of an Untrusted Email Content boundary. */
const val UNTRUSTED_EMAIL_CONTENT_CLOSE = "<<<END_UNTRUSTED_EMAIL_CONTENT>>>"

private const val MESSAGE_TRUNCATION_MARKER = "\n\n[... message body truncated at 8000 characters ...]"
private const val THREAD_TRUNCATION_MARKER = "\n\n[... thread text truncated at 24000 characters ...]"
private const val THREAD_MESSAGE_SEPARATOR = "\n\n================ next message ================\n\n"

private val BLOCK_LEVEL_TAGS =
    setOf(
        "p",
        "div",
        "br",
        "li",
        "ul",
        "ol",
        "tr",
        "td",
        "th",
        "table",
        "h1",
        "h2",
        "h3",
        "h4",
        "h5",
        "h6",
        "blockquote",
        "pre",
        "section",
        "article",
        "header",
        "footer",
        "hr",
    )

/**
 * Parses Gmail REST message/thread payloads into plain-text domain models and renders every
 * external email field inside explicit Untrusted Email Content boundaries.
 *
 * MIME traversal collects body text and attachment metadata without downloading attachment bytes.
 * HTML bodies are converted with jsoup (scripts and styles stripped, paragraph breaks preserved,
 * whitespace collapsed). Delimiter markers embedded inside untrusted input are neutralized so a
 * crafted email cannot spoof the boundary and escape the untrusted region.
 */
class GmailMessageParser {
    /** Parses one hydrated message into a [GmailMessageDetail] with the Untrusted Email Content rendering. */
    internal fun parseMessage(message: GmailMessageDto): GmailMessageDetail {
        val headers = message.payload?.headers.orEmpty()
        val from = findHeaderValue(headers, "From")
        val to = findHeaderValue(headers, "To")
        val cc = findHeaderValue(headers, "Cc")
        val subject = findHeaderValue(headers, "Subject")
        val date = findHeaderValue(headers, "Date")
        val traversal = traversePayload(message.payload)
        val (bodyText, bodyTruncated) = truncate(traversal.preferredBodyText(), MAX_MESSAGE_BODY_CHARS, MESSAGE_TRUNCATION_MARKER)
        val formattedText = renderMessage(from, to, cc, subject, date, message.snippet, bodyText)
        return GmailMessageDetail(
            id = message.id,
            threadId = message.threadId,
            labelIds = message.labelIds,
            snippet = message.snippet,
            internalDateMs = message.internalDate?.toLongOrNull(),
            from = from,
            to = to,
            cc = cc,
            subject = subject,
            date = date,
            bodyText = bodyText,
            bodyTruncated = bodyTruncated,
            attachments = traversal.attachments,
            formattedText = formattedText,
        )
    }

    /** Parses a thread, combining every message rendering and capping the result at 24,000 chars. */
    internal fun parseThread(thread: GmailThreadDto): GmailThreadDetail {
        val messages = thread.messages.map { parseMessage(it) }
        val combined = messages.joinToString(THREAD_MESSAGE_SEPARATOR) { it.formattedText }
        val (combinedText, truncated) = truncateWrapped(combined, MAX_THREAD_TEXT_CHARS, THREAD_TRUNCATION_MARKER)
        return GmailThreadDetail(id = thread.id, messages = messages, combinedText = combinedText, truncated = truncated)
    }

    /** Renders search results for the MCP tool, wrapping every untrusted summary field in delimiters. */
    fun renderSearchResults(results: GmailMessageSearchResults): String {
        if (results.messages.isEmpty()) {
            return "No messages matched the search."
        }
        return results.messages.joinToString("\n\n") { summary ->
            buildString {
                appendLine("Message ID: ${summary.id}")
                summary.threadId?.let { appendLine("Thread ID: $it") }
                listOf(
                    "From" to summary.from,
                    "To" to summary.to,
                    "Subject" to summary.subject,
                    "Date" to summary.date,
                    "Snippet" to summary.snippet,
                ).forEach { (label, value) ->
                    wrapUntrusted(label, value)?.let { appendLine(it) }
                }
                if (summary.labelIds.isNotEmpty()) {
                    appendLine("Labels: ${sanitizeUntrustedContent(summary.labelIds.joinToString(", "))}")
                }
            }
        }
    }

    /** Renders one attachment extraction: extracted text inside untrusted delimiters, or the structured notice. */
    fun renderAttachment(extraction: GmailAttachmentExtraction): String {
        val blocks =
            listOfNotNull(
                wrapUntrusted("Filename", extraction.filename),
                wrapUntrusted("Mime type", extraction.mimeType),
            ) +
                buildString {
                    append("Size: ").append(extraction.sizeBytes).append(" bytes")
                    if (extraction.truncated) append(" [truncated]")
                }
        val text = extraction.text
        val body =
            if (text != null) {
                "$UNTRUSTED_EMAIL_CONTENT_OPEN\n${sanitizeUntrustedContent(text)}\n$UNTRUSTED_EMAIL_CONTENT_CLOSE"
            } else {
                extraction.notice ?: "No attachment text available."
            }
        return (blocks + body).joinToString("\n\n")
    }

    /** Collects attachment metadata from a message payload without downloading attachment bytes. */
    internal fun collectAttachmentMetadata(payload: GmailMessagePartDto?): List<GmailAttachmentMetadata> = traversePayload(payload).attachments

    private fun traversePayload(payload: GmailMessagePartDto?): PayloadTraversal {
        val plainTexts = mutableListOf<String>()
        val htmlTexts = mutableListOf<String>()
        val attachments = mutableListOf<GmailAttachmentMetadata>()

        fun visit(part: GmailMessagePartDto) {
            val mimeType = part.mimeType?.lowercase().orEmpty()
            val isAttachmentPart = !part.filename.isNullOrBlank() || part.body?.attachmentId != null
            if (isAttachmentPart) {
                attachments +=
                    GmailAttachmentMetadata(
                        attachmentId = part.body?.attachmentId.orEmpty(),
                        filename = part.filename.orEmpty(),
                        mimeType = part.mimeType.orEmpty(),
                        sizeBytes = part.body?.size ?: 0L,
                    )
                return
            }
            if (mimeType.startsWith("multipart/")) {
                part.parts.forEach { visit(it) }
                return
            }
            val data = part.body?.data
            if (!data.isNullOrBlank()) {
                val decoded = decodeBase64Url(data)
                when {
                    mimeType.startsWith("text/plain") && decoded.isNotBlank() -> plainTexts += decoded
                    mimeType.startsWith("text/html") && decoded.isNotBlank() -> htmlTexts += decoded
                }
            }
        }
        payload?.let { visit(it) }
        return PayloadTraversal(plainTexts, htmlTexts, attachments)
    }

    private fun renderMessage(
        from: String?,
        to: String?,
        cc: String?,
        subject: String?,
        date: String?,
        snippet: String?,
        bodyText: String,
    ): String {
        val blocks = mutableListOf<String>()
        listOf("From" to from, "To" to to, "Cc" to cc, "Subject" to subject, "Date" to date, "Snippet" to snippet)
            .forEach { (label, value) ->
                wrapUntrusted(label, value)?.let { blocks += it }
            }
        blocks += "Body:\n$UNTRUSTED_EMAIL_CONTENT_OPEN\n${sanitizeUntrustedContent(bodyText)}\n$UNTRUSTED_EMAIL_CONTENT_CLOSE"
        return blocks.joinToString("\n\n")
    }

    private fun truncate(
        text: String,
        maxChars: Int,
        marker: String,
    ): Pair<String, Boolean> {
        if (text.length <= maxChars) return text to false
        val keep = maxChars - marker.length
        return text.take(keep) + marker to true
    }

    /**
     * Truncates already-wrapped text to [maxChars] while keeping every Untrusted Email Content
     * boundary balanced: if the slice ends inside an open region, a closing delimiter is appended
     * before the truncation marker so the rendered output never leaks an unclosed untrusted region.
     */
    private fun truncateWrapped(
        text: String,
        maxChars: Int,
        marker: String,
    ): Pair<String, Boolean> {
        if (text.length <= maxChars) return text to false
        val keep = maxChars - marker.length - UNTRUSTED_EMAIL_CONTENT_CLOSE.length - 1
        val prefix = text.take(keep)
        var depth = 0
        var index = 0
        while (index < prefix.length) {
            val nextOpen = prefix.indexOf(UNTRUSTED_EMAIL_CONTENT_OPEN, index)
            val nextClose = prefix.indexOf(UNTRUSTED_EMAIL_CONTENT_CLOSE, index)
            when {
                nextOpen == -1 && nextClose == -1 -> {
                    break
                }

                nextClose != -1 && (nextOpen == -1 || nextClose < nextOpen) -> {
                    depth--
                    index = nextClose + UNTRUSTED_EMAIL_CONTENT_CLOSE.length
                }

                else -> {
                    depth++
                    index = nextOpen + UNTRUSTED_EMAIL_CONTENT_OPEN.length
                }
            }
        }
        val balanced = if (depth > 0) prefix + "\n" + UNTRUSTED_EMAIL_CONTENT_CLOSE else prefix
        return "$balanced$marker" to true
    }

    private fun wrapUntrusted(
        label: String,
        value: String?,
    ): String? {
        if (value.isNullOrBlank()) return null
        return "$label: ${wrapUntrustedContent(value.trim())}"
    }

    private fun decodeBase64Url(data: String): String {
        val normalized = data.filterNot { it.isWhitespace() }
        return try {
            String(Base64.getUrlDecoder().decode(normalized), StandardCharsets.UTF_8)
        } catch (exception: IllegalArgumentException) {
            try {
                String(Base64.getDecoder().decode(normalized), StandardCharsets.UTF_8)
            } catch (fallback: IllegalArgumentException) {
                ""
            }
        }
    }

    private class PayloadTraversal(
        private val plainTexts: List<String>,
        private val htmlTexts: List<String>,
        val attachments: List<GmailAttachmentMetadata>,
    ) {
        fun preferredBodyText(): String {
            plainTexts.firstOrNull()?.let { return it }
            htmlTexts.firstOrNull()?.let { return htmlToPlainText(it) }
            return ""
        }
    }

    companion object {
        /**
         * Neutralizes Untrusted Email Content delimiter markers inside attacker-controlled text so a
         * crafted email cannot spoof the closing boundary and escape the untrusted region. Any `<<<`
         * or `>>>` run is rewritten; the real boundary markers are appended by the renderer afterwards.
         */
        internal fun sanitizeUntrustedContent(value: String): String = value.replace("<<<", "[[").replace(">>>", "]]")

        /**
         * Wraps one attacker-controlled value in Untrusted Email Content delimiters after
         * neutralizing any spoofed delimiter markers inside it, so result envelopes can carry such
         * values only inside an explicit untrusted boundary.
         */
        fun wrapUntrustedContent(value: String): String = "$UNTRUSTED_EMAIL_CONTENT_OPEN\n${sanitizeUntrustedContent(value)}\n$UNTRUSTED_EMAIL_CONTENT_CLOSE"
    }
}

/** Converts an HTML email body to compact plain text: scripts/styles stripped, paragraph breaks preserved. */
private fun htmlToPlainText(html: String): String {
    val document = Jsoup.parse(html)
    document.select("script, style, noscript").remove()
    val root = document.body() ?: return ""
    val builder = StringBuilder()
    appendVisibleText(root, builder)
    return builder
        .toString()
        .lines()
        .joinToString("\n") { it.trim() }
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

private fun appendVisibleText(
    element: Element,
    out: StringBuilder,
) {
    element.childNodes().forEach { node: Node ->
        when (node) {
            is TextNode -> {
                out.append(node.text())
            }

            is Element -> {
                if (node.tagName() == "br") {
                    out.append('\n')
                } else {
                    appendVisibleText(node, out)
                    if (node.tagName() in BLOCK_LEVEL_TAGS) out.append('\n')
                }
            }

            else -> {
                Unit
            }
        }
    }
}
