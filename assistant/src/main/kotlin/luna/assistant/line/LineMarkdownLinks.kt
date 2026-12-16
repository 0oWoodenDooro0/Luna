package luna.assistant.line

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Strict link safety and label budget helpers shared by the Flex block and inline renderers. */
internal object LineMarkdownLinks {
    const val LINK_COLOR = "#0B6EFD"
    private const val MAX_LABEL_LENGTH = 40
    private const val ELLIPSIS = "\u2026"

    /** Returns [destination] only for strict `http`/`https` URIs; anything else is unsafe. */
    fun safeUri(destination: String): String? {
        val trimmed = destination.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        return if (lower.startsWith("http://") || lower.startsWith("https://")) trimmed else null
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

    fun uriAction(uri: String): JsonObject =
        buildJsonObject {
            put("type", "uri")
            put("uri", uri)
        }
}
