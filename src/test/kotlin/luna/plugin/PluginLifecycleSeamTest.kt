package luna.plugin

import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import luna.config.EnvReader
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class PluginLifecycleSeamTest {
    @Test
    fun `plugin loader provides isolated pluginScope per plugin and cancels on shutdown`() =
        runTest {
            val capturedScopes = mutableMapOf<String, CoroutineScope>()
            val pluginA =
                object : LunaPlugin {
                    override val name: String = "scope-a"

                    override suspend fun initialize(context: PluginContext) {
                        capturedScopes[name] = context.pluginScope
                        context.pluginScope.launch { delay(60_000) }
                    }
                }
            val pluginB =
                object : LunaPlugin {
                    override val name: String = "scope-b"

                    override suspend fun initialize(context: PluginContext) {
                        capturedScopes[name] = context.pluginScope
                        context.pluginScope.launch { delay(60_000) }
                    }
                }

            val sharedRouter = InteractionRouter()
            val customDataDir = Path.of("/tmp/luna-seam-test")
            val baseContext =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env =
                        EnvReader.of(
                            mapOf(
                                "PLUGINS_SCOPE_A_ENABLED" to "true",
                                "PLUGINS_SCOPE_B_ENABLED" to "true",
                            ),
                        ),
                    interactionRouter = sharedRouter,
                    dataDir = customDataDir,
                )

            val loader = PluginLoader(plugins = listOf(pluginA, pluginB))
            loader.initializePlugins(baseContext)

            val scopeA = requireNotNull(capturedScopes["scope-a"])
            val scopeB = requireNotNull(capturedScopes["scope-b"])
            assertNotSame(scopeA, scopeB, "Each plugin should receive an isolated CoroutineScope")
            assertTrue(scopeA.isActive, "Plugin A scope should be active after initialization")
            assertTrue(scopeB.isActive, "Plugin B scope should be active after initialization")
            assertEquals(sharedRouter, baseContext.interactionRouter)
            assertEquals(customDataDir, baseContext.dataDir)

            loader.shutdownPlugins()

            assertFalse(scopeA.isActive, "Plugin A scope should be cancelled on shutdown")
            assertFalse(scopeB.isActive, "Plugin B scope should be cancelled on shutdown")
        }

    @Test
    fun `plugin with defaultEnabled false is skipped unless explicitly enabled via env`() =
        runTest {
            var initialized = false
            val optInPlugin =
                object : LunaPlugin {
                    override val name: String = "opt-in-game"
                    override val defaultEnabled: Boolean = false

                    override suspend fun initialize(context: PluginContext) {
                        initialized = true
                    }
                }

            val defaultContext =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of(emptyMap()),
                )
            val loaderDefault = PluginLoader(plugins = listOf(optInPlugin))
            loaderDefault.initializePlugins(defaultContext)
            assertFalse(initialized, "Opt-in plugin should be skipped when env flag is unset")

            val enabledContext =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    env = EnvReader.of(mapOf("PLUGINS_OPT_IN_GAME_ENABLED" to "true")),
                )
            val loaderEnabled = PluginLoader(plugins = listOf(optInPlugin))
            loaderEnabled.initializePlugins(enabledContext)
            assertTrue(initialized, "Opt-in plugin should initialize when env flag is true")
        }
}
