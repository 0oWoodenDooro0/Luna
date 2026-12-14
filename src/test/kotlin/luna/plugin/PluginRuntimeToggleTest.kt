package luna.plugin

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.kord.core.Kord
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import luna.config.EnvReader
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class PluginRuntimeToggleTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `plugins default to disabled ignoring legacy env flags and persist runtime toggles across restart`() =
        runTest {
            val dbPath = tempDir.resolve("toggle-persist.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val events = mutableListOf<String>()
                val scopes = mutableListOf<CoroutineScope>()
                val removedDiscordCommands = mutableListOf<Set<String>>()
                val disabledNotices = mutableListOf<Pair<String, String>>()

                val router =
                    InteractionRouter(
                        disabledCommandResponder = { ix, pluginName ->
                            disabledNotices.add(ix.command.rootName to pluginName)
                        },
                    )
                val pluginA =
                    object : LunaPlugin {
                        override val name: String = "alpha"

                        override suspend fun initialize(context: PluginContext) {
                            events.add("init-alpha")
                            scopes.add(context.pluginScope)
                            context.pluginScope.launch { delay(60_000) }
                            context.interactionRouter.registerSlashCommand("alpha-cmd") {
                                events.add("cmd-alpha")
                            }
                        }

                        override suspend fun start() {
                            events.add("start-alpha")
                        }

                        override suspend fun shutdown() {
                            events.add("shutdown-alpha")
                        }
                    }
                val pluginB =
                    object : LunaPlugin {
                        override val name: String = "beta"

                        override suspend fun initialize(context: PluginContext) {
                            events.add("init-beta")
                            context.interactionRouter.registerSlashCommand("beta-cmd") {
                                events.add("cmd-beta")
                            }
                        }

                        override suspend fun start() {
                            events.add("start-beta")
                        }

                        override suspend fun shutdown() {
                            events.add("shutdown-beta")
                        }
                    }

                val context =
                    DefaultPluginContext(
                        kord = mockk(relaxed = true),
                        routing = mockk(relaxed = true),
                        sqlite = runtime,
                        // Legacy env flags must have zero effect
                        env = EnvReader.of("PLUGINS_ALPHA_ENABLED" to "true", "PLUGINS_BETA_ENABLED" to "true"),
                        interactionRouter = router,
                    )

                val loader =
                    PluginLoader(
                        plugins = listOf(pluginA, pluginB),
                        slashCommandRemover = { _, commands -> removedDiscordCommands.add(commands) },
                    )
                loader.initializePlugins(context)
                loader.startPlugins()

                assertEquals(emptyList(), events, "All plugins must start disabled when SQLite has no rows")
                assertEquals(emptyList(), loader.plugins)
                assertEquals(2, loader.discoveredPlugins.size)

                // Enable alpha at runtime
                val enableAlpha = loader.setPluginEnabled("alpha", enabled = true, updatedBy = "111")
                val enabledChanged = assertIs<PluginToggleResult.Changed>(enableAlpha)
                assertFalse(enabledChanged.alreadyInState, "First enable must mark alreadyInState=false")
                assertTrue(enabledChanged.status.enabled, "Status must be enabled")
                assertEquals("111", enabledChanged.status.updatedBy)
                assertEquals(listOf("init-alpha", "start-alpha"), events)
                assertTrue(scopes.first().isActive, "Alpha scope must be active")

                // Idempotent re-enable does not re-initialize
                val repeatEnable = loader.setPluginEnabled("alpha", enabled = true, updatedBy = "111")
                val repeatChanged = assertIs<PluginToggleResult.Changed>(repeatEnable)
                assertTrue(repeatChanged.alreadyInState, "Repeat enable must be idempotent")
                assertEquals(listOf("init-alpha", "start-alpha"), events)

                // Enable beta too
                assertIs<PluginToggleResult.Changed>(loader.setPluginEnabled("beta", enabled = true, updatedBy = "111"))

                val alphaIx = mockk<ChatInputCommandInteraction>(relaxed = true)
                every { alphaIx.command.rootName } returns "alpha-cmd"
                val betaIx = mockk<ChatInputCommandInteraction>(relaxed = true)
                every { betaIx.command.rootName } returns "beta-cmd"

                assertTrue(router.dispatchSlashCommand(alphaIx), "Enabled alpha command must dispatch")
                assertTrue(router.dispatchSlashCommand(betaIx), "Enabled beta command must dispatch")

                // Disable alpha: tears down scope & routes, removes Discord commands, leaves beta intact
                val disableAlpha = loader.setPluginEnabled("alpha", enabled = false, updatedBy = "222")
                val disabledChanged = assertIs<PluginToggleResult.Changed>(disableAlpha)
                assertFalse(disabledChanged.alreadyInState, "Disable must mark alreadyInState=false")
                assertFalse(disabledChanged.status.enabled, "Status must be disabled")
                assertFalse(scopes.first().isActive, "Alpha scope must be cancelled on disable")
                assertEquals(listOf(setOf("alpha-cmd")), removedDiscordCommands)

                assertTrue(router.dispatchSlashCommand(alphaIx), "Stale alpha command must hit disabled responder")
                assertEquals(listOf("alpha-cmd" to "alpha"), disabledNotices)
                assertTrue(router.dispatchSlashCommand(betaIx), "Sibling beta command must stay active")

                // Re-enable alpha with a fresh scope
                assertIs<PluginToggleResult.Changed>(loader.setPluginEnabled("alpha", enabled = true, updatedBy = "333"))
                assertEquals(2, scopes.size, "Re-enabling must create a fresh scope")
                assertNotSame(scopes[0], scopes[1], "Re-enabled plugin must get a new CoroutineScope")
                assertTrue(scopes[1].isActive, "New alpha scope must be active")

                loader.shutdownPlugins()
            }

            // Simulate process restart on the same SQLite database: both alpha and beta were left enabled
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val restartedEvents = mutableListOf<String>()
                val alphaRestarted =
                    object : LunaPlugin {
                        override val name: String = "alpha"

                        override suspend fun initialize(context: PluginContext) {
                            restartedEvents.add("init-alpha")
                        }

                        override suspend fun start() {
                            restartedEvents.add("start-alpha")
                        }
                    }
                val gammaRestarted =
                    object : LunaPlugin {
                        override val name: String = "gamma"

                        override suspend fun initialize(context: PluginContext) {
                            restartedEvents.add("init-gamma")
                        }
                    }

                val restartContext =
                    DefaultPluginContext(
                        kord = mockk(relaxed = true),
                        routing = mockk(relaxed = true),
                        sqlite = runtime,
                    )
                val restartLoader = PluginLoader(plugins = listOf(alphaRestarted, gammaRestarted))
                restartLoader.initializePlugins(restartContext)
                restartLoader.startPlugins()

                assertEquals(listOf("init-alpha", "start-alpha"), restartedEvents)
                assertEquals(listOf("alpha"), restartLoader.plugins.map { it.name })
                val statuses = restartLoader.listPluginStatuses().associateBy { it.name }
                assertTrue(statuses.getValue("alpha").enabled, "Alpha must be enabled after restart")
                assertFalse(statuses.getValue("gamma").enabled, "Gamma must remain disabled after restart")
            }
        }

    @Test
    fun `enable failure rolls back scope, routes, and SQLite state and reports Failed`() =
        runTest {
            val dbPath = tempDir.resolve("toggle-rollback.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                var capturedScope: CoroutineScope? = null
                var shutdownCalled = false
                val brokenPlugin =
                    object : LunaPlugin {
                        override val name: String = "broken"

                        override suspend fun initialize(context: PluginContext) {
                            capturedScope = context.pluginScope
                            context.pluginScope.launch { delay(60_000) }
                            context.interactionRouter.registerSlashCommand("broken-cmd") {}
                        }

                        override suspend fun start(): Unit = throw IllegalStateException("missing GEMINI_API_KEY")

                        override suspend fun shutdown() {
                            shutdownCalled = true
                        }
                    }

                val router = InteractionRouter()
                val context =
                    DefaultPluginContext(
                        kord = mockk(relaxed = true),
                        routing = mockk(relaxed = true),
                        sqlite = runtime,
                        interactionRouter = router,
                    )
                val storage = PluginStateStorage(runtime)
                val loader = PluginLoader(plugins = listOf(brokenPlugin))
                loader.initializePlugins(context, storage)

                val result = loader.setPluginEnabled("broken", enabled = true, updatedBy = "111")
                val failed = assertIs<PluginToggleResult.Failed>(result)
                assertEquals("broken", failed.pluginName)
                assertTrue(failed.targetEnabled, "Failed toggle must report targetEnabled=true")
                assertTrue(failed.reason.contains("GEMINI_API_KEY"), "Failure reason must include cause: ${failed.reason}")
                assertTrue(shutdownCalled, "Rollback must invoke best-effort shutdown()")
                assertFalse(capturedScope!!.isActive, "Rollback must cancel plugin scope")
                assertFalse(storage.isEnabled("broken"), "SQLite state must remain disabled after rollback")
                assertTrue(loader.plugins.isEmpty(), "Failed plugin must not be active")
            }
        }

    @Test
    fun `disable logs DEGRADED and still completes when Discord command cleanup fails and NotFound for unknown plugin`() =
        runTest {
            val dbPath = tempDir.resolve("toggle-degraded.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val plugin =
                    object : LunaPlugin {
                        override val name: String = "sample"

                        override suspend fun initialize(context: PluginContext) {
                            context.interactionRouter.registerSlashCommand("sample-cmd") {}
                        }
                    }
                val context =
                    DefaultPluginContext(
                        kord = mockk<Kord>(relaxed = true),
                        routing = mockk(relaxed = true),
                        sqlite = runtime,
                    )
                val storage = PluginStateStorage(runtime)
                val loader =
                    PluginLoader(
                        plugins = listOf(plugin),
                        slashCommandRemover = { _, _ -> throw RuntimeException("discord 503") },
                    )
                loader.initializePlugins(context, storage)

                val notFound = loader.setPluginEnabled("does-not-exist", enabled = true, updatedBy = "111")
                val missing = assertIs<PluginToggleResult.NotFound>(notFound)
                assertEquals("does-not-exist", missing.pluginName)
                assertEquals(listOf("sample"), missing.availablePlugins)

                assertIs<PluginToggleResult.Changed>(loader.setPluginEnabled("sample", enabled = true, updatedBy = "111"))

                val events =
                    captureJsonLogs {
                        val disabled = loader.setPluginEnabled("sample", enabled = false, updatedBy = "222")
                        val changed = assertIs<PluginToggleResult.Changed>(disabled)
                        assertFalse(changed.status.enabled, "Plugin must still be disabled despite REST failure")
                    }

                assertFalse(storage.isEnabled("sample"), "SQLite state must persist false even when REST cleanup fails")
                val degradedLogs =
                    events.filter { event ->
                        val args = event.argumentArray.joinToString(" | ")
                        args.contains("status=DEGRADED") && args.contains("discord 503")
                    }
                assertTrue(degradedLogs.isNotEmpty(), "Degraded REST cleanup failure must emit observable DEGRADED log")
            }
        }

    private suspend fun captureJsonLogs(block: suspend () -> Unit): List<ILoggingEvent> {
        val jsonLogger = LoggerFactory.getLogger("JSON_LOGGER") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        jsonLogger.addAppender(appender)
        return try {
            block()
            appender.list.toList()
        } finally {
            jsonLogger.detachAppender(appender)
            appender.stop()
        }
    }
}
