package luna.plugin

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import luna.config.EnvReader
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginLoaderTest {
    private fun createInMemorySqlite(): SqliteRuntime =
        SqliteRuntime.fromDatabase(
            Database.connect(
                "jdbc:h2:mem:plugin_loader_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                driver = "org.h2.Driver",
            ),
        )

    @Test
    fun `plugin loader initializes enabled plugins from state store and passes context`() =
        runTest {
            val events = mutableListOf<String>()
            val pluginA =
                object : LunaPlugin {
                    override val name: String = "plugin-a"

                    override suspend fun initialize(context: PluginContext) {
                        events.add("init-a:${context.env.string("ENV")}")
                    }

                    override suspend fun start() {
                        events.add("start-a")
                    }

                    override suspend fun shutdown() {
                        events.add("shutdown-a")
                    }
                }

            val pluginB =
                object : LunaPlugin {
                    override val name: String = "plugin-b"

                    override suspend fun initialize(context: PluginContext) {
                        events.add("init-b")
                    }

                    override suspend fun start() {
                        events.add("start-b")
                    }

                    override suspend fun shutdown() {
                        events.add("shutdown-b")
                    }
                }

            val sqlite = createInMemorySqlite()
            val storage = PluginStateStorage(sqlite)
            storage.setEnabled("plugin-a", enabled = true)
            storage.setEnabled("plugin-b", enabled = true)

            val loader = PluginLoader(plugins = listOf(pluginA, pluginB))
            assertEquals(2, loader.plugins.size)

            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    env = EnvReader.of("ENV" to "test"),
                )

            loader.initializePlugins(context, storage)
            assertEquals(listOf("init-a:test", "init-b"), events)

            loader.startPlugins()
            assertEquals(listOf("init-a:test", "init-b", "start-a", "start-b"), events)

            loader.shutdownPlugins()
            assertEquals(
                listOf("init-a:test", "init-b", "start-a", "start-b", "shutdown-b", "shutdown-a"),
                events,
            )
        }

    @Test
    fun `plugin loader isolates shutdown exceptions and continues shutting down other plugins`() =
        runTest {
            val events = mutableListOf<String>()

            val failingPlugin =
                object : LunaPlugin {
                    override val name: String = "failing-plugin"

                    override suspend fun initialize(context: PluginContext) {}

                    override suspend fun shutdown() {
                        events.add("shutdown-failing")
                        throw RuntimeException("Shutdown explosion")
                    }
                }

            val healthyPlugin =
                object : LunaPlugin {
                    override val name: String = "healthy-plugin"

                    override suspend fun initialize(context: PluginContext) {}

                    override suspend fun shutdown() {
                        events.add("shutdown-healthy")
                    }
                }

            val loader = PluginLoader(plugins = listOf(healthyPlugin, failingPlugin))
            loader.shutdownPlugins()

            assertEquals(listOf("shutdown-failing", "shutdown-healthy"), events)
        }

    @Test
    fun `plugin loader propagates initialization failure when an enabled plugin fails to initialize`() =
        runTest {
            val brokenPlugin =
                object : LunaPlugin {
                    override val name: String = "broken-plugin"

                    override suspend fun initialize(context: PluginContext): Unit = throw IllegalStateException("Missing required configuration")
                }

            val sqlite = createInMemorySqlite()
            val storage = PluginStateStorage(sqlite)
            storage.setEnabled("broken-plugin", enabled = true)

            val loader = PluginLoader(plugins = listOf(brokenPlugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                )

            val exception =
                assertFailsWith<IllegalStateException> {
                    loader.initializePlugins(context, storage)
                }
            assertTrue(
                exception.message.orEmpty().contains("broken-plugin"),
                "Failure message must name broken-plugin, got: ${exception.message}",
            )
        }

    @Test
    fun `plugin loader skips plugins by default and ignores removed env flags`() =
        runTest {
            var initialized = false
            val plugin =
                object : LunaPlugin {
                    override val name: String = "social-preview"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val sqlite = createInMemorySqlite()
            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    env =
                        EnvReader.of(
                            mapOf(
                                "PLUGINS_SOCIAL_PREVIEW_ENABLED" to "true",
                                "plugins.social-preview.enabled" to "true",
                            ),
                        ),
                )

            val events =
                capturePluginLoaderLogs {
                    loader.initializePlugins(context)
                }

            assertFalse(initialized, "Plugin must stay disabled when unrecorded in SQLite even if legacy env keys are set")
            assertEquals(emptyList(), loader.plugins)
            assertEquals(listOf("social-preview"), loader.discoveredPlugins.map { it.name })

            val infoMessages = events.filter { it.level == Level.INFO }.map { it.formattedMessage }
            assertTrue(
                infoMessages.any { msg ->
                    msg.contains("social-preview") && msg.contains("disabled_in_state_store")
                },
                "Expected INFO log naming skipped plugin and disabled_in_state_store reason, got: $infoMessages",
            )
        }

    @Test
    fun `plugin loader logs lifecycle summaries with plugin names for discover, initialize, start, and shutdown`() =
        runTest {
            val pluginA =
                object : LunaPlugin {
                    override val name: String = "plugin-alpha"

                    override suspend fun initialize(context: PluginContext) {}
                }

            val emptyClassLoader =
                object : ClassLoader(null) {
                    override fun findResources(name: String) = java.util.Collections.emptyEnumeration<java.net.URL>()
                }

            val discoveryEvents =
                capturePluginLoaderLogs {
                    PluginLoader(classLoader = emptyClassLoader).loadPlugins()
                }
            val discoveryMessages = discoveryEvents.filter { it.level == Level.INFO }.map { it.formattedMessage }
            assertTrue(
                discoveryMessages.any { it == "Discovered 0 plugin(s)" },
                "Expected clean empty discovery log, got: $discoveryMessages",
            )

            val nonEmptyDiscoveryEvents =
                capturePluginLoaderLogs {
                    val discovered = PluginLoader().loadPlugins()
                    assertTrue(discovered.isNotEmpty(), "Expected classpath ServiceLoader to discover at least one plugin")
                }
            val nonEmptyDiscoveryMessages = nonEmptyDiscoveryEvents.filter { it.level == Level.INFO }.map { it.formattedMessage }
            assertTrue(
                nonEmptyDiscoveryMessages.any { it.startsWith("Discovered ") && it.contains("plugin(s): ") },
                "Expected non-empty discovery log listing plugin names, got: $nonEmptyDiscoveryMessages",
            )

            val sqlite = createInMemorySqlite()
            val storage = PluginStateStorage(sqlite)
            storage.setEnabled("plugin-alpha", enabled = true)

            val loader = PluginLoader(plugins = listOf(pluginA))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                )

            val lifecycleEvents =
                capturePluginLoaderLogs {
                    loader.initializePlugins(context, storage)
                    loader.startPlugins()
                    loader.shutdownPlugins()
                }

            val infoMessages = lifecycleEvents.filter { it.level == Level.INFO }.map { it.formattedMessage }
            assertTrue(
                infoMessages.any { it.contains("Initialized") && it.contains("plugin-alpha") },
                "Expected INFO log for initialized plugin, got: $infoMessages",
            )
            assertTrue(
                infoMessages.any { it.contains("Started") && it.contains("plugin-alpha") },
                "Expected INFO log for started plugin, got: $infoMessages",
            )
            assertTrue(
                infoMessages.any { it.contains("Shut down") && it.contains("plugin-alpha") },
                "Expected INFO log for shut down plugin, got: $infoMessages",
            )
        }

    @Test
    fun `plugin loader injects a scoped InteractionRegistrar and not the host InteractionRouter`() =
        runTest {
            lateinit var injectedRouter: InteractionRegistrar
            val plugin =
                object : LunaPlugin {
                    override val name: String = "curtly"

                    override suspend fun initialize(context: PluginContext) {
                        injectedRouter = context.interactionRouter
                        context.interactionRouter.registerSlashCommand("shorten") {}
                    }
                }

            val hostRouter = InteractionRouter()
            val sqlite = createInMemorySqlite()
            val storage = PluginStateStorage(sqlite)
            storage.setEnabled("curtly", enabled = true)

            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    interactionRouter = hostRouter,
                )
            loader.initializePlugins(context, storage)

            assertTrue(injectedRouter is InteractionRegistrar, "Plugin must receive an InteractionRegistrar")
            assertFalse(injectedRouter is InteractionRouter, "Plugin must not receive the host InteractionRouter")

            val shortenIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { shortenIx.command.rootName } returns "shorten"
            assertTrue(
                hostRouter.dispatchSlashCommand(shortenIx),
                "Scoped registration must dispatch through the host router",
            )
            assertEquals(
                setOf("shorten"),
                hostRouter.unregisterPlugin("curtly"),
                "Scoped registration must stay attributed to the owning plugin",
            )
        }

    @Test
    fun `plugin loader rejects a non-host InteractionRegistrar unless the host router is passed explicitly`() =
        runTest {
            var initialized = false
            val plugin =
                object : LunaPlugin {
                    override val name: String = "sample"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val hostRouter = InteractionRouter()
            val sqlite = createInMemorySqlite()
            val storage = PluginStateStorage(sqlite)
            storage.setEnabled("sample", enabled = true)
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    sqlite = sqlite,
                    interactionRouter = hostRouter.scopedForPlugin("other"),
                )

            val loader = PluginLoader(plugins = listOf(plugin))
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    loader.initializePlugins(context, storage)
                }
            assertTrue(
                failure.message.orEmpty().contains("InteractionRouter"),
                "Failure must name the missing host router type, got: ${failure.message}",
            )
            assertFalse(initialized, "Plugin must not initialize without a host InteractionRouter")

            loader.initializePlugins(context, storage, hostRouter)
            assertTrue(initialized, "Plugin must initialize when the host InteractionRouter is passed explicitly")
        }

    private suspend fun capturePluginLoaderLogs(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(PluginLoader::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            block()
            appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }
}
