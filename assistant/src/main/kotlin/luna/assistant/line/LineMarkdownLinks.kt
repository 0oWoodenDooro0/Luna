package luna.assistant.line

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/** Strict link safety and label budget helpers shared by the Flex block and inline renderers. */
internal object LineMarkdownLinks {
    const val LINK_COLOR = "#0B6EFD"
    private const val MAX_LABEL_LENGTH = 40
    private const val MAX_URI_LENGTH = 1_000
    private const val ELLIPSIS = "\u2026"
    private val ALLOWED_SCHEMES = setOf("http", "https")

    /**
     * Returns [destination] only for strict `http`/`https` URIs that LINE can act on: parseable,
     * host-bearing, free of whitespace/control characters, and within the 1,000-character URI
     * action budget. Anything else is unsafe and degrades to plain text.
     */
    fun safeUri(destination: String): String? {
        val trimmed = destination.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URI_LENGTH) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in ALLOWED_SCHEMES) return null
        if (uri.host.isNullOrBlank()) return null
        return trimmed
    }

    /** Link label: [label] when present, else [uri], truncated to the 40-character budget. */
    fun displayLabel(
        label: String,
        uri: String,
    ): String {
        val text = label.ifBlank { uri }
        return if (text.length > MAX_LABEL_LENGTH) {
            text.take(MAX_LABEL_LENGTH - ELLIPSIS.length) + ELLIPSIS
        } else {
            text
        }
    }

    /** Clickable link row: underlined link-colored text carrying the validated `uri` action. */
    fun linkComponent(
        label: String,
        uri: String,
    ): JsonObject =
        buildJsonObject {
            put("type", "text")
            put("text", displayLabel(label, uri))
            put("wrap", true)
            put("color", LINK_COLOR)
            put("decoration", "underline")
            put("action", uriAction(uri))
        }

    fun uriAction(uri: String): JsonObject =
        buildJsonObject {
            put("type", "uri")
            put("uri", uri)
        }
}
