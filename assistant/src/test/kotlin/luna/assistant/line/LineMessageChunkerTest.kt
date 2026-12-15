package luna.assistant.line

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LineMessageChunkerTest {
    @Test
    fun `short text is returned as a single unchanged chunk`() {
        val text = "Hello assistant!"
        val chunks = LineMessageChunker.chunk(text, maxChunkSize = 100)
        assertEquals(1, chunks.size, "Short text must stay a single chunk")
        assertEquals(text, chunks[0], "Short text chunk must equal the original text")
    }

    @Test
    fun `text at exactly the max length is a single chunk`() {
        val text = "a".repeat(5000)
        val chunks = LineMessageChunker.chunk(text)
        assertEquals(1, chunks.size, "Text at exactly the limit must stay a single chunk")
        assertEquals(5000, chunks[0].length, "Single chunk must keep the full text length")
    }

    @Test
    fun `blank text produces no chunks`() {
        assertTrue(LineMessageChunker.chunk("").isEmpty(), "Empty text must produce no chunks")
        assertTrue(
            LineMessageChunker.chunk("   \n\n  ").isEmpty(),
            "Whitespace-only text must produce no chunks",
        )
    }

    @Test
    fun `oversized paragraphs split at double newline boundaries`() {
        val p1 = "A".repeat(3000)
        val p2 = "B".repeat(3000)
        val p3 = "C".repeat(3000)
        val text = listOf(p1, p2, p3).joinToString("\n\n")
        val chunks = LineMessageChunker.chunk(text, maxChunkSize = 5000)

        assertTrue(chunks.all { it.length <= 5000 }, "Every chunk must respect the 5000 char limit")
        assertTrue(chunks.none { it.isEmpty() }, "Chunks must never be empty")
        assertEquals(listOf(p1, p2, p3), chunks, "Paragraph-sized chunks must preserve each paragraph exactly")
        assertEquals(text, chunks.joinToString("\n\n"), "Paragraph chunks must rejoin to the original text")
    }

    @Test
    fun `long lines inside one paragraph split at newline boundaries`() {
        val lines = List(20) { idx -> "L${idx.toString().padStart(2, '0')}".repeat(100) }
        val text = lines.joinToString("\n")
        val chunks = LineMessageChunker.chunk(text, maxChunkSize = 5000)

        assertTrue(chunks.all { it.length <= 5000 }, "Every chunk must respect the 5000 char limit")
        assertEquals(2, chunks.size, "20 lines of 300 chars must split into exactly 2 chunks")
        assertEquals(lines.take(16).joinToString("\n"), chunks[0], "First chunk must hold whole lines up to the limit")
        assertEquals(lines.drop(16).joinToString("\n"), chunks[1], "Second chunk must hold the remaining whole lines")
        assertEquals(text, chunks.joinToString("\n"), "Line-boundary chunks must rejoin to the original text")
    }

    @Test
    fun `single oversized line is hard split at the limit`() {
        val text = "x".repeat(12_000)
        val chunks = LineMessageChunker.chunk(text, maxChunkSize = 5000)
        assertEquals(listOf(5000, 5000, 2000), chunks.map { it.length }, "Oversized line must hard-split into bounded pieces")
        assertEquals(text, chunks.joinToString(""), "Hard-split pieces must concatenate back to the original text")
    }

    @Test
    fun `oversized line mixed with normal paragraphs preserves all content`() {
        val para = "P".repeat(1000)
        val huge = "H".repeat(11_000)
        val text = "$para\n\n$huge\n\n$para"
        val chunks = LineMessageChunker.chunk(text, maxChunkSize = 5000)

        assertTrue(chunks.all { it.length <= 5000 }, "Every chunk must respect the 5000 char limit")
        assertTrue(chunks.none { it.isEmpty() }, "Chunks must never be empty")
        assertEquals(5, chunks.size, "Expected 1 paragraph + 3 hard-split pieces + 1 paragraph")
        assertEquals(para, chunks[0], "Leading paragraph must be preserved")
        assertEquals(huge, chunks[1] + chunks[2] + chunks[3], "Hard-split line pieces must concatenate to the original line")
        assertEquals(para, chunks[4], "Trailing paragraph must be preserved")
    }

    @Test
    fun `default chunk size is the LINE 5000 character limit`() {
        assertEquals(5000, LineMessageChunker.MAX_LINE_MESSAGE_LENGTH, "Default limit must match the LINE text message cap")
        assertEquals(5, LineMessageChunker.MAX_MESSAGES_PER_REQUEST, "Default batch size must match the LINE API reply cap")
    }

    @Test
    fun `batches group chunks into groups of at most five`() {
        val chunks = (1..12).map { "chunk-$it" }
        val batches = LineMessageChunker.batchChunks(chunks)

        assertEquals(listOf(5, 5, 2), batches.map { it.size }, "12 chunks must batch as 5 plus 5 plus 2")
        assertEquals(chunks, batches.flatten(), "Batching must preserve chunk order and content")
        assertTrue(LineMessageChunker.batchChunks(emptyList()).isEmpty(), "Empty chunk list must batch to no batches")
    }

    @Test
    fun `batch size can be overridden`() {
        val batches = LineMessageChunker.batchChunks((1..7).map { "c$it" }, batchSize = 3)
        assertEquals(listOf(3, 3, 1), batches.map { it.size }, "Custom batch size must chunk the list accordingly")
    }

    @Test
    fun `invalid batch size fails fast`() {
        assertThrows<IllegalArgumentException>(
            "Batch size below 1 must be rejected",
        ) {
            LineMessageChunker.batchChunks(listOf("a"), batchSize = 0)
        }
    }
}
