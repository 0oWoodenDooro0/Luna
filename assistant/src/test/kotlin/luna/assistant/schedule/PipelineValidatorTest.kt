package luna.assistant.schedule

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PipelineValidatorTest {
    @Test
    fun `accepts 4-step label classification pipeline`() {
        val pipeline =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionChoiceLabel(),
                        PipelineStep.GmailApplyLabels(),
                    ),
            )

        assertEquals(PipelineValidationResult.Valid, PipelineValidator.validate(pipeline))
    }

    @Test
    fun `accepts 5-step filter and label classification pipeline regardless of fetch order`() {
        val pipeline =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchMessages(beforeDays = 1, withinDays = 7, maxMessages = 100),
                        PipelineStep.DecisionFilterEmails(instruction = "是否為帳單或收據", threshold = 0.8),
                        PipelineStep.GmailFetchLabels(includeNames = listOf("帳單", "發票"), excludeNames = listOf("暫存")),
                        PipelineStep.DecisionChoiceLabel(
                            threshold = 0.75,
                            labelDescriptions = mapOf("帳單" to "信用卡或水電帳單"),
                            instructionHint = "優先辨識寄件者網域",
                        ),
                        PipelineStep.GmailApplyLabels(archive = true, markRead = true),
                    ),
            )

        assertEquals(PipelineValidationResult.Valid, PipelineValidator.validate(pipeline))
    }

    @Test
    fun `accepts filter and archive pipeline without labels`() {
        val pipeline =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchMessages(extraQuery = "from:newsletter@example.com"),
                        PipelineStep.DecisionFilterEmails(instruction = "是否為電子報"),
                        PipelineStep.GmailApplyLabels(archive = true, markRead = false),
                    ),
            )

        assertEquals(PipelineValidationResult.Valid, PipelineValidator.validate(pipeline))
    }

    @Test
    fun `accepts filter and apply with addLabelNames when labels were fetched`() {
        val pipeline =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionFilterEmails(instruction = "是否為重要通知"),
                        PipelineStep.GmailApplyLabels(archive = false, markRead = false, addLabelNames = listOf("重要")),
                    ),
            )

        assertEquals(PipelineValidationResult.Valid, PipelineValidator.validate(pipeline))
    }

    @Test
    fun `rejects unsupported version, empty steps, and step count above cap`() {
        val badVersion =
            ScheduledPipeline(
                version = 99,
                steps = listOf(PipelineStep.GmailFetchMessages()),
            )
        assertInvalidContaining(badVersion, "version")

        val empty = ScheduledPipeline(steps = emptyList())
        assertInvalidContaining(empty, "empty")

        val tooMany =
            ScheduledPipeline(
                steps = List(PipelineValidator.MAX_PIPELINE_STEPS + 1) { PipelineStep.GmailFetchLabels() },
            )
        assertInvalidContaining(tooMany, "at most")
    }

    @Test
    fun `rejects missing required slots and reversed step ordering`() {
        val filterWithoutMessages =
            ScheduledPipeline(
                steps = listOf(PipelineStep.DecisionFilterEmails(instruction = "帳單")),
            )
        assertInvalidContaining(filterWithoutMessages, "MESSAGES")

        val choiceMissingLabels =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionChoiceLabel(),
                    ),
            )
        assertInvalidContaining(choiceMissingLabels, "LABELS")

        val choiceMissingMessages =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.DecisionChoiceLabel(),
                    ),
            )
        assertInvalidContaining(choiceMissingMessages, "MESSAGES")

        val reversedApplyBeforeChoice =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailApplyLabels(),
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionChoiceLabel(),
                    ),
            )
        assertInvalidContaining(reversedApplyBeforeChoice, "ASSIGNMENTS")

        val applyNoOpAfterMessages =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.GmailApplyLabels(archive = false, markRead = false, addLabelNames = emptyList()),
                    ),
            )
        assertInvalidContaining(applyNoOpAfterMessages, "action")

        val applyAddLabelsWithoutFetchLabels =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.GmailApplyLabels(archive = false, addLabelNames = listOf("重要")),
                    ),
            )
        assertInvalidContaining(applyAddLabelsWithoutFetchLabels, "LABELS")
    }

    @Test
    fun `rejects out-of-range message query parameters and control characters`() {
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(beforeDays = -1))),
            "before_days",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(beforeDays = 3651))),
            "before_days",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(beforeDays = 1, withinDays = 0))),
            "within_days",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(beforeDays = 1, withinDays = 3651))),
            "within_days",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(beforeDays = 7, withinDays = 7))),
            "within_days",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(beforeDays = 7, withinDays = 3))),
            "within_days",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(maxMessages = 0))),
            "max_messages",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(maxMessages = 501))),
            "max_messages",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(extraQuery = "a".repeat(257)))),
            "extra_query",
        )
        assertInvalidContaining(
            ScheduledPipeline(steps = listOf(PipelineStep.GmailFetchMessages(extraQuery = "from:test\nBcc:evil"))),
            "control",
        )
    }

    @Test
    fun `rejects invalid thresholds, instructions, hints, and label constraints`() {
        val invalidThresholds = listOf(0.0, 0.009, 0.991, 1.0, -0.5, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (bad in invalidThresholds) {
            assertInvalidContaining(
                ScheduledPipeline(
                    steps =
                        listOf(
                            PipelineStep.GmailFetchMessages(),
                            PipelineStep.DecisionFilterEmails(instruction = "帳單", threshold = bad),
                        ),
                ),
                "threshold",
            )
            assertInvalidContaining(
                ScheduledPipeline(
                    steps =
                        listOf(
                            PipelineStep.GmailFetchLabels(),
                            PipelineStep.GmailFetchMessages(),
                            PipelineStep.DecisionChoiceLabel(threshold = bad),
                        ),
                ),
                "threshold",
            )
        }

        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionFilterEmails(instruction = "   "),
                    ),
            ),
            "instruction",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionFilterEmails(instruction = "a".repeat(501)),
                    ),
            ),
            "instruction",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionChoiceLabel(instructionHint = "h".repeat(501)),
                    ),
            ),
            "instruction_hint",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(includeNames = listOf(" ")),
                    ),
            ),
            "include_names",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(excludeNames = List(51) { "L$it" }),
                    ),
            ),
            "exclude_names",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(includeNames = listOf("x".repeat(101))),
                    ),
            ),
            "include_names",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionChoiceLabel(
                            labelDescriptions = (1..101).associate { "L$it" to "desc" },
                        ),
                    ),
            ),
            "label_descriptions",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionChoiceLabel(
                            labelDescriptions = mapOf("" to "desc"),
                        ),
                    ),
            ),
            "label_descriptions",
        )
        assertInvalidContaining(
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(),
                        PipelineStep.DecisionChoiceLabel(
                            labelDescriptions = mapOf("帳單" to "d".repeat(301)),
                        ),
                    ),
            ),
            "label_descriptions",
        )
    }

    @Test
    fun `parseAndValidate parses snake_case JSON and rejects unknown or destructive block types and unknown keys`() {
        val validJson =
            """
            {
              "version": 1,
              "steps": [
                {"type": "gmail_fetch_labels", "include_names": ["帳單"], "exclude_names": ["舊"]},
                {"type": "gmail_fetch_messages", "before_days": 1, "within_days": 14, "only_inbox": true, "exclude_user_labeled": false, "extra_query": "category:updates", "max_messages": 150},
                {"type": "decision_choice_label", "threshold": 0.8, "label_descriptions": {"帳單": "每月費用"}, "instruction_hint": "優先帳單"},
                {"type": "gmail_apply_labels", "archive": true, "mark_read": true, "add_label_names": []}
              ]
            }
            """.trimIndent()

        val parsed = assertIs<PipelineParseResult.Valid>(PipelineValidator.parseAndValidate(validJson))
        assertEquals(4, parsed.pipeline.steps.size)
        val fetchMsg = assertIs<PipelineStep.GmailFetchMessages>(parsed.pipeline.steps[1])
        assertEquals(14, fetchMsg.withinDays)
        assertEquals(false, fetchMsg.excludeUserLabeled)
        assertEquals(150, fetchMsg.maxMessages)

        val trashJson =
            """
            {
              "version": 1,
              "steps": [
                {"type": "gmail_fetch_messages"},
                {"type": "gmail_trash"}
              ]
            }
            """.trimIndent()
        val trashResult = assertIs<PipelineParseResult.Invalid>(PipelineValidator.parseAndValidate(trashJson))
        assertTrue(trashResult.reasons.any { it.contains("gmail_trash") }, "Expected gmail_trash in ${trashResult.reasons}")

        val deleteAllJson = """{"version":1,"steps":[{"type":"delete_all"}]}"""
        val deleteAllResult = assertIs<PipelineParseResult.Invalid>(PipelineValidator.parseAndValidate(deleteAllJson))
        assertTrue(deleteAllResult.reasons.any { it.contains("delete_all") }, "Expected delete_all in ${deleteAllResult.reasons}")

        val unknownKeyJson = """{"version":1,"steps":[{"type":"gmail_fetch_labels","bogus":true}]}"""
        assertIs<PipelineParseResult.Invalid>(PipelineValidator.parseAndValidate(unknownKeyJson))

        assertIs<PipelineParseResult.Invalid>(PipelineValidator.parseAndValidate("{not-json"))
        assertIs<PipelineParseResult.Invalid>(PipelineValidator.parseAndValidate("   "))
    }

    @Test
    fun `summarizes pipeline steps in Traditional Chinese`() {
        val pipeline =
            ScheduledPipeline(
                steps =
                    listOf(
                        PipelineStep.GmailFetchLabels(),
                        PipelineStep.GmailFetchMessages(beforeDays = 1, maxMessages = 200),
                        PipelineStep.DecisionChoiceLabel(threshold = 0.75),
                        PipelineStep.GmailApplyLabels(archive = true, markRead = false),
                    ),
            )

        val summary = pipeline.summarizeSteps()
        assertTrue(summary.contains("標籤"), "Expected label mention in $summary")
        assertTrue(summary.contains("200"), "Expected maxMessages in $summary")
        assertTrue(summary.contains("0.75"), "Expected threshold in $summary")
        assertTrue(summary.contains("封存"), "Expected archive mention in $summary")
        assertEquals(4, summary.lines().size)
    }

    private fun assertInvalidContaining(
        pipeline: ScheduledPipeline,
        expectedFragment: String,
    ) {
        val result = assertIs<PipelineValidationResult.Invalid>(PipelineValidator.validate(pipeline))
        assertTrue(
            result.reasons.any { it.contains(expectedFragment, ignoreCase = true) },
            "Expected validation reason containing '$expectedFragment', got: ${result.reasons}",
        )
    }
}
