package luna.preview

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.event.Event
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import luna.config.EnvReader
import luna.core.Command
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SocialPreviewPluginTest {
    private fun createTestDb(): Database =
        Database.connect(
            "jdbc:h2:mem:social_preview_test_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
            driver = "org.h2.Driver",
        )

    private fun createMockKord(eventsFlow: MutableSharedFlow<Event>): Kord =
        mockk<Kord>(relaxed = true) {
            every { coroutineContext } returns EmptyCoroutineContext
            every { events } returns eventsFlow
        }

    @Test
    fun `initialize creates guild preview settings table in database`() =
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

            val plugin = SocialPreviewPlugin()
            plugin.initialize(context)

            assertNotNull(plugin.settingsStorage)
            assertNotNull(plugin.previewCommand)
            assertNotNull(plugin.previewService, "initialize should expose the preview service")
            assertEquals("preview", plugin.previewCommand?.name)

            // Verify table was initialized in DB by querying and updating through storage and exposed
            val guildId = "guild_test_123"
            assertTrue(plugin.settingsStorage!!.isGuildEnabled(guildId))
            plugin.settingsStorage!!.setGuildEnabled(guildId, false)
            assertEquals(false, plugin.settingsStorage!!.isGuildEnabled(guildId))

            sqlite.read {
                val rows = GuildPreviewSettingsTable.selectAll().toList()
                assertEquals(1, rows.size)
                assertEquals(guildId, rows.first()[GuildPreviewSettingsTable.guildId])
                assertEquals(false, rows.first()[GuildPreviewSettingsTable.enabled])
            }
        }

    @Test
    fun `initialize persists settings via context sqlite runtime`() =
        runTest {
            val runtimeDb = createTestDb()
            val sqlite = SqliteRuntime.fromDatabase(runtimeDb)
            val eventsFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventsFlow)

            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                )

            val plugin = SocialPreviewPlugin()
            plugin.initialize(context)

            val guildId = "guild_sqlite_boundary"
            plugin.settingsStorage!!.setGuildEnabled(guildId, false)

            val persistedCount =
                sqlite.read {
                    GuildPreviewSettingsTable.selectAll().toList().size
                }
            assertEquals(1, persistedCount)
        }

    @Test
    fun `initialize registers and routes preview slash command through interactionRouter without duplicate kord interaction listener`() =
        runTest {
            val db = createTestDb()
            val eventsFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventsFlow)
            val router = InteractionRouter()
            val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

            val mockCommand =
                mockk<Command>(relaxed = true) {
                    every { name } returns "preview"
                }

            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = SqliteRuntime.fromDatabase(db),
                    interactionRouter = router,
                    pluginScope = pluginScope,
                )

            val plugin = SocialPreviewPlugin(commandFactory = { mockCommand })
            plugin.initialize(context)

            assertEquals(mockCommand, plugin.previewCommand)
            coVerify(exactly = 1) { mockCommand.register(mockKord) }

            val interaction =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "preview"
                    every { user.id } returns Snowflake(123456789L)
                }

            assertTrue(
                router.dispatchSlashCommand(interaction),
                "preview slash command should route through InteractionRouter",
            )
            coVerify(exactly = 1) { mockCommand.handle(interaction) }

            // Only the MessageCreateEvent listener should subscribe to kord.events, and cancelling pluginScope cancels it.
            assertEquals(1, eventsFlow.subscriptionCount.value)
            pluginScope.cancel()
            assertEquals(0, eventsFlow.subscriptionCount.value)
        }

    @Test
    fun `initialize ignores slash command interaction with different command root name`() =
        runTest {
            val db = createTestDb()
            val eventsFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventsFlow)
            val router = InteractionRouter()
            val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

            val mockCommand =
                mockk<Command>(relaxed = true) {
                    every { name } returns "preview"
                }

            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = SqliteRuntime.fromDatabase(db),
                    interactionRouter = router,
                    pluginScope = pluginScope,
                )

            val plugin = SocialPreviewPlugin(commandFactory = { mockCommand })
            plugin.initialize(context)

            val otherInteraction =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "shorten"
                }

            assertFalse(
                router.dispatchSlashCommand(otherInteraction),
                "Unrelated slash command should not match SocialPreviewPlugin route",
            )
            coVerify(exactly = 0) { mockCommand.handle(any()) }
            pluginScope.cancel()
        }

    @Test
    fun `initialize resolves youtubeApiKey from YOUTUBE_API_KEY and ignores missing blank or legacy alias values`() =
        runTest {
            val cases =
                listOf(
                    Triple("valid key", EnvReader.of("YOUTUBE_API_KEY" to "test-youtube-api-key"), "test-youtube-api-key"),
                    Triple("missing key", EnvReader.of(), null),
                    Triple(
                        "blank and legacy alias keys",
                        EnvReader.of(
                            "YOUTUBE_API_KEY" to "   ",
                            "youtube.apiKey" to "legacy-1",
                            "youtube.api_key" to "legacy-2",
                            "social_preview.youtubeApiKey" to "legacy-3",
                        ),
                        null,
                    ),
                )

            for ((label, env, expectedApiKey) in cases) {
                val db = createTestDb()
                val eventsFlow = MutableSharedFlow<Event>()
                val mockKord = createMockKord(eventsFlow)
                val context =
                    DefaultPluginContext(
                        kord = mockKord,
                        routing = mockk(relaxed = true),
                        sqlite = SqliteRuntime.fromDatabase(db),
                        env = env,
                    )

                val plugin = SocialPreviewPlugin()
                plugin.initialize(context)

                assertEquals(expectedApiKey, plugin.youtubeApiKey, "Unexpected youtubeApiKey for case: $label")
                assertNotNull(plugin.linkEnricher, "linkEnricher should be initialized for case: $label")
                assertSame(context.linkEnricher, plugin.linkEnricher, "Plugin must adopt the host context enricher for case: $label")
                assertNull(plugin.peekClient, "Production path must not construct its own SocialPeekClient for case: $label")
            }
        }
}
