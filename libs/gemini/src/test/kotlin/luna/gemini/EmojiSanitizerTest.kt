package luna.gemini

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmojiSanitizerTest {
    @Test
    fun `containsEmoji detects various Unicode emojis`() {
        assertTrue(EmojiSanitizer.containsEmoji("測試 🚀 飛向宇宙"), "Rocket emoji should be detected")
        assertTrue(EmojiSanitizer.containsEmoji("按讚 👍"), "Thumbs up emoji should be detected")
        assertTrue(EmojiSanitizer.containsEmoji("笑臉 😀"), "Grinning face emoji should be detected")
        assertTrue(EmojiSanitizer.containsEmoji("靈感 💡"), "Light bulb emoji should be detected")
        assertTrue(EmojiSanitizer.containsEmoji("警告 ⚠️"), "Warning emoji should be detected")
    }

    @Test
    fun `containsEmoji returns false for plain CJK and ASCII text`() {
        assertFalse(EmojiSanitizer.containsEmoji("你是一個專業的內容摘要助理。"), "Plain CJK text should not be flagged as emoji")
        assertFalse(EmojiSanitizer.containsEmoji("TL;DR: 這是摘要。"), "Mixed ASCII/CJK text should not be flagged as emoji")
        assertFalse(EmojiSanitizer.containsEmoji("重點摘要:\n• 第 1 點\n• 第 2 點"), "Bullet points should not be flagged as emoji")
        assertFalse(EmojiSanitizer.containsEmoji("社群討論風向: 大家都在討論。"), "CJK punctuation should not be flagged as emoji")
        assertFalse(
            EmojiSanitizer.containsEmoji("1234567890 !@#$%^&*()-_=+[]{}|;:',.<>?/`~"),
            "ASCII symbols should not be flagged as emoji",
        )
    }

    @Test
    fun `stripEmojis removes all Unicode emojis while keeping text intact`() {
        val input = "📌 重點摘要：\n• 項目一 ✅\n• 項目二 🚀\n結論：太棒了 🎉🔥"
        val expected = " 重點摘要：\n• 項目一 \n• 項目二 \n結論：太棒了 "
        val result = EmojiSanitizer.stripEmojis(input)
        assertEquals(expected, result)
        assertFalse(EmojiSanitizer.containsEmoji(result), "Stripped text must not contain emojis")
    }

    @Test
    fun `stripEmojis handles ZWJ family and skin tone sequences`() {
        val input = "團隊合作 👨‍👩‍👧‍👦 開發 👍🏽 完成"
        val expected = "團隊合作  開發  完成"
        val result = EmojiSanitizer.stripEmojis(input)
        assertEquals(expected, result)
        assertTrue(EmojiSanitizer.containsEmoji(input), "Input with ZWJ/skin-tone emoji must be detected")
        assertFalse(EmojiSanitizer.containsEmoji(result), "Stripped text must not contain emojis")
    }

    @Test
    fun `stripEmojis preserves allowed Discord custom emoji tokens and strips unverified ones`() {
        val input = "太神啦 <:blobcat:123456789> <a:party:987654321> <:fake:111111> 🚀"
        val allowedIds = setOf("123456789", "987654321")
        val result = EmojiSanitizer.stripEmojis(input, allowedCustomEmojiIds = allowedIds)
        assertEquals("太神啦 <:blobcat:123456789> <a:party:987654321>  ", result)
        assertTrue(EmojiSanitizer.containsEmoji(input, allowedCustomEmojiIds = allowedIds), "Unverified custom + Unicode emoji should be detected")
        assertFalse(EmojiSanitizer.containsEmoji(result, allowedCustomEmojiIds = allowedIds), "Result with only allowed custom emojis should pass")
    }

    @Test
    fun `stripEmojis strips all custom emoji tokens when allowedCustomEmojiIds is empty`() {
        val input = "好耶 <:blobcat:123456789> <a:party:987654321>"
        assertEquals("好耶", EmojiSanitizer.stripEmojis(input).trim())

        val result = EmojiSanitizer.stripEmojis(input, allowedCustomEmojiIds = setOf("999")).trim()
        assertEquals("好耶", result)
        assertFalse(EmojiSanitizer.containsEmoji(result, allowedCustomEmojiIds = setOf("999")), "Result should contain no emojis")
    }
}
