package luna.assistant.line

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Packs rendered Flex blocks into standalone `mega` bubbles under conservative LINE budgets.
 * Blocks that cannot fit a bubble on their own are expanded (split) before packing, and the
 * greedy packer never mixes blocks across bubbles once a budget would be exceeded.
 */
internal object LineFlexPacking {
    private const val FLATTEN_CHUNK_CHARS = 3_000

    private val EMPTY_BUBBLE_BYTES: Int = wrapBubble(emptyList()).toString().toByteArray(Charsets.UTF_8).size

    /** Builds the light-themed `mega` bubble shell around [components]. */
    fun wrapBubble(components: List<JsonObject>): JsonObject =
        buildJsonObject {
            put("type", "bubble")
            put("size", "mega")
            put(
                "body",
                buildJsonObject {
                    put("type", "box")
                    put("layout", "vertical")
                    put("spacing", "md")
                    put("paddingAll", "16px")
                    put("backgroundColor", "#FFFFFF")
                    put("contents", JsonArray(components))
                },
            )
        }

    /**
     * Greedily packs [blocks] into sequential bubbles so no bubble exceeds [maxBubbleBytes]
     * serialized UTF-8 bytes or [maxComponents] top-level body components.
     */
    fun pack(
        blocks: List<RenderedBlock>,
        maxBubbleBytes: Int,
        maxComponents: Int,
    ): List<List<RenderedBlock>> {
        val expanded = blocks.flatMap { expandToFit(it, maxBubbleBytes, maxComponents) }
        val bubbles = mutableListOf<MutableList<RenderedBlock>>()
        var current = mutableListOf<RenderedBlock>()
        var currentComponentCount = 0
        var currentComponentBytes = 0
        expanded.forEach { block ->
            val components = block.components()
            if (components.isEmpty()) return@forEach
            val componentBytes = components.sumOf { serializedSize(it) }
            val combinedCount = currentComponentCount + components.size
            val combinedBytes = currentComponentBytes + componentBytes
            if (
                current.isNotEmpty() &&
                (combinedCount > maxComponents || bubbleBytes(combinedBytes, combinedCount) > maxBubbleBytes)
            ) {
                bubbles.add(current)
                current = mutableListOf()
                currentComponentCount = 0
                currentComponentBytes = 0
            }
            current.add(block)
            currentComponentCount += components.size
            currentComponentBytes += componentBytes
        }
        if (current.isNotEmpty()) bubbles.add(current)
        return bubbles
    }

    /** UTF-8 serialized byte size of [bubble] carrying [componentBytes] of component payload. */
    fun bubbleBytes(
        componentBytes: Int,
        componentCount: Int,
    ): Int {
        val commaOverhead = if (componentCount == 0) 0 else componentCount - 1
        return EMPTY_BUBBLE_BYTES + componentBytes + commaOverhead
    }

    /** Plain-text block for flattened or fail-open content: one wrapped text component. */
    fun plainTextBlock(chunk: String): FixedBlock =
        FixedBlock(
            listOf(
                buildJsonObject {
                    put("type", "text")
                    put("text", chunk)
                    put("wrap", true)
                },
            ),
            plain = chunk,
        )

    fun serializedSize(component: JsonObject): Int = component.toString().toByteArray(Charsets.UTF_8).size

    private fun expandToFit(
        block: RenderedBlock,
        maxBubbleBytes: Int,
        maxComponents: Int,
    ): List<RenderedBlock> {
        val components = block.components()
        if (components.isEmpty()) return emptyList()
        val fits =
            components.size <= maxComponents &&
                bubbleBytes(components.sumOf { serializedSize(it) }, components.size) <= maxBubbleBytes
        if (fits) return listOf(block)
        return flattenToTextBlocks(block)
    }

    private fun flattenToTextBlocks(block: RenderedBlock): List<RenderedBlock> {
        val chunks = LineMessageChunker.chunk(block.plain, FLATTEN_CHUNK_CHARS)
        if (chunks.isEmpty()) return listOf(block)
        return chunks.map { plainTextBlock(it) }
    }
}
