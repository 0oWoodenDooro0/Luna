package luna.assistant.line

/**
 * Typed failure for LINE Messaging API interactions, so callers can distinguish transport errors,
 * HTTP rejections, and content-policy rejections (wrong MIME type or oversize payload).
 */
class LineMessagingException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Reason {
        HttpError,
        TransportError,
        ContentTypeRejected,
        ContentTooLarge,
    }
}
