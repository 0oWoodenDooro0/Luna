package luna.assistant.line

/**
 * Splits outgoing Personal Assistant replies into LINE-safe message batches.
 *
 * LINE text messages cap each message at [MAX_LINE_MESSAGE_LENGTH] (5,000) characters and each
 * reply/push request at [MAX_MESSAGES_PER_REQUEST] messages. Chunking prefers paragraph
 * (`\n\n`) and line (`\n`) boundaries, falling back to a hard split only when a single line
 * exceeds the limit, so no content is ever truncated.
 */
object LineMessageChunker {
    const val MAX_LINE_MESSAGE_LENGTH = 5_000
    const val MAX_MESSAGES_PER_REQUEST = 5

    private const val PARAGRAPH_SEPARATOR = "\n\n"
    private const val LINE_SEPARATOR = "\n"

    /**
     * Splits [text] into chunks of at most [maxChunkSize] characters, preserving paragraph and
     * line boundaries wherever possible. Blank text produces no chunks.
     */
    fun chunk(
        text: String,
        maxChunkSize: Int = MAX_LINE_MESSAGE_LENGTH,
    ): List<String> {
        require(maxChunkSize > 0) { "maxChunkSize must be positive" }
        if (text.isBlank()) return emptyList()
        if (text.length <= maxChunkSize) return listOf(text)

        val chunks = mutableListOf<String>()
        var current: String? = null
        for (paragraph in text.split(PARAGRAPH_SEPARATOR)) {
            if (paragraph.length > maxChunkSize) {
                current?.let { chunks.add(it) }
                current = null
                chunks.addAll(splitOversizedParagraph(paragraph, maxChunkSize))
                continue
            }
            current =
                when {
                    current == null -> {
                        paragraph
                    }

                    current.length + PARAGRAPH_SEPARATOR.length + paragraph.length <= maxChunkSize -> {
                        current + PARAGRAPH_SEPARATOR + paragraph
                    }

                    else -> {
                        chunks.add(current)
                        paragraph
                    }
                }
        }
        current?.let { chunks.add(it) }
        return chunks
    }

    /**
     * Groups [chunks] into sequential batches of at most [batchSize] messages for one LINE
     * reply/push request.
     */
    fun batchChunks(
        chunks: List<String>,
        batchSize: Int = MAX_MESSAGES_PER_REQUEST,
    ): List<List<String>> {
        require(batchSize >= 1) { "batchSize must be >= 1" }
        return chunks.chunked(batchSize)
    }

    private fun splitOversizedParagraph(
        paragraph: String,
        maxChunkSize: Int,
    ): List<String> {
        val pieces = mutableListOf<String>()
        var current: String? = null
        for (line in paragraph.split(LINE_SEPARATOR)) {
            if (line.length > maxChunkSize) {
                current?.let { pieces.add(it) }
                current = null
                var remaining = line
                while (remaining.length > maxChunkSize) {
                    pieces.add(remaining.substring(0, maxChunkSize))
                    remaining = remaining.substring(maxChunkSize)
                }
                if (remaining.isNotEmpty()) current = remaining
                continue
            }
            current =
                when {
                    current == null -> {
                        line
                    }

                    current.length + LINE_SEPARATOR.length + line.length <= maxChunkSize -> {
                        current + LINE_SEPARATOR + line
                    }

                    else -> {
                        pieces.add(current)
                        line
                    }
                }
        }
        current?.let { pieces.add(it) }
        return pieces
    }
}
