package luna.plugin

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import luna.config.ConfigValidationException
import luna.config.EnvReader
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginLoaderTest {
    @Test
    fun `plugin loader initializes discovered plugins and passes context`() =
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

            val loader = PluginLoader(plugins = listOf(pluginA, pluginB))
            assertEquals(2, loader.plugins.size)

            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env =
                        EnvReader.of(
                            mapOf(
                                "ENV" to "test",
                                "PLUGINS_PLUGIN_A_ENABLED" to "true",
                                "PLUGINS_PLUGIN_B_ENABLED" to "true",
                            ),
                        ),
                )

            loader.initializePlugins(context)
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

            // Failing plugin is registered after healthy plugin, so in reverse shutdown order, failing runs first
            val loader = PluginLoader(plugins = listOf(healthyPlugin, failingPlugin))
            loader.shutdownPlugins()

            assertEquals(listOf("shutdown-failing", "shutdown-healthy"), events)
        }

    @Test
    fun `plugin loader propagates initialization failure when a plugin fails to initialize`() =
        runTest {
            val brokenPlugin =
                object : LunaPlugin {
                    override val name: String = "broken-plugin"

                    override suspend fun initialize(context: PluginContext): Unit = throw IllegalStateException("Missing required configuration")
                }

            val loader = PluginLoader(plugins = listOf(brokenPlugin))
            val context =
                mockk<PluginContext>(relaxed = true) {
                    every { env } returns EnvReader.of("PLUGINS_BROKEN_PLUGIN_ENABLED" to "true")
                }

            val exception =
                assertFailsWith<IllegalStateException> {
                    loader.initializePlugins(context)
                }
            assertTrue(exception.message!!.contains("broken-plugin"))
        }

    @Test
    fun `plugin loader ignores removed plugins dot name dot enabled key`() =
        runTest {
            var initialized = false
            val plugin =
                object : LunaPlugin {
                    override val name: String = "optional-plugin"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env =
                        EnvReader.of(
                            mapOf(
                                "PLUGINS_OPTIONAL_PLUGIN_ENABLED" to "true",
                                "plugins.optional-plugin.enabled" to "false",
                            ),
                        ),
                )

            loader.initializePlugins(context)
            assertTrue(initialized, "Removed dotted key plugins.optional-plugin.enabled must be ignored")
            assertEquals(1, loader.plugins.size)
        }

    @Test
    fun `plugin loader ignores removed plugins dot disabled key`() =
        runTest {
            var initialized = false
            val plugin =
                object : LunaPlugin {
                    override val name: String = "feature-x"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env =
                        EnvReader.of(
                            mapOf(
                                "PLUGINS_FEATURE_X_ENABLED" to "true",
                                "plugins.disabled" to "feature-y, feature-x, feature-z",
                            ),
                        ),
                )

            loader.initializePlugins(context)
            assertTrue(initialized, "Removed key plugins.disabled must be ignored")
            assertEquals(1, loader.plugins.size)
        }

    @Test
    fun `plugin loader ignores removed PLUGINS_DISABLED env variable`() =
        runTest {
            var initialized = false
            val plugin =
                object : LunaPlugin {
                    override val name: String = "social-preview"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env =
                        EnvReader.of(
                            mapOf(
                                "PLUGINS_SOCIAL_PREVIEW_ENABLED" to "true",
                                "PLUGINS_DISABLED" to "undercover, social-preview",
                            ),
                        ),
                )

            loader.initializePlugins(context)
            assertTrue(initialized, "Removed key PLUGINS_DISABLED must be ignored")
            assertEquals(1, loader.plugins.size)
        }

    @Test
    fun `plugin loader skips disabled plugins when configured via PLUGINS_NAME_ENABLED false`() =
        runTest {
            var initialized = false
            val plugin =
                object : LunaPlugin {
                    override val name: String = "social-preview"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of("PLUGINS_SOCIAL_PREVIEW_ENABLED" to "false"),
                )

            loader.initializePlugins(context)
            assertFalse(initialized, "Plugin disabled via PLUGINS_SOCIAL_PREVIEW_ENABLED should not be initialized")
            assertEquals(0, loader.plugins.size)
        }

    @Test
    fun `plugin loader skips plugins by default when PLUGINS_NAME_ENABLED is unset or blank`() =
        runTest {
            var initialized = false
            val plugin =
                object : LunaPlugin {
                    override val name: String = "social-preview"

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val unsetContext =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of(),
                )
            val unsetLoader = PluginLoader(plugins = listOf(plugin))
            unsetLoader.initializePlugins(unsetContext)
            assertFalse(initialized, "Unset PLUGINS_SOCIAL_PREVIEW_ENABLED should default to disabled")
            assertEquals(0, unsetLoader.plugins.size)

            val blankContext =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of("PLUGINS_SOCIAL_PREVIEW_ENABLED" to "   "),
                )
            val blankLoader = PluginLoader(plugins = listOf(plugin))
            blankLoader.initializePlugins(blankContext)
            assertFalse(initialized, "Blank PLUGINS_SOCIAL_PREVIEW_ENABLED should default to disabled")
            assertEquals(0, blankLoader.plugins.size)
        }

    @Test
    fun `plugin loader fails fast with ConfigValidationException on non-boolean PLUGINS_NAME_ENABLED`() =
        runTest {
            val plugin =
                object : LunaPlugin {
                    override val name: String = "social-preview"

                    override suspend fun initialize(context: PluginContext) {}
                }

            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of("PLUGINS_SOCIAL_PREVIEW_ENABLED" to "yes"),
                )

            val ex =
                assertFailsWith<ConfigValidationException> {
                    loader.initializePlugins(context)
                }
            assertTrue(
                ex.message!!.contains("PLUGINS_SOCIAL_PREVIEW_ENABLED"),
                "Exception message must name PLUGINS_SOCIAL_PREVIEW_ENABLED, got: ${ex.message}",
            )
        }

    @Test
    fun `plugin loader logs plugin name, skip reason, and env key to stdout logger when skipping disabled plugin`() =
        runTest {
            val plugin =
                object : LunaPlugin {
                    override val name: String = "factory-game"

                    override suspend fun initialize(context: PluginContext) {}
                }

            val loader = PluginLoader(plugins = listOf(plugin))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of(),
                )

            val events =
                capturePluginLoaderLogs {
                    loader.initializePlugins(context)
                }

            val infoMessages = events.filter { it.level == Level.INFO }.map { it.formattedMessage }
            assertTrue(
                infoMessages.any { msg ->
                    msg.contains("factory-game") &&
                        msg.contains("disabled_by_config") &&
                        msg.contains("PLUGINS_FACTORY_GAME_ENABLED")
                },
                "Expected INFO log naming skipped plugin, reason, and env key, got: $infoMessages",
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

            val loader = PluginLoader(plugins = listOf(pluginA))
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of("PLUGINS_PLUGIN_ALPHA_ENABLED" to "true"),
                )

            val lifecycleEvents =
                capturePluginLoaderLogs {
                    loader.initializePlugins(context)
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
