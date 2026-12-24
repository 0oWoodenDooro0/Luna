package luna.assistant.schedule

internal enum class PipelineSkipReason(
    val label: String,
) {
    FILTERED_OUT("未符合篩選條件"),
    LOW_CONFIDENCE("信心不足"),
    OTHER("無合適標籤"),
    ERROR("處理異常"),
}

internal data class PipelineSkippedEmail(
    val messageId: String,
    val subject: String,
    val reason: PipelineSkipReason,
    val detail: String? = null,
)

internal data class PipelineReportInput(
    val title: String,
    val cutoffLabel: String?,
    val scannedCount: Int,
    val filterRan: Boolean,
    val filteredInCount: Int,
    val appliedByLabel: Map<String, Int>,
    val totalAppliedMessages: Int,
    val archiveEnabled: Boolean?,
    val markReadEnabled: Boolean?,
    val skipped: List<PipelineSkippedEmail>,
    val failedBatches: Int,
    val missingLabelNames: List<String>,
    val hasMore: Boolean,
)

/**
 * Deterministic Traditional Chinese summary formatter for completed [ScheduledPipeline] runs.
 */
internal object PipelineReportFormatter {
    const val MAX_SKIPPED_SUBJECTS = 10
    const val MAX_SUBJECT_DISPLAY_CHARS = 60

    fun format(input: PipelineReportInput): String =
        buildString {
            appendLine("排程「${input.title}」執行摘要")
            input.cutoffLabel?.let { appendLine("• 範圍：$it") }
            appendLine("• 掃描郵件：${input.scannedCount} 封")
            if (input.filterRan) {
                appendLine("• 符合篩選：${input.filteredInCount} 封")
            }

            if (input.totalAppliedMessages > 0 || input.appliedByLabel.isNotEmpty()) {
                val actions =
                    buildList {
                        if (input.archiveEnabled == true) add("已封存")
                        if (input.markReadEnabled == true) add("已標記已讀")
                    }
                val actionSuffix = if (actions.isEmpty()) "" else "（${actions.joinToString("、")}）"
                appendLine("• 已處理：${input.totalAppliedMessages} 封$actionSuffix")
                if (input.appliedByLabel.isNotEmpty()) {
                    input.appliedByLabel.entries
                        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                        .forEach { (labelName, count) ->
                            appendLine("  - ${sanitizeDisplayText(labelName)}：$count 封")
                        }
                }
            } else if (input.scannedCount == 0) {
                appendLine("• 目前沒有符合條件的郵件。")
            } else {
                appendLine("• 已處理：0 封")
            }

            if (input.missingLabelNames.isNotEmpty()) {
                val names = input.missingLabelNames.joinToString("、") { sanitizeDisplayText(it) }
                appendLine("• 找不到標籤（未套用）：$names")
            }

            if (input.skipped.isNotEmpty()) {
                appendLine("• 略過郵件：${input.skipped.size} 封")
                input.skipped.take(MAX_SKIPPED_SUBJECTS).forEach { item ->
                    val subject = sanitizeDisplayText(item.subject).ifEmpty { "(無主旨)" }
                    val detailSuffix =
                        item.detail
                            ?.takeIf { it.isNotBlank() }
                            ?.let { " - $it" }
                            .orEmpty()
                    appendLine("  - $subject（${item.reason.label}$detailSuffix）")
                }
                val remaining = input.skipped.size - MAX_SKIPPED_SUBJECTS
                if (remaining > 0) {
                    appendLine("  - ……另有 $remaining 封略過郵件未列出")
                }
            }

            if (input.failedBatches > 0) {
                appendLine("• 失敗批次：${input.failedBatches} 批（其餘批次已完成）")
            }

            if (input.hasMore) {
                appendLine("• 提示：尚有更多符合條件的郵件未處理，將於下次排程或手動執行時繼續。")
            }
        }.trimEnd()

    fun sanitizeDisplayText(raw: String): String {
        val cleaned =
            raw
                .replace(GmailPipelineMcpGateway.UNTRUSTED_EMAIL_CONTENT_OPEN, "")
                .replace(GmailPipelineMcpGateway.UNTRUSTED_EMAIL_CONTENT_CLOSE, "")
                .replace(Regex("[\\p{Cntrl}\\s]+"), " ")
                .trim()
        return if (cleaned.length <= MAX_SUBJECT_DISPLAY_CHARS) {
            cleaned
        } else {
            cleaned.take(MAX_SUBJECT_DISPLAY_CHARS - 1).trimEnd() + "…"
        }
    }
}
