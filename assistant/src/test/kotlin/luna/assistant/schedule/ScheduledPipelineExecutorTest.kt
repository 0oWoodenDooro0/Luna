package luna.assistant.schedule

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import luna.assistant.engine.ScheduledPromptRunOutcome
import luna.assistant.schedule.ScheduledPipelineTestSupport.FakeDecisionPort
import luna.assistant.schedule.ScheduledPipelineTestSupport.ModifyBehavior
import luna.assistant.schedule.ScheduledPipelineTestSupport.buildPrompt
import luna.assistant.schedule.ScheduledPipelineTestSupport.createHttpMcpClient
import luna.assistant.schedule.ScheduledPipelineTestSupport.fixedClock
import luna.assistant.schedule.ScheduledPipelineTestSupport.gmailCatalog
import luna.assistant.schedule.ScheduledPipelineTestSupport.labelJson
import luna.assistant.schedule.ScheduledPipelineTestSupport.messageJson
import luna.assistant.schedule.ScheduledPipelineTestSupport.principal
import luna.assistant.schedule.ScheduledPipelineTestSupport.taipeiZone
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ScheduledPipelineExecutorTest {
    @Test
    fun `executes 4-block flow with 24 user labels pagination batch chunking and archive true`() =
        runTest {
            val userLabels = (1..24).map { labelJson("Label_$it", "Category_$it", type = "user") }
            val allLabels = listOf(labelJson("INBOX", "INBOX", type = "system")) + userLabels
            val page1 = (1..15).map { messageJson("m$it", "Receipt #$it") }
            val page2 = (16..25).map { messageJson("m$it", "Receipt #$it") }
            val searchQueries = mutableListOf<String>()
            val searchPageTokens = mutableListOf<String?>()
            val modifyCalls = mutableListOf<JsonObject>()

            val expectedCutoffEpoch =
                LocalDate
                    .of(2026, 12, 24)
                    .minusDays(1)
                    .atStartOfDay(taipeiZone)
                    .toEpochSecond()
            val expectedAfterEpoch =
                LocalDate
                    .of(2026, 12, 24)
                    .minusDays(30)
                    .atStartOfDay(taipeiZone)
                    .toEpochSecond()

            val mcp =
                createHttpMcpClient(
                    labels = allLabels,
                    pages = listOf(page1 to "tok-2", page2 to null),
                    onSearch = { args ->
                        searchQueries.add(args["query"]?.jsonPrimitive?.content.orEmpty())
                        searchPageTokens.add(args["page_token"]?.jsonPrimitive?.content)
                    },
                    onModify = { args ->
                        modifyCalls.add(args)
                        ModifyBehavior.Ok
                    },
                )
            val decision =
                FakeDecisionPort(
                    choiceHandler = { _, _, criteria ->
                        assertEquals(25, criteria.size, "Must offer 24 user labels + 'other'")
                        assertTrue(criteria.containsKey("other"), "Criteria must include 'other' fallback")
                        assertTrue(criteria["Label_1"]!!.contains("發票"), "Must include optional label description")
                        PipelineChoiceDecision.Success("Label_1", 0.92)
                    },
                )
            val pipeline =
                ScheduledPipeline(
                    steps =
                        listOf(
                            PipelineStep.GmailFetchLabels(),
                            PipelineStep.GmailFetchMessages(beforeDays = 1, withinDays = 30, onlyInbox = true, maxMessages = 100),
                            PipelineStep.DecisionChoiceLabel(
                                threshold = 0.75,
                                labelDescriptions = mapOf("Category_1" to "發票與收據"),
                            ),
                            PipelineStep.GmailApplyLabels(archive = true, markRead = false),
                        ),
                )
            val outcome =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    ScheduledPipelineExecutor(mcp, decision, fixedClock).execute(principal, buildPrompt(pipeline), gmailCatalog()),
                )

            assertEquals(listOf(null, "tok-2"), searchPageTokens, "Must auto-paginate using next_page_token")
            assertTrue(searchQueries.first().contains("before:$expectedCutoffEpoch"), "Must use timezone-exact before epoch")
            assertTrue(searchQueries.first().contains("after:$expectedAfterEpoch"), "Must use timezone-exact after epoch")
            assertTrue(searchQueries.first().contains("in:inbox"), "onlyInbox=true must include in:inbox filter")

            assertEquals(2, modifyCalls.size, "25 messages must chunk into batches of 20 and 5")
            assertEquals(20, modifyCalls[0]["message_ids"]!!.jsonArray.size)
            assertEquals(5, modifyCalls[1]["message_ids"]!!.jsonArray.size)
            assertEquals(listOf("Label_1"), modifyCalls[0]["add_label_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("INBOX"), modifyCalls[0]["remove_label_ids"]!!.jsonArray.map { it.jsonPrimitive.content })

            assertTrue(outcome.replyText.contains("掃描郵件：25 封"), "Report must state scanned email count")
            assertTrue(outcome.replyText.contains("已處理：25 封（已封存）"), "Report must state applied count and archive flag")
            assertTrue(outcome.replyText.contains("Category_1：25 封"), "Report must show per-label count")
            assertTrue(
                decision.choiceInputsSeen.all { it.contains("<<<UNTRUSTED_EMAIL_CONTENT>>>") },
                "Every choice decision input must frame email content as untrusted",
            )
        }

    @Test
    fun `excludes already user-labeled messages and emits has_more continuation notice when hitting max_messages`() =
        runTest {
            val labels = listOf(labelJson("Label_1", "Saved"), labelJson("Label_2", "Finance"))
            val messages =
                listOf(
                    messageJson("m-labeled", "Already Done", labelIds = listOf("INBOX", "Label_1")),
                    messageJson("m-new-1", "New Mail 1", labelIds = listOf("INBOX")),
                    messageJson("m-new-2", "New Mail 2", labelIds = listOf("INBOX")),
                )
            val mcp = createHttpMcpClient(labels, listOf(messages to "more-token"))
            val decision =
                FakeDecisionPort(
                    choiceHandler = { _, _, _ -> PipelineChoiceDecision.Success("Label_2", 0.9) },
                )
            val pipeline =
                ScheduledPipeline(
                    steps =
                        listOf(
                            PipelineStep.GmailFetchLabels(),
                            PipelineStep.GmailFetchMessages(beforeDays = 1, excludeUserLabeled = true, maxMessages = 1),
                            PipelineStep.DecisionChoiceLabel(threshold = 0.75),
                            PipelineStep.GmailApplyLabels(archive = true),
                        ),
                )
            val outcome =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    ScheduledPipelineExecutor(mcp, decision, fixedClock).execute(principal, buildPrompt(pipeline), gmailCatalog()),
                )

            assertTrue(outcome.replyText.contains("掃描郵件：1 封"), "Must skip already user-labeled message and honor max_messages=1")
            assertTrue(outcome.replyText.contains("尚有更多符合條件的郵件未處理"), "Must show has_more continuation notice")
        }

    @Test
    fun `executes 3-block filter flow with archive and markRead`() =
        runTest {
            val messages =
                listOf(
                    messageJson("m-keep", "Promo Blast"),
                    messageJson("m-drop", "Personal Note"),
                    messageJson("m-labeled", "Already Sorted", labelIds = listOf("INBOX", "Label_9")),
                )
            val modifyCalls = mutableListOf<JsonObject>()
            val mcp =
                createHttpMcpClient(
                    labels = emptyList(),
                    pages = listOf(messages to null),
                    onModify = { args ->
                        modifyCalls.add(args)
                        ModifyBehavior.Ok
                    },
                )
            val decision =
                FakeDecisionPort(
                    noulHandler = { input, _ ->
                        if (input.contains("Promo Blast")) {
                            PipelineNoulDecision.Success(0.86)
                        } else {
                            PipelineNoulDecision.Success(0.20)
                        }
                    },
                )
            val pipeline =
                ScheduledPipeline(
                    steps =
                        listOf(
                            PipelineStep.GmailFetchMessages(beforeDays = 1, excludeUserLabeled = true),
                            PipelineStep.DecisionFilterEmails(instruction = "Is this promotional?", threshold = 0.75),
                            PipelineStep.GmailApplyLabels(archive = true, markRead = true),
                        ),
                )
            val outcome =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    ScheduledPipelineExecutor(mcp, decision, fixedClock).execute(principal, buildPrompt(pipeline), gmailCatalog()),
                )

            assertEquals(1, modifyCalls.size)
            assertEquals(listOf("m-keep"), modifyCalls.single()["message_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(
                listOf("INBOX", "UNREAD"),
                modifyCalls.single()["remove_label_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(2, decision.noulInputsSeen.size, "Fallback Label_ check must exclude m-labeled before decision API")
            assertTrue(outcome.replyText.contains("符合篩選：1 封"), "Report must state filtered-in email count")
            assertTrue(outcome.replyText.contains("已封存、已標記已讀"), "Report must state archive and mark-read actions")
        }
}
