package luna.assistant.line

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Webhook JSON dialect for LINE Messaging API callbacks. Unknown keys are ignored so new LINE
 * event fields never break parsing, and coerced nulls keep optional fields on their defaults.
 */
internal val LineWebhookJson: Json =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

@Serializable
data class LineWebhookPayload(
    val destination: String? = null,
    val events: List<LineWebhookEvent> = emptyList(),
)

@Serializable
data class LineWebhookEvent(
    val type: String,
    val replyToken: String? = null,
    val timestamp: Long = 0L,
    val source: LineEventSource? = null,
    val message: LineEventMessage? = null,
)

@Serializable
data class LineEventSource(
    val type: String? = null,
    val userId: String? = null,
    val groupId: String? = null,
    val roomId: String? = null,
)

@Serializable
data class LineEventMessage(
    val id: String,
    val type: String? = null,
    val text: String? = null,
)
