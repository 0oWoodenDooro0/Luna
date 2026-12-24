package luna.gemini

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeminiDecisionApiClientTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `default decision model is gemini-decision-2`() {
        assertEquals("gemini-decision-2", DEFAULT_DECISION_MODEL)
    }

    @Test
    fun `decide sends noul request with text and low-res image blocks and parses answer without ContentNegotiation`() =
        runTest {
            var capturedUrl: String? = null
            var capturedMethod: HttpMethod? = null
            var capturedKeyHeader: String? = null
            var capturedContentType: String? = null
            var capturedBody: String? = null

            val engine =
                MockEngine { request ->
                    capturedUrl = request.url.toString()
                    capturedMethod = request.method
                    capturedKeyHeader = request.headers[GeminiDecisionApiClient.API_KEY_HEADER]
                    capturedContentType = request.body.contentType?.toString() ?: request.headers[HttpHeaders.ContentType]
                    capturedBody = request.body.toByteArray().decodeToString()
                    respond(
                        content =
                            """
                            {
                              "model": "gemini-decision-2",
                              "answers": {
                                "should_participate": {
                                  "type": "noul",
                                  "noul": 0.87,
                                  "confidence": 0.87
                                }
                              }
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }

            val bareClient = HttpClient(engine)
            val apiClient = GeminiDecisionApiClient(httpClient = bareClient)
            val request =
                GeminiDecisionRequest(
                    model = "models/$DEFAULT_DECISION_MODEL",
                    input =
                        listOf(
                            GeminiDecisionInputBlock.text("hello luna"),
                            GeminiDecisionInputBlock.image("https://example.com/a.png", "image/png"),
                        ),
                    questions =
                        mapOf(
                            "should_participate" to GeminiDecisionQuestion.noul("Should Luna reply?"),
                        ),
                )

            val result =
                apiClient.decide(
                    baseUrl = "https://generativelanguage.googleapis.com/v1beta/",
                    apiKey = "  secret-key  ",
                    request = request,
                    timeoutMs = 5_000L,
                )

            val success = assertIs<GeminiDecisionApiResult.Success>(result)
            assertEquals(200, success.httpStatus)
            assertEquals("gemini-decision-2", success.response.model)
            val answer = assertNotNull(success.response.answers["should_participate"])
            assertEquals("noul", answer.type)
            assertEquals(0.87, answer.noul)
            assertEquals(0.87, answer.confidence)
            assertNull(answer.choice)

            assertEquals(HttpMethod.Post, capturedMethod)
            assertEquals("https://generativelanguage.googleapis.com/v1beta/decisions", capturedUrl)
            assertEquals("secret-key", capturedKeyHeader)
            assertTrue(capturedContentType?.startsWith("application/json") == true, "Expected JSON Content-Type, got $capturedContentType")

            val bodyJson = json.parseToJsonElement(assertNotNull(capturedBody)).jsonObject
            assertEquals("gemini-decision-2", bodyJson["model"]?.jsonPrimitive?.content)
            val inputs = bodyJson["input"]!!.jsonArray
            assertEquals(2, inputs.size)
            assertEquals("text", inputs[0].jsonObject["type"]?.jsonPrimitive?.content)
            assertEquals("image", inputs[1].jsonObject["type"]?.jsonPrimitive?.content)
            assertEquals("low", inputs[1].jsonObject["resolution"]?.jsonPrimitive?.content)
            assertEquals("image/png", inputs[1].jsonObject["mime_type"]?.jsonPrimitive?.content)
            val question = bodyJson["questions"]!!.jsonObject["should_participate"]!!.jsonObject
            assertEquals("noul", question["type"]?.jsonPrimitive?.content)
            assertFalse("criteria" in question, "Expected noul question payload to omit criteria")
        }

    @Test
    fun `evaluateChoice supports 24+ options with other fallback and sorts criteria keys alphabetically`() =
        runTest {
            var capturedBody: String? = null
            val labels =
                linkedMapOf<String, String>().apply {
                    put("other", "Does not fit any listed label")
                    for (i in 24 downTo 1) {
                        put("label_${i.toString().padStart(2, '0')}", "Emails about topic $i")
                    }
                }
            assertEquals(25, labels.size)

            val engine =
                MockEngine { request ->
                    capturedBody = request.body.toByteArray().decodeToString()
                    respond(
                        content =
                            """
                            {
                              "model": "gemini-decision-2",
                              "answers": {
                                "email_label": {
                                  "type": "choice",
                                  "choice": "label_07",
                                  "confidence": 0.91,
                                  "probabilities": {
                                    "label_07": 0.91,
                                    "other": 0.05,
                                    "label_01": 0.04
                                  }
                                }
                              }
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }

            val apiClient = GeminiDecisionApiClient(httpClient = GeminiHttpClientFactory.create(engine))
            val result =
                apiClient.evaluateChoice(
                    apiKey = "test-key",
                    request =
                        GeminiDecisionChoiceRequest(
                            input = listOf(GeminiDecisionInputBlock.text("Subject: Invoice #42")),
                            instructions = "Pick the best Gmail label.",
                            criteria = labels,
                            questionKey = "email_label",
                        ),
                )

            val success = assertIs<GeminiDecisionChoiceResult.Success>(result)
            assertEquals("email_label", success.questionKey)
            assertEquals("label_07", success.choice)
            assertEquals(0.91, success.confidence)
            assertEquals(0.91, success.probabilities["label_07"])
            assertEquals(0.05, success.probabilities["other"])

            val bodyJson = json.parseToJsonElement(assertNotNull(capturedBody)).jsonObject
            assertEquals(DEFAULT_DECISION_MODEL, bodyJson["model"]?.jsonPrimitive?.content)
            val questionJson = bodyJson["questions"]!!.jsonObject["email_label"]!!.jsonObject
            assertEquals("choice", questionJson["type"]?.jsonPrimitive?.content)
            val criteriaKeys = questionJson["criteria"]!!.jsonObject.keys.toList()
            assertEquals(labels.keys.sorted(), criteriaKeys)
        }

    @Test
    fun `GeminiDecisionQuestion choice factory validates criteria bounds 2 to 255 and non-blank keys`() {
        assertFailsWith<IllegalArgumentException> {
            GeminiDecisionQuestion.choice("Pick", emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            GeminiDecisionQuestion.choice("Pick", mapOf("only" to "one"))
        }
        val maxValid = (1..255).associate { "k$it" to "desc $it" }
        assertEquals(255, GeminiDecisionQuestion.choice("Pick", maxValid).criteria?.size)
        val tooMany = (1..256).associate { "k$it" to "desc $it" }
        assertFailsWith<IllegalArgumentException> {
            GeminiDecisionQuestion.choice("Pick", tooMany)
        }
        assertFailsWith<IllegalArgumentException> {
            GeminiDecisionQuestion.choice("Pick", mapOf(" " to "blank", "valid" to "ok"))
        }
    }

    @Test
    fun `decide rejects invalid choice criteria and invalid request fields without HTTP call`() =
        runTest {
            var httpCalls = 0
            val engine =
                MockEngine {
                    httpCalls++
                    respond(content = "{}", status = HttpStatusCode.OK)
                }
            val apiClient = GeminiDecisionApiClient(httpClient = GeminiHttpClientFactory.create(engine))
            val validInput = listOf(GeminiDecisionInputBlock.text("hello"))

            val tooFew =
                GeminiDecisionRequest(
                    model = DEFAULT_DECISION_MODEL,
                    input = validInput,
                    questions = mapOf("q" to GeminiDecisionQuestion(type = "choice", instructions = "Pick", criteria = mapOf("a" to "1"))),
                )
            val tooMany =
                GeminiDecisionRequest(
                    model = DEFAULT_DECISION_MODEL,
                    input = validInput,
                    questions =
                        mapOf(
                            "q" to
                                GeminiDecisionQuestion(
                                    type = "choice",
                                    instructions = "Pick",
                                    criteria = (1..256).associate { "k$it" to "v$it" },
                                ),
                        ),
                )
            val nullCriteria =
                GeminiDecisionRequest(
                    model = DEFAULT_DECISION_MODEL,
                    input = validInput,
                    questions = mapOf("q" to GeminiDecisionQuestion(type = "choice", instructions = "Pick", criteria = null)),
                )
            val badType =
                GeminiDecisionRequest(
                    model = DEFAULT_DECISION_MODEL,
                    input = validInput,
                    questions = mapOf("q" to GeminiDecisionQuestion(type = "ranking", instructions = "Rank")),
                )

            assertEquals(
                AiTraceFailureCategory.CONTEXT_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "k", request = tooFew)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.CONTEXT_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "k", request = tooMany)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.CONTEXT_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "k", request = nullCriteria)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.CONTEXT_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "k", request = badType)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.NOT_CONFIGURED,
                assertIs<GeminiDecisionApiResult.Failure>(
                    apiClient.decide(
                        apiKey = "   ",
                        request =
                            GeminiDecisionRequest(
                                model = DEFAULT_DECISION_MODEL,
                                input = validInput,
                                questions = mapOf("q" to GeminiDecisionQuestion.noul("Ok?")),
                            ),
                    ),
                ).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.CONTEXT_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(
                    apiClient.decide(
                        baseUrl = "   ",
                        apiKey = "k",
                        request =
                            GeminiDecisionRequest(
                                model = DEFAULT_DECISION_MODEL,
                                input = validInput,
                                questions = mapOf("q" to GeminiDecisionQuestion.noul("Ok?")),
                            ),
                    ),
                ).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.CONTEXT_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(
                    apiClient.decide(
                        apiKey = "k",
                        request =
                            GeminiDecisionRequest(
                                model = DEFAULT_DECISION_MODEL,
                                input = emptyList(),
                                questions = mapOf("q" to GeminiDecisionQuestion.noul("Ok?")),
                            ),
                    ),
                ).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.CONTEXT_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(
                    apiClient.decide(
                        apiKey = "k",
                        request =
                            GeminiDecisionRequest(
                                model = DEFAULT_DECISION_MODEL,
                                input = validInput,
                                questions = mapOf("q" to GeminiDecisionQuestion.noul("Ok?")),
                            ),
                        timeoutMs = 0L,
                    ),
                ).failureCategory,
            )
            assertEquals(0, httpCalls)
        }

    @Test
    fun `evaluateChoice fails closed on missing answer, unknown choice, and invalid confidence`() =
        runTest {
            var call = 0
            val engine =
                MockEngine {
                    call++
                    val content =
                        when (call) {
                            1 -> """{"answers":{}}"""
                            2 -> """{"answers":{"label":{"type":"choice","choice":"hallucinated","confidence":0.9}}}"""
                            else -> """{"answers":{"label":{"type":"choice","choice":"work"}}}"""
                        }
                    respond(
                        content = content,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }

            val apiClient = GeminiDecisionApiClient(httpClient = GeminiHttpClientFactory.create(engine))
            val req =
                GeminiDecisionChoiceRequest(
                    input = listOf(GeminiDecisionInputBlock.text("msg")),
                    instructions = "Classify",
                    criteria = mapOf("work" to "Work", "other" to "Other"),
                    questionKey = "label",
                )

            assertEquals(
                AiTraceFailureCategory.PARSE_ERROR,
                assertIs<GeminiDecisionChoiceResult.Failure>(apiClient.evaluateChoice(apiKey = "k", request = req)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.PARSE_ERROR,
                assertIs<GeminiDecisionChoiceResult.Failure>(apiClient.evaluateChoice(apiKey = "k", request = req)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.PARSE_ERROR,
                assertIs<GeminiDecisionChoiceResult.Failure>(apiClient.evaluateChoice(apiKey = "k", request = req)).failureCategory,
            )
            assertEquals(3, call)
        }

    @Test
    fun `decide fails closed without caching on timeouts, HTTP 429, 5xx, 4xx, API error, empty body, and malformed JSON`() =
        runTest {
            var call = 0
            val engine =
                MockEngine {
                    call++
                    when (call) {
                        1 -> {
                            throw HttpRequestTimeoutException("https://generativelanguage.googleapis.com/v1beta/decisions", 1_000L)
                        }

                        2 -> {
                            throw SocketTimeoutException("read timed out")
                        }

                        3 -> {
                            withTimeout(0L) {
                                error("unreachable")
                            }
                        }

                        4 -> {
                            respond(
                                content = """{"error":{"code":429,"message":"rate limit"}}""",
                                status = HttpStatusCode.TooManyRequests,
                                headers =
                                    headersOf(
                                        HttpHeaders.ContentType to listOf("application/json"),
                                        HttpHeaders.RetryAfter to listOf("5"),
                                    ),
                            )
                        }

                        5 -> {
                            respondError(
                                status = HttpStatusCode.InternalServerError,
                                content = """{"error":{"code":500,"message":"boom"}}""",
                            )
                        }

                        6 -> {
                            respondError(
                                status = HttpStatusCode.BadRequest,
                                content = """{"error":{"code":400,"message":"bad key secret-value"}}""",
                            )
                        }

                        7 -> {
                            respond(
                                content = """{"error":{"code":400,"message":"api error"}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        }

                        8 -> {
                            respond(
                                content = "   ",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        }

                        9 -> {
                            respond(
                                content = "{not-json",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        }

                        else -> {
                            respond(
                                content = """{"answers":{"q":{"type":"noul","noul":0.8,"confidence":0.8}}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        }
                    }
                }

            val apiClient = GeminiDecisionApiClient(httpClient = GeminiHttpClientFactory.create(engine))
            val req =
                GeminiDecisionRequest(
                    model = DEFAULT_DECISION_MODEL,
                    input = listOf(GeminiDecisionInputBlock.text("msg")),
                    questions = mapOf("q" to GeminiDecisionQuestion.noul("Ok?")),
                )

            assertEquals(
                AiTraceFailureCategory.TIMEOUT,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.TIMEOUT,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.TIMEOUT,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req)).failureCategory,
            )
            val rateLimit = assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req))
            assertEquals(AiTraceFailureCategory.RATE_LIMIT, rateLimit.failureCategory)
            assertEquals(429, rateLimit.httpStatus)
            val serverErr = assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req))
            assertEquals(AiTraceFailureCategory.HTTP_ERROR, serverErr.failureCategory)
            assertEquals(500, serverErr.httpStatus)
            val redactedErr = assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req))
            assertEquals(AiTraceFailureCategory.HTTP_ERROR, redactedErr.failureCategory)
            assertFalse(redactedErr.reason.contains("secret-value"), "Expected API key secret to be redacted from failure reason")
            assertEquals(
                AiTraceFailureCategory.HTTP_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.PARSE_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req)).failureCategory,
            )
            assertEquals(
                AiTraceFailureCategory.PARSE_ERROR,
                assertIs<GeminiDecisionApiResult.Failure>(apiClient.decide(apiKey = "secret-value", request = req)).failureCategory,
            )
            assertIs<GeminiDecisionApiResult.Success>(apiClient.decide(apiKey = "secret-value", request = req))
            assertEquals(10, call)
        }

    @Test
    fun `decide rethrows CancellationException`() =
        runTest {
            val engine =
                MockEngine {
                    throw CancellationException("caller cancelled")
                }
            val apiClient = GeminiDecisionApiClient(httpClient = GeminiHttpClientFactory.create(engine))
            val req =
                GeminiDecisionRequest(
                    model = DEFAULT_DECISION_MODEL,
                    input = listOf(GeminiDecisionInputBlock.text("msg")),
                    questions = mapOf("q" to GeminiDecisionQuestion.noul("Ok?")),
                )

            assertFailsWith<CancellationException> {
                apiClient.decide(apiKey = "k", request = req)
            }
        }
}
