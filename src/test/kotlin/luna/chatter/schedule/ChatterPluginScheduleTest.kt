package luna.chatter.schedule

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.event.Event
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.chatter.ChatterPlugin
import luna.config.EnvReader
import luna.core.LunaHost
import luna.core.ai.GeminiHttpClientFactory
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ChatterPluginScheduleTest {
    @TempDir
    lateinit var tempDir: Path

    private val openedRuntimes = mutableListOf<SqliteRuntime>()

    @AfterEach
    fun tearDown() {
        openedRuntimes.forEach { it.close() }
        openedRuntimes.clear()
    }

    private fun openSqlite(fileName: String): SqliteRuntime =
        LunaHost
            .initSqliteRuntime(
                dbPath = tempDir.resolve(fileName).toString(),
                vecExtensionPath = tempDir.resolve("missing-vec0.so").toString(),
            ).also { openedRuntimes += it }

    private fun mockScheduleInteractionResponse(): String {
        val scheduleJson =
            """
            {
              "summary": "Deterministic test schedule",
              "blocks": [
                {
                  "startMinute": 0,
                  "endMinute": 480,
                  "activityTitle": "Sleep",
                  "activityDetail": "Rest overnight",
                  "statusText": "Sleeping",
                  "availability": "SLEEPING"
                },
                {
                  "startMinute": 480,
                  "endMinute": 1440,
                  "activityTitle": "Chatting",
                  "activityDetail": "Available in channel",
                  "statusText": "Available",
                  "availability": "AVAILABLE"
                }
              ]
            }
            """.trimIndent()
        return buildJsonObject {
            put("id", "int-plugin-schedule-test")
            put("status", "completed")
            put(
                "steps",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "model_output")
                            put(
                                "content",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", scheduleJson)
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }.toString()
    }

    @Test
    fun `ChatterPlugin initializes and starts DailyScheduleCoordinator when schedule is enabled`() =
        runTest {
            val sqlite = openSqlite("plugin-schedule-enabled.db")
            val interceptedRequestUrl = CompletableDeferred<String>()
            val mockEngine =
                MockEngine { request ->
                    interceptedRequestUrl.complete(request.url.toString())
                    respond(
                        content = mockScheduleInteractionResponse(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }

            val plugin =
                ChatterPlugin(
                    httpClientFactory = { GeminiHttpClientFactory.create(engine = mockEngine) },
                )
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    env =
                        EnvReader.of(
                            mapOf(
                                "GEMINI_API_KEY" to "test-key",
                                "CHATTER_ENABLED" to "true",
                                "CHATTER_SCHEDULE_ENABLED" to "true",
                            ),
                        ),
                )

            try {
                plugin.initialize(context)

                val coordinator = assertNotNull(plugin.scheduleCoordinator, "Expected scheduleCoordinator to be initialized")
                assertTrue(coordinator.isEnabled(), "Coordinator should be enabled when CHATTER_SCHEDULE_ENABLED=true")
                assertSame(coordinator, plugin.service?.scheduleProvider)
                assertNotNull(plugin.service?.scheduleStore)

                val requestUrl =
                    withContext(Dispatchers.Default) {
                        withTimeout(5.seconds) {
                            interceptedRequestUrl.await()
                        }
                    }
                assertTrue(
                    requestUrl.contains("/v1beta/interactions"),
                    "Expected DailyScheduleCoordinator startup to route schedule generation through injected HttpClient, got: $requestUrl",
                )

                plugin.shutdown()
                assertNull(plugin.scheduleCoordinator)
            } finally {
                plugin.shutdown()
                context.pluginScope.cancel()
            }
        }

    @Test
    fun `ChatterPlugin degrades fail-open with WARN log when DailyScheduleStore initialization fails`() =
        runTest {
            val pluginLogger = LoggerFactory.getLogger(ChatterPlugin::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            pluginLogger.addAppender(appender)

            val plugin =
                ChatterPlugin(
                    httpClientFactory = {
                        GeminiHttpClientFactory.create(
                            engine = MockEngine { error("Unexpected outbound HTTP call in DailyScheduleStore fail-open test") },
                        )
                    },
                )
            val failingSqlite = SqliteRuntime.fromDatabase(mockk(relaxed = true))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = failingSqlite,
                    env =
                        EnvReader.of(
                            mapOf(
                                "GEMINI_API_KEY" to "test-key",
                                "CHATTER_ENABLED" to "true",
                                "CHATTER_SCHEDULE_ENABLED" to "true",
                            ),
                        ),
                )

            try {
                plugin.initialize(context)

                assertNull(plugin.scheduleCoordinator)
                assertNotNull(plugin.service)
                assertTrue(
                    appender.list.any { event ->
                        event.level == Level.WARN && event.formattedMessage.contains("DailyScheduleCoordinator")
                    },
                    "Expected observable WARN log when DailyScheduleCoordinator initialization fails",
                )
            } finally {
                plugin.shutdown()
                context.pluginScope.cancel()
                pluginLogger.detachAppender(appender)
            }
        }

    @Test
    fun `ChatterPlugin registers ScheduleCommand even when CHATTER_SCHEDULE_ENABLED is false and clears on shutdown`() =
        runTest {
            val sqlite = openSqlite("plugin-schedule-cmd.db")

            val plugin = ChatterPlugin()
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    env =
                        EnvReader.of(
                            mapOf(
                                "GEMINI_API_KEY" to "test-key",
                                "CHATTER_ENABLED" to "true",
                                "CHATTER_SCHEDULE_ENABLED" to "false",
                            ),
                        ),
                )

            try {
                plugin.initialize(context)

                assertNull(plugin.scheduleCoordinator)
                val scheduleCommand = assertNotNull(plugin.scheduleCommand, "Expected scheduleCommand to be initialized")
                assertEquals("schedule", scheduleCommand.name)

                plugin.shutdown()
                assertNull(plugin.scheduleCommand)
            } finally {
                plugin.shutdown()
                context.pluginScope.cancel()
            }
        }

    @Test
    fun `ChatterPlugin wires kordSelfIdProvider into ChatterGenerator`() =
        runTest {
            val sqlite = openSqlite("plugin-self-id.db")

            val kord =
                mockk<Kord>(relaxed = true).apply {
                    every { selfId } returns Snowflake(999123456UL)
                }
            val plugin = ChatterPlugin()
            val context =
                DefaultPluginContext(
                    kord = kord,
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    env =
                        EnvReader.of(
                            mapOf(
                                "GEMINI_API_KEY" to "test-key",
                                "CHATTER_ENABLED" to "true",
                                "CHATTER_SCHEDULE_ENABLED" to "false",
                            ),
                        ),
                )

            try {
                plugin.initialize(context)

                assertNull(plugin.scheduleCoordinator)
                val generator = assertNotNull(plugin.chatterGenerator, "Expected chatterGenerator to be initialized")
                assertEquals("999123456", generator.kordSelfIdProvider())
            } finally {
                plugin.shutdown()
                context.pluginScope.cancel()
            }
        }

    @Test
    fun `ChatterPlugin routes schedule and memory slash commands through interactionRouter and binds listeners to pluginScope`() =
        runTest {
            val sqlite = openSqlite("plugin-seams.db")

            val eventsFlow = MutableSharedFlow<Event>()
            val kordJob = Job()
            val kord =
                mockk<Kord>(relaxed = true).apply {
                    every { events } returns eventsFlow
                    every { coroutineContext } returns Dispatchers.Unconfined + kordJob
                }
            val router = InteractionRouter()
            val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

            val plugin = ChatterPlugin()
            val context =
                DefaultPluginContext(
                    kord = kord,
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    env =
                        EnvReader.of(
                            mapOf(
                                "GEMINI_API_KEY" to "test-key",
                                "CHATTER_ENABLED" to "true",
                                "CHATTER_SCHEDULE_ENABLED" to "false",
                            ),
                        ),
                    interactionRouter = router,
                    pluginScope = pluginScope,
                )

            try {
                plugin.initialize(context)
                assertNull(plugin.scheduleCoordinator)

                val scheduleIx =
                    mockk<ChatInputCommandInteraction>(relaxed = true) {
                        every { command.rootName } returns "schedule"
                    }
                val memoryIx =
                    mockk<ChatInputCommandInteraction>(relaxed = true) {
                        every { command.rootName } returns "memory"
                    }
                val otherIx =
                    mockk<ChatInputCommandInteraction>(relaxed = true) {
                        every { command.rootName } returns "other"
                    }

                assertTrue(
                    router.dispatchSlashCommand(scheduleIx),
                    "schedule command should route through InteractionRouter",
                )
                assertTrue(
                    router.dispatchSlashCommand(memoryIx),
                    "memory command should route through InteractionRouter",
                )
                assertFalse(
                    router.dispatchSlashCommand(otherIx),
                    "Unrelated command should not match ChatterPlugin routes",
                )

                // Cancelling pluginScope must cancel all Kord event listeners registered by ChatterPlugin
                assertTrue(eventsFlow.subscriptionCount.value > 0, "Expected active Kord event listeners before pluginScope cancel")
                pluginScope.cancel()
                assertEquals(0, eventsFlow.subscriptionCount.value)
            } finally {
                plugin.shutdown()
                pluginScope.cancel()
                kordJob.cancel()
            }
        }
}
