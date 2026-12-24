package luna.assistant.schedule

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Property-based & exhaustive finite-slot invariant tests for High-Risk pure validation seams:
 * 1. Exhaustive check over all 16 `PipelineSlot` prerequisite combinations for `gmail_apply_labels`
 *    and `decision_choice_label` / `decision_filter_emails` (exhaustive over finite slot state).
 * 2. Sampled seeded checks (`Random(20261224)`, 250 iterations) verifying `PipelineValidator`
 *    bounds, slot ordering, and strict JSON round-trip preservation.
 * 3. Sampled seeded checks verifying unknown/destructive block types and oversized Gmail batches
 *    are unconditionally rejected by `PipelineValidator.parseAndValidate` and `UnattendedToolPolicy`.
 */
class PipelineValidatorPropertyTest {
    @Test
    fun `exhaustive - PipelineValidator enforces exact slot preconditions across all 16 slot subsets`() {
        val allSubsets =
            (0 until 16).map { mask ->
                buildSet {
                    if (mask and 1 != 0) add(PipelineSlot.LABELS)
                    if (mask and 2 != 0) add(PipelineSlot.MESSAGES)
                    if (mask and 4 != 0) add(PipelineSlot.ASSIGNMENTS)
                    if (mask and 8 != 0) add(PipelineSlot.REPORT)
                }
            }

        for (slots in allSubsets) {
            val prefixSteps = buildPrerequisitePrefix(slots)
            val reachableSlots = prefixSteps.fold(emptySet<PipelineSlot>()) { acc, step -> acc + producedSlot(step) }

            val filterResult =
                PipelineValidator.validate(
                    ScheduledPipeline(
                        steps = prefixSteps + PipelineStep.DecisionFilterEmails(instruction = "is bill"),
                    ),
                )
            assertEquals(
                PipelineSlot.MESSAGES in reachableSlots,
                filterResult is PipelineValidationResult.Valid,
                "DecisionFilterEmails validity mismatch for reachableSlots=$reachableSlots",
            )

            val choiceResult =
                PipelineValidator.validate(
                    ScheduledPipeline(
                        steps = prefixSteps + PipelineStep.DecisionChoiceLabel(),
                    ),
                )
            assertEquals(
                PipelineSlot.LABELS in reachableSlots && PipelineSlot.MESSAGES in reachableSlots,
                choiceResult is PipelineValidationResult.Valid,
                "DecisionChoiceLabel validity mismatch for reachableSlots=$reachableSlots",
            )

            val applyWithAddLabels =
                PipelineValidator.validate(
                    ScheduledPipeline(
                        steps =
                            prefixSteps +
                                PipelineStep.GmailApplyLabels(
                                    archive = false,
                                    markRead = false,
                                    addLabelNames = listOf("Bills"),
                                ),
                    ),
                )
            val expectedAddLabelsValid =
                PipelineSlot.ASSIGNMENTS !in reachableSlots &&
                    PipelineSlot.MESSAGES in reachableSlots &&
                    PipelineSlot.LABELS in reachableSlots
            assertEquals(
                expectedAddLabelsValid,
                applyWithAddLabels is PipelineValidationResult.Valid,
                "GmailApplyLabels(addLabelNames) validity mismatch for reachableSlots=$reachableSlots",
            )
        }
    }

    @Test
    fun `property - PipelineValidator accepts only pipelines obeying slot ordering and numeric bounds`() {
        val rng = Random(seed = 20261224)
        repeat(250) { iteration ->
            val stepCount = rng.nextInt(0, PipelineValidator.MAX_PIPELINE_STEPS + 3)
            val steps = (0 until stepCount).map { randomStep(rng) }
            val version = if (rng.nextInt(12) == 0) rng.nextInt(2, 5) else ScheduledPipeline.CURRENT_VERSION
            val pipeline = ScheduledPipeline(version = version, steps = steps)

            val actual = PipelineValidator.validate(pipeline)
            val expectedValid = oracleIsValid(pipeline)
            assertEquals(
                expectedValid,
                actual is PipelineValidationResult.Valid,
                "Iteration $iteration mismatch for pipeline=$pipeline, actual=$actual",
            )

            if (actual is PipelineValidationResult.Valid) {
                val json = PipelineJson.codec.encodeToString(ScheduledPipeline.serializer(), pipeline)
                val reparsed = PipelineValidator.parseAndValidate(json)
                assertIs<PipelineParseResult.Valid>(reparsed, "Iteration $iteration valid pipeline failed strict round-trip")
                assertEquals(pipeline, reparsed.pipeline, "Iteration $iteration round-trip altered pipeline")
            }
        }
    }

