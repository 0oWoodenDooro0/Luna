package luna.gemini

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeminiDecisionApiClientDegradedLoggingTest {
    @Test
    fun `decide logs WARN status=DEGRADED with redacted cause when error response body read fails`() =
        runTest {
            val (result, logs) =
                captureDecisionClientLogs {
                    val apiClient =
                        createFailingBodyClient(
                            status = HttpStatusCode.InternalServerError,
                            bodyFailure = { IOException("truncated upstream error for secret-api-key") },
                        )
                    apiClient.decide(apiKey = "secret-api-key", request = sampleNoulRequest())
                }

            val failure = assertIs<GeminiDecisionApiResult.Failure>(result)
            assertEquals(AiTraceFailureCategory.HTTP_ERROR, failure.failureCategory)
            assertEquals(500, failure.httpStatus)
            assertNull(failure.rawBody)

            val degradedLogs = logs.filter { it.level == Level.WARN && it.formattedMessage.contains("status=DEGRADED") }
            assertEquals(1, degradedLogs.size, "Expected one WARN status=DEGRADED log, got: ${logs.map { it.formattedMessage }}")
            val logMessage = degradedLogs.single().formattedMessage
            assertTrue(logMessage.contains("httpStatus=500"), "Expected httpStatus=500 in log: $logMessage")
            assertTrue(logMessage.contains("cause=IOException"), "Expected exception type in log: $logMessage")
            assertTrue(logMessage.contains("truncated upstream error"), "Expected failure detail in log: $logMessage")
            assertFalse(logMessage.contains("secret-api-key"), "Expected API key to be redacted from log: $logMessage")
            assertTrue(logMessage.contains("***"), "Expected redaction mask in log: $logMessage")
        }

    @Test
    fun `decide logs WARN status=DEGRADED and fails closed as PARSE_ERROR when HTTP 200 body read throws without message`() =
        runTest {
            val (result, logs) =
                captureDecisionClientLogs {
                    val apiClient =
                        createFailingBodyClient(
                            status = HttpStatusCode.OK,
                            bodyFailure = { IllegalStateException() },
                        )
                    apiClient.decide(apiKey = "k", request = sampleNoulRequest())
                }

            val failure = assertIs<GeminiDecisionApiResult.Failure>(result)
            assertEquals(AiTraceFailureCategory.PARSE_ERROR, failure.failureCategory)
            assertEquals(200, failure.httpStatus)
            assertNull(failure.rawBody)

            val degradedLogs = logs.filter { it.level == Level.WARN && it.formattedMessage.contains("status=DEGRADED") }
            assertEquals(1, degradedLogs.size, "Expected one WARN status=DEGRADED log, got: ${logs.map { it.formattedMessage }}")
            val logMessage = degradedLogs.single().formattedMessage
            assertTrue(logMessage.contains("httpStatus=200"), "Expected httpStatus=200 in log: $logMessage")
            assertTrue(logMessage.contains("cause=IllegalStateException"), "Expected exception type in log: $logMessage")
            assertTrue(logMessage.contains("err=no message"), "Expected fallback err detail in log: $logMessage")
        }

    @Test
    fun `decide rethrows CancellationException from response body read without logging status=DEGRADED`() =
        runTest {
            val (_, logs) =
                captureDecisionClientLogs {
                    val apiClient =
                        createFailingBodyClient(
                            status = HttpStatusCode.OK,
                            bodyFailure = { CancellationException("cancelled mid-body") },
                        )
                    assertFailsWith<CancellationException> {
                        apiClient.decide(apiKey = "k", request = sampleNoulRequest())
                    }
                }

            assertTrue(
                logs.none { it.formattedMessage.contains("status=DEGRADED") },
                "CancellationException must not emit status=DEGRADED warning, got: ${logs.map { it.formattedMessage }}",
            )
        }

    private fun sampleNoulRequest(): GeminiDecisionRequest =
        GeminiDecisionRequest(
            model = DEFAULT_DECISION_MODEL,
            input = listOf(GeminiDecisionInputBlock.text("msg")),
            questions = mapOf("q" to GeminiDecisionQuestion.noul("Ok?")),
        )

    private fun createFailingBodyClient(
        status: HttpStatusCode,
        bodyFailure: () -> Throwable,
    ): GeminiDecisionApiClient {
        val engine =
            MockEngine {
                respond(
                    content = """{"answers":{}}""",
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        val failingBodyClient =
            HttpClient(engine).apply {
                responsePipeline.intercept(HttpResponsePipeline.Transform) {
                    throw bodyFailure()
                }
            }
        return GeminiDecisionApiClient(httpClient = failingBodyClient)
    }

    private suspend fun <T> captureDecisionClientLogs(block: suspend () -> T): Pair<T, List<ILoggingEvent>> {
        val clientLogger = LoggerFactory.getLogger(GeminiDecisionApiClient::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        clientLogger.addAppender(appender)
        return try {
            val result = block()
            result to appender.list.toList()
        } finally {
            clientLogger.detachAppender(appender)
        }
    }
}
