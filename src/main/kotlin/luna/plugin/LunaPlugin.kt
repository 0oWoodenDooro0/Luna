package luna.plugin

/**
 * An isolated, self-contained business module implementing the plugin lifecycle,
 * encapsulating Discord commands, event listeners, and optional Ktor Web routes
 * without directly depending on peer plugins.
 *
 * All plugins default to disabled until enabled via the host-level `/plugin` command
 * and persisted in [PluginStateStorage] (ADR-0038).
 */
interface LunaPlugin {
    /**
     * Unique identifier and human-readable name of the plugin.
     */
    val name: String

    /**
     * Called by Luna Host during startup or runtime activation to inject runtime capabilities
     * and configure event listeners, commands, and HTTP routes.
     */
    suspend fun initialize(context: PluginContext)

    /**
     * Optional lifecycle hook executed after initialization,
     * signaling that the bot and server runtime are active.
     */
    suspend fun start() {}

    /**
     * Optional lifecycle hook executed during graceful shutdown or runtime deactivation.
     */
    suspend fun shutdown() {}
}
