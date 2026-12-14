package luna.core

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.DeferredEphemeralMessageInteractionResponseBehavior
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.rest.service.InteractionService
import dev.kord.rest.service.RestClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import luna.config.ConfigValidationException
import luna.core.ai.AiAttemptOutcome
import luna.core.ai.AiAttemptStage
import luna.core.ai.AiTraceDiscordContext
import luna.core.ai.AiTracePipeline
import luna.core.ai.AiTraceTrigger
import luna.core.ai.NoOpAiTraceRecorder
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext
import luna.plugin.PluginLoader
import luna.plugin.PluginStateStorage
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LunaHostTest {
    @Test
    fun testLunaHostBootstrap() =
        runTest {
            val testSqlite =
                SqliteRuntime.fromDatabase(
                    Database.connect(
                        "jdbc:h2:mem:luna_host_bootstrap_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                        driver = "org.h2.Driver",
                    ),
                )
            PluginStateStorage(testSqlite).setEnabled("test-plugin", enabled = true)
            val mockKord = mockk<Kord>(relaxed = true)
            val events = mutableListOf<String>()

            val testPlugin =
                object : LunaPlugin {
                    override val name: String = "test-plugin"

                    override suspend fun initialize(context: PluginContext) {
                        events.add("init")
                        assertNotNull(context.kord)
                        assertNotNull(context.routing)
                        assertNotNull(context.sqlite)
                    }

                    override suspend fun start() {
                        events.add("start")
                    }

                    override suspend fun shutdown() {
                        events.add("shutdown")
                    }
                }

            val loader = PluginLoader(plugins = listOf(testPlugin))
            val host =
                LunaHost(
                    customConfig =
                        mapOf(
                            "PORT" to 8080,
                            "DISCORD_TOKEN" to "dummy_token",
                            "DISCORD_CLIENT_ID" to "dummy_client_id",
                            "DISCORD_CLIENT_SECRET" to "dummy_client_secret",
                        ),
                    customSqliteRuntime = testSqlite,
                    pluginLoader = loader,
                    kordFactory = { mockKord },
                )

            val context = host.start(loginKord = false)
            assertNotNull(context)
            assertEquals(listOf("init", "start"), events)
            assertNotNull(host.server)
            assertNotNull(host.kord)

            host.shutdown()
            assertEquals(listOf("init", "start", "shutdown"), events)
        }

    @Test
    fun testConfigLoading() {
        val config = LunaHost.loadConfig()
        assertNotNull(config)
        // application.yml is no longer loaded in host bootstrap
        assertFalse(config.containsKey("curtly.baseUrl"), "Host bootstrap must not load application.yml keys")
    }

    @Test
    fun `LunaHost wires JsonlAiTraceRecorder into PluginContext and drains on shutdown`(
        @TempDir tempDir: Path,
    ) = runTest {
        val testSqlite = mockk<SqliteRuntime>(relaxed = true)
        val mockKord = mockk<Kord>(relaxed = true)
        val traceDir = tempDir.resolve("ai-traces")

        val host =
            LunaHost(
                customConfig =
                    mapOf(
                        "PORT" to 18081,
                        "DISCORD_TOKEN" to "dummy_token",
                        "DISCORD_CLIENT_ID" to "dummy_client_id",
                        "DISCORD_CLIENT_SECRET" to "dummy_client_secret",
                        "AI_TRACE_ENABLED" to "true",
                        "AI_TRACE_DIR" to traceDir.toString(),
                    ),
                customSqliteRuntime = testSqlite,
                pluginLoader = PluginLoader(plugins = emptyList()),
                kordFactory = { mockKord },
            )

        val context = host.start(loginKord = false)
        assertTrue(context.aiTraceRecorder.isEnabled())

        val session =
            context.aiTraceRecorder.startSession(
                pipeline = AiTracePipeline.SUMMARY,
                trigger = AiTraceTrigger.REACTION,
                discord = AiTraceDiscordContext(guildId = "g", channelId = "c", messageId = "m", authorId = "a"),
            )
        session.recordAttempt(stage = AiAttemptStage.SUMMARY_GENERATE, parsedOutcome = AiAttemptOutcome.SUCCESS)
        session.complete("Host wired output")
        session.finish()

        host.shutdown()

        val files = Files.list(traceDir).use { it.toList() }
        assertEquals(1, files.size, "Host shutdown must flush trace file to AI_TRACE_DIR")
        val lines = Files.readAllLines(files.first())
        assertEquals(1, lines.size)
        assertTrue(lines.first().contains("Host wired output"))
    }

    @Test
    fun `LunaHost uses NoOpAiTraceRecorder when AI_TRACE_ENABLED is false`() =
        runTest {
            val testSqlite = mockk<SqliteRuntime>(relaxed = true)
            val mockKord = mockk<Kord>(relaxed = true)

            val host =
                LunaHost(
                    customConfig =
                        mapOf(
                            "PORT" to 18082,
                            "DISCORD_TOKEN" to "dummy_token",
                            "DISCORD_CLIENT_ID" to "dummy_client_id",
                            "DISCORD_CLIENT_SECRET" to "dummy_client_secret",
                            "AI_TRACE_ENABLED" to "false",
                        ),
                    customSqliteRuntime = testSqlite,
                    pluginLoader = PluginLoader(plugins = emptyList()),
                    kordFactory = { mockKord },
                )

            val context = host.start(loginKord = false)
            assertFalse(context.aiTraceRecorder.isEnabled(), "AI trace recorder must be disabled when AI_TRACE_ENABLED=false")
            assertEquals(NoOpAiTraceRecorder, context.aiTraceRecorder)
            host.shutdown()
        }

    @Test
    fun `LunaHost wires host-level plugin command on InteractionRouter and fails fast on invalid admin IDs`() =
        runTest {
            val badSqlite = mockk<SqliteRuntime>(relaxed = true)
            val ex =
                org.junit.jupiter.api.assertThrows<ConfigValidationException> {
                    LunaHost(
                        customConfig =
                            mapOf(
                                "PORT" to 18083,
                                "DISCORD_TOKEN" to "dummy_token",
                                "DISCORD_CLIENT_ID" to "dummy_client_id",
                                "DISCORD_CLIENT_SECRET" to "dummy_client_secret",
                                "LUNA_ADMIN_DISCORD_USER_IDS" to "not-a-snowflake",
                            ),
                        customSqliteRuntime = badSqlite,
                        pluginLoader = PluginLoader(plugins = emptyList()),
                    )
                }
            assertTrue(
                ex.message.orEmpty().contains("LUNA_ADMIN_DISCORD_USER_IDS"),
                "Invalid admin ID must fail fast naming LUNA_ADMIN_DISCORD_USER_IDS: ${ex.message}",
            )

            val testSqlite =
                SqliteRuntime.fromDatabase(
                    Database.connect(
                        "jdbc:h2:mem:luna_host_plugin_cmd_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                        driver = "org.h2.Driver",
                    ),
                )
            var initialized = false
            val samplePlugin =
                object : LunaPlugin {
                    override val name: String = "toggle-target"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }
            val mockKord = mockk<Kord>(relaxed = true)
            val operatorId = Snowflake(555555555555555555uL)
            val host =
                LunaHost(
                    customConfig =
                        mapOf(
                            "PORT" to 18084,
                            "DISCORD_TOKEN" to "dummy_token",
                            "DISCORD_CLIENT_ID" to "dummy_client_id",
                            "DISCORD_CLIENT_SECRET" to "dummy_client_secret",
                            "LUNA_ADMIN_DISCORD_USER_IDS" to operatorId.toString(),
                        ),
                    customSqliteRuntime = testSqlite,
                    pluginLoader = PluginLoader(plugins = listOf(samplePlugin)),
                    kordFactory = { mockKord },
                )

            try {
                val context = host.start(loginKord = false)
                assertFalse(initialized, "Plugin must start disabled before operator enables it via /plugin")

                val mockInteractionService = mockk<InteractionService>(relaxed = true)
                val mockRest = mockk<RestClient>(relaxed = true) { every { interaction } returns mockInteractionService }
                val responseKord = mockk<Kord>(relaxed = true) { every { rest } returns mockRest }
                val mockResponse =
                    mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true) {
                        every { kord } returns responseKord
                        every { applicationId } returns Snowflake(999uL)
                        every { token } returns "tok"
                    }
                val mockSubCommand =
                    mockk<SubCommand>(relaxed = true) {
                        every { rootName } returns "plugin"
                        every { name } returns "toggle"
                        every { strings } returns mapOf("plugin" to "toggle-target")
                        every { booleans } returns mapOf("enabled" to true)
                    }
                val interaction =
                    mockk<ChatInputCommandInteraction>(relaxed = true) {
                        every { user.id } returns operatorId
                        every { command } returns mockSubCommand
                        coEvery { deferEphemeralResponse() } returns mockResponse
                    }

                assertTrue(
                    context.interactionRouter.dispatchSlashCommand(interaction),
                    "LunaHost must register host-level /plugin command on InteractionRouter",
                )
                assertTrue(initialized, "Host-wired /plugin toggle must initialize target plugin at runtime")
                assertTrue(
                    host.pluginStateStorage.isEnabled("toggle-target"),
                    "Host-wired /plugin toggle must persist state in SQLite",
                )
            } finally {
                host.shutdown()
            }
        }
}
