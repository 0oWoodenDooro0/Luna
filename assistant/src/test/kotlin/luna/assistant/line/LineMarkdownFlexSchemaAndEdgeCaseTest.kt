package luna.assistant.line

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Schema-level and edge-case invariants for the Markdown-to-Flex renderer: the LINE Flex
 * Messaging API rejects bubbles that omit required discriminators or carry empty containers, so
 * these assertions guard the emitted JSON shape across every supported Markdown construct.
 */
class LineMarkdownFlexSchemaAndEdgeCaseTest {
    private fun LineOutboundMessage.asFlex(): JsonObject {
        assertTrue(this is LineOutboundMessage.Flex, "Expected a Flex message but was $this")
        return (this as LineOutboundMessage.Flex).contents
    }

    private fun JsonObject.bubbleBodyComponents(): List<JsonObject> =
        this["body"]
            ?.jsonObject
            ?.get("contents")
            ?.jsonArray
            ?.map { it.jsonObject }
            ?: emptyList()

    private fun JsonObject.cellComponents(): List<JsonObject> =
        this["contents"]
            ?.jsonArray
            ?.map { it.jsonObject }
            ?: emptyList()

    private val corpus =
        listOf(
            "# 標題 **粗體** 與 `code`",
            "- 項目一\n- 項目二\n  - 下層項目",
            "> 引用 **強調** 的內容",
            "```kotlin\nval x = 1\n```",
            "|名稱|數量|\n|---|---|\n|苹果|3|",
            "|姓名|部門|城市|職位|\n|---|---|---|---|\n|王小明|工程|台北|工程師|",
            "[Luna](https://example.com) 與內文 [文件](https://docs.example.com)",
            "上面\n\n---\n\n下面 <b>html</b>",
        )

    @Test
    fun `every flex span declares the span type and non empty text`() {
        corpus.forEach { markdown ->
            val bubbles = LineMarkdownFlexRenderer.render(markdown).map { it.asFlex() }
            assertTrue(bubbles.isNotEmpty(), "Markdown must render at least one Flex bubble for '$markdown'")
            bubbles.forEach { bubble -> assertFlexSchema(bubble, markdown, "$") }
        }
    }

    @Test
    fun `table columns honor gfm alignment in flex text components`() {
        val markdown = "|左|中|右|\n| :--- | :---: | ---: |\n| a | b | c |"

        val bubble = LineMarkdownFlexRenderer.render(markdown).single().asFlex()
        val bodyRow = bubble.bubbleBodyComponents()[1]
        val alignments =
            bodyRow.cellComponents().map { cell ->
                cell
                    .cellComponents()
                    .single()["align"]
                    ?.jsonPrimitive
                    ?.content
            }

        assertEquals(listOf("start", "center", "end"), alignments, "Table cells must carry their GFM column alignment")
    }

    @Test
    fun `blank table cells render the em dash placeholder instead of empty boxes`() {
        val markdown = "|名称|數量|\n|---|---|\n|苹果|  |\n|  |5|"

        val bubble = LineMarkdownFlexRenderer.render(markdown).single().asFlex()
        assertFlexSchema(bubble, markdown, "$")

        val bodyTexts = bubble.bubbleBodyComponents().drop(1).flatMap { collectText(it) }
        assertTrue(bodyTexts.contains("\u2014"), "Blank cells must render the em dash placeholder")
    }

    @Test
    fun `blank key value card cells render the em dash placeholder`() {
        val markdown = "|姓名|部門|城市|職位|\n|---|---|---|---|\n|王小明|  |台北|  |"

        val bubble = LineMarkdownFlexRenderer.render(markdown).single().asFlex()
        assertFlexSchema(bubble, markdown, "$")

        val cardTexts = collectText(bubble.bubbleBodyComponents().single())
        assertEquals(2, cardTexts.count { it == "：\u2014" }, "Blank card values must render the em dash placeholder")
    }

    @Test
    fun `uri candidates outside the strict http allowlist are rejected`() {
        val oversized = "https://example.com/" + "a".repeat(1_000)

        listOf(
            "",
            "   ",
            "https://",
            "http://example.com/bad path",
            "https://example.com/\u0001path",
            "https://example.com/\tpath",
            "ftp://example.com/file",
            oversized,
        ).forEach { candidate ->
            assertNull(LineMarkdownLinks.safeUri(candidate), "Unsafe URI candidate must be rejected: '$candidate'")
        }
        assertEquals("https://example.com/ok", LineMarkdownLinks.safeUri("https://example.com/ok"), "Strict https URIs must stay clickable")
    }

    @Test
    fun `oversized and malformed link targets never produce uri actions`() {
        val oversized = "[很長](" + "https://example.com/" + "a".repeat(1_000) + ")"
        val safe = "[Luna](https://example.com)"

        val oversizedBubble = LineMarkdownFlexRenderer.render(oversized).single().asFlex()
        val safeBubble = LineMarkdownFlexRenderer.render(safe).single().asFlex()

        assertTrue(!containsAction(oversizedBubble), "An oversized link target must degrade to plain text")
        assertTrue(containsAction(safeBubble), "A strict https link target must stay clickable")
    }

    private fun containsAction(element: JsonElement): Boolean =
        when (element) {
            is JsonObject -> element.containsKey("action") || element.values.any { containsAction(it) }
            is JsonArray -> element.any { containsAction(it) }
            else -> false
        }

    private fun collectText(element: JsonElement): List<String> =
        when (element) {
            is JsonObject -> {
                listOfNotNull(element["text"]?.jsonPrimitive?.contentOrNull) +
                    element.values.flatMap { collectText(it) }
            }

            is JsonArray -> {
                element.flatMap { collectText(it) }
            }

            else -> {
                emptyList()
            }
        }

    private fun assertFlexSchema(
        element: JsonElement,
        markdown: String,
        path: String,
    ) {
        when (element) {
            is JsonObject -> {
                val type = element["type"]?.jsonPrimitive?.content
                if (type == "text") {
                    element["contents"]?.jsonArray?.forEach { entry ->
                        val span = entry.jsonObject
                        assertEquals(
                            "span",
                            span["type"]?.jsonPrimitive?.content,
                            "Every text contents entry must declare type span in '$markdown' at $path",
                        )
                        assertTrue(
                            !span["text"]?.jsonPrimitive?.content.isNullOrEmpty(),
                            "Every span must carry non-empty text in '$markdown' at $path",
                        )
                    }
                }
                if (type == "box") {
                    val contents = element["contents"]?.jsonArray
                    assertTrue(
                        !contents.isNullOrEmpty(),
                        "Every box must carry non-empty contents in '$markdown' at $path",
                    )
                }
                element.forEach { (key, value) -> assertFlexSchema(value, markdown, "$path.$key") }
            }

            is JsonArray -> {
                element.forEach { assertFlexSchema(it, markdown, "$path[]") }
            }

            else -> {
                Unit
            }
        }
    }
}
