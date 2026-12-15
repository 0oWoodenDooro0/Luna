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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import luna.assistant.config.AssistantConfig
import luna.assistant.line.LineEventDispatcher
import luna.assistant.line.LineWebhookEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AssistantServerTest {
    private val testSecret = "test-line-channel-secret"
    private val testMasterKey = "0123456789abcdef0123456789abcdef"

    private fun buildConfig(tempDir: Path): AssistantConfig =
        AssistantConfig(
            port = 8082,
            dbPath = tempDir.resolve("assistant-test.db").toString(),
            publicBaseUrl = "https://assistant.example.com",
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
    fun `health endpoint returns ok JSON and bind route returns gone for invalid token`(
        @TempDir tempDir: Path,
    ) = testApplication {
        val runtime = AssistantBootstrap.build(buildConfig(tempDir))
        try {
            application {
                assistantServerModule(
                    mcpBindingRepository = runtime.mcpBindingRepository,
                    mcpUrlValidator = runtime.mcpUrlValidator,
                    httpMcpClient = runtime.httpMcpClient,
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
            assertEquals(HttpStatusCode.Gone, bindResp.status, "Unknown Magic Link token should return 410 Gone")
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
                    mcpBindingRepository = runtime.mcpBindingRepository,
                    mcpUrlValidator = runtime.mcpUrlValidator,
                    httpMcpClient = runtime.httpMcpClient,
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
    fun `shutdownServer invokes server stop and closes runtime cleanly`(
        @TempDir tempDir: Path,
    ) {
        val runtime = AssistantBootstrap.build(buildConfig(tempDir))
        var stopped = false
        AssistantBootstrap.shutdownServer(
            stopServer = { stopped = true },
            runtime = runtime,
        )
        assertTrue(stopped, "shutdownServer should invoke the HTTP server stop callback")
    }
}
