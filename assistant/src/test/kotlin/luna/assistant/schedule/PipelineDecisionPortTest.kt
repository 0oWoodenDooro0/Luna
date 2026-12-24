package luna.assistant.schedule

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import luna.assistant.db.AssistantJson
import luna.gemini.DEFAULT_DECISION_MODEL
import luna.gemini.GeminiDecisionApiClient
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PipelineDecisionPortTest {
    @Test
    fun `evaluateNoul sends noul question to configured model and returns calibrated noul score`() =
        runTest {
            var capturedBody = ""
            var capturedApiKey = ""
            val engine =
                MockEngine { request ->
                    capturedApiKey = request.headers[GeminiDecisionApiClient.API_KEY_HEADER].orEmpty()
                    capturedBody = (request.body as TextContent).text
                    respond(
                        content =
                            """
                            {
                              "model": "gemini-decision-2",
                              "answers": {
                                "match": { "type": "noul", "noul": 0.84, "confidence": 0.84 }
                              }
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            GeminiDecisionApiClient(HttpClient(engine)).use { client ->
                val port =
                    GeminiPipelineDecisionPort(
                        apiClient = client,
                        apiKey = "test-api-key",
                        model = DEFAULT_DECISION_MODEL,
                    )
                val decision = port.evaluateNoul(inputText = "Subject: Invoice #123", instruction = "Is this an invoice?")
                val ok = assertIs<PipelineNoulDecision.Success>(decision)
                assertEquals(0.84, ok.noul, 1e-6, "Must return calibrated noul probability")
                assertEquals("test-api-key", capturedApiKey, "Must pass API key header")
                val parsed = AssistantJson.codec.parseToJsonElement(capturedBody).jsonObject
                assertEquals(DEFAULT_DECISION_MODEL, parsed["model"]?.jsonPrimitive?.content, "Must use configured decision model")
                assertEquals(
                    "noul",
                    parsed["questions"]
                        ?.jsonObject
                        ?.get("match")
                        ?.jsonObject
                        ?.get("type")
                        ?.jsonPrimitive
                        ?.content,
                )
            }
        }

    @Test
    fun `evaluateChoice returns selected choice and confidence and fails closed on API errors`() =
        runTest {
            var returnError = false
            val engine =
                MockEngine {
                    if (returnError) {
                        respond(
                            content = """{"error":{"message":"rate limited"}}""",
                            status = HttpStatusCode.TooManyRequests,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        respond(
                            content =
                                """
                                {
                                  "model": "gemini-decision-2",
                                  "answers": {
                                    "choice": {
                                      "type": "choice",
                                      "choice": "Label_1",
                                      "confidence": 0.91,
                                      "probabilities": { "Label_1": 0.91, "other": 0.09 }
                                    }
                                  }
                                }
                                """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
            GeminiDecisionApiClient(HttpClient(engine)).use { client ->
                val port =
                    GeminiPipelineDecisionPort(
                        apiClient = client,
                        apiKey = "test-api-key",
                        model = DEFAULT_DECISION_MODEL,
                    )
                val criteria = mapOf("Label_1" to "Receipts", "other" to "None fit")
                val ok =
                    assertIs<PipelineChoiceDecision.Success>(
                        port.evaluateChoice("Receipt email", "Choose label", criteria),
                    )
                assertEquals("Label_1", ok.choice)
                assertEquals(0.91, ok.confidence, 1e-6)

                returnError = true
                val choiceFail =
                    assertIs<PipelineChoiceDecision.Degraded>(
                        port.evaluateChoice("Receipt email", "Choose label", criteria),
                    )
                assertTrue(choiceFail.reason.isNotBlank(), "Degraded choice decision must include a reason")

                val noulFail =
                    assertIs<PipelineNoulDecision.Degraded>(
                        port.evaluateNoul("Receipt email", "Is this a receipt?"),
                    )
                assertTrue(noulFail.reason.isNotBlank(), "Degraded noul decision must include a reason")
            }
        }

    @Test
    fun `evaluateNoul degrades fail-closed when response omits noul score`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        content =
                            """
                            {
                              "model": "gemini-decision-2",
                              "answers": {
                                "match": { "type": "noul", "confidence": 0.99 }
                              }
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            GeminiDecisionApiClient(HttpClient(engine)).use { client ->
                val port = GeminiPipelineDecisionPort(client, apiKey = "k", model = DEFAULT_DECISION_MODEL)
                val degraded =
                    assertIs<PipelineNoulDecision.Degraded>(
                        port.evaluateNoul("text", "instruction"),
                    )
                assertTrue(degraded.reason.contains("noul"), "Must fail closed rather than substituting confidence for noul")
            }
        }
}
