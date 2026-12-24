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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.gemini.GeminiHttpClientFactory
import luna.gemini.GeminiInteractionClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchedulePromptRefinerTest {
    private fun geminiSuccessPayload(modelText: String): String =
        buildJsonObject {
            put("id", "int-refine-1")
            put("status", "completed")
            put("output_text", modelText)
        }.toString()

    private fun refinerResponding(
        status: HttpStatusCode = HttpStatusCode.OK,
        responseText: String,
        onRequestBody: (String) -> Unit = {},
    ): GeminiSchedulePromptRefiner {
        val engine =
            MockEngine { request ->
                val body = (request.body as? TextContent)?.text.orEmpty()
                onRequestBody(body)
                respond(
                    content = responseText,
                    status = status,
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
    fun `refineAndVerify sends available unattended tools and parses compatible JSON with warnings`() =
        runTest {
            var capturedBody = ""
            val modelJson =
                """
                ```json
                {
                  "compatible": true,
                  "refined_prompt": "1. 搜尋收件匣早於今天的郵件。\n2. 列出標籤並依規則分類。\n3. 使用批次操作套用標籤並封存（每次最多 20 封）。",
                  "warnings": ["單次批次整理上限為 20 封", "   "]
                }
                ```
                """.trimIndent()
            val refiner =
                refinerResponding(
                    responseText = geminiSuccessPayload(modelJson),
                    onRequestBody = { capturedBody = it },
                )

            val result =
                refiner.refineAndVerify(
                    SchedulePromptRefinementRequest(
                        title = "每日收件匣整理",
                        prompt = "幫我每天整理昨天的信並封存",
                        availableTools =
                            listOf(
                                ScheduleToolCapability("mcp__luna__gmail_search_messages", "Search Gmail messages"),
                                ScheduleToolCapability("mcp__luna__gmail_archive", "Archive messages " + "x".repeat(300)),
                            ),
                    ),
                )

            assertTrue(capturedBody.contains("每日收件匣整理"), "Request must include schedule title")
            assertTrue(capturedBody.contains("幫我每天整理昨天的信並封存"), "Request must include raw prompt")
            assertTrue(capturedBody.contains("mcp__luna__gmail_search_messages"), "Request must include available tool names")
            assertTrue(capturedBody.contains("Archive messages"), "Request must include available tool descriptions")
            assertTrue(
                !capturedBody.contains("x".repeat(250)),
                "Tool description exceeding 240 chars must be truncated in refiner prompt",
            )
            assertTrue(result is SchedulePromptRefinementResult.Compatible, "Expected Compatible result, got $result")
            assertTrue(result.refinedPrompt.contains("最多 20 封"), "Refined prompt must be preserved")
            assertEquals(listOf("單次批次整理上限為 20 封"), result.warnings, "Blank warnings must be filtered out")
        }

    @Test
    fun `refineAndVerify parses incompatible JSON with unsupported reasons and optional suggestion`() =
        runTest {
            val modelJson =
                """
                {
                  "compatible": false,
                  "unsupported_reasons": [
                    "目前系統不支援自動寄信或回覆郵件",
                    "無人值守排程禁止呼叫 gmail_trash 將信件移至垃圾桶"
                  ],
                  "suggested_prompt": "改為搜尋廣告信並加上待確認標籤後封存，於摘要中列出建議刪除清單"
                }
                """.trimIndent()
            val refiner = refinerResponding(responseText = geminiSuccessPayload(modelJson))

            val result =
                refiner.refineAndVerify(
                    SchedulePromptRefinementRequest(
                        title = "自動回信與刪信",
                        prompt = "自動回老闆信並把廣告丟垃圾桶",
                        availableTools = listOf(ScheduleToolCapability("mcp__luna__gmail_archive", "Archive")),
                    ),
                )

            assertTrue(result is SchedulePromptRefinementResult.Incompatible, "Expected Incompatible result, got $result")
            assertEquals(2, result.reasons.size, "Must preserve both unsupported reasons")
            assertEquals(
                "改為搜尋廣告信並加上待確認標籤後封存，於摘要中列出建議刪除清單",
                result.suggestedPrompt,
            )
        }

    @Test
    fun `refineAndVerify derives guardrail blocked and reversible tool lists from policy descriptors`() =
        runTest {
            var capturedBody = ""
            val refiner =
                refinerResponding(
                    responseText = geminiSuccessPayload("""{"compatible": true, "refined_prompt": "整理信件"}"""),
                    onRequestBody = { capturedBody = it },
                )

            refiner.refineAndVerify(
                SchedulePromptRefinementRequest(
                    title = "收件匣整理",
                    prompt = "幫我整理昨天的信",
                    availableTools = listOf(ScheduleToolCapability("mcp__luna__gmail_archive", "Archive")),
                ),
            )

            for (pattern in UnattendedToolPolicy.allBlockedPatterns) {
                assertTrue(
                    capturedBody.contains(pattern),
                    "Refiner request must list blocked pattern '$pattern' from UnattendedToolPolicy.allBlockedPatterns",
                )
            }
            for (tool in UnattendedToolPolicy.reversibleGmailTriageTools) {
                assertTrue(
                    capturedBody.contains(tool),
                    "Refiner request must list reversible tool '$tool' from UnattendedToolPolicy.reversibleGmailTriageTools",
                )
            }
            assertTrue(
                capturedBody.contains("${UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE} messages per batch call"),
                "Refiner request must state the unattended Gmail batch cap from UnattendedToolPolicy",
            )
        }

    @Test
    fun `refineAndVerify degrades gracefully on HTTP errors, malformed JSON, and missing required fields`() =
        runTest {
            val request =
                SchedulePromptRefinementRequest(
                    title = "早安提醒",
                    prompt = "提醒我喝水",
                    availableTools = emptyList(),
                )

            val httpError =
                refinerResponding(status = HttpStatusCode.InternalServerError, responseText = "boom")
                    .refineAndVerify(request)
            assertTrue(httpError is SchedulePromptRefinementResult.Degraded, "HTTP 500 must degrade fail-open")

            val noJson =
                refinerResponding(responseText = geminiSuccessPayload("這不是 JSON"))
                    .refineAndVerify(request)
            assertTrue(noJson is SchedulePromptRefinementResult.Degraded, "Non-JSON response must degrade fail-open")

            val malformedJson =
                refinerResponding(responseText = geminiSuccessPayload("{broken"))
                    .refineAndVerify(request)
            assertTrue(malformedJson is SchedulePromptRefinementResult.Degraded, "Malformed JSON must degrade fail-open")

            val blankRefined =
                refinerResponding(
                    responseText = geminiSuccessPayload("""{"compatible": true, "refined_prompt": "   "}"""),
                ).refineAndVerify(request)
            assertTrue(
                blankRefined is SchedulePromptRefinementResult.Degraded,
                "Compatible result with blank refined_prompt must degrade fail-open",
            )

            val emptyReasons =
                refinerResponding(
                    responseText = geminiSuccessPayload("""{"compatible": false, "unsupported_reasons": []}"""),
                ).refineAndVerify(request)
            assertTrue(
                emptyReasons is SchedulePromptRefinementResult.Degraded,
                "Incompatible result with empty reasons must degrade fail-open",
            )

            val missingCompatible =
                refinerResponding(
                    responseText = geminiSuccessPayload("""{"refined_prompt": "整理信件"}"""),
                ).refineAndVerify(request)
            assertTrue(
                missingCompatible is SchedulePromptRefinementResult.Degraded,
                "Response omitting compatible boolean must degrade fail-open",
            )

            val functionCallPayload =
                """{"id":"int-fc","status":"completed","steps":[{"type":"function_call","call_id":"c1","name":"noop","arguments":{}}]}"""
            val unexpectedFunctionCall =
                refinerResponding(responseText = functionCallPayload).refineAndVerify(request)
            assertTrue(
                unexpectedFunctionCall is SchedulePromptRefinementResult.Degraded,
                "Unexpected FunctionCall response must degrade fail-open",
            )

            val incompatibleWithoutSuggestion =
                refinerResponding(
                    responseText =
                        geminiSuccessPayload(
                            """{"compatible": false, "unsupported_reasons": ["缺少行事曆工具"], "suggested_prompt": "  "}""",
                        ),
                ).refineAndVerify(request)
            assertTrue(
                incompatibleWithoutSuggestion is SchedulePromptRefinementResult.Incompatible,
                "Valid Incompatible with blank suggestion must remain Incompatible",
            )
            assertNull(incompatibleWithoutSuggestion.suggestedPrompt, "Blank suggestion must normalize to null")
        }

    @Test
    fun `refineAndVerify rethrows CancellationException`() =
        runTest {
            val engine = MockEngine { throw CancellationException("cancelled") }
            val httpClient =
                HttpClient(engine) {
                    install(ContentNegotiation) { json(GeminiHttpClientFactory.json) }
                }
            val refiner =
                GeminiSchedulePromptRefiner(
                    client = GeminiInteractionClient(httpClient = httpClient),
                    baseUrl = "https://generativelanguage.googleapis.com",
                    apiKey = "test-key",
                )
            assertThrows<CancellationException> {
                refiner.refineAndVerify(
                    SchedulePromptRefinementRequest("t", "p", emptyList()),
                )
            }
        }
}
