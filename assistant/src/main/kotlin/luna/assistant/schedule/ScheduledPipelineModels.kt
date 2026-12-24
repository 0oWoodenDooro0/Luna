package luna.assistant.schedule

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class ScheduleExecutionMode {
    PROMPT,
    PIPELINE,
}

enum class PipelineSlot {
    LABELS,
    MESSAGES,
    ASSIGNMENTS,
    REPORT,
}

/**
 * Strict JSON codec for compile-time pipeline validation.
 * Unknown properties or block types are rejected rather than ignored.
 */
object PipelineJson {
    val codec: Json =
        Json {
            classDiscriminator = "type"
            ignoreUnknownKeys = false
            encodeDefaults = true
        }
}

@Serializable
data class ScheduledPipeline(
    val version: Int = CURRENT_VERSION,
    val steps: List<PipelineStep>,
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

@Serializable
sealed interface PipelineStep {
    /** Stable serialized block type identifier safe for operational logs. */
    val stepTypeName: String
        get() =
            when (this) {
                is GmailFetchLabels -> "gmail_fetch_labels"
                is GmailFetchMessages -> "gmail_fetch_messages"
                is DecisionFilterEmails -> "decision_filter_emails"
                is DecisionChoiceLabel -> "decision_choice_label"
                is GmailApplyLabels -> "gmail_apply_labels"
            }

    @Serializable
    @SerialName("gmail_fetch_labels")
    data class GmailFetchLabels(
        @SerialName("include_names")
        val includeNames: List<String> = emptyList(),
        @SerialName("exclude_names")
        val excludeNames: List<String> = emptyList(),
    ) : PipelineStep

    @Serializable
    @SerialName("gmail_fetch_messages")
    data class GmailFetchMessages(
        @SerialName("before_days")
        val beforeDays: Int = DEFAULT_BEFORE_DAYS,
        @SerialName("within_days")
        val withinDays: Int? = null,
        @SerialName("only_inbox")
        val onlyInbox: Boolean = true,
        @SerialName("exclude_user_labeled")
        val excludeUserLabeled: Boolean = true,
        @SerialName("extra_query")
        val extraQuery: String? = null,
        @SerialName("max_messages")
        val maxMessages: Int = DEFAULT_MAX_MESSAGES,
    ) : PipelineStep

    @Serializable
    @SerialName("decision_filter_emails")
    data class DecisionFilterEmails(
        val instruction: String,
        val threshold: Double = DEFAULT_DECISION_THRESHOLD,
    ) : PipelineStep

    @Serializable
    @SerialName("decision_choice_label")
    data class DecisionChoiceLabel(
        val threshold: Double = DEFAULT_DECISION_THRESHOLD,
        @SerialName("label_descriptions")
        val labelDescriptions: Map<String, String> = emptyMap(),
        @SerialName("instruction_hint")
        val instructionHint: String? = null,
    ) : PipelineStep

    @Serializable
    @SerialName("gmail_apply_labels")
    data class GmailApplyLabels(
        val archive: Boolean = true,
        @SerialName("mark_read")
        val markRead: Boolean = false,
        @SerialName("add_label_names")
        val addLabelNames: List<String> = emptyList(),
    ) : PipelineStep

    companion object {
        const val DEFAULT_BEFORE_DAYS = 1
        const val DEFAULT_MAX_MESSAGES = 200
        const val DEFAULT_DECISION_THRESHOLD = 0.75
    }
}

fun describeInTraditionalChinese(step: PipelineStep): String =
    when (step) {
        is PipelineStep.GmailFetchLabels -> {
            describeFetchLabels(step)
        }

        is PipelineStep.GmailFetchMessages -> {
            describeFetchMessages(step)
        }

        is PipelineStep.DecisionFilterEmails -> {
            "以門檻 ${step.threshold} 篩選郵件：「${step.instruction}」"
        }

        is PipelineStep.DecisionChoiceLabel -> {
            describeChoiceLabel(step)
        }

        is PipelineStep.GmailApplyLabels -> {
            describeApplyLabels(step)
        }
    }

fun ScheduledPipeline.summarizeSteps(): String =
    steps
        .mapIndexed { index, step ->
            "${index + 1}. ${describeInTraditionalChinese(step)}"
        }.joinToString(separator = "\n")

private fun describeFetchLabels(step: PipelineStep.GmailFetchLabels): String {
    val filters =
        buildList {
            if (step.includeNames.isNotEmpty()) {
                add("僅限：${step.includeNames.joinToString("、")}")
            }
            if (step.excludeNames.isNotEmpty()) {
                add("排除：${step.excludeNames.joinToString("、")}")
            }
        }
    return if (filters.isEmpty()) {
        "讀取 Gmail 使用者標籤清單"
    } else {
        "讀取 Gmail 使用者標籤清單（${filters.joinToString("；")}）"
    }
}

private fun describeFetchMessages(step: PipelineStep.GmailFetchMessages): String {
    val details =
        buildList {
            add("${step.beforeDays} 天前")
            step.withinDays?.let { add("且 $it 天內") }
            if (step.onlyInbox) add("僅收件匣")
            if (step.excludeUserLabeled) add("排除已有使用者標籤")
            step.extraQuery?.takeIf { it.isNotBlank() }?.let { add("附加條件：$it") }
            add("上限 ${step.maxMessages} 封")
        }
    return "搜尋 Gmail 郵件（${details.joinToString("、")}）"
}

private fun describeChoiceLabel(step: PipelineStep.DecisionChoiceLabel): String {
    val details =
        buildList {
            add("門檻 ${step.threshold}")
            if (step.labelDescriptions.isNotEmpty()) add("含 ${step.labelDescriptions.size} 筆標籤說明")
            step.instructionHint?.takeIf { it.isNotBlank() }?.let { add("提示：$it") }
        }
    return "單選分類郵件至對應標籤（${details.joinToString("，")}）"
}

private fun describeApplyLabels(step: PipelineStep.GmailApplyLabels): String {
    val actions =
        buildList {
            add("套用標籤")
            if (step.addLabelNames.isNotEmpty()) {
                add("加上：${step.addLabelNames.joinToString("、")}")
            }
            if (step.archive) add("封存（移出收件匣）")
            if (step.markRead) add("標記已讀")
        }
    return "執行 Gmail 更新（${actions.joinToString("、")}）"
}
