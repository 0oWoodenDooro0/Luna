package luna.assistant.engine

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
import kotlinx.serialization.json.JsonPrimitive
import luna.gemini.GeminiHttpClientFactory
import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.GeminiInteractionTool
import luna.gemini.InteractionExecutionResult
import luna.gemini.ToolExecutionOutcome
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GeminiAssistantLlmPortTest {
    @Test
    fun `chains previous_interaction_id only inside single turn tool loop`() =
        runTest {
            val capturedBodies = mutableListOf<String>()
            var step = 0
            val mockGemini =
                HttpClient(
                    MockEngine { request ->
                        val body = (request.body as? TextContent)?.text.orEmpty()
                        capturedBodies.add(body)
                        step++
                        val responseJson =
                            when (step) {
                                1 -> {
                                    """{"id":"int-turn1-step1","status":"completed","steps":[""" +
                                        """{"type":"function_call","call_id":"c1","name":"memory_save",""" +
                                        """"arguments":{"category":"fact","content":"likes tea"}}]}"""
                                }

                                2 -> {
                                    """{"id":"int-turn1-step2","status":"completed","output_text":"記住了！"}"""
                                }

                                else -> {
                                    """{"id":"int-turn2-step1","status":"completed","output_text":"第二輪回覆"}"""
                                }
                            }
                        respond(
                            content = responseJson,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                ) {
                    install(ContentNegotiation) { json(GeminiHttpClientFactory.json) }
                }

            val llmPort = GeminiAssistantLlmPort(GeminiInteractionClient(mockGemini), apiKey = "gemini-key")
            val tools =
                listOf(
                    GeminiInteractionTool.function(
                        name = "memory_save",
                        description = "Save memory",
                        parameters = kotlinx.serialization.json.buildJsonObject {},
                    ),
                )

            val turn1 =
                llmPort.interactWithTools(
                    request =
                        GeminiInteractionRequest(
                            model = "gemini-3.5-flash-lite",
                            input = listOf(GeminiInteractionInput.text("記住我喜歡喝茶")),
                            tools = tools,
                            background = false,
                        ),
                    maxTurns = 6,
                ) { _ ->
                    ToolExecutionOutcome.Result(JsonPrimitive("ok"))
                }
            assertIs<InteractionExecutionResult.Success>(turn1)
            assertEquals("記住了！", turn1.text)

            val turn2 =
                llmPort.interactWithTools(
                    request =
                        GeminiInteractionRequest(
                            model = "gemini-3.5-flash-lite",
                            input = listOf(GeminiInteractionInput.text("我剛說什麼？")),
                            tools = tools,
                            background = false,
                        ),
                    maxTurns = 6,
                ) { _ ->
                    ToolExecutionOutcome.Result(JsonPrimitive("ok"))
                }
            assertIs<InteractionExecutionResult.Success>(turn2)
            assertEquals("第二輪回覆", turn2.text)

            assertEquals(3, capturedBodies.size, "Expected 2 HTTP calls in turn 1 and 1 HTTP call in turn 2")
            assertFalse(capturedBodies[0].contains("previous_interaction_id"), "Turn 1 initial call must not set previous_interaction_id")
            assertTrue(
                capturedBodies[1].contains("\"previous_interaction_id\":\"int-turn1-step1\""),
                "Tool continuation inside turn 1 must chain previous_interaction_id",
            )
            assertFalse(
                capturedBodies[2].contains("previous_interaction_id"),
                "Turn 2 must NOT reuse turn 1 previous_interaction_id",
            )
        }

    @Test
    fun `gracefully wraps up when maxTurns tool rounds are exhausted`() =
        runTest {
            val capturedBodies = mutableListOf<String>()
            var step = 0
            val mockGemini =
                HttpClient(
                    MockEngine { request ->
                        val body = (request.body as? TextContent)?.text.orEmpty()
                        capturedBodies.add(body)
                        step++
                        val responseJson =
                            when (step) {
                                1, 2, 3 -> {
                                    """{"id":"int-step-$step","status":"completed","steps":[""" +
                                        """{"type":"function_call","call_id":"c-$step","name":"mcp__luna__gmail_get_message",""" +
                                        """"arguments":{"message_id":"m-$step"}}]}"""
                                }

                                else -> {
                                    """{"id":"int-wrap","status":"completed","output_text":"已處理前兩封信，回覆「繼續」可接著處理。"}"""
                                }
                            }
                        respond(
                            content = responseJson,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                ) {
                    install(ContentNegotiation) { json(GeminiHttpClientFactory.json) }
                }

            val llmPort = GeminiAssistantLlmPort(GeminiInteractionClient(mockGemini), apiKey = "gemini-key")
            val tools =
                listOf(
                    GeminiInteractionTool.function(
                        name = "mcp__luna__gmail_get_message",
                        description = "Get Gmail message",
                        parameters = kotlinx.serialization.json.buildJsonObject {},
                    ),
                )

            val executedIds = mutableListOf<String>()
            val result =
                llmPort.interactWithTools(
                    request =
                        GeminiInteractionRequest(
                            model = "gemini-3.5-flash-lite",
                            input = listOf(GeminiInteractionInput.text("幫我檢查信箱並記帳")),
                            tools = tools,
                            background = false,
                        ),
                    maxTurns = 2,
                ) { call ->
                    executedIds.add(call.id)
                    ToolExecutionOutcome.Result(JsonPrimitive("ok"))
                }

            assertIs<InteractionExecutionResult.Success>(result)
            assertEquals("已處理前兩封信，回覆「繼續」可接著處理。", result.text)
            assertEquals(listOf("c-1", "c-2"), executedIds, "Must execute exactly maxTurns=2 tool rounds before wrapping up")
            assertEquals(4, capturedBodies.size, "Initial + 2 tool continuations + 1 wrap-up continuation")
            assertTrue(
                capturedBodies[3].contains("step_limit_reached"),
                "Wrap-up continuation must send step_limit_reached function_result",
            )
        }
}
