package luna.assistant.memory

/**
 * Shared FTS5 query sanitization for assistant history and `Personal Memory` search.
 *
 * Raw user text is never interpolated into FTS5 `MATCH` expressions: queries are reduced to
 * bounded alphanumeric tokens, each emitted as a quoted phrase joined with `OR`, so FTS5
 * operators and injected syntax cannot corrupt the query.
 */
internal object FtsQuerySanitizer {
    /** Upper bound on tokens emitted into a single FTS5 MATCH expression. */
    const val MAX_FTS_TOKENS = 16

    /** Upper bound on a single token's length inside a MATCH expression. */
    const val MAX_TOKEN_LENGTH = 64

    private val TOKEN_REGEX = Regex("""[\p{L}\p{N}_]+""")

    /**
     * Extracts bounded, deduplicated, lowercased FTS5-safe tokens from [query].
     */
    fun tokens(query: String): List<String> =
        TOKEN_REGEX
            .findAll(query)
            .map { it.value.take(MAX_TOKEN_LENGTH).lowercase() }
            .distinct()
            .take(MAX_FTS_TOKENS)
            .toList()

    /**
     * Builds a safe FTS5 MATCH expression from sanitized [tokens] (quoted phrases joined with
     * `AND`, so every sanitized term must be present for a hit).
     */
    fun matchExpression(tokens: List<String>): String = tokens.joinToString(" AND ") { "\"${it.replace("\"", "\"\"")}\"" }

    /**
     * Escapes a value for safe use inside a SQLite `LIKE ... ESCAPE '\'` pattern.
     */
    fun escapeLikePattern(value: String): String = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
