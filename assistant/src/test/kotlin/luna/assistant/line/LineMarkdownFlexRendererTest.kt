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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LineMarkdownFlexRendererTest {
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

    @Test
    fun `blank markdown renders no messages`() {
        assertEquals(0, LineMarkdownFlexRenderer.render("").size, "Blank input must render no messages")
        assertEquals(0, LineMarkdownFlexRenderer.render("   \n  ").size, "Whitespace-only input must render no messages")
    }

    @Test
    fun `plain single paragraph stays a native line text message`() {
        val messages = LineMarkdownFlexRenderer.render("今天的天氣不錯，適合出門走走。")

        assertEquals(1, messages.size, "One plain paragraph must render exactly one message")
        val message = messages[0]
        assertTrue(message is LineOutboundMessage.Text, "Markdown-free replies must stay native text messages")
        assertEquals("今天的天氣不錯，適合出門走走。", (message as LineOutboundMessage.Text).text, "Plain text must be delivered unchanged")
    }

    @Test
    fun `multi paragraph plain text with emoji stays native text messages`() {
        val markdown = "第一段内容。\n\n第二段内容 🎉 emoji 混合。"

        val messages = LineMarkdownFlexRenderer.render(markdown)

        assertEquals(1, messages.size, "Short multi-paragraph plain text must stay one text message")
        assertTrue(messages[0] is LineOutboundMessage.Text, "Markdown-free multi-paragraph replies must stay text")
        assertEquals(markdown, (messages[0] as LineOutboundMessage.Text).text, "Plain text must be preserved verbatim")
    }

    @Test
    fun `headings render hierarchical bold text sizes in flex bubbles`() {
        val headingSizes =
            mapOf(
                "#" to "xl",
                "##" to "lg",
                "###" to "md",
                "####" to "sm",
                "#####" to "sm",
                "######" to "sm",
            )

        headingSizes.forEach { (marker, expectedSize) ->
            val messages = LineMarkdownFlexRenderer.render("$marker 月度支出摘要")

            assertEquals(1, messages.size, "A single heading must render one message for $marker")
            val bubble = messages[0].asFlex()
            assertEquals("mega", bubble["size"]?.jsonPrimitive?.content, "Flex bubbles must use the mega size for $marker")
            val components = bubble.bubbleBodyComponents()
            assertEquals(1, components.size, "A heading bubble must carry exactly one component for $marker")
            val heading = components[0]
            assertEquals("bold", heading["weight"]?.jsonPrimitive?.content, "Heading text must be bold for $marker")
            assertEquals(expectedSize, heading["size"]?.jsonPrimitive?.content, "Heading $marker must map to text size $expectedSize")
            assertEquals("月度支出摘要", heading["text"]?.jsonPrimitive?.content, "Heading literal must be preserved for $marker")
            assertEquals("#111827", heading["color"]?.jsonPrimitive?.content, "Heading text must use the dark reading color for $marker")
        }
    }

    @Test
    fun `inline formatting renders styled spans without empty spans`() {
        val messages = LineMarkdownFlexRenderer.render("**bold** *italic* ~~strike~~ `code`")

        val bubble = messages[0].asFlex()
        val component = bubble.bubbleBodyComponents().single()
        val spans = component["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertTrue(spans.isNotEmpty(), "A styled paragraph must render span contents")
        assertTrue(
            spans.all { span -> span["text"]?.jsonPrimitive?.content?.isNotEmpty() == true },
            "No span may carry empty text",
        )
        val byText = spans.associateBy { it["text"]?.jsonPrimitive?.content }
        assertEquals("bold", byText["bold"]?.get("weight")?.jsonPrimitive?.content, "Bold text must carry bold weight")
        assertEquals("italic", byText["italic"]?.get("style")?.jsonPrimitive?.content, "Italic text must carry italic style")
        assertEquals(
            "line-through",
            byText["strike"]?.get("decoration")?.jsonPrimitive?.content,
            "Strikethrough text must carry line-through decoration",
        )
        assertEquals("#B42318", byText["code"]?.get("color")?.jsonPrimitive?.content, "Inline code must carry the code color")
        assertEquals("bold", byText["code"]?.get("weight")?.jsonPrimitive?.content, "Inline code must carry bold weight")
    }

    @Test
    fun `nested inline emphasis preserves all active styles`() {
        val messages = LineMarkdownFlexRenderer.render("***bold italic*** and **~~bold strike~~**")

        val bubble = messages[0].asFlex()
        val component = bubble.bubbleBodyComponents().single()
        val spans = component["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val combined = spans.firstOrNull { it["text"]?.jsonPrimitive?.content == "bold italic" }
        assertEquals("bold", combined?.get("weight")?.jsonPrimitive?.content, "Nested bold italic must preserve bold weight")
        assertEquals("italic", combined?.get("style")?.jsonPrimitive?.content, "Nested bold italic must preserve italic style")
        val strikeCombined = spans.firstOrNull { it["text"]?.jsonPrimitive?.content == "bold strike" }
        assertEquals("bold", strikeCombined?.get("weight")?.jsonPrimitive?.content, "Nested bold strike must preserve bold weight")
        assertEquals(
            "line-through",
            strikeCombined?.get("decoration")?.jsonPrimitive?.content,
            "Nested bold strike must preserve line-through decoration",
        )
    }

    @Test
    fun `heading preserves inline formatting spans`() {
        val messages = LineMarkdownFlexRenderer.render("## **重要** 通知")

        val bubble = messages[0].asFlex()
        val component = bubble.bubbleBodyComponents().single()
        assertEquals("bold", component["weight"]?.jsonPrimitive?.content, "Heading component must stay bold")
        assertEquals("lg", component["size"]?.jsonPrimitive?.content, "H2 heading must stay lg")
        val spans = component["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val important = spans.firstOrNull { it["text"]?.jsonPrimitive?.content == "重要" }
        assertEquals("bold", important?.get("weight")?.jsonPrimitive?.content, "Bold span inside a heading must stay bold")
    }

    @Test
    fun `unordered lists render bullet marker boxes with horizontal layout`() {
        val messages = LineMarkdownFlexRenderer.render("- 第一項\n- 第二項")

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        assertEquals(2, components.size, "Each list item must render its own component")
        val firstItem = components[0]
        assertEquals("box", firstItem["type"]?.jsonPrimitive?.content, "List item must be a box")
        assertEquals("horizontal", firstItem["layout"]?.jsonPrimitive?.content, "List item box must be horizontal")
        val itemContents = firstItem["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertEquals(2, itemContents.size, "List item must hold a marker and a content box")
        val marker = itemContents[0]
        assertEquals("\u2022", marker["text"]?.jsonPrimitive?.content, "Top-level bullet marker must be a bullet")
        assertEquals(0, marker["flex"]?.jsonPrimitive?.content?.toInt(), "Marker must not flex")
        val contentBox = itemContents[1]
        assertEquals("vertical", contentBox["layout"]?.jsonPrimitive?.content, "Item content box must be vertical")
        assertEquals(1, contentBox["flex"]?.jsonPrimitive?.content?.toInt(), "Item content box must flex")
        val paragraph = contentBox["contents"]?.jsonArray?.map { it.jsonObject }?.single()
        assertEquals("第一項", paragraph?.get("text")?.jsonPrimitive?.content, "Item content must keep its text")
    }

    @Test
    fun `ordered lists honor custom start numbers in markers`() {
        val messages = LineMarkdownFlexRenderer.render("3. 第三\n4. 第四")

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        val markers =
            components.map { component ->
                component["contents"]
                    ?.jsonArray
                    ?.map { it.jsonObject }
                    ?.first()
                    ?.get("text")
                    ?.jsonPrimitive
                    ?.content
            }
        assertEquals(listOf("3.", "4."), markers, "Ordered markers must start at the custom start number")
    }

    @Test
    fun `nested lists render hollow markers inside parent item content`() {
        val messages = LineMarkdownFlexRenderer.render("- 上層\n  - 下層")

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        assertEquals(1, components.size, "A nested list belongs to its parent item")
        val outerItem = components[0]
        val outerContents = outerItem["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertEquals("\u2022", outerContents[0]["text"]?.jsonPrimitive?.content, "Outer marker must be a bullet")
        val outerContentBox = outerContents[1]
        val nestedBoxes = outerContentBox["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val nestedItem = nestedBoxes.firstOrNull { it["type"]?.jsonPrimitive?.content == "box" }
        assertNotNull(nestedItem, "Nested list must render inside the parent item content box")
        assertEquals("horizontal", nestedItem["layout"]?.jsonPrimitive?.content, "Nested item box must be horizontal")
        val nestedContents = nestedItem["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertEquals("\u25e6", nestedContents[0]["text"]?.jsonPrimitive?.content, "Nested marker must be a hollow bullet")
    }

    @Test
    fun `deeply nested lists cap marker depth and keep flex invariants`() {
        val markdown =
            """
            - L1
              - L2
                - L3
                  - L4
                    - L5
                      - L6
            """.trimIndent()

        val messages = LineMarkdownFlexRenderer.render(markdown)

        assertTrue(messages.isNotEmpty(), "Deeply nested list must still render")
        val bubble = messages[0].asFlex()
        assertFlexInvariants(bubble, "root")
        val allText = collectText(bubble)
        listOf("L1", "L2", "L3", "L4", "L5", "L6").forEach { label ->
            assertTrue(allText.any { it.contains(label) }, "Deep list content must keep $label")
        }
    }

    @Test
    fun `standalone link renders a uri action component`() {
        val messages = LineMarkdownFlexRenderer.render("[Luna 官方網站](https://example.com/article)")

        val bubble = messages[0].asFlex()
        val component = bubble.bubbleBodyComponents().single()
        assertEquals("text", component["type"]?.jsonPrimitive?.content, "Standalone link must render a text component")
        val action = component["action"]?.jsonObject
        assertEquals("uri", action?.get("type")?.jsonPrimitive?.content, "Standalone link must carry a uri action")
        assertEquals(
            "https://example.com/article",
            action?.get("uri")?.jsonPrimitive?.content,
            "Standalone link action must keep the target uri",
        )
    }

    @Test
    fun `inline link renders styled span plus clickable link row`() {
        val messages = LineMarkdownFlexRenderer.render("請參考 [文件](https://docs.example.com/guide) 以了解更多。")

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        assertEquals(2, components.size, "Inline link paragraph must render text plus a link row")
        val spans = components[0]["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val linkSpan = spans.firstOrNull { it["text"]?.jsonPrimitive?.content == "文件" }
        assertEquals("#0B6EFD", linkSpan?.get("color")?.jsonPrimitive?.content, "Inline link span must use the link color")
        assertEquals("underline", linkSpan?.get("decoration")?.jsonPrimitive?.content, "Inline link span must be underlined")
        val action = components[1]["action"]?.jsonObject
        assertEquals("uri", action?.get("type")?.jsonPrimitive?.content, "Link row must carry a uri action")
        assertEquals(
            "https://docs.example.com/guide",
            action?.get("uri")?.jsonPrimitive?.content,
            "Link row must keep the target uri",
        )
    }

    @Test
    fun `unsafe link schemes render as plain text without uri actions`() {
        val messages = LineMarkdownFlexRenderer.render("[click](javascript:alert(1)) 與 [data](data:text/html;base64,AAA)")

        val bubble = messages[0].asFlex()
        assertTrue(!containsAction(bubble), "Unsafe link schemes must not produce uri actions")
        val allText = collectText(bubble)
        assertTrue(allText.any { it.contains("click") }, "Unsafe link label must still render as text")
        assertTrue(allText.any { it.contains("data") }, "Unsafe link label must still render as text")
    }

    @Test
    fun `long link labels truncate within the forty character budget`() {
        val longLabel = "很".repeat(50)
        val messages = LineMarkdownFlexRenderer.render("[$longLabel](https://example.com)")

        val bubble = messages[0].asFlex()
        val component = bubble.bubbleBodyComponents().single()
        val label = component["text"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(label.length <= 40, "Link label must not exceed 40 characters but was ${label.length}")
        assertTrue(label.endsWith("\u2026"), "Truncated link label must end with an ellipsis")
    }

    @Test
    fun `fenced code blocks render shaded cards with language header`() {
        val messages = LineMarkdownFlexRenderer.render("```kotlin\nfun main() = println(\"hi\")\n```")

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        assertEquals(1, components.size, "Code block must render a single card component")
        val card = components[0]
        assertEquals("box", card["type"]?.jsonPrimitive?.content, "Code card must be a box")
        assertNotNull(card["backgroundColor"], "Code card must be shaded")
        val cardContents = card["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertEquals(2, cardContents.size, "Code card with a language must hold a header and the code")
        assertEquals("kotlin", cardContents[0]["text"]?.jsonPrimitive?.content, "Code header must show the language")
        assertEquals(
            "fun main() = println(\"hi\")",
            cardContents[1]["text"]?.jsonPrimitive?.content,
            "Code body must keep the literal content",
        )
    }

    @Test
    fun `indented code blocks render without a language header`() {
        val messages = LineMarkdownFlexRenderer.render("    val x = 1")

        val bubble = messages[0].asFlex()
        val card = bubble.bubbleBodyComponents().single()
        val cardContents = card["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertEquals(1, cardContents.size, "Indented code without a language must not render a header")
        assertEquals("val x = 1", cardContents[0]["text"]?.jsonPrimitive?.content, "Indented code must keep its literal")
    }

    @Test
    fun `blockquotes render a left bar beside quoted content`() {
        val messages = LineMarkdownFlexRenderer.render("> 引用的話\n> 第二行")

        val bubble = messages[0].asFlex()
        val quote = bubble.bubbleBodyComponents().single()
        assertEquals("box", quote["type"]?.jsonPrimitive?.content, "Blockquote must be a box")
        assertEquals("horizontal", quote["layout"]?.jsonPrimitive?.content, "Blockquote bar layout must be horizontal")
        val quoteContents = quote["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertEquals(2, quoteContents.size, "Blockquote must hold a bar and a content box")
        assertEquals("\u258E", quoteContents[0]["text"]?.jsonPrimitive?.content, "Blockquote bar must be a left bar glyph")
        assertEquals("vertical", quoteContents[1]["layout"]?.jsonPrimitive?.content, "Blockquote content box must be vertical")
        val quotedText = collectText(quoteContents[1])
        assertTrue(
            quotedText.any { it.contains("引用的話") },
            "Blockquote content must keep the quoted text",
        )
    }

    @Test
    fun `thematic breaks render separators between paragraphs`() {
        val messages = LineMarkdownFlexRenderer.render("上面\n\n---\n\n下面")

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        assertEquals(3, components.size, "Separator must sit between the two paragraphs")
        assertEquals("separator", components[1]["type"]?.jsonPrimitive?.content, "Middle component must be a separator")
    }

    @Test
    fun `tables with up to three columns render horizontal tinted rows`() {
        val markdown = "|名稱 | 數量 |\n| --- | --- |\n| 苹果 | 3 |\n| 香蕉 | 5 |"

        val messages = LineMarkdownFlexRenderer.render(markdown)

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        assertEquals(3, components.size, "Table must render one horizontal row per markdown line")
        components.forEach { row ->
            assertEquals("box", row["type"]?.jsonPrimitive?.content, "Table row must be a box")
            assertEquals("horizontal", row["layout"]?.jsonPrimitive?.content, "Table row must be horizontal")
            val cells = row["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
            assertEquals(2, cells.size, "Row must hold one cell per column")
            cells.forEach { cell ->
                assertEquals("box", cell["type"]?.jsonPrimitive?.content, "Cell must be a box")
                assertEquals(1, cell["flex"]?.jsonPrimitive?.content?.toInt(), "Cell must flex equally")
            }
        }
        assertNotNull(components[0]["backgroundColor"], "Header row must be tinted")
        assertNull(components[1]["backgroundColor"], "Body rows must stay untinted")
        assertEquals(
            "bold",
            components[0]
                .firstCellComponent()
                ?.get("weight")
                ?.jsonPrimitive
                ?.content,
            "Header cells must be bold",
        )
        val headerTexts = collectText(components[0])
        assertTrue(headerTexts.contains("名稱"), "Header must keep column names")
        assertTrue(headerTexts.contains("數量"), "Header must keep column names")
        val bodyTexts = collectText(components[1])
        assertTrue(bodyTexts.contains("苹果"), "Body row must keep cell content")
        assertTrue(bodyTexts.contains("3"), "Body row must keep cell content")
    }

    @Test
    fun `tables with more than three columns stack key value cards`() {
        val markdown = "|姓名 | 部門 | 城市 | 職位 |\n| --- | --- | --- | --- |\n| 王小明 | 工程 | 台北 | 工程師 |"

        val messages = LineMarkdownFlexRenderer.render(markdown)

        val bubble = messages[0].asFlex()
        val components = bubble.bubbleBodyComponents()
        assertEquals(1, components.size, "Each data row must render its own stacked card")
        val card = components[0]
        assertEquals("box", card["type"]?.jsonPrimitive?.content, "Card must be a box")
        assertEquals("vertical", card["layout"]?.jsonPrimitive?.content, "Card must stack key-value rows vertically")
        assertNotNull(card["backgroundColor"], "Card must be shaded")
        val cardRows = card["contents"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        assertEquals(4, cardRows.size, "Card must hold one row per column")
        val allText = collectText(card)
        listOf("姓名", "王小明", "工程", "台北", "工程師").forEach { fragment ->
            assertTrue(allText.any { it.contains(fragment) }, "Card must keep key or value fragment $fragment")
        }
    }

    @Test
    fun `alt text is never blank and never exceeds four hundred characters`() {
        assertEquals("Luna 助理回覆", LineMarkdownFlexRenderer.buildAltText(""), "Blank plain text must fall back to the default alt text")
        assertEquals(
            "Luna 助理回覆",
            LineMarkdownFlexRenderer.buildAltText("   \n  "),
            "Whitespace plain text must fall back to the default alt text",
        )
        assertEquals("多 行 文字", LineMarkdownFlexRenderer.buildAltText("  多 行\n\n文字  "), "Alt text must collapse whitespace")
        val long = LineMarkdownFlexRenderer.buildAltText("字".repeat(500))
        assertTrue(long.length <= 400, "Alt text must not exceed 400 characters but was ${long.length}")
        assertTrue(long.endsWith("\u2026"), "Truncated alt text must end with an ellipsis")
    }

    @Test
    fun `long markdown documents split into multiple budget-compliant bubbles`() {
        val paragraphs =
            (1..60).joinToString("\n\n") { i -> "段落 $i " + "内容".repeat(20) + "**強調**" }

        val messages = LineMarkdownFlexRenderer.render(paragraphs)

        assertTrue(messages.size >= 2, "Long document must split into multiple bubbles but was ${messages.size}")
        messages.forEach { message ->
            val flexMessage = message as LineOutboundMessage.Flex
            val bubble = flexMessage.contents
            val components = bubble.bubbleBodyComponents()
            assertTrue(
                components.size <= LineMarkdownFlexRenderer.MAX_COMPONENTS_PER_BUBBLE,
                "Bubble must not exceed ${LineMarkdownFlexRenderer.MAX_COMPONENTS_PER_BUBBLE} components",
            )
            val bytes = bubble.toString().toByteArray(Charsets.UTF_8).size
            assertTrue(
                bytes <= LineMarkdownFlexRenderer.MAX_BUBBLE_JSON_BYTES,
                "Bubble must not exceed ${LineMarkdownFlexRenderer.MAX_BUBBLE_JSON_BYTES} bytes but was $bytes",
            )
            assertTrue(flexMessage.altText.isNotBlank(), "Flex bubble must carry a non-blank altText")
            assertTrue(flexMessage.altText.length <= 400, "Flex bubble altText must not exceed 400 characters")
            assertTrue(flexMessage.fallbackText.isNotBlank(), "Flex bubble must carry a non-blank fallbackText")
        }
    }

    @Test
    fun `oversized markdown paragraph stays within bubble budgets and keeps content`() {
        val huge = "**重要** " + "字".repeat(9_000)

        val messages = LineMarkdownFlexRenderer.render(huge)

        assertTrue(messages.isNotEmpty(), "Oversized paragraph must still render")
        messages.forEach { message ->
            val bytes =
                when (message) {
                    is LineOutboundMessage.Flex -> {
                        message.contents
                            .toString()
                            .toByteArray(Charsets.UTF_8)
                            .size
                    }

                    is LineOutboundMessage.Text -> {
                        message.text.toByteArray(Charsets.UTF_8).size
                    }
                }
            assertTrue(
                bytes <= LineMarkdownFlexRenderer.MAX_BUBBLE_JSON_BYTES,
                "Every message must stay within the bubble byte budget but was $bytes",
            )
        }
        val joined =
            messages.joinToString(" ") { message ->
                when (message) {
                    is LineOutboundMessage.Flex -> message.fallbackText
                    is LineOutboundMessage.Text -> message.text
                }
            }
        assertTrue(joined.contains("重要"), "Oversized paragraph content must survive degradation")
        assertTrue(joined.contains("字"), "Oversized paragraph content must survive degradation")
    }

    @Test
    fun `oversized plain reply stays native text messages within chunk limits`() {
        val huge = "字。".repeat(4_000)

        val messages = LineMarkdownFlexRenderer.render(huge)

        assertTrue(messages.size >= 2, "Oversized plain reply must chunk into multiple text messages")
        messages.forEach { message ->
            assertTrue(message is LineOutboundMessage.Text, "Markdown-free reply must stay native text")
            val text = (message as LineOutboundMessage.Text).text
            assertTrue(
                text.length <= LineMessageChunker.MAX_LINE_MESSAGE_LENGTH,
                "Plain chunk must not exceed the LINE message length limit",
            )
        }
    }

    /** Recursively asserts every box has non-empty contents and every text/span carries content. */
    private fun assertFlexInvariants(
        element: JsonElement,
        path: String,
    ) {
        when (element) {
            is JsonObject -> {
                when (element["type"]?.jsonPrimitive?.content) {
                    "box" -> {
                        val contents = element["contents"]?.jsonArray
                        assertTrue(
                            contents != null && contents.isNotEmpty(),
                            "Box at $path must not have empty contents",
                        )
                    }

                    "text" -> {
                        val text = element["text"]?.jsonPrimitive?.content
                        val contents = element["contents"]?.jsonArray
                        assertTrue(
                            !text.isNullOrEmpty() || !contents.isNullOrEmpty(),
                            "Text at $path must carry text or contents",
                        )
                    }
                }
                element["text"]?.let {
                    assertTrue(it.jsonPrimitive.content.isNotEmpty(), "Text value at $path must not be empty")
                }
                element.values.forEach { assertFlexInvariants(it, "$path/*") }
            }

            is JsonArray -> {
                element.forEach { assertFlexInvariants(it, "$path[]") }
            }

            else -> {
                Unit
            }
        }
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

    private fun containsAction(element: JsonElement): Boolean =
        when (element) {
            is JsonObject -> element.containsKey("action") || element.values.any { containsAction(it) }
            is JsonArray -> element.any { containsAction(it) }
            else -> false
        }

    private fun JsonObject.firstCellComponent(): JsonObject? =
        this["contents"]
            ?.jsonArray
            ?.getOrNull(0)
            ?.jsonObject
            ?.get("contents")
            ?.jsonArray
            ?.getOrNull(0)
            ?.jsonObject
}
