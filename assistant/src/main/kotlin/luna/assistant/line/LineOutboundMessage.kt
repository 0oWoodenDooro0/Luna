package luna.assistant.line

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Outbound LINE message variants produced by [LineMarkdownFlexRenderer] for a single assistant
 * reply: native text for Markdown-free conversation and Flex bubbles for rich Markdown
 * presentation. [Flex.fallbackText] carries the Markdown-stripped plain text used when LINE
 * rejects a Flex payload, so delivery can degrade without losing content.
 */
sealed interface LineOutboundMessage {
    fun toLinePayload(): JsonObject

    data class Text(
        val text: String,
    ) : LineOutboundMessage {
        override fun toLinePayload(): JsonObject =
            buildJsonObject {
                put("type", "text")
                put("text", text)
            }
    }

    data class Flex(
        val altText: String,
        val contents: JsonObject,
        val fallbackText: String = altText,
    ) : LineOutboundMessage {
        override fun toLinePayload(): JsonObject =
            buildJsonObject {
                put("type", "flex")
                put("altText", altText)
                put("contents", contents)
            }
    }
}
