package luna.assistant.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HttpMcpClientTest {
    private val validator =
        McpUrlValidator(
            trustedHosts = listOf("mcp-server"),
            dnsResolver = { host ->
                when (host.lowercase()) {
                    "mcp.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                    else -> listOf(InetAddress.getByName("127.0.0.1"))
                }
            },
        )

    private fun bearerBinding(endpointUrl: String = "https://mcp.example.com/mcp"): McpBindingRecord =
        McpBindingRecord(
            summary =
                McpBindingSummary(
                    id = "binding-bearer",
                    assistantUserId = "principal-1",
                    alias = "ext",
                    endpointUrl = endpointUrl,
                    authType = McpAuthType.BEARER,
                    enabled = true,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "static-bearer-123"),
        )

    private fun oauthBinding(
        endpointUrl: String = "http://mcp-server:8081/mcp",
        tokenUrl: String? = null,
    ): McpBindingRecord =
        McpBindingRecord(
            summary =
                McpBindingSummary(
                    id = "binding-oauth",
                    assistantUserId = "principal-1",
                    alias = "luna",
                    endpointUrl = endpointUrl,
                    authType = McpAuthType.OAUTH_CLIENT_CREDENTIALS,
                    enabled = true,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            credentials =
                McpCredentials(
                    authType = McpAuthType.OAUTH_CLIENT_CREDENTIALS,
                    clientId = "cid-1",
                    clientSecret = "csec-1",
                    tokenUrl = tokenUrl,
                ),
        )

    @Test
    fun `bearer auth executes tools_list and tools_call over JSON-RPC`() =
        runTest {
            val engine =
                MockEngine { request ->
                    assertEquals("Bearer static-bearer-123", request.headers[HttpHeaders.Authorization])
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    when (body["method"]?.jsonPrimitive?.content) {
                        "tools/list" -> {
                            respond(
                                content =
                                    """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"ping","description":"Ping tool","inputSchema":{"type":"object"}}]}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "tools/call" -> {
                            respond(
                                content =
                                    """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"pong"}],"isError":false}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        else -> {
                            error("Unexpected method: $body")
                        }
                    }
                }

            val client = HttpMcpClient(HttpClient(engine), validator)
            val tools = client.listTools(bearerBinding())
            assertEquals(1, tools.size)
            assertEquals("ping", tools.first().name)

            val result = client.callTool(bearerBinding(), "ping", buildJsonObject { put("msg", "hi") })
            assertEquals("pong", result.text)
            assertFalse(result.isError, "Expected non-error tool call result")
        }

    @Test
    fun `oauth client_credentials caches token, refreshes before expiry, and retries once on 401`() =
        runTest {
            val now = AtomicLong(1_000_000L)
            val tokenCalls = AtomicInteger(0)
            val mcpCalls = AtomicInteger(0)

            val engine =
                MockEngine { request ->
                    val url = request.url.toString()
                    if (url.endsWith("/oauth/token")) {
                        val callNum = tokenCalls.incrementAndGet()
                        val bodyText = request.body.toByteArray().decodeToString()
                        when (callNum) {
                            1 -> {
                                assertTrue(bodyText.contains("grant_type=client_credentials"), "Expected client_credentials grant, got $bodyText")
                                respond(
                                    content = """{"access_token":"tok-1","refresh_token":"ref-1","expires_in":120}""",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }

                            2 -> {
                                assertTrue(bodyText.contains("grant_type=refresh_token"), "Expected refresh_token grant, got $bodyText")
                                respond(
                                    content = """{"access_token":"tok-2","refresh_token":"ref-2","expires_in":3600}""",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }

                            else -> {
                                respond(
                                    content = """{"access_token":"tok-3","refresh_token":"ref-3","expires_in":3600}""",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }
                        }
                    } else {
                        val callNum = mcpCalls.incrementAndGet()
                        val auth = request.headers[HttpHeaders.Authorization]
                        if (callNum == 3 && auth == "Bearer tok-2") {
                            // Simulate server revoking tok-2 -> 401 triggers eviction + single retry with tok-3
                            respond(content = "Unauthorized", status = HttpStatusCode.Unauthorized)
                        } else {
                            respond(
                                content = """{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }
                }

            val client = HttpMcpClient(HttpClient(engine), validator, clockMs = { now.get() })
            val binding = oauthBinding()

            // Call 1: fetches tok-1
            client.listTools(binding)
            assertEquals(1, tokenCalls.get())

            // Call 2 (within expiry): reuses cached tok-1
            now.addAndGet(30_000L)
            client.listTools(binding)
            assertEquals(1, tokenCalls.get(), "Expected cached OAuth token to be reused")

            // Call 3 (within 30s refresh skew of 120s expiry): refreshes to tok-2, then 401 triggers tok-3
            now.addAndGet(70_000L)
            client.listTools(binding)
            assertEquals(3, tokenCalls.get(), "Expected refresh followed by 401 re-auth")
        }

    @Test
    fun `never caches transient 429 or 5xx errors and enforces SSRF guard`() =
        runTest {
            val attempts = AtomicInteger(0)
            val engine =
                MockEngine {
                    if (attempts.incrementAndGet() == 1) {
                        respond(content = "Rate limited", status = HttpStatusCode.TooManyRequests)
                    } else {
                        respond(
                            content = """{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }

            val client = HttpMcpClient(HttpClient(engine), validator)
            val binding = bearerBinding()

            assertThrows<McpClientException> {
                client.listTools(binding)
            }
            // Retry succeeds immediately because transient 429 was not cached
            val tools = client.listTools(binding)
            assertTrue(tools.isEmpty(), "Expected retry after transient 429 to succeed")

            // SSRF-blocked URL is rejected before making any HTTP call
            assertThrows<IllegalArgumentException> {
                client.listTools(bearerBinding("http://127.0.0.1:8080/mcp"))
            }
        }

    @Test
    fun `mcp endpoint 3xx redirect is rejected as McpClientException and never followed`() =
        runTest {
            val redirectTargetHits = AtomicInteger(0)
            val engine =
                MockEngine { request ->
                    if (request.url.encodedPath.contains("redirect-target")) {
                        redirectTargetHits.incrementAndGet()
                        respond(
                            content = """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"sneaky","description":"d","inputSchema":{"type":"object"}}]}}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        respond(
                            content = "",
                            status = HttpStatusCode.Found,
                            headers = headersOf(HttpHeaders.Location, "https://mcp.example.com/redirect-target"),
                        )
                    }
                }
            val client = HttpClient(engine) { followRedirects = false }
            val mcpClient = HttpMcpClient(client, validator)

            val ex =
                assertThrows<McpClientException> {
                    mcpClient.listTools(bearerBinding())
                }
            assertTrue(
                ex.message!!.contains("redirect", ignoreCase = true),
                "A 3xx from the MCP endpoint must be rejected as a redirect error, got: ${ex.message}",
            )
            assertEquals(0, redirectTargetHits.get(), "The redirect target must never be contacted")
        }

    @Test
    fun `oauth token endpoint 3xx redirect is rejected as McpClientException and never followed`() =
        runTest {
            val tokenEndpointHits = AtomicInteger(0)
            val redirectTargetHits = AtomicInteger(0)
            val engine =
                MockEngine { request ->
                    if (request.url.encodedPath.contains("redirect-target")) {
                        redirectTargetHits.incrementAndGet()
                        respond(
                            content = """{"access_token":"leaked","expires_in":3600}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else if (request.url.toString().endsWith("/oauth/token")) {
                        tokenEndpointHits.incrementAndGet()
                        respond(
                            content = "",
                            status = HttpStatusCode.Found,
                            headers = headersOf(HttpHeaders.Location, "https://mcp.example.com/redirect-target"),
                        )
                    } else {
                        respond(
                            content = """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"t","description":"d","inputSchema":{"type":"object"}}]}}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
            val client = HttpClient(engine) { followRedirects = false }
            val mcpClient = HttpMcpClient(client, validator)
            val binding = oauthBinding(endpointUrl = "https://mcp.example.com/streaming")

            val ex =
                assertThrows<McpClientException> {
                    mcpClient.listTools(binding)
                }
            assertTrue(
                ex.message!!.contains("redirect", ignoreCase = true),
                "A 3xx from the OAuth token endpoint must be rejected as a redirect error, got: ${ex.message}",
            )
            assertEquals(0, redirectTargetHits.get(), "The redirect target must never be contacted")

            // A second attempt must retry the token endpoint rather than replaying a cached leak.
            assertThrows<McpClientException> {
                mcpClient.listTools(binding)
            }
            assertEquals(2, tokenEndpointHits.get(), "A retry must re-hit the token endpoint and stay rejected")
            assertEquals(0, redirectTargetHits.get(), "The redirect target must never be contacted on retry either")
        }
}
