package luna.assistant.schedule

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.engine.ScheduledPromptRunOutcome
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.schedule.ScheduledPipelineTestSupport.FakeDecisionPort
import luna.assistant.schedule.ScheduledPipelineTestSupport.ModifyBehavior
import luna.assistant.schedule.ScheduledPipelineTestSupport.buildPrompt
import luna.assistant.schedule.ScheduledPipelineTestSupport.createHttpMcpClient
import luna.assistant.schedule.ScheduledPipelineTestSupport.fixedClock
import luna.assistant.schedule.ScheduledPipelineTestSupport.gmailCatalog
import luna.assistant.schedule.ScheduledPipelineTestSupport.labelJson
import luna.assistant.schedule.ScheduledPipelineTestSupport.messageJson
import luna.assistant.schedule.ScheduledPipelineTestSupport.principal
import luna.assistant.schedule.ScheduledPipelineTestSupport.rpcResponse
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ScheduledPipelineBoundaryTest {
    @Test
    fun `rejects null or invalid pipelines with friendly failure`() =
        runTest {
            val mcp = createHttpMcpClient(emptyList(), emptyList())
            val executor = ScheduledPipelineExecutor(mcp, FakeDecisionPort(), fixedClock)

            val nullOutcome = assertIs<ScheduledPromptRunOutcome.Failed>(executor.execute(principal, buildPrompt(null), gmailCatalog()))
            assertTrue(nullOutcome.reason.contains("損毀"), "Null pipeline failure must report corruption message")

            val invalidPipeline = ScheduledPipeline(steps = listOf(PipelineStep.DecisionFilterEmails("missing fetch")))
            val invalidOutcome =
                assertIs<ScheduledPromptRunOutcome.Failed>(executor.execute(principal, buildPrompt(invalidPipeline), gmailCatalog()))
            assertTrue(invalidOutcome.reason.contains("損毀"), "Invalid pipeline failure must report corruption message")
        }

    @Test
    fun `skips low confidence other unknown label ids and caps report subjects at 10`() =
        runTest {
            val labels = listOf(labelJson("Label_1", "Work"))
            val messages =
                (1..12).map { messageJson("m$it", "Uncertain Subject $it") } +
                    listOf(
                        messageJson("m-other", "Random Newsletter"),
                        messageJson("m-spoof", "Spoofed Choice Email"),
                        messageJson("m-ok", "Real Work Email"),
                    )
            val modifyCalls = mutableListOf<JsonObject>()
            val mcp =
                createHttpMcpClient(
                    labels = labels,
                    pages = listOf(messages to null),
                    onModify = { args ->
                        modifyCalls.add(args)
                        ModifyBehavior.Ok
                    },
                )
            val decision =
                FakeDecisionPort(
                    choiceHandler = { input, _, _ ->
                        when {
                            input.contains("Random Newsletter") -> PipelineChoiceDecision.Success("other", 0.95)
                            input.contains("Spoofed Choice Email") -> PipelineChoiceDecision.Success("Label_EVIL", 0.99)
                            input.contains("Real Work Email") -> PipelineChoiceDecision.Success("Label_1", 0.88)
                            else -> PipelineChoiceDecision.Success("Label_1", 0.42)
                        }
                    },
                )
            val pipeline =
                ScheduledPipeline(
                    steps =
                        listOf(
                            PipelineStep.GmailFetchLabels(),
                            PipelineStep.GmailFetchMessages(beforeDays = 1),
                            PipelineStep.DecisionChoiceLabel(threshold = 0.75),
                            PipelineStep.GmailApplyLabels(archive = false),
                        ),
                )
            val outcome =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    ScheduledPipelineExecutor(mcp, decision, fixedClock).execute(principal, buildPrompt(pipeline), gmailCatalog()),
                )

            assertEquals(1, modifyCalls.size)
            assertEquals(listOf("m-ok"), modifyCalls.single()["message_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(null, modifyCalls.single()["remove_label_ids"], "archive=false must not remove INBOX")
            assertTrue(outcome.replyText.contains("略過郵件：14 封"), "Report must count all 14 skipped emails")
            assertTrue(outcome.replyText.contains("另有 4 封略過郵件未列出"), "Skipped subjects list must cap at 10")
            assertFalse(outcome.replyText.contains("Label_EVIL"), "Spoofed label ID must not be applied or echoed")
        }

    @Test
    fun `isolates decision errors and partial modify batch failures and surfaces auth required`() =
        runTest {
            val labels = listOf(labelJson("Label_1", "Receipts"))
            val messages = (1..25).map { messageJson("m$it", "Msg $it") }
            val batchCounter = AtomicInteger(0)
            val mcp =
                createHttpMcpClient(
                    labels = labels,
                    pages = listOf(messages to null),
                    onModify = {
                        if (batchCounter.getAndIncrement() == 0) {
                            ModifyBehavior.Error("transient 503")
                        } else {
                            ModifyBehavior.Ok
                        }
                    },
                )
            val decision =
                FakeDecisionPort(
                    choiceHandler = { input, _, _ ->
                        if (input.contains("Msg 1\n")) {
                            PipelineChoiceDecision.Degraded("timeout")
                        } else {
                            PipelineChoiceDecision.Success("Label_1", 0.9)
                        }
                    },
                )
            val pipeline =
                ScheduledPipeline(
                    steps =
                        listOf(
                            PipelineStep.GmailFetchLabels(),
                            PipelineStep.GmailFetchMessages(),
                            PipelineStep.DecisionChoiceLabel(),
                            PipelineStep.GmailApplyLabels(archive = true),
                        ),
                )
            val outcome =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    ScheduledPipelineExecutor(mcp, decision, fixedClock).execute(principal, buildPrompt(pipeline), gmailCatalog()),
                )

            assertEquals(2, batchCounter.get(), "Must continue second batch after first batch fails")
            assertTrue(outcome.replyText.contains("失敗批次：1 批"), "Report must include failed batch count")
            assertTrue(outcome.replyText.contains("已處理：4 封"), "Second batch of 4 messages must succeed (24 valid - 20 failed)")
            assertTrue(outcome.replyText.contains("略過郵件：1 封"), "Degraded decision email must appear in skipped count")

            val authEngine =
                MockEngine {
                    respond(
                        content =
                            rpcResponse(
                                buildJsonObject {
                                    put("status", "authorization_required")
                                    put("authorization_url", "https://auth.example/connect")
                                },
                            ),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val authOutcome =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    ScheduledPipelineExecutor(
                        HttpMcpClient(HttpClient(authEngine), McpUrlValidator(listOf("mcp.internal"))),
                        decision,
                        fixedClock,
                    ).execute(principal, buildPrompt(pipeline), gmailCatalog()),
                )
            assertTrue(authOutcome.replyText.contains("https://auth.example/connect"), "Must surface Gmail authorization URL")
            assertTrue(authOutcome.replyText.contains("授權"), "Must explain user needs to authorize Gmail")
        }

    @Test
    fun `reports missing user labels cleanly when choice step has zero candidate labels`() =
        runTest {
            val mcp = createHttpMcpClient(listOf(labelJson("INBOX", "INBOX", type = "system")), listOf(listOf(messageJson("m1", "Hi")) to null))
            val decision = FakeDecisionPort()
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
            val outcome =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    ScheduledPipelineExecutor(mcp, decision, fixedClock).execute(principal, buildPrompt(pipeline), gmailCatalog()),
                )
            assertTrue(
                outcome.replyText.contains("找不到符合條件的 Gmail 使用者標籤"),
                "Zero candidate labels must explain why no classification ran",
            )
            assertEquals(0, decision.choiceInputsSeen.size, "Must not call decision API with zero labels")
        }

    @Test
    fun `honors CONDITIONAL silent skip on zero actionable messages and ALWAYS delivers notice`() =
        runTest {
            val mcp = createHttpMcpClient(listOf(labelJson("Label_1", "Receipts")), listOf(emptyList<JsonObject>() to null))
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
            val executor = ScheduledPipelineExecutor(mcp, FakeDecisionPort(), fixedClock)

            val skip =
                executor.execute(principal, buildPrompt(pipeline, notifyMode = NotifyMode.CONDITIONAL), gmailCatalog())
            assertIs<ScheduledPromptRunOutcome.SilentSkip>(skip)

            val always =
                assertIs<ScheduledPromptRunOutcome.Delivered>(
                    executor.execute(principal, buildPrompt(pipeline, notifyMode = NotifyMode.ALWAYS), gmailCatalog()),
                )
            assertTrue(always.replyText.contains("目前沒有符合條件的郵件。"), "ALWAYS mode must deliver zero-message notice")
        }
}
