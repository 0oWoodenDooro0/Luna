package luna.assistant.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import kotlinx.serialization.json.buildJsonObject
import luna.assistant.db.AssistantDatabase
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpAuthType
import luna.assistant.mcp.McpBindingRecord
import luna.assistant.mcp.McpBindingSummary
import luna.assistant.mcp.McpCredentials
import luna.assistant.mcp.McpDiscoveredTool
import luna.assistant.mcp.McpToolNamespace
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.AssistantMemoryToolHandler
import luna.assistant.memory.SqliteConversationRepository
import luna.assistant.memory.SqlitePersonalMemoryStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AssistantToolDispatcherTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `buildScheduledTools strips GmailPlugin batch warning and filters nested-alias destructive tools`() {
        val gmailPluginFile =
            File("mcp-server/src/main/kotlin/luna/mcp/server/GmailPlugin.kt").takeIf { it.isFile }
                ?: File("../mcp-server/src/main/kotlin/luna/mcp/server/GmailPlugin.kt").takeIf { it.isFile }
        assertNotNull(gmailPluginFile, "GmailPlugin.kt must be locatable to verify BATCH_CONFIRMATION_WARNING parity")
        val warningMatch =
            Regex("""const\s+val\s+BATCH_CONFIRMATION_WARNING\s*=\s*"([^"]+)"""")
                .find(gmailPluginFile.readText())
        val batchConfirmationWarning =
            assertNotNull(warningMatch, "GmailPlugin.BATCH_CONFIRMATION_WARNING must be parseable").groupValues[1]

        val dbPath = tempDir.resolve("dispatcher-${System.nanoTime()}.db").toString()
        AssistantDatabase.connect(dbPath = dbPath).use { db ->
            val dispatcher =
                AssistantToolDispatcher(
                    memoryToolHandler =
                        AssistantMemoryToolHandler(
                            memoryStore = SqlitePersonalMemoryStore(db),
                            conversationRepository = SqliteConversationRepository(db.sqlite),
                        ),
                    httpMcpClient =
                        HttpMcpClient(
                            httpClient = HttpClient(MockEngine { respondOk("{}") }),
                            urlValidator = McpUrlValidator(trustedHosts = listOf("mcp.internal")),
                        ),
                    scheduleToolHandler = null,
                )

            val binding =
                McpBindingRecord(
                    summary =
                        McpBindingSummary(
                            id = "b1",
                            assistantUserId = "u1",
                            alias = "a__b",
                            endpointUrl = "https://mcp.internal/mcp",
                            authType = McpAuthType.BEARER,
                            enabled = true,
                            createdAt = 1L,
                            updatedAt = 1L,
                        ),
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
                )
            val catalog =
                McpToolNamespace.buildCatalog(
                    bindings = listOf(binding),
                    toolsByAlias =
                        mapOf(
                            "a__b" to
                                listOf(
                                    McpDiscoveredTool(
                                        name = "gmail_modify_labels",
                                        description = "Add or remove labels. $batchConfirmationWarning",
                                        inputSchema = buildJsonObject {},
                                    ),
                                    McpDiscoveredTool(
                                        name = "gmail_archive",
                                        description = "Reversibly archive messages. $batchConfirmationWarning",
                                        inputSchema = buildJsonObject {},
                                    ),
                                    McpDiscoveredTool(
                                        name = "gmail_trash",
                                        description = "Move messages to Trash. $batchConfirmationWarning",
                                        inputSchema = buildJsonObject {},
                                    ),
                                ),
                        ),
                )

            val interactiveTools = dispatcher.buildInteractiveTools(catalog)
            val scheduledTools = dispatcher.buildScheduledTools(catalog)

            val interactiveModify = interactiveTools.first { it.name == "mcp__a__b__gmail_modify_labels" }
            val scheduledModify = scheduledTools.first { it.name == "mcp__a__b__gmail_modify_labels" }
            val scheduledArchive = scheduledTools.first { it.name == "mcp__a__b__gmail_archive" }

            assertTrue(
                interactiveModify.description.orEmpty().contains(batchConfirmationWarning),
                "Interactive declarations must preserve GmailPlugin.BATCH_CONFIRMATION_WARNING",
            )
            assertFalse(
                scheduledModify.description.orEmpty().contains(batchConfirmationWarning),
                "Scheduled declarations must strip GmailPlugin.BATCH_CONFIRMATION_WARNING from gmail_modify_labels",
            )
            assertTrue(
                scheduledModify.description.orEmpty().contains("Add or remove labels."),
                "Scheduled declarations must preserve core tool description",
            )
            assertFalse(
                scheduledArchive.description.orEmpty().contains(batchConfirmationWarning),
                "Scheduled declarations must strip GmailPlugin.BATCH_CONFIRMATION_WARNING from gmail_archive",
            )
            assertTrue(
                interactiveTools.any { it.name == "mcp__a__b__gmail_trash" },
                "Interactive declarations may still include gmail_trash",
            )
            assertFalse(
                scheduledTools.any { it.name == "mcp__a__b__gmail_trash" },
                "Scheduled declarations must filter destructive tool via originalToolName even with nested __ alias",
            )
            assertFalse(
                scheduledTools.any { it.name == "memory_forget" },
                "Scheduled declarations must filter memory_forget",
            )
        }
    }
}
