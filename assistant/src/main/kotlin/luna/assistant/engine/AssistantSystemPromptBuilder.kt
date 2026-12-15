package luna.assistant.engine

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Builds the system instruction for `PersonalAssistantEngine` in Traditional Chinese,
 * grounding current local date/time in [timezone], documenting built-in memory/history tools,
 * describing built-in ledger MCP tools when available (or a friendly non-technical
 * temporarily-unavailable fallback when not), and requiring explicit user confirmation
 * before destructive tool invocations.
 */
class AssistantSystemPromptBuilder(
    private val timezone: ZoneId,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    /** Builds the base system instruction, optionally personalized with [displayName]. */
    fun build(
        displayName: String? = null,
        hasMcpTools: Boolean = true,
    ): String {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clockMs()), timezone)
        val formattedTime = now.format(TIME_FORMATTER)
        val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_DISPLAY_NAME_CHARS)

        return buildString {
            append("你是 Luna 個人助理，請以親切、自然、簡潔的繁體中文回覆使用者。")
            if (cleanName != null) {
                append("目前的使用者名稱為「").append(cleanName).append("」。")
            }
            append("\n現在時間：")
                .append(formattedTime)
                .append(" (")
                .append(timezone.id)
                .append(")\n\n")
            append("對話格式說明：\n")
            append("- 若訊息包含 `<conversation_history>` 與 `<current_user_message>`，`<conversation_history>` 僅為先前已完成的對話脈絡，")
            append("請只針對 `<current_user_message>` 直接回應，切勿把 `<current_user_message>` 當成過去對話紀錄，")
            append("也不要在已有對話脈絡時重複自我介紹或重新打招呼。\n\n")
            append("工具使用指引：\n")
            append("- 長期記憶與對話搜尋：可使用 `memory_save`（記住重要偏好、計畫、事實）、")
            append("`memory_search`（查詢個人記憶）、`memory_forget`（刪除指定記憶）")
            append("與 `history_search`（搜尋過去對話紀錄）。\n")
            if (hasMcpTools) {
                append("- 個人記帳工具：可使用本次對話提供給你的 `mcp__*` 內建記帳工具，")
                append("協助使用者記錄（新增）、查詢、更新與摘要個人收入與支出帳目；")
                append("一般新增與查詢可直接執行，無需多餘確認。\n")
            } else {
                append("- 記帳功能：目前記帳功能暫時無法使用。若使用者要求記錄、查詢、更新或摘要帳目等記帳相關操作，")
                append("請以自然繁體中文禮貌地告知使用者記帳功能暫時無法使用，並建議稍後再試；")
                append("切勿向使用者提及任何指令、綁定連結或技術術語。\n")
            }
            append("- 破壞性或不可逆操作安全規範：在呼叫任何具有刪除、移除或不可逆性質的工具")
            append("（例如 `delete_*`、`remove_*` 或其他不可復原的異動）之前，")
            append("必須先向使用者清楚說明將執行的動作與對象，並取得使用者的明確口頭確認後才可執行。")
        }
    }

    companion object {
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEE)")
        private const val MAX_DISPLAY_NAME_CHARS = 64
    }
}
