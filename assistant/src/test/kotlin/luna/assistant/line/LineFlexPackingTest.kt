package luna.assistant.line

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Byte-budget arithmetic for Flex bubble packing: the estimate must match what LINE receives. */
class LineFlexPackingTest {
    private fun textComponent(text: String): JsonObject =
        buildJsonObject {
            put("type", "text")
            put("text", text)
            put("wrap", true)
        }

    @Test
    fun `bubble byte estimate matches the serialized bubble size`() {
        val components = listOf(textComponent("甲"), textComponent("乙"), textComponent("丙"))

        val bubble = LineFlexPacking.wrapBubble(components)
        val serializedBytes = bubble.toString().toByteArray(Charsets.UTF_8).size
        val estimatedBytes =
            LineFlexPacking.bubbleBytes(
                components.sumOf { LineFlexPacking.serializedSize(it) },
                components.size,
            )

        assertEquals(serializedBytes, estimatedBytes, "The bubble byte estimate must match the serialized bubble exactly")
    }

    @Test
    fun `empty bubble estimate matches the serialized empty bubble`() {
        val bubble = LineFlexPacking.wrapBubble(emptyList())
        val serializedBytes = bubble.toString().toByteArray(Charsets.UTF_8).size

        assertEquals(serializedBytes, LineFlexPacking.bubbleBytes(0, 0), "An empty bubble estimate must match its serialization")
    }
}
