package luna.mcp.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.gmail.GmailMessageParser
import luna.gmail.GmailOAuthConfig
import luna.gmail.GmailOAuthService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Focused coverage for Rule 2 degraded logging on the Gmail plugin's fail-open paths: when a new
 * authorization link cannot be created, the plugin must log a `status=DEGRADED` WARN carrying the
 * underlying exception instead of swallowing it silently.
 */
class GmailPluginDegradedLoggingTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var harness: GmailMcpHarness
    private val ownerAuth = McpAuthContext(clientId = "client-1", ownerId = GMAIL_MCP_TEST_OWNER)

    @BeforeEach
    fun setUp() {
        harness = GmailMcpHarness(tempDir)
    }

    @AfterEach
    fun tearDown() {
        harness.close()
    }

    @Test
    fun `authorization link creation failure logs a DEGRADED warning carrying the cause`() =
        runTest {
            val failingOAuthService =
                GmailOAuthService(
                    repository = harness.repository,
                    tokenCipher = harness.tokenCipher,
                    config =
                        GmailOAuthConfig(
                            clientId = "test-client-id",
                            clientSecret = "test-client-secret",
                            tokenEncryptionKey = GMAIL_MCP_TEST_TOKEN_ENCRYPTION_KEY,
                            publicBaseUrl = GMAIL_MCP_TEST_PUBLIC_BASE_URL,
                        ),
                    httpClient = HttpClient(harness.googleStub.engine()),
                    clock = failingClock,
                )
            val plugin =
                GmailPlugin(
                    gmailService = harness.service,
                    gmailOAuthService = failingOAuthService,
                    messageParser = GmailMessageParser(),
                )
            val handler = McpProtocolHandler(plugins = listOf(plugin))

            val logger = LoggerFactory.getLogger(GmailPlugin::class.java) as ch.qos.logback.classic.Logger
            val appender = ListAppender<ILoggingEvent>()
            appender.start()
            logger.addAppender(appender)
            val output =
                try {
                    callTool(handler, ownerAuth, GmailPlugin.TOOL_SEARCH_MESSAGES, buildJsonObject { put("query", "is:unread") })
                } finally {
                    logger.detachAppender(appender)
                }

            assertTrue(output.isError, "An unbound owner with failing link creation must receive an error result, got: ${output.text}")
            assertTrue(
                appender.list.any {
                    it.level == Level.WARN &&
                        it.formattedMessage.contains("status=DEGRADED") &&
                        it.throwableProxy?.message?.contains("clock failure injected") == true
                },
                "authorization link creation failure must log a status=DEGRADED warning carrying the cause, got: ${appender.list.map { it.formattedMessage }}",
            )
        }

    private val failingClock =
        object : Clock() {
            override fun instant(): Instant = throw IllegalStateException("clock failure injected")

            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = this
        }

    private data class ToolCallOutput(
        val text: String,
        val isError: Boolean,
    )

    private suspend fun callTool(
        handler: McpProtocolHandler,
        auth: McpAuthContext,
        toolName: String,
        arguments: JsonObject,
    ): ToolCallOutput {
        val requestBody =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 99)
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", toolName)
                        put("arguments", arguments)
                    },
                )
            }.toString()
        val raw = handler.handle(requestBody, auth)!!
        val result = Json.parseToJsonElement(raw).jsonObject["result"]!!.jsonObject
        val text =
            result["content"]!!
                .jsonArray
                .first()
                .jsonObject["text"]!!
                .jsonPrimitive.content
        val isError = result["isError"]?.jsonPrimitive?.boolean ?: false
        return ToolCallOutput(text = text, isError = isError)
    }
}