    @Test
    fun `property - PipelineValidator parseAndValidate unconditionally rejects destructive or unknown block types`() {
        val rng = Random(seed = 20261225)
        val forbiddenTypes =
            listOf(
                "gmail_trash",
                "gmail_delete",
                "gmail_send",
                "gmail_disconnect",
                "delete_records",
                "remove_label",
                "memory_forget",
                "schedule_create",
                "arbitrary_script",
            )
        repeat(200) { iteration ->
            val badType =
                if (rng.nextBoolean()) {
                    forbiddenTypes[rng.nextInt(forbiddenTypes.size)]
                } else {
                    "custom_${rng.nextInt(10_000)}"
                }
            val raw = """{"version":1,"steps":[{"type":"$badType"}]}"""
            val result = PipelineValidator.parseAndValidate(raw)
            assertIs<PipelineParseResult.Invalid>(result, "Iteration $iteration accepted forbidden block type '$badType'")
            assertTrue(result.reasons.isNotEmpty(), "Iteration $iteration invalid result must explain rejection")
        }
    }

    @Test
    fun `property - UnattendedToolPolicy never permits oversized Gmail batches or destructive tools`() {
        val rng = Random(seed = 20261226)
        val gmailTools =
            listOf(
                "gmail_modify_labels",
                "mcp__luna__gmail_modify_labels",
                "gmail_archive",
                "mcp__luna__gmail_mark_read",
            )
        val blockedTools =
            listOf(
                "gmail_trash",
                "mcp__luna__gmail_trash",
                "gmail_disconnect",
                "schedule_create",
                "memory_forget",
                "ledger_delete_entry",
                "portfolio_remove_item",
            )
        repeat(200) { iteration ->
            val batchSize = rng.nextInt(1, 50)
            val tool = gmailTools[rng.nextInt(gmailTools.size)]
            val args =
                buildJsonObject {
                    put(
                        "message_ids",
                        buildJsonArray {
                            repeat(batchSize) { idx -> add(JsonPrimitive("msg-$idx")) }
                        },
                    )
                }
            val decision = UnattendedToolPolicy.evaluateCall(tool, tool.substringAfterLast("__"), args)
            val expectedAllowed = batchSize <= UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE
            assertEquals(
                expectedAllowed,
                decision is ToolPolicyDecision.Allowed,
                "Iteration $iteration batch cap mismatch for tool=$tool size=$batchSize decision=$decision",
            )

            val blocked = blockedTools[rng.nextInt(blockedTools.size)]
            val blockedDecision = UnattendedToolPolicy.evaluateCall(blocked, blocked.substringAfterLast("__"), buildJsonObject {})
            assertIs<ToolPolicyDecision.Blocked>(
                blockedDecision,
                "Iteration $iteration failed to block destructive/recursive tool '$blocked'",
            )
        }
    }

    private fun buildPrerequisitePrefix(slots: Set<PipelineSlot>): List<PipelineStep> =
        buildList {
            if (PipelineSlot.LABELS in slots || PipelineSlot.ASSIGNMENTS in slots) {
                add(PipelineStep.GmailFetchLabels())
            }
            if (PipelineSlot.MESSAGES in slots || PipelineSlot.ASSIGNMENTS in slots) {
                add(PipelineStep.GmailFetchMessages())
            }
            if (PipelineSlot.ASSIGNMENTS in slots) {
                add(PipelineStep.DecisionChoiceLabel())
            }
            if (PipelineSlot.REPORT in slots && PipelineSlot.MESSAGES in slots) {
                add(PipelineStep.GmailApplyLabels(archive = true))
            }
        }

    private fun producedSlot(step: PipelineStep): PipelineSlot =
        when (step) {
            is PipelineStep.GmailFetchLabels -> PipelineSlot.LABELS
            is PipelineStep.GmailFetchMessages -> PipelineSlot.MESSAGES
            is PipelineStep.DecisionFilterEmails -> PipelineSlot.MESSAGES
            is PipelineStep.DecisionChoiceLabel -> PipelineSlot.ASSIGNMENTS
            is PipelineStep.GmailApplyLabels -> PipelineSlot.REPORT
        }

