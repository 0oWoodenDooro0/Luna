package luna.assistant.schedule

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.gemini.GeminiHttpClientFactory
import luna.gemini.GeminiInteractionClient
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchedulePipelineCompilerTest {
    private val gmailTools =
        listOf(
            ScheduleToolCapability("mcp__luna__gmail_list_labels", "List Gmail labels"),
            ScheduleToolCapability("mcp__luna__gmail_search_messages", "Search Gmail messages"),
            ScheduleToolCapability("mcp__luna__gmail_modify_labels", "Modify labels on messages"),
        )

    private val ledgerAndGmailTools =
        gmailTools + ScheduleToolCapability("mcp__luna__ledger_list_entries", "List ledger entries")

    private fun geminiSuccessPayload(modelText: String): String =
        buildJsonObject {
            put("id", "int-compile-1")
            put("status", "completed")
            put("output_text", modelText)
        }.toString()

    private fun refinerResponding(
        responseText: String,
        onRequestBody: (String) -> Unit = {},
    ): GeminiSchedulePromptRefiner {
        val engine =
            MockEngine { request ->
                onRequestBody((request.body as? TextContent)?.text.orEmpty())
                respond(
                    content = responseText,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        val httpClient =
            HttpClient(engine) {
                install(ContentNegotiation) { json(GeminiHttpClientFactory.json) }
            }
        return GeminiSchedulePromptRefiner(
            client = GeminiInteractionClient(httpClient = httpClient),
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-3.5-flash-lite",
        )
    }

    @Test
    fun `compiles bulk Gmail label organization into validated 4-block PIPELINE and documents schemas`() =
        runTest {
            var capturedBody = ""
            val modelJson =
                """
                {
                  "compatible": true,
                  "execution_mode": "PIPELINE",
                  "refined_prompt": "1. 讀取使用者標籤\n2. 搜尋昨天以前的收件匣郵件\n3. 單選分類郵件\n4. 套用標籤並封存",
                  "warnings": ["每批最多處理 20 封"],
                  "pipeline": {
                    "version": 1,
                    "steps": [
                      {"type": "gmail_fetch_labels"},
                      {"type": "gmail_fetch_messages", "before_days": 1, "only_inbox": true, "exclude_user_labeled": true, "max_messages": 200},
                      {"type": "decision_choice_label", "threshold": 0.75},
                      {"type": "gmail_apply_labels", "archive": true, "mark_read": false}
                    ]
                  }
                }
                """.trimIndent()
            val refiner = refinerResponding(geminiSuccessPayload(modelJson)) { capturedBody = it }

            val result =
                assertIs<SchedulePromptRefinementResult.Compatible>(
                    refiner.refineAndVerify(
                        SchedulePromptRefinementRequest(
                            title = "每日信箱分類整理",
                            prompt = "每天把收件匣昨天以前的信分類到我現有的標籤並封存",
                            availableTools = gmailTools,
                        ),
                    ),
                )

            // Verify compiler prompt includes all 5 blocks and default parameters
            assertTrue(capturedBody.contains("gmail_fetch_labels"), "Prompt must document gmail_fetch_labels")
            assertTrue(capturedBody.contains("gmail_fetch_messages"), "Prompt must document gmail_fetch_messages")
            assertTrue(capturedBody.contains("decision_filter_emails"), "Prompt must document decision_filter_emails")
            assertTrue(capturedBody.contains("decision_choice_label"), "Prompt must document decision_choice_label")
            assertTrue(capturedBody.contains("gmail_apply_labels"), "Prompt must document gmail_apply_labels")
            assertTrue(
                capturedBody.contains("before_days") && capturedBody.contains("0.75") && capturedBody.contains("200"),
                "Prompt must document pipeline parameter defaults",
            )

            assertEquals(ScheduleExecutionMode.PIPELINE, result.executionMode)
            val pipeline = requireNotNull(result.pipeline)
            assertEquals(4, pipeline.steps.size)
            assertIs<PipelineStep.GmailFetchLabels>(pipeline.steps[0])
            assertIs<PipelineStep.GmailFetchMessages>(pipeline.steps[1])
            assertIs<PipelineStep.DecisionChoiceLabel>(pipeline.steps[2])
            assertIs<PipelineStep.GmailApplyLabels>(pipeline.steps[3])
            assertEquals(listOf("每批最多處理 20 封"), result.warnings)
        }

    @Test
    fun `compiles filter and archive into 3-block PIPELINE and fills blank refined_prompt with summary`() =
        runTest {
            val modelJson =
                """
                {
                  "compatible": true,
                  "execution_mode": "PIPELINE",
                  "refined_prompt": "   ",
                  "pipeline": {
                    "version": 1,
                    "steps": [
                      {"type": "gmail_fetch_messages", "before_days": 2, "max_messages": 100},
                      {"type": "decision_filter_emails", "instruction": "是否為廣告電子報", "threshold": 0.8},
                      {"type": "gmail_apply_labels", "archive": true, "mark_read": true}
                    ]
                  }
                }
                """.trimIndent()
            val refiner = refinerResponding(geminiSuccessPayload(modelJson))

            val result =
                assertIs<SchedulePromptRefinementResult.Compatible>(
                    refiner.refineAndVerify(
                        SchedulePromptRefinementRequest(
                            title = "清理電子報",
                            prompt = "把兩天前的廣告信封存並標記已讀",
                            availableTools = gmailTools,
                        ),
                    ),
                )

            assertEquals(ScheduleExecutionMode.PIPELINE, result.executionMode)
            val pipeline = requireNotNull(result.pipeline)
            assertEquals(3, pipeline.steps.size)
            assertEquals(pipeline.summarizeSteps(), result.refinedPrompt)
        }

    @Test
    fun `keeps reminders and ledger plus Gmail requests in PROMPT mode and omits block catalog without Gmail tools`() =
        runTest {
            var capturedWithoutGmail = ""
            val promptModeJson =
                """
                {
                  "compatible": true,
                  "execution_mode": "PROMPT",
                  "refined_prompt": "查詢本週記帳支出並整理收件匣帳單摘要",
                  "pipeline": null
                }
                """.trimIndent()
            val refinerNoGmail = refinerResponding(geminiSuccessPayload(promptModeJson)) { capturedWithoutGmail = it }

            val reminderResult =
                assertIs<SchedulePromptRefinementResult.Compatible>(
                    refinerNoGmail.refineAndVerify(
                        SchedulePromptRefinementRequest(
                            title = "喝水提醒",
                            prompt = "每天提醒我喝水",
                            availableTools = emptyList(),
                        ),
                    ),
                )
            assertFalse(
                capturedWithoutGmail.contains("decision_choice_label"),
                "Block catalog must be omitted when Gmail pipeline tools are absent",
            )
            assertEquals(ScheduleExecutionMode.PROMPT, reminderResult.executionMode)
            assertNull(reminderResult.pipeline)

            val refinerCombo = refinerResponding(geminiSuccessPayload(promptModeJson))
            val comboResult =
                assertIs<SchedulePromptRefinementResult.Compatible>(
                    refinerCombo.refineAndVerify(
                        SchedulePromptRefinementRequest(
                            title = "週報摘要",
                            prompt = "比較本週記帳支出和信箱裡的帳單",
                            availableTools = ledgerAndGmailTools,
                        ),
                    ),
                )
            assertEquals(ScheduleExecutionMode.PROMPT, comboResult.executionMode)
            assertNull(comboResult.pipeline)
        }

    @Test
    fun `rejects destructive gmail_trash request as Incompatible`() =
        runTest {
            val modelJson =
                """
                {
                  "compatible": false,
                  "unsupported_reasons": ["無人值守排程禁止呼叫 gmail_trash 將郵件移至垃圾桶"],
                  "suggested_prompt": "改為篩選廣告信並封存或標記待處理"
                }
                """.trimIndent()
            val refiner = refinerResponding(geminiSuccessPayload(modelJson))

            val result =
                assertIs<SchedulePromptRefinementResult.Incompatible>(
                    refiner.refineAndVerify(
                        SchedulePromptRefinementRequest(
                            title = "刪除廣告信",
                            prompt = "每天把廣告信丟到垃圾桶",
                            availableTools = gmailTools,
                        ),
                    ),
                )
            assertEquals(1, result.reasons.size)
            assertTrue(
                result.reasons.first().contains("gmail_trash"),
                "Incompatible reason must explain why gmail_trash is rejected",
            )
        }

    @Test
    fun `degrades safely to PROMPT when pipeline is missing LABELS, uses gmail_trash, has unknown key, or lacks Gmail tools`() =
        runTest {
            val invalidCases =
                listOf(
                    // Missing LABELS slot before decision_choice_label
                    Triple(
                        "missing LABELS slot",
                        gmailTools,
                        """
                        {
                          "compatible": true,
                          "execution_mode": "PIPELINE",
                          "refined_prompt": "搜尋郵件並分類封存",
                          "pipeline": {
                            "version": 1,
                            "steps": [
                              {"type": "gmail_fetch_messages", "before_days": 1},
                              {"type": "decision_choice_label", "threshold": 0.75},
                              {"type": "gmail_apply_labels", "archive": true}
                            ]
                          }
                        }
                        """.trimIndent(),
                    ),
                    // Unknown destructive block type gmail_trash
                    Triple(
                        "unknown gmail_trash block",
                        gmailTools,
                        """
                        {
                          "compatible": true,
                          "execution_mode": "PIPELINE",
                          "refined_prompt": "搜尋郵件並處理",
                          "pipeline": {
                            "version": 1,
                            "steps": [
                              {"type": "gmail_fetch_messages", "before_days": 1},
                              {"type": "gmail_trash"}
                            ]
                          }
                        }
                        """.trimIndent(),
                    ),
                    // Unknown key rejected by strict PipelineJson
                    Triple(
                        "unknown key inside step",
                        gmailTools,
                        """
                        {
                          "compatible": true,
                          "execution_mode": "PIPELINE",
                          "refined_prompt": "搜尋郵件並封存",
                          "pipeline": {
                            "version": 1,
                            "steps": [
                              {"type": "gmail_fetch_messages", "before_days": 1, "delete_forever": true},
                              {"type": "gmail_apply_labels", "archive": true}
                            ]
                          }
                        }
                        """.trimIndent(),
                    ),
                    // Missing pipeline object
                    Triple(
                        "missing pipeline object",
                        gmailTools,
                        """
                        {
                          "compatible": true,
                          "execution_mode": "PIPELINE",
                          "refined_prompt": "搜尋郵件並封存",
                          "pipeline": null
                        }
                        """.trimIndent(),
                    ),
                    // Non-object pipeline value
                    Triple(
                        "non-object pipeline value",
                        gmailTools,
                        """
                        {
                          "compatible": true,
                          "execution_mode": "PIPELINE",
                          "refined_prompt": "搜尋郵件並封存",
                          "pipeline": "invalid"
                        }
                        """.trimIndent(),
                    ),
                    // Required Gmail tools absent (missing gmail_modify_labels)
                    Triple(
                        "Gmail tools absent",
                        listOf(
                            ScheduleToolCapability("mcp__luna__gmail_list_labels", "List"),
                            ScheduleToolCapability("mcp__luna__gmail_search_messages", "Search"),
                        ),
                        """
                        {
                          "compatible": true,
                          "execution_mode": "PIPELINE",
                          "refined_prompt": "搜尋郵件並分類封存",
                          "pipeline": {
                            "version": 1,
                            "steps": [
                              {"type": "gmail_fetch_labels"},
                              {"type": "gmail_fetch_messages", "before_days": 1},
                              {"type": "decision_choice_label", "threshold": 0.75},
                              {"type": "gmail_apply_labels", "archive": true}
                            ]
                          }
                        }
                        """.trimIndent(),
                    ),
                    // Unknown execution_mode
                    Triple(
                        "unknown execution_mode",
                        gmailTools,
                        """
                        {
                          "compatible": true,
                          "execution_mode": "DAG",
                          "refined_prompt": "搜尋郵件並封存"
                        }
                        """.trimIndent(),
                    ),
                )

            for ((label, tools, payload) in invalidCases) {
                val result =
                    assertIs<SchedulePromptRefinementResult.Compatible>(
                        refinerResponding(geminiSuccessPayload(payload)).refineAndVerify(
                            SchedulePromptRefinementRequest("t", "p", tools),
                        ),
                        "Case '$label' must fall back to Compatible(PROMPT)",
                    )
                assertEquals(ScheduleExecutionMode.PROMPT, result.executionMode, "Case '$label' must degrade to PROMPT mode")
                assertNull(result.pipeline, "Case '$label' must drop invalid pipeline")
                assertTrue(
                    result.warnings.any { it.contains("自動管線驗證未通過，已改用一般排程模式執行。") },
                    "Case '$label' must append degraded fallback warning, got ${result.warnings}",
                )
            }

            // Invalid pipeline with blank refined_prompt must return Degraded
            val blankFallbackJson =
                """
                {
                  "compatible": true,
                  "execution_mode": "PIPELINE",
                  "refined_prompt": "  ",
                  "pipeline": {
                    "version": 1,
                    "steps": [{"type": "gmail_trash"}]
                  }
                }
                """.trimIndent()
            assertIs<SchedulePromptRefinementResult.Degraded>(
                refinerResponding(geminiSuccessPayload(blankFallbackJson)).refineAndVerify(
                    SchedulePromptRefinementRequest("t", "p", gmailTools),
                ),
                "Invalid pipeline with blank refined_prompt must return Degraded",
            )
        }
}
