package luna.assistant.memory

/**
 * Clean seam for turning recent transcript turns into durable `Personal Memory` facts.
 * The default implementation is [GeminiMemoryExtractor]; tests and alternative deployments
 * supply their own.
 */
fun interface MemoryExtractor {
    /**
     * Extracts durable facts from [turns] (oldest first). Implementations must not throw for
     * empty input; failures propagate to [MemoryDistiller], which fails open.
     */
    suspend fun extractFacts(turns: List<ConversationRecord>): List<ExtractedFact>
}

/**
 * One durable fact proposed by a [MemoryExtractor] before persistence.
 */
data class ExtractedFact(
    val category: String,
    val content: String,
    val importance: Int = 5,
)