    private fun randomStep(rng: Random): PipelineStep =
        when (rng.nextInt(5)) {
            0 -> {
                PipelineStep.GmailFetchLabels(
                    includeNames = if (rng.nextInt(5) == 0) listOf(" ") else listOf("Work"),
                )
            }

            1 -> {
                val beforeDays = if (rng.nextInt(6) == 0) rng.nextInt(-5, 0) else rng.nextInt(0, 30)
                val withinDays = if (rng.nextBoolean()) null else rng.nextInt(0, 40)
                val maxMessages = if (rng.nextInt(6) == 0) rng.nextInt(501, 700) else rng.nextInt(1, 500)
                PipelineStep.GmailFetchMessages(
                    beforeDays = beforeDays,
                    withinDays = withinDays,
                    maxMessages = maxMessages,
                )
            }

            2 -> {
                val threshold = if (rng.nextInt(6) == 0) 1.2 else rng.nextDouble(0.05, 0.95)
                val instruction = if (rng.nextInt(6) == 0) "   " else "is invoice"
                PipelineStep.DecisionFilterEmails(instruction = instruction, threshold = threshold)
            }

            3 -> {
                val threshold = if (rng.nextInt(6) == 0) 0.0 else rng.nextDouble(0.05, 0.95)
                PipelineStep.DecisionChoiceLabel(threshold = threshold)
            }

            else -> {
                val addNames = if (rng.nextInt(4) == 0) listOf("Bills") else emptyList()
                PipelineStep.GmailApplyLabels(
                    archive = rng.nextBoolean(),
                    markRead = rng.nextBoolean(),
                    addLabelNames = addNames,
                )
            }
        }

    private fun oracleIsValid(pipeline: ScheduledPipeline): Boolean {
        if (pipeline.version != ScheduledPipeline.CURRENT_VERSION) return false
        if (pipeline.steps.isEmpty() || pipeline.steps.size > PipelineValidator.MAX_PIPELINE_STEPS) return false
        val slots = mutableSetOf<PipelineSlot>()
        for (step in pipeline.steps) {
            when (step) {
                is PipelineStep.GmailFetchLabels -> {
                    if (step.includeNames.any { it.isBlank() } || step.excludeNames.any { it.isBlank() }) return false
                    slots += PipelineSlot.LABELS
                }

                is PipelineStep.GmailFetchMessages -> {
                    if (step.beforeDays !in PipelineValidator.MIN_BEFORE_DAYS..PipelineValidator.MAX_BEFORE_DAYS) return false
                    if (step.withinDays != null &&
                        (
                            step.withinDays !in PipelineValidator.MIN_WITHIN_DAYS..PipelineValidator.MAX_WITHIN_DAYS ||
                                step.withinDays <= step.beforeDays
                        )
                    ) {
                        return false
                    }
                    if (step.maxMessages !in PipelineValidator.MIN_MAX_MESSAGES..PipelineValidator.MAX_MAX_MESSAGES) return false
                    slots += PipelineSlot.MESSAGES
                }

                is PipelineStep.DecisionFilterEmails -> {
                    if (PipelineSlot.MESSAGES !in slots) return false
                    if (step.instruction.isBlank()) return false
                    if (!step.threshold.isFinite() ||
                        step.threshold !in PipelineValidator.MIN_DECISION_THRESHOLD..PipelineValidator.MAX_DECISION_THRESHOLD
                    ) {
                        return false
                    }
                    slots += PipelineSlot.MESSAGES
                }

                is PipelineStep.DecisionChoiceLabel -> {
                    if (PipelineSlot.LABELS !in slots || PipelineSlot.MESSAGES !in slots) return false
                    if (!step.threshold.isFinite() ||
                        step.threshold !in PipelineValidator.MIN_DECISION_THRESHOLD..PipelineValidator.MAX_DECISION_THRESHOLD
                    ) {
                        return false
                    }
                    slots += PipelineSlot.ASSIGNMENTS
                }

                is PipelineStep.GmailApplyLabels -> {
                    val hasAssignments = PipelineSlot.ASSIGNMENTS in slots
                    val hasMessages = PipelineSlot.MESSAGES in slots
                    if (!hasAssignments && !hasMessages) return false
                    if (!hasAssignments && !step.archive && !step.markRead && step.addLabelNames.isEmpty()) return false
                    if (hasAssignments && step.addLabelNames.isNotEmpty()) return false
                    if (step.addLabelNames.isNotEmpty() && PipelineSlot.LABELS !in slots) return false
                    if (step.addLabelNames.any { it.isBlank() }) return false
                    slots += PipelineSlot.REPORT
                }
            }
        }
        return true
    }
}
