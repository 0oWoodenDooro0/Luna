package luna.plugin

import dev.kord.core.Kord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import luna.core.JsonLogger
import org.slf4j.LoggerFactory
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * Runtime status snapshot of a discovered [LunaPlugin].
 */
data class PluginRuntimeStatus(
    val name: String,
    val enabled: Boolean,
    val updatedAtEpochMs: Long? = null,
    val updatedBy: String? = null,
)

/**
 * Outcome of a runtime [PluginLoader.setPluginEnabled] operation.
 */
sealed interface PluginToggleResult {
    data class Changed(
        val status: PluginRuntimeStatus,
        val alreadyInState: Boolean = false,
    ) : PluginToggleResult

    data class NotFound(
        val pluginName: String,
        val availablePlugins: List<String>,
    ) : PluginToggleResult

    data class Failed(
        val pluginName: String,
        val targetEnabled: Boolean,
        val reason: String,
    ) : PluginToggleResult
}

/**
 * Luna Host infrastructure orchestrator helper responsible for discovering and managing
 * the lifecycle and runtime hot-toggle of [LunaPlugin] implementations.
 */
class PluginLoader(
    val classLoader: ClassLoader = Thread.currentThread().contextClassLoader,
    plugins: List<LunaPlugin>? = null,
    private val slashCommandRemover: suspend (Kord, Set<String>) -> Unit = ::defaultRemoveGlobalSlashCommands,
) {
    private val lifecycleMutex = Mutex()
    private val _discoveredPlugins = mutableListOf<LunaPlugin>()
    private val activePlugins = mutableListOf<LunaPlugin>()
    private val pluginScopes = ConcurrentHashMap<String, CoroutineScope>()
    private var discovered = false
    private var initialized = false
    private var runtimeContext: PluginContext? = null
    private var stateStore: PluginStateStorage? = null
    private var hostRouter: InteractionRouter? = null

    /**
     * Returns discovered plugins prior to [initializePlugins], and currently active plugins thereafter.
     */
    val plugins: List<LunaPlugin>
        get() = if (initialized) activePlugins.toList() else _discoveredPlugins.toList()

    /**
     * Returns all discovered [LunaPlugin] implementations regardless of enabled state.
     */
    val discoveredPlugins: List<LunaPlugin>
        get() = _discoveredPlugins.toList()

    init {
        if (plugins != null) {
            _discoveredPlugins.addAll(plugins)
            discovered = true
        }
    }

    /**
     * Discovers and loads all [LunaPlugin] implementations using [ServiceLoader].
     */
    fun loadPlugins(): List<LunaPlugin> {
        val loader = ServiceLoader.load(LunaPlugin::class.java, classLoader)
        _discoveredPlugins.clear()
        _discoveredPlugins.addAll(loader.toList())
        discovered = true

        if (_discoveredPlugins.isEmpty()) {
            logger.info("Discovered 0 plugin(s)")
        } else {
            logger.info(
                "Discovered {} plugin(s): {}",
                _discoveredPlugins.size,
                _discoveredPlugins.joinToString(", ") { it.name },
            )
        }

        JsonLogger.log(
            layer = "PLUGIN",
            component = "PluginLoader",
            operation = "loadPlugins",
            data =
                mapOf(
                    "count" to _discoveredPlugins.size,
                    "plugins" to _discoveredPlugins.map { it.name },
                ),
        )

        return discoveredPlugins
    }

    /**
     * Initializes all discovered plugins that are enabled in [stateStorage] (defaulting to disabled
     * when unrecorded). Discovers plugins via [loadPlugins] if not already loaded.
     */
    suspend fun initializePlugins(
        context: PluginContext,
        stateStorage: PluginStateStorage = PluginStateStorage(context.sqlite),
        interactionRouter: InteractionRouter =
            context.interactionRouter as? InteractionRouter
                ?: throw IllegalArgumentException(
                    "PluginLoader requires a host InteractionRouter; pass interactionRouter explicitly when PluginContext exposes only an InteractionRegistrar",
                ),
    ) {
        lifecycleMutex.withLock {
            if (!discovered) {
                loadPlugins()
            }
            runtimeContext = context
            stateStore = stateStorage
            hostRouter = interactionRouter

            val persistedStates =
                if (_discoveredPlugins.isEmpty()) {
                    emptyMap()
                } else {
                    stateStorage.getAllStates()
                }
            val enabledPlugins = mutableListOf<LunaPlugin>()

            for (plugin in _discoveredPlugins) {
                val isEnabled = persistedStates[plugin.name.trim().lowercase()]?.enabled == true
                if (!isEnabled) {
                    logger.info("Skipping plugin '{}' (reason=disabled_in_state_store)", plugin.name)
                    JsonLogger.log(
                        layer = "PLUGIN",
                        component = "PluginLoader",
                        operation = "skipPlugin",
                        data = mapOf("plugin" to plugin.name, "reason" to "disabled_in_state_store"),
                    )
                    continue
                }

                val scope = createPluginScope(plugin)
                val scopedContext = createScopedContext(context, plugin, scope, interactionRouter)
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
                    interactionRouter.unregisterPlugin(plugin.name, recordDisabledNotice = false)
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

            activePlugins.clear()
            activePlugins.addAll(enabledPlugins)
            initialized = true
        }
    }

    /**
     * Signals all currently active plugins to start their background jobs or listeners.
     */
    suspend fun startPlugins() {
        lifecycleMutex.withLock {
            for (plugin in activePlugins) {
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
    }

    /**
     * Signals all active plugins to shut down gracefully in reverse initialization order.
     * Continues shutting down remaining plugins if an individual plugin throws.
     */
    suspend fun shutdownPlugins() {
        lifecycleMutex.withLock {
            val targets = if (initialized) activePlugins.toList() else _discoveredPlugins.toList()
            for (plugin in targets.reversed()) {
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
                    hostRouter?.unregisterPlugin(plugin.name, recordDisabledNotice = false)
                }
            }
            activePlugins.clear()
        }
    }

    /**
     * Returns the current runtime status and persisted metadata for every discovered plugin.
     */
    suspend fun listPluginStatuses(): List<PluginRuntimeStatus> =
        lifecycleMutex.withLock {
            val persisted = stateStore?.getAllStates().orEmpty()
            val activeNames = activePlugins.map { it.name.trim().lowercase() }.toSet()
            _discoveredPlugins.map { plugin ->
                val key = plugin.name.trim().lowercase()
                val record = persisted[key]
                PluginRuntimeStatus(
                    name = plugin.name,
                    enabled = key in activeNames,
                    updatedAtEpochMs = record?.updatedAtEpochMs,
                    updatedBy = record?.updatedBy,
                )
            }
        }

    /**
     * Enables or disables a discovered plugin at runtime, persisting the state in [PluginStateStorage].
     * Serialized via [lifecycleMutex] so concurrent toggles never race.
     */
    suspend fun setPluginEnabled(
        pluginName: String,
        enabled: Boolean,
        updatedBy: String? = null,
    ): PluginToggleResult =
        lifecycleMutex.withLock {
            val context =
                runtimeContext
                    ?: throw IllegalStateException("PluginLoader must be initialized before toggling plugins")
            val storage =
                stateStore
                    ?: throw IllegalStateException("PluginStateStorage is not initialized")
            val hostRouter =
                hostRouter
                    ?: throw IllegalStateException("PluginLoader must be initialized before toggling plugins")

            val trimmedName = pluginName.trim()
            val plugin =
                _discoveredPlugins.firstOrNull { it.name.equals(trimmedName, ignoreCase = true) }
                    ?: return@withLock PluginToggleResult.NotFound(
                        pluginName = trimmedName,
                        availablePlugins = _discoveredPlugins.map { it.name },
                    )

            val currentlyActive = activePlugins.any { it.name.equals(plugin.name, ignoreCase = true) }
            if (currentlyActive == enabled) {
                val existing = storage.getState(plugin.name)
                return@withLock PluginToggleResult.Changed(
                    status =
                        PluginRuntimeStatus(
                            name = plugin.name,
                            enabled = currentlyActive,
                            updatedAtEpochMs = existing?.updatedAtEpochMs,
                            updatedBy = existing?.updatedBy,
                        ),
                    alreadyInState = true,
                )
            }

            if (enabled) {
                enablePluginLocked(plugin, context, storage, hostRouter, updatedBy)
            } else {
                disablePluginLocked(plugin, context, storage, hostRouter, updatedBy)
            }
        }

    private suspend fun enablePluginLocked(
        plugin: LunaPlugin,
        context: PluginContext,
        storage: PluginStateStorage,
        hostRouter: InteractionRouter,
        updatedBy: String?,
    ): PluginToggleResult {
        val priorDisabledCommands = hostRouter.disabledCommandsFor(plugin.name)
        val scope = createPluginScope(plugin)
        val scopedContext = createScopedContext(context, plugin, scope, hostRouter)
        try {
            plugin.initialize(scopedContext)
            plugin.start()
        } catch (e: CancellationException) {
            rollbackFailedEnable(plugin, scope, hostRouter, priorDisabledCommands)
            throw e
        } catch (e: Exception) {
            rollbackFailedEnable(plugin, scope, hostRouter, priorDisabledCommands)
            val reason = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "Unknown error"
            logger.error("Failed to enable plugin '{}' at runtime: {}", plugin.name, reason, e)
            JsonLogger.error(
                layer = "PLUGIN",
                component = "PluginLoader",
                operation = "enablePlugin",
                data = mapOf("plugin" to plugin.name, "updatedBy" to (updatedBy ?: "system")),
                errorMessage = reason,
            )
            return PluginToggleResult.Failed(pluginName = plugin.name, targetEnabled = true, reason = reason)
        }

        pluginScopes[plugin.name] = scope
        activePlugins.add(plugin)
        val record = storage.setEnabled(plugin.name, enabled = true, updatedBy = updatedBy)
        logger.info("Enabled plugin '{}' at runtime (updatedBy={})", plugin.name, updatedBy ?: "system")
        JsonLogger.log(
            layer = "PLUGIN",
            component = "PluginLoader",
            operation = "enablePlugin",
            data = mapOf("plugin" to plugin.name, "updatedBy" to (updatedBy ?: "system")),
        )
        return PluginToggleResult.Changed(
            status =
                PluginRuntimeStatus(
                    name = plugin.name,
                    enabled = true,
                    updatedAtEpochMs = record.updatedAtEpochMs,
                    updatedBy = record.updatedBy,
                ),
            alreadyInState = false,
        )
    }

    private suspend fun disablePluginLocked(
        plugin: LunaPlugin,
        context: PluginContext,
        storage: PluginStateStorage,
        hostRouter: InteractionRouter,
        updatedBy: String?,
    ): PluginToggleResult {
        try {
            plugin.shutdown()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error shutting down plugin '{}' during runtime disable: {}", plugin.name, e.message, e)
            JsonLogger.error(
                layer = "PLUGIN",
                component = "PluginLoader",
                operation = "disablePluginShutdown",
                data = mapOf("plugin" to plugin.name),
                errorMessage = e.message,
            )
        } finally {
            pluginScopes.remove(plugin.name)?.cancel("Plugin '${plugin.name}' disabled at runtime")
            activePlugins.removeAll { it.name.equals(plugin.name, ignoreCase = true) }
        }

        val removedCommands = hostRouter.unregisterPlugin(plugin.name)
        if (removedCommands.isNotEmpty()) {
            try {
                slashCommandRemover(context.kord, removedCommands)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val cause = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "Unknown error"
                logger.warn(
                    "Degraded Discord slash command cleanup while disabling '{}': {}",
                    plugin.name,
                    cause,
                )
                JsonLogger.log(
                    layer = "PLUGIN",
                    component = "PluginLoader",
                    operation = "removeSlashCommands",
                    data =
                        mapOf(
                            "plugin" to plugin.name,
                            "commands" to removedCommands.sorted(),
                            "cause" to cause,
                        ),
                    status = "DEGRADED",
                )
            }
        }

        val record = storage.setEnabled(plugin.name, enabled = false, updatedBy = updatedBy)
        logger.info("Disabled plugin '{}' at runtime (updatedBy={})", plugin.name, updatedBy ?: "system")
        JsonLogger.log(
            layer = "PLUGIN",
            component = "PluginLoader",
            operation = "disablePlugin",
            data =
                mapOf(
                    "plugin" to plugin.name,
                    "removedCommands" to removedCommands.sorted(),
                    "updatedBy" to (updatedBy ?: "system"),
                ),
        )
        return PluginToggleResult.Changed(
            status =
                PluginRuntimeStatus(
                    name = plugin.name,
                    enabled = false,
                    updatedAtEpochMs = record.updatedAtEpochMs,
                    updatedBy = record.updatedBy,
                ),
            alreadyInState = false,
        )
    }

    private suspend fun rollbackFailedEnable(
        plugin: LunaPlugin,
        scope: CoroutineScope,
        hostRouter: InteractionRouter,
        priorDisabledCommands: Set<String>,
    ) {
        runCatching { plugin.shutdown() }.onFailure { rollbackErr ->
            logger.warn("Rollback shutdown for plugin '{}' failed: {}", plugin.name, rollbackErr.message)
        }
        scope.cancel("Plugin '${plugin.name}' enable rollback")
        hostRouter.unregisterPlugin(plugin.name, recordDisabledNotice = false)
        hostRouter.restoreDisabledCommands(plugin.name, priorDisabledCommands)
    }

    private fun createPluginScope(plugin: LunaPlugin): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("plugin-${plugin.name}"))

    private fun createScopedContext(
        context: PluginContext,
        plugin: LunaPlugin,
        scope: CoroutineScope,
        hostRouter: InteractionRouter,
    ): PluginContext {
        val scopedRouter = hostRouter.scopedForPlugin(plugin.name)
        return if (context is DefaultPluginContext) {
            context.forPlugin(scope = scope, scopedRouter = scopedRouter)
        } else {
            ScopedPluginContext(context, scope, scopedRouter)
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(PluginLoader::class.java)

        internal suspend fun defaultRemoveGlobalSlashCommands(
            kord: Kord,
            commandNames: Set<String>,
        ) {
            if (commandNames.isEmpty()) return
            val hasValidContext =
                runCatching {
                    kord.coroutineContext.fold(true) { acc, _ -> acc }
                }.getOrDefault(false)
            if (!hasValidContext) return

            kord.getGlobalApplicationCommands().collect { command ->
                if (command.name in commandNames) {
                    command.delete()
                }
            }
        }
    }
}

private class ScopedPluginContext(
    private val delegate: PluginContext,
    override val pluginScope: CoroutineScope,
    override val interactionRouter: InteractionRegistrar,
) : PluginContext by delegate
