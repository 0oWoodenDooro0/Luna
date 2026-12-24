package luna.assistant

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.config.AssistantConfig
import luna.assistant.line.LineEventDispatcher
import luna.assistant.line.LineWebhookEvent
import luna.assistant.schedule.ActiveScheduleCapExceededException
import luna.assistant.schedule.ScheduleContent
import luna.assistant.schedule.ScheduleOwner
import luna.assistant.schedule.ScheduleRule
import luna.assistant.schedule.ScheduleSpec
import luna.assistant.schedule.ScheduleToolResult
import luna.assistant.schedule.ScheduledPromptDraft
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalTime
import java.time.ZoneId
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssistantServerTest {
    private val testSecret = "test-line-channel-secret"
    private val testMasterKey = "0123456789abcdef0123456789abcdef"

    private fun buildConfig(tempDir: Path): AssistantConfig =
        AssistantConfig(
            port = 8082,
            dbPath = tempDir.resolve("assistant-test.db").toString(),
            masterKey = testMasterKey,
            lineChannelSecret = testSecret,
            lineChannelAccessToken = "test-line-access-token",
            geminiApiKey = "test-gemini-api-key",
            trustedMcpHosts = listOf("mcp-server"),
        )

    private fun sign(body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(testSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(body.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `health endpoint returns ok JSON and removed magic link bind route returns not found`(
        @TempDir tempDir: Path,
    ) = testApplication {
        val runtime = AssistantBootstrap.build(buildConfig(tempDir))
        try {
            application {
                assistantServerModule(
                    lineSignatureVerifier = runtime.lineSignatureVerifier,
                    lineEventDispatcher = LineEventDispatcher { },
                )
            }

            val healthResp = client.get("/health")
            assertEquals(HttpStatusCode.OK, healthResp.status, "GET /health should return 200 OK")
            val json = Json.parseToJsonElement(healthResp.bodyAsText()).jsonObject
            assertEquals("ok", json["status"]?.jsonPrimitive?.content, "Health status should be 'ok'")
            assertEquals("assistant", json["service"]?.jsonPrimitive?.content, "Health service should be 'assistant'")

            val bindResp = client.get("/bind/non-existent-token")
            assertEquals(HttpStatusCode.NotFound, bindResp.status, "Removed Magic Link bind route must return 404 Not Found")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `webhook route enforces signature and dispatches verified LINE events`(
        @TempDir tempDir: Path,
    ) = testApplication {
        val runtime = AssistantBootstrap.build(buildConfig(tempDir))
        val captured = mutableListOf<LineWebhookEvent>()
        try {
            application {
                assistantServerModule(
                    lineSignatureVerifier = runtime.lineSignatureVerifier,
                    lineEventDispatcher = LineEventDispatcher { captured += it },
                )
            }

            val payload =
                """
                {
                  "events": [
                    {
                      "type": "message",
                      "replyToken": "reply-tok-1",
                      "timestamp": 1700000000000,
                      "source": { "type": "user", "userId": "U1234567890abcdef1234567890abcdef" },
                      "message": { "id": "msg-1", "type": "text", "text": "hello" }
                    }
                  ]
                }
                """.trimIndent()

            val rejected =
                client.post("/webhook/line") {
                    contentType(ContentType.Application.Json)
                    header("X-Line-Signature", "bad-signature")
                    setBody(payload)
                }
            assertEquals(HttpStatusCode.Unauthorized, rejected.status, "Invalid signature must return 401")
            assertTrue(captured.isEmpty(), "Rejected webhook must not dispatch events")

            val accepted =
                client.post("/webhook/line") {
                    contentType(ContentType.Application.Json)
                    header("X-Line-Signature", sign(payload))
                    setBody(payload)
                }
            assertEquals(HttpStatusCode.OK, accepted.status, "Valid signed webhook must return 200 OK")
            assertEquals(1, captured.size, "Valid webhook should dispatch exactly one event")
            assertEquals("hello", captured.first().message?.text, "Dispatched event should preserve message text")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `bootstrap wires scheduleToolHandler manual trigger to scheduledPromptRunner lifecycle`(
        @TempDir tempDir: Path,
    ) = runTest {
        val runtime = AssistantBootstrap.build(buildConfig(tempDir), startScheduler = false)
        val owner = ScheduleOwner("user-1", "line", "U123")
        val created =
            runtime.scheduledPromptRepository.create(
                ScheduledPromptDraft(
                    owner = owner,
                    content = ScheduleContent("早安", "早安提醒"),
                    rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(8, 0)), ZoneId.of("Asia/Taipei")),
                ),
            )

        val openResult =
            runtime.scheduleToolHandler.execute(
                toolName = "schedule_run_now",
                arguments = buildJsonObject { put("schedule_id", created.id) },
                owner = owner,
            )
        assertTrue(openResult is ScheduleToolResult.Success, "Open runtime must queue manual runs, got $openResult")
        assertEquals(
            true,
            (openResult as ScheduleToolResult.Success).payload["queued"]?.jsonPrimitive?.booleanOrNull,
            "Open runtime manual run must report queued=true",
        )

        runtime.close()

        val closedResult =
            runtime.scheduleToolHandler.execute(
                toolName = "schedule_run_now",
                arguments = buildJsonObject { put("schedule_id", created.id) },
                owner = owner,
            )
        assertTrue(closedResult is ScheduleToolResult.Failure, "Closed runtime must reject manual runs, got $closedResult")
    }

    @Test
    fun `shutdownServer invokes server stop and closes runtime cleanly`(
        @TempDir tempDir: Path,
    ) {
        val runtime = AssistantBootstrap.build(buildConfig(tempDir))
        assertTrue(runtime.scheduledPromptRunner.isRunning, "AssistantBootstrap.build must start scheduledPromptRunner by default")
        var stopped = false
        AssistantBootstrap.shutdownServer(
            stopServer = { stopped = true },
            runtime = runtime,
        )
        assertTrue(stopped, "shutdownServer should invoke the HTTP server stop callback")
        assertFalse(runtime.scheduledPromptRunner.isRunning, "runtime.close() must stop scheduledPromptRunner cleanly")
    }

    @Test
    fun `bootstrap wires scheduledPromptRepository with configured cap and respects startScheduler flag`(
        @TempDir tempDir: Path,
    ) = runTest {
        val config = buildConfig(tempDir).copy(maxScheduledPrompts = 1, schedulerPollIntervalSeconds = 60)
        val runtime = AssistantBootstrap.build(config, startScheduler = false)
        try {
            assertFalse(
                runtime.scheduledPromptRunner.isRunning,
                "scheduledPromptRunner must stay stopped when startScheduler is false",
            )
            val draft =
                ScheduledPromptDraft(
                    owner = ScheduleOwner("user-1", "line", "U123"),
                    content = ScheduleContent("早安", "早安提醒"),
                    rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(8, 0)), ZoneId.of("Asia/Taipei")),
                )
            val created = runtime.scheduledPromptRepository.create(draft)
            assertEquals("早安", created.content.title, "Repository should persist created scheduled prompt")
            assertThrows<ActiveScheduleCapExceededException> {
                runtime.scheduledPromptRepository.create(draft.copy(content = ScheduleContent("午安", "午安提醒")))
            }
        } finally {
            runtime.close()
        }
    }
}
