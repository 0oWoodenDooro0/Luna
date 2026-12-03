package luna.plugin

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import luna.core.JsonLogger
import org.slf4j.LoggerFactory
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * Luna Host infrastructure orchestrator helper responsible for discovering and managing
 * the lifecycle of [LunaPlugin] implementations available on the classpath.
 */
class PluginLoader(
    val classLoader: ClassLoader = Thread.currentThread().contextClassLoader,
    plugins: List<LunaPlugin>? = null,
) {
    private val _plugins = mutableListOf<LunaPlugin>()
    private val pluginScopes = ConcurrentHashMap<String, CoroutineScope>()
    private var discovered = false

    val plugins: List<LunaPlugin>
        get() = _plugins.toList()

    init {
        if (plugins != null) {
            _plugins.addAll(plugins)
            discovered = true
        }
    }

    /**
     * Discovers and loads all [LunaPlugin] implementations using [ServiceLoader].
     */
    fun loadPlugins(): List<LunaPlugin> {
        val loader = ServiceLoader.load(LunaPlugin::class.java, classLoader)
        _plugins.clear()
        _plugins.addAll(loader.toList())
        discovered = true

        if (_plugins.isEmpty()) {
            logger.info("Discovered 0 plugin(s)")
        } else {
            logger.info("Discovered {} plugin(s): {}", _plugins.size, _plugins.joinToString(", ") { it.name })
        }

        JsonLogger.log(
            layer = "PLUGIN",
            component = "PluginLoader",
            operation = "loadPlugins",
            data =
                mapOf(
                    "count" to _plugins.size,
                    "plugins" to _plugins.map { it.name },
                ),
        )

        return plugins
    }

    /**
     * Initializes all discovered plugins with the provided [context].
     * Discovers plugins via [loadPlugins] if not already loaded.
     * Skips plugins that are disabled via configuration (default: `false`; opt-in via `PLUGINS_<NAME>_ENABLED=true`).
     */
    suspend fun initializePlugins(context: PluginContext) {
        if (!discovered) {
            loadPlugins()
        }

        val enabledPlugins = mutableListOf<LunaPlugin>()
        for (plugin in _plugins) {
            val envKey = enabledEnvKey(plugin)
            if (!isPluginEnabled(plugin, context)) {
                logger.info("Skipping plugin '{}' (reason=disabled_by_config, env={})", plugin.name, envKey)
                JsonLogger.log(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "skipPlugin",
                    data = mapOf("plugin" to plugin.name, "reason" to "disabled_by_config"),
                )
                continue
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("plugin-${plugin.name}"))
            val scopedContext =
                if (context is DefaultPluginContext) {
                    context.withPluginScope(scope)
                } else {
                    ScopedPluginContext(context, scope)
                }
            try {
                plugin.initialize(scopedContext)
                pluginScopes[plugin.name] = scope
                enabledPlugins.add(plugin)
                logger.info("Initialized plugin '{}'", plugin.name)
                JsonLogger.log(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "initializePlugin",
                    data = mapOf("plugin" to plugin.name),
                )
            } catch (e: Exception) {
                scope.cancel("Plugin '${plugin.name}' initialization failed")
                JsonLogger.error(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "initializePlugin",
                    data = mapOf("plugin" to plugin.name),
                    errorMessage = e.message,
                )
                throw IllegalStateException("Failed to initialize plugin '${plugin.name}': ${e.message}", e)
            }
        }

        _plugins.clear()
        _plugins.addAll(enabledPlugins)
    }

    private fun enabledEnvKey(plugin: LunaPlugin): String = "PLUGINS_${plugin.name.replace('-', '_').uppercase()}_ENABLED"

    private fun isPluginEnabled(
        plugin: LunaPlugin,
        context: PluginContext,
    ): Boolean = context.env.boolean(enabledEnvKey(plugin), default = plugin.defaultEnabled)

    /**
     * Signals all initialized plugins to start their active background jobs or listeners.
     */
    suspend fun startPlugins() {
        for (plugin in _plugins) {
            try {
                plugin.start()
                logger.info("Started plugin '{}'", plugin.name)
                JsonLogger.log(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "startPlugin",
                    data = mapOf("plugin" to plugin.name),
                )
            } catch (e: Exception) {
                JsonLogger.error(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "startPlugin",
                    data = mapOf("plugin" to plugin.name),
                    errorMessage = e.message,
                )
                throw IllegalStateException("Failed to start plugin '${plugin.name}': ${e.message}", e)
            }
        }
    }

    /**
     * Signals all plugins to shutdown gracefully in reverse initialization order.
     * Continues shut down of remaining plugins if an individual plugin throws.
     */
    suspend fun shutdownPlugins() {
        for (plugin in _plugins.reversed()) {
            try {
                plugin.shutdown()
                logger.info("Shut down plugin '{}'", plugin.name)
                JsonLogger.log(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "shutdownPlugin",
                    data = mapOf("plugin" to plugin.name),
                )
            } catch (e: Exception) {
                JsonLogger.error(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "shutdownPlugin",
                    data = mapOf("plugin" to plugin.name),
                    errorMessage = e.message,
                )
            } finally {
                pluginScopes.remove(plugin.name)?.cancel("Plugin '${plugin.name}' shut down")
            }
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(PluginLoader::class.java)
    }
}

private class ScopedPluginContext(
    private val delegate: PluginContext,
    override val pluginScope: CoroutineScope,
) : PluginContext by delegate
