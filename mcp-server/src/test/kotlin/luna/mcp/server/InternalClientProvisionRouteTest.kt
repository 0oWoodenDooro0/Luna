package luna.mcp.server

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import luna.ledger.LedgerDatabase
import luna.ledger.LedgerRepository
import luna.ledger.LedgerService
import luna.mcp.data.McpClientRecord
import luna.mcp.data.McpClientRepository
import luna.mcp.data.McpDatabase
import luna.mcp.data.McpWebhookRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InternalClientProvisionRouteTest {
    @TempDir
    lateinit var tempDir: Path

    private val provisionSecret = "internal-provision-secret-0123456789abcdef"

    @Test
    fun `returns 404 when internal provision secret is not configured`() =
        testApplication {
            val mcpSqlite = McpDatabase.connect(tempDir.resolve("mcp-disabled.db").toString())
            val webhookRepo = McpWebhookRepository(mcpSqlite)
            val clientRepo = McpClientRepository(mcpSqlite)
            val broadcaster = DiscordWebhookBroadcaster(webhookRepo)
            try {
                application {
                    mcpServerModule(
                        broadcaster = broadcaster,
                        clientRepository = clientRepo,
                        internalProvisionSecret = "",
                    )
                }

                val response =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U111"}""")
                    }
                assertEquals(HttpStatusCode.NotFound, response.status)
            } finally {
                mcpSqlite.shutdown()
            }
        }

    @Test
    fun `rejects missing or invalid bearer secret with 401`() =
        testApplication {
            val mcpSqlite = McpDatabase.connect(tempDir.resolve("mcp-auth.db").toString())
            val webhookRepo = McpWebhookRepository(mcpSqlite)
            val clientRepo = McpClientRepository(mcpSqlite)
            val broadcaster = DiscordWebhookBroadcaster(webhookRepo)
            try {
                application {
                    mcpServerModule(
                        broadcaster = broadcaster,
                        clientRepository = clientRepo,
                        internalProvisionSecret = provisionSecret,
                    )
                }

                val missing =
                    client.post("/internal/clients/provision") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U111"}""")
                    }
                assertEquals(HttpStatusCode.Unauthorized, missing.status)

                val wrong =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer wrong-secret-0123456789abcdef0123456789")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U111"}""")
                    }
                assertEquals(HttpStatusCode.Unauthorized, wrong.status)
            } finally {
                mcpSqlite.shutdown()
            }
        }

    @Test
    fun `provisions isolated per-user oauth client that immediately accesses LedgerPlugin tools`() =
        testApplication {
            val mcpSqlite = McpDatabase.connect(tempDir.resolve("mcp-ledger.db").toString())
            val ledgerSqlite = LedgerDatabase.connect(tempDir.resolve("ledger.db").toString())
            val webhookRepo = McpWebhookRepository(mcpSqlite)
            val clientRepo = McpClientRepository(mcpSqlite)
            val broadcaster = DiscordWebhookBroadcaster(webhookRepo)
            val ledgerService = LedgerService(LedgerRepository(ledgerSqlite))
            try {
                application {
                    mcpServerModule(
                        broadcaster = broadcaster,
                        clientRepository = clientRepo,
                        plugins = listOf(DiscordWebhookPlugin(broadcaster, webhookRepo), LedgerPlugin(ledgerService)),
                        internalProvisionSecret = provisionSecret,
                    )
                }

                // Provision User A
                val provA =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U11111111111111111111111111111111"}""")
                    }
                assertEquals(HttpStatusCode.Created, provA.status)
                assertEquals("no-store", provA.headers[HttpHeaders.CacheControl])
                val jsonA = Json.parseToJsonElement(provA.bodyAsText()).jsonObject
                val clientIdA = jsonA["client_id"]?.jsonPrimitive?.content.orEmpty()
                val secretA = jsonA["client_secret"]?.jsonPrimitive?.content.orEmpty()
                assertTrue(clientIdA.isNotBlank() && secretA.isNotBlank(), "Provisioning must return non-blank client_id and client_secret")
                assertEquals("line:U11111111111111111111111111111111", jsonA["user_id"]?.jsonPrimitive?.content)
                assertTrue(jsonA["created"]?.jsonPrimitive?.boolean == true, "First provisioning must report created=true")

                // Exchange OAuth client_credentials token for User A
                val tokenRespA =
                    client.post("/oauth/token") {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody("grant_type=client_credentials&client_id=$clientIdA&client_secret=$secretA")
                    }
                assertEquals(HttpStatusCode.OK, tokenRespA.status)
                val accessTokenA =
                    Json
                        .parseToJsonElement(tokenRespA.bodyAsText())
                        .jsonObject["access_token"]
                        ?.jsonPrimitive
                        ?.content
                assertNotNull(accessTokenA)

                // List MCP tools for User A -> Ledger tools must be visible
                val toolsRespA =
                    client.post("/mcp") {
                        header(HttpHeaders.Authorization, "Bearer $accessTokenA")
                        contentType(ContentType.Application.Json)
                        setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
                    }
                assertEquals(HttpStatusCode.OK, toolsRespA.status)
                val toolNamesA =
                    Json
                        .parseToJsonElement(toolsRespA.bodyAsText())
                        .jsonObject["result"]!!
                        .jsonObject["tools"]!!
                        .jsonArray
                        .map { it.jsonObject["name"]!!.jsonPrimitive.content }
                        .toSet()
                assertTrue(LedgerPlugin.TOOL_ADD_ENTRY in toolNamesA, "Provisioned LINE user must see ledger_add_entry")
                assertTrue(LedgerPlugin.TOOL_LIST_ENTRIES in toolNamesA, "Provisioned LINE user must see ledger_list_entries")

                // Record breakfast 60 TWD for User A
                val addRespA =
                    client.post("/mcp") {
                        header(HttpHeaders.Authorization, "Bearer $accessTokenA")
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"ledger_add_entry","arguments":{"type":"expense","amount":"60","category":"food","payment_method":"現金","note":"早餐"}}}""",
                        )
                    }
                assertEquals(HttpStatusCode.OK, addRespA.status)
                assertTrue(addRespA.bodyAsText().contains("60"), "Ledger add response must confirm recorded 60 amount")

                // Provision User B -> must see zero entries from User A
                val provB =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U22222222222222222222222222222222"}""")
                    }
                assertEquals(HttpStatusCode.Created, provB.status)
                val jsonB = Json.parseToJsonElement(provB.bodyAsText()).jsonObject
                val tokenRespB =
                    client.post("/oauth/token") {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody(
                            "grant_type=client_credentials&client_id=${jsonB["client_id"]!!.jsonPrimitive.content}" +
                                "&client_secret=${jsonB["client_secret"]!!.jsonPrimitive.content}",
                        )
                    }
                val accessTokenB =
                    Json
                        .parseToJsonElement(tokenRespB.bodyAsText())
                        .jsonObject["access_token"]!!
                        .jsonPrimitive
                        .content

                val listRespB =
                    client.post("/mcp") {
                        header(HttpHeaders.Authorization, "Bearer $accessTokenB")
                        contentType(ContentType.Application.Json)
                        setBody("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"ledger_list_entries","arguments":{}}}""")
                    }
                assertEquals(HttpStatusCode.OK, listRespB.status)
                assertFalse(listRespB.bodyAsText().contains("早餐"), "User B must never see User A's ledger entries")
            } finally {
                ledgerSqlite.shutdown()
                mcpSqlite.shutdown()
            }
        }

    @Test
    fun `rotates secret idempotently for auto-provisioned client and refuses to overwrite manual client`() =
        testApplication {
            val mcpSqlite = McpDatabase.connect(tempDir.resolve("mcp-idemp.db").toString())
            val webhookRepo = McpWebhookRepository(mcpSqlite)
            val clientRepo = McpClientRepository(mcpSqlite)
            val broadcaster = DiscordWebhookBroadcaster(webhookRepo)
            try {
                // Seed a manually managed client
                val manualSalt = "manual-salt"
                val manualSecret = "manual-secret-value"
                clientRepo.createClient(
                    McpClientRecord(
                        clientId = "luna_cli_manual",
                        userId = "line:U-manual",
                        clientName = "my-custom-cli-client",
                        secretHash = McpOAuthSecurity.hashSecret(manualSecret, manualSalt),
                        secretSalt = manualSalt,
                        createdAt = 1_000L,
                        updatedAt = 1_000L,
                    ),
                )

                application {
                    mcpServerModule(
                        broadcaster = broadcaster,
                        clientRepository = clientRepo,
                        internalProvisionSecret = provisionSecret,
                    )
                }

                // Manual client must return 409 Conflict without touching its secret
                val conflict =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U-manual"}""")
                    }
                assertEquals(HttpStatusCode.Conflict, conflict.status)
                val manualToken =
                    client.post("/oauth/token") {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody("grant_type=client_credentials&client_id=luna_cli_manual&client_secret=$manualSecret")
                    }
                assertEquals(HttpStatusCode.OK, manualToken.status, "Manual client secret must remain untouched")

                // Auto-provisioned client rotates cleanly on repeat call
                val first =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U-auto"}""")
                    }
                assertEquals(HttpStatusCode.Created, first.status)
                val firstJson = Json.parseToJsonElement(first.bodyAsText()).jsonObject
                val cid = firstJson["client_id"]!!.jsonPrimitive.content
                val firstSecret = firstJson["client_secret"]!!.jsonPrimitive.content

                val second =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"line:U-auto"}""")
                    }
                assertEquals(HttpStatusCode.OK, second.status)
                val secondJson = Json.parseToJsonElement(second.bodyAsText()).jsonObject
                assertEquals(cid, secondJson["client_id"]!!.jsonPrimitive.content)
                assertFalse(secondJson["created"]!!.jsonPrimitive.boolean, "Repeat provisioning must report created=false")
                val secondSecret = secondJson["client_secret"]!!.jsonPrimitive.content
                assertNotEquals(firstSecret, secondSecret)

                val oldTok =
                    client.post("/oauth/token") {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody("grant_type=client_credentials&client_id=$cid&client_secret=$firstSecret")
                    }
                assertEquals(HttpStatusCode.Unauthorized, oldTok.status)

                val newTok =
                    client.post("/oauth/token") {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody("grant_type=client_credentials&client_id=$cid&client_secret=$secondSecret")
                    }
                assertEquals(HttpStatusCode.OK, newTok.status)
            } finally {
                mcpSqlite.shutdown()
            }
        }

    @Test
    fun `rejects invalid userId and malformed payloads with 400`() =
        testApplication {
            val mcpSqlite = McpDatabase.connect(tempDir.resolve("mcp-bad.db").toString())
            val webhookRepo = McpWebhookRepository(mcpSqlite)
            val clientRepo = McpClientRepository(mcpSqlite)
            val broadcaster = DiscordWebhookBroadcaster(webhookRepo)
            try {
                application {
                    mcpServerModule(
                        broadcaster = broadcaster,
                        clientRepository = clientRepo,
                        internalProvisionSecret = provisionSecret,
                    )
                }

                val blank =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"   "}""")
                    }
                assertEquals(HttpStatusCode.BadRequest, blank.status)

                val tooLong =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("""{"userId":"${"a".repeat(129)}"}""")
                    }
                assertEquals(HttpStatusCode.BadRequest, tooLong.status)

                val malformed =
                    client.post("/internal/clients/provision") {
                        header(HttpHeaders.Authorization, "Bearer $provisionSecret")
                        contentType(ContentType.Application.Json)
                        setBody("{not-json")
                    }
                assertEquals(HttpStatusCode.BadRequest, malformed.status)
            } finally {
                mcpSqlite.shutdown()
            }
        }
}
