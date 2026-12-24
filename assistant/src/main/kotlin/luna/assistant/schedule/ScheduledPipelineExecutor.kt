package luna.assistant.schedule

import luna.assistant.domain.AssistantPrincipal
import luna.assistant.engine.ScheduledPromptRunOutcome
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpToolCatalog
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.LocalDate
import java.util.Locale

/**
 * Deterministic runtime executor for validated [ScheduledPipeline] definitions.
 *
 * Runs Gmail MCP blocks and `gemini-decision-2` blocks linearly under strict allowlist
 * validation, bounded decision concurrency, `<= 20` mutation batch chunking, fail-closed
 * decision degradation, and deterministic Traditional Chinese reporting.
 */
class ScheduledPipelineExecutor(
    httpMcpClient: HttpMcpClient,
    decisionPort: PipelineDecisionPort,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val gateway = GmailPipelineMcpGateway(httpMcpClient)
    private val decisionEvaluator = PipelineDecisionEvaluator(decisionPort)

    suspend fun execute(
        principal: AssistantPrincipal,
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
    ): ScheduledPromptRunOutcome {
        val pipeline = prompt.content.pipeline
        if (pipeline == null) {
            logger.warn(
                "status=DEGRADED scheduled pipeline is null for scheduleId={} principal={}",
                prompt.id,
                principal.id,
            )
            return ScheduledPromptRunOutcome.Failed(CORRUPT_PIPELINE_MESSAGE)
        }
        val validation = PipelineValidator.validate(pipeline)
        if (validation is PipelineValidationResult.Invalid) {
            logger.warn(
                "status=DEGRADED scheduled pipeline failed validation for scheduleId={} principal={}: {}",
                prompt.id,
                principal.id,
                validation.reasons.joinToString("; "),
            )
            return ScheduledPromptRunOutcome.Failed(CORRUPT_PIPELINE_MESSAGE)
        }

        val ctx = PipelineExecutionContext()
        for (step in pipeline.steps) {
            val earlyOutcome = executeStep(step, prompt, mcpCatalog, ctx)
            if (earlyOutcome != null) return earlyOutcome
        }
        return buildFinalOutcome(prompt, ctx)
    }

    private suspend fun executeStep(
        step: PipelineStep,
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
        ctx: PipelineExecutionContext,
    ): ScheduledPromptRunOutcome? =
        when (step) {
            is PipelineStep.GmailFetchLabels -> runFetchLabels(step, prompt, mcpCatalog, ctx)
            is PipelineStep.GmailFetchMessages -> runFetchMessages(step, prompt, mcpCatalog, ctx)
            is PipelineStep.DecisionFilterEmails -> runFilterEmails(step, ctx)
            is PipelineStep.DecisionChoiceLabel -> runChoiceLabel(step, prompt, ctx)
            is PipelineStep.GmailApplyLabels -> runApplyLabels(step, prompt, mcpCatalog, ctx)
        }

    private suspend fun runFetchLabels(
        step: PipelineStep.GmailFetchLabels,
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
        ctx: PipelineExecutionContext,
    ): ScheduledPromptRunOutcome? {
        val allLabels =
            when (val res = gateway.listLabels(mcpCatalog)) {
                is GmailMcpResult.Ok -> res.value
                is GmailMcpResult.AuthorizationRequired -> return authRequiredOutcome(prompt.content.title, res.authorizationUrl)
                is GmailMcpResult.Failure -> return ScheduledPromptRunOutcome.Failed(res.reason)
            }
        val userLabels = allLabels.filter { it.type.equals(USER_LABEL_TYPE, ignoreCase = true) }
        ctx.allUserLabelIds = userLabels.mapTo(mutableSetOf()) { it.id }

        val includeSet =
            step.includeNames
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .toSet()
        val excludeSet =
            step.excludeNames
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .toSet()
        val filtered =
            userLabels.filter { label ->
                val normalized = label.name.trim().lowercase(Locale.ROOT)
                (includeSet.isEmpty() || normalized in includeSet) && normalized !in excludeSet
            }
        ctx.labels = filtered
        ctx.labelsById = filtered.associateBy { it.id }
        ctx.labelsFetched = true
        return null
    }

    private suspend fun runFetchMessages(
        step: PipelineStep.GmailFetchMessages,
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
        ctx: PipelineExecutionContext,
    ): ScheduledPromptRunOutcome? {
        val query = buildSearchQuery(step, prompt, ctx)
        val collected = mutableListOf<GmailPipelineMessage>()
        val seenIds = mutableSetOf<String>()
        var pageToken: String? = null
        var pageCount = 0
        var hasMore = false

        while (collected.size < step.maxMessages) {
            if (pageCount >= MAX_FETCH_PAGES) {
                logger.warn("status=DEGRADED Gmail pagination hit MAX_FETCH_PAGES={} for scheduleId={}", MAX_FETCH_PAGES, prompt.id)
                hasMore = true
                break
            }
            val page =
                when (
                    val res =
                        gateway.searchMessages(
                            catalog = mcpCatalog,
                            query = query,
                            maxResults = GmailPipelineMcpGateway.DEFAULT_SEARCH_PAGE_SIZE,
                            pageToken = pageToken,
                        )
                ) {
                    is GmailMcpResult.Ok -> res.value
                    is GmailMcpResult.AuthorizationRequired -> return authRequiredOutcome(prompt.content.title, res.authorizationUrl)
                    is GmailMcpResult.Failure -> return ScheduledPromptRunOutcome.Failed(res.reason)
                }
            pageCount++

            var remainingOnPage = false
            for (msg in page.messages) {
                if (!seenIds.add(msg.id)) continue
                if (step.excludeUserLabeled && hasUserLabel(msg, ctx)) continue
                if (collected.size < step.maxMessages) {
                    collected.add(msg)
                } else {
                    remainingOnPage = true
                    break
                }
            }

            val nextToken = page.nextPageToken
            when {
                remainingOnPage -> {
                    hasMore = true
                    break
                }

                nextToken == null -> {
                    break
                }

                nextToken == pageToken -> {
                    logger.warn("status=DEGRADED Gmail pagination returned repeated page_token for scheduleId={}", prompt.id)
                    hasMore = true
                    break
                }

                collected.size >= step.maxMessages -> {
                    hasMore = true
                    break
                }

                else -> {
                    pageToken = nextToken
                }
            }
        }

        ctx.messages = collected
        ctx.scannedCount = collected.size
        ctx.allowedMessageIds = collected.mapTo(mutableSetOf()) { it.id }
        ctx.hasMore = hasMore
        return null
    }

    private fun buildSearchQuery(
        step: PipelineStep.GmailFetchMessages,
        prompt: ScheduledPrompt,
        ctx: PipelineExecutionContext,
    ): String {
        val zone = prompt.rule.timezone
        val today = LocalDate.now(clock.withZone(zone))
        val cutoffDate = today.minusDays(step.beforeDays.toLong())
        val beforeEpoch = cutoffDate.atStartOfDay(zone).toEpochSecond()
        val afterDate = step.withinDays?.let { today.minusDays(it.toLong()) }
        ctx.cutoffLabel =
            if (afterDate != null) {
                "$afterDate 00:00 至 $cutoffDate 00:00（${zone.id}）"
            } else {
                "$cutoffDate 00:00 前（${zone.id}）"
            }
        return buildList {
            add("before:$beforeEpoch")
            afterDate?.let { add("after:${it.atStartOfDay(zone).toEpochSecond()}") }
            if (step.onlyInbox) add("in:inbox")
            step.extraQuery
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { add(it) }
        }.joinToString(" ")
    }

    private suspend fun runFilterEmails(
        step: PipelineStep.DecisionFilterEmails,
        ctx: PipelineExecutionContext,
    ): ScheduledPromptRunOutcome? {
        ctx.filterRan = true
        val evaluated = decisionEvaluator.evaluateFilter(step, ctx.messages)
        ctx.skipped.addAll(evaluated.skipped)
        ctx.messages = evaluated.keptMessages
        ctx.filteredInCount = evaluated.keptMessages.size
        return null
    }

    private suspend fun runChoiceLabel(
        step: PipelineStep.DecisionChoiceLabel,
        prompt: ScheduledPrompt,
        ctx: PipelineExecutionContext,
    ): ScheduledPromptRunOutcome? {
        val candidateLabels = ctx.labels.filter { it.id != OTHER_CHOICE_KEY }
        if (candidateLabels.isEmpty()) {
            if (ctx.messages.isEmpty() && prompt.content.notifyMode == NotifyMode.CONDITIONAL) {
                return ScheduledPromptRunOutcome.SilentSkip
            }
            return ScheduledPromptRunOutcome.Delivered(
                "排程「${prompt.content.title}」執行完成：目前找不到符合條件的 Gmail 使用者標籤，未進行任何分類。",
            )
        }
        val evaluated = decisionEvaluator.evaluateChoice(step, prompt.id, candidateLabels, ctx.messages)
        ctx.skipped.addAll(evaluated.skipped)
        ctx.assignments = evaluated.assignments
        ctx.hasAssignments = true
        return null
    }

    private suspend fun runApplyLabels(
        step: PipelineStep.GmailApplyLabels,
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
        ctx: PipelineExecutionContext,
    ): ScheduledPromptRunOutcome? {
        ctx.archiveEnabled = step.archive
        ctx.markReadEnabled = step.markRead
        val removeLabelIds =
            buildList {
                if (step.archive) add(INBOX_LABEL_ID)
                if (step.markRead) add(UNREAD_LABEL_ID)
            }
        return if (ctx.hasAssignments) {
            applyAssignments(prompt, mcpCatalog, ctx, removeLabelIds)
        } else {
            applyDirectToMessages(step, prompt, mcpCatalog, ctx, removeLabelIds)
        }
    }

    private suspend fun applyAssignments(
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
        ctx: PipelineExecutionContext,
        removeLabelIds: List<String>,
    ): ScheduledPromptRunOutcome? {
        val grouped = LinkedHashMap<String, MutableList<String>>()
        for (assignment in ctx.assignments) {
            if (assignment.messageId !in ctx.allowedMessageIds) {
                logger.warn("status=DEGRADED rejected unknown messageId='{}' in apply step", assignment.messageId)
                continue
            }
            if (assignment.labelId !in ctx.labelsById) {
                logger.warn("status=DEGRADED rejected unknown labelId='{}' in apply step", assignment.labelId)
                continue
            }
            grouped.getOrPut(assignment.labelId) { mutableListOf() }.add(assignment.messageId)
        }

        for ((labelId, messageIds) in grouped) {
            val labelName = ctx.labelsById[labelId]?.name ?: labelId
            val early = applyChunks(prompt, mcpCatalog, ctx, messageIds.distinct(), listOf(labelId), removeLabelIds, listOf(labelName))
            if (early != null) return early
        }
        return null
    }

    private suspend fun applyDirectToMessages(
        step: PipelineStep.GmailApplyLabels,
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
        ctx: PipelineExecutionContext,
        removeLabelIds: List<String>,
    ): ScheduledPromptRunOutcome? {
        val labelByLowerName = ctx.labels.associateBy { it.name.trim().lowercase(Locale.ROOT) }
        val resolvedLabels = mutableListOf<GmailPipelineLabel>()
        for (rawName in step.addLabelNames) {
            val matched = labelByLowerName[rawName.trim().lowercase(Locale.ROOT)]
            if (matched != null && matched.id in ctx.labelsById) {
                resolvedLabels.add(matched)
            } else {
                logger.warn("status=DEGRADED requested add_label_name='{}' not found in fetched user labels", rawName)
                ctx.missingLabelNames.add(rawName)
            }
        }
        val addLabelIds = resolvedLabels.map { it.id }.distinct()
        if (addLabelIds.isEmpty() && removeLabelIds.isEmpty()) return null

        val validMessageIds =
            ctx.messages
                .map { it.id }
                .filter { it in ctx.allowedMessageIds }
                .distinct()
        val labelNames = resolvedLabels.map { it.name }.distinct()
        return applyChunks(prompt, mcpCatalog, ctx, validMessageIds, addLabelIds, removeLabelIds, labelNames)
    }

    private suspend fun applyChunks(
        prompt: ScheduledPrompt,
        mcpCatalog: McpToolCatalog,
        ctx: PipelineExecutionContext,
        messageIds: List<String>,
        addLabelIds: List<String>,
        removeLabelIds: List<String>,
        labelNames: List<String>,
    ): ScheduledPromptRunOutcome? {
        for (chunk in messageIds.chunked(UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE)) {
            when (
                val res =
                    gateway.modifyLabels(
                        catalog = mcpCatalog,
                        messageIds = chunk,
                        addLabelIds = addLabelIds,
                        removeLabelIds = removeLabelIds,
                    )
            ) {
                is GmailMcpResult.Ok -> {
                    val applied = res.value.messageIds.size
                    ctx.totalAppliedMessages += applied
                    labelNames.forEach { name -> ctx.appliedByLabel[name] = (ctx.appliedByLabel[name] ?: 0) + applied }
                }

                is GmailMcpResult.AuthorizationRequired -> {
                    return authRequiredOutcome(prompt.content.title, res.authorizationUrl)
                }

                is GmailMcpResult.Failure -> {
                    logger.warn(
                        "status=DEGRADED batch modifyLabels failed for scheduleId={} count={}: {}",
                        prompt.id,
                        chunk.size,
                        res.reason,
                    )
                    ctx.failedBatches++
                }
            }
        }
        return null
    }

    private fun buildFinalOutcome(
        prompt: ScheduledPrompt,
        ctx: PipelineExecutionContext,
    ): ScheduledPromptRunOutcome {
        val hasActionableSkips = ctx.skipped.any { it.reason != PipelineSkipReason.FILTERED_OUT }
        val noActionableOutcome =
            ctx.scannedCount == 0 ||
                (
                    ctx.totalAppliedMessages == 0 &&
                        ctx.failedBatches == 0 &&
                        ctx.missingLabelNames.isEmpty() &&
                        !hasActionableSkips
                )
        if (prompt.content.notifyMode == NotifyMode.CONDITIONAL && noActionableOutcome) {
            return ScheduledPromptRunOutcome.SilentSkip
        }
        return ScheduledPromptRunOutcome.Delivered(
            PipelineReportFormatter.format(
                PipelineReportInput(
                    title = prompt.content.title,
                    cutoffLabel = ctx.cutoffLabel,
                    scannedCount = ctx.scannedCount,
                    filterRan = ctx.filterRan,
                    filteredInCount = ctx.filteredInCount,
                    appliedByLabel = ctx.appliedByLabel,
                    totalAppliedMessages = ctx.totalAppliedMessages,
                    archiveEnabled = ctx.archiveEnabled,
                    markReadEnabled = ctx.markReadEnabled,
                    skipped = ctx.skipped,
                    failedBatches = ctx.failedBatches,
                    missingLabelNames = ctx.missingLabelNames,
                    hasMore = ctx.hasMore,
                ),
            ),
        )
    }

    private fun hasUserLabel(
        msg: GmailPipelineMessage,
        ctx: PipelineExecutionContext,
    ): Boolean =
        if (ctx.labelsFetched) {
            msg.labelIds.any { it in ctx.allUserLabelIds }
        } else {
            msg.labelIds.any { it.startsWith(USER_LABEL_ID_PREFIX) }
        }

    private fun authRequiredOutcome(
        title: String,
        authorizationUrl: String,
    ): ScheduledPromptRunOutcome.Delivered =
        ScheduledPromptRunOutcome.Delivered(
            "排程「$title」尚未連接 Gmail 帳號，請先點擊以下連結完成授權後再重試：\n$authorizationUrl",
        )

    private class PipelineExecutionContext {
        var labelsFetched: Boolean = false
        var allUserLabelIds: Set<String> = emptySet()
        var labels: List<GmailPipelineLabel> = emptyList()
        var labelsById: Map<String, GmailPipelineLabel> = emptyMap()
        var messages: List<GmailPipelineMessage> = emptyList()
        var allowedMessageIds: Set<String> = emptySet()
        var assignments: List<LabelAssignment> = emptyList()
        var hasAssignments: Boolean = false
        var scannedCount: Int = 0
        var filterRan: Boolean = false
        var filteredInCount: Int = 0
        var cutoffLabel: String? = null
        var hasMore: Boolean = false
        var archiveEnabled: Boolean? = null
        var markReadEnabled: Boolean? = null
        var failedBatches: Int = 0
        val skipped: MutableList<PipelineSkippedEmail> = mutableListOf()
        val appliedByLabel: MutableMap<String, Int> = LinkedHashMap()
        val missingLabelNames: MutableList<String> = mutableListOf()
        var totalAppliedMessages: Int = 0
    }

    companion object {
        const val OTHER_CHOICE_KEY = PipelineDecisionEvaluator.OTHER_CHOICE_KEY
        const val MAX_FETCH_PAGES = 50
        private const val USER_LABEL_TYPE = "user"
        private const val USER_LABEL_ID_PREFIX = "Label_"
        private const val INBOX_LABEL_ID = "INBOX"
        private const val UNREAD_LABEL_ID = "UNREAD"
        private const val CORRUPT_PIPELINE_MESSAGE = "排程管線設定損毀，請重新建立或更新此排程。"

        private val logger = LoggerFactory.getLogger(ScheduledPipelineExecutor::class.java)
    }
}
