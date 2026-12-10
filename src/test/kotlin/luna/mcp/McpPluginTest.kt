package luna.mcp

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.event.Event
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import luna.config.EnvReader
import luna.core.Command
import luna.mcp.data.McpWebhookRecord
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class McpPluginTest {
    private fun createTestDb(): Database =
        Database.connect(
            "jdbc:h2:mem:mcp_plugin_test_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
            driver = "org.h2.Driver",
        )

    private fun createMockKord(eventsFlow: MutableSharedFlow<Event>): Kord =
        mockk<Kord>(relaxed = true) {
            every { coroutineContext } returns EmptyCoroutineContext
            every { events } returns eventsFlow
        }

    @Test
    fun `initialize creates mcp tables in database`() =
        runTest {
            val db = createTestDb()
            val sqlite = SqliteRuntime.fromDatabase(db)
            val eventsFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventsFlow)

            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                )

            val plugin = McpPlugin()
            plugin.initialize(context)

            assertNotNull(plugin.clientRepository)
            assertNotNull(plugin.webhookRepository)
            assertEquals(sqlite, plugin.clientRepository!!.sqlite)
            assertEquals(sqlite, plugin.webhookRepository!!.sqlite)
            assertNotNull(plugin.clientCommand)
            assertEquals("mcp", plugin.clientCommand?.name)

            val webhookRecord =
                McpWebhookRecord(
                    id = "wh-1",
                    clientId = "cli-1",
                    tag = "general",
                    webhookUrl = "https://discord.com/api/webhooks/123/abc",
                    channelId = "channel-test",
                    guildId = "guild-test",
                    isAutoProvisioned = true,
                    createdAt = System.currentTimeMillis(),
                )
            plugin.webhookRepository!!.addWebhook(webhookRecord)

            val stored = plugin.webhookRepository!!.findByClientAndTag("cli-1", "general")
            assertNotNull(stored)
            assertEquals("wh-1", stored.id)
            assertEquals("general", stored.tag)
            assertEquals(1, plugin.webhookRepository!!.getAllWebhooks().size)
        }

    @Test
    fun `initialize registers mcp command on kord and routes through interactionRouter`() =
        runTest {
            val db = createTestDb()
            val eventsFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventsFlow)
            val router = InteractionRouter()

            val mockClientCommand =
                mockk<Command>(relaxed = true) {
                    every { name } returns "mcp"
                }

            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = SqliteRuntime.fromDatabase(db),
                    interactionRouter = router,
                )

            val plugin = McpPlugin(clientCommandFactory = { _, _, _ -> mockClientCommand })
            plugin.initialize(context)

            assertNotNull(plugin.clientRepository)
            assertNotNull(plugin.webhookRepository)
            assertEquals(mockClientCommand, plugin.clientCommand)
            coVerify(exactly = 1) { mockClientCommand.register(mockKord) }
            assertEquals(0, eventsFlow.subscriptionCount.value)

            val interaction =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "mcp"
                    every { user.id } returns Snowflake(456789123L)
                }

            assertTrue(
                router.dispatchSlashCommand(interaction),
                "mcp slash command should route through InteractionRouter",
            )

            coVerify(exactly = 1) { mockClientCommand.handle(interaction) }
        }

    @Test
    fun `initialize ignores slash command interaction with different command root name`() =
        runTest {
            val db = createTestDb()
            val eventsFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventsFlow)
            val router = InteractionRouter()

            val mockClientCommand =
                mockk<Command>(relaxed = true) {
                    every { name } returns "mcp"
                }

            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = SqliteRuntime.fromDatabase(db),
                    interactionRouter = router,
                )

            val plugin = McpPlugin(clientCommandFactory = { _, _, _ -> mockClientCommand })
            plugin.initialize(context)

            val otherInteraction =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "preview"
                }

            assertFalse(
                router.dispatchSlashCommand(otherInteraction),
                "Unrelated slash command should not match McpPlugin route",
            )

            coVerify(exactly = 0) { mockClientCommand.handle(any()) }
        }

    @Test
    fun `initialize reads MCP_PUBLIC_BASE_URL from EnvReader and falls back to default when unset or blank`() =
        runTest {
            val db = createTestDb()
            val mockKord = createMockKord(MutableSharedFlow())
            var capturedBaseUrl: String? = null

            val configuredPlugin =
                McpPlugin(clientCommandFactory = { _, _, baseUrl ->
                    capturedBaseUrl = baseUrl
                    mockk<Command>(relaxed = true) {
                        every { name } returns "mcp"
                    }
                })
            configuredPlugin.initialize(
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = SqliteRuntime.fromDatabase(db),
                    env = EnvReader.of("MCP_PUBLIC_BASE_URL" to "  https://mcp.example.com  "),
                ),
            )
            assertEquals("https://mcp.example.com", capturedBaseUrl)

            val blankPlugin =
                McpPlugin(clientCommandFactory = { _, _, baseUrl ->
                    capturedBaseUrl = baseUrl
                    mockk<Command>(relaxed = true) {
                        every { name } returns "mcp"
                    }
                })
            blankPlugin.initialize(
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = SqliteRuntime.fromDatabase(db),
                    env = EnvReader.of("MCP_PUBLIC_BASE_URL" to "   "),
                ),
            )
            assertEquals(McpClientCommand.DEFAULT_PUBLIC_BASE_URL, capturedBaseUrl)
        }
}
