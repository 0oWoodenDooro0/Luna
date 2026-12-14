package luna.plugin

import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.core.entity.interaction.SelectMenuInteraction
import dev.kord.core.event.interaction.ButtonInteractionCreateEvent
import dev.kord.core.event.interaction.ChatInputCommandInteractionCreateEvent
import dev.kord.core.event.interaction.ModalSubmitInteractionCreateEvent
import dev.kord.core.event.interaction.SelectMenuInteractionCreateEvent
import dev.kord.core.on
import kotlinx.coroutines.CancellationException
import luna.core.Command
import luna.core.JsonLogger
import org.slf4j.LoggerFactory
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Centralized Discord interaction dispatcher shared across [LunaPlugin] instances via [PluginContext].
 * Routes Slash Commands by exact root command name and Button, Select Menu, and Modal Submit
 * interactions by longest matching custom-ID prefix.
 *
 * Supports plugin-scoped handles via [scopedForPlugin] so [PluginLoader] can cleanly unregister
 * a plugin's routes during runtime hot-disable while returning an Ephemeral disabled notice
 * for stale cached Discord client invocations.
 */
interface InteractionRouter {
    fun registerSlashCommand(
        commandName: String,
        handler: suspend (ChatInputCommandInteraction) -> Unit,
    )

    /**
     * Registers a [Command] slash command route with standardized `COMMAND`-layer [JsonLogger]
     * success/error telemetry and exception propagation.
     */
    fun registerCommand(
        command: Command,
        component: String = command.javaClass.simpleName.ifBlank { command.name },
        includeOptions: Boolean = false,
    ) {
        registerSlashCommand(command.name) { interaction ->
            val data =
                buildMap<String, Any> {
                    put("userId", interaction.user.id.toString())
                    put("command", command.name)
                    if (includeOptions) {
                        put("options", interaction.command.options.mapValues { it.value.toString() })
                    }
                }
            try {
                command.handle(interaction)
                JsonLogger.log(
                    layer = "COMMAND",
                    component = component,
                    operation = "handle",
                    data = data,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                JsonLogger.error(
                    layer = "COMMAND",
                    component = component,
                    operation = "handle",
                    data = data,
                    errorMessage = e.message,
                )
                throw e
            }
        }
    }

    fun registerButtonPrefix(
        prefix: String,
        handler: suspend (ButtonInteraction) -> Unit,
    )

    fun registerSelectMenuPrefix(
        prefix: String,
        handler: suspend (SelectMenuInteraction) -> Unit,
    )

    fun registerModalPrefix(
        prefix: String,
        handler: suspend (ModalSubmitInteraction) -> Unit,
    )

    /**
     * Returns a lightweight [InteractionRouter] view that attributes all registrations to [pluginName]
     * so [unregisterPlugin] can cleanly tear them down when the plugin is disabled at runtime.
     */
    fun scopedForPlugin(pluginName: String): InteractionRouter

    /**
     * Removes all slash commands, button prefixes, select menu prefixes, and modal prefixes
     * owned by [pluginName], recording removed slash commands for disabled-plugin notices.
     *
     * @return the set of unregistered slash command root names.
     */
    fun unregisterPlugin(
        pluginName: String,
        recordDisabledNotice: Boolean = true,
    ): Set<String>

    fun disabledCommandsFor(pluginName: String): Set<String>

    fun restoreDisabledCommands(
        pluginName: String,
        commandNames: Set<String>,
    )

    suspend fun dispatchSlashCommand(interaction: ChatInputCommandInteraction): Boolean

    suspend fun dispatchButton(interaction: ButtonInteraction): Boolean

    suspend fun dispatchSelectMenu(interaction: SelectMenuInteraction): Boolean

    suspend fun dispatchModal(interaction: ModalSubmitInteraction): Boolean

    /**
     * Attaches Kord interaction event listeners to this router once per router instance.
     * Safe to call in unit tests with relaxed mock Kord instances; in production this ensures
     * plugin routes receive live Discord interactions.
     */
    fun attachTo(kord: Kord)

    companion object {
        operator fun invoke(
            disabledCommandResponder: suspend (ChatInputCommandInteraction, String) -> Unit = ::defaultDisabledCommandResponder,
        ): InteractionRouter = DefaultInteractionRouter(disabledCommandResponder)
    }
}

private suspend fun defaultDisabledCommandResponder(
    interaction: ChatInputCommandInteraction,
    pluginName: String,
) {
    val response = interaction.deferEphemeralResponse()
    response.respond {
        content = "⏸️ 外掛 `$pluginName` 目前已停用，此指令暫時無法使用。"
    }
}

/**
 * Default [InteractionRouter] implementation owning the route registries, plugin attribution
 * buckets, disabled-command notices, and the Kord attachment guard.
 */
class DefaultInteractionRouter(
    private val disabledCommandResponder: suspend (ChatInputCommandInteraction, String) -> Unit = ::defaultDisabledCommandResponder,
) : InteractionRouter {
    private val logger = LoggerFactory.getLogger(InteractionRouter::class.java)
    private val attached = AtomicBoolean(false)

    private val slashCommands = ConcurrentHashMap<String, suspend (ChatInputCommandInteraction) -> Unit>()
    private val buttonPrefixes = ConcurrentHashMap<String, suspend (ButtonInteraction) -> Unit>()
    private val selectMenuPrefixes = ConcurrentHashMap<String, suspend (SelectMenuInteraction) -> Unit>()
    private val modalPrefixes = ConcurrentHashMap<String, suspend (ModalSubmitInteraction) -> Unit>()

    private val pluginRoutes = ConcurrentHashMap<String, PluginRouteBucket>()
    private val disabledSlashCommands = ConcurrentHashMap<String, String>()

    override fun registerSlashCommand(
        commandName: String,
        handler: suspend (ChatInputCommandInteraction) -> Unit,
    ) {
        registerSlashCommandInternal(commandName, ownerPlugin = null, handler = handler)
    }

    override fun registerButtonPrefix(
        prefix: String,
        handler: suspend (ButtonInteraction) -> Unit,
    ) {
        registerButtonPrefixInternal(prefix, ownerPlugin = null, handler = handler)
    }

    override fun registerSelectMenuPrefix(
        prefix: String,
        handler: suspend (SelectMenuInteraction) -> Unit,
    ) {
        registerSelectMenuPrefixInternal(prefix, ownerPlugin = null, handler = handler)
    }

    override fun registerModalPrefix(
        prefix: String,
        handler: suspend (ModalSubmitInteraction) -> Unit,
    ) {
        registerModalPrefixInternal(prefix, ownerPlugin = null, handler = handler)
    }

    override fun scopedForPlugin(pluginName: String): InteractionRouter {
        val normalized = pluginName.trim().lowercase()
        require(normalized.isNotEmpty()) { "Plugin name must not be blank" }
        return PluginScopedInteractionRouter(parent = this, ownerPlugin = normalized)
    }

    override fun unregisterPlugin(
        pluginName: String,
        recordDisabledNotice: Boolean,
    ): Set<String> {
        val normalized = pluginName.trim().lowercase()
        val bucket = pluginRoutes.remove(normalized) ?: return emptySet()

        val removedSlashCommands = linkedSetOf<String>()
        for (commandName in bucket.slashCommands) {
            if (slashCommands.remove(commandName) != null) {
                removedSlashCommands.add(commandName)
                if (recordDisabledNotice) {
                    disabledSlashCommands[commandName] = normalized
                }
            }
        }
        for (prefix in bucket.buttonPrefixes) {
            buttonPrefixes.remove(prefix)
        }
        for (prefix in bucket.selectMenuPrefixes) {
            selectMenuPrefixes.remove(prefix)
        }
        for (prefix in bucket.modalPrefixes) {
            modalPrefixes.remove(prefix)
        }
        return removedSlashCommands
    }

    override fun disabledCommandsFor(pluginName: String): Set<String> {
        val normalized = pluginName.trim().lowercase()
        return disabledSlashCommands.entries
            .asSequence()
            .filter { it.value == normalized }
            .map { it.key }
            .toSet()
    }

    override fun restoreDisabledCommands(
        pluginName: String,
        commandNames: Set<String>,
    ) {
        val normalized = pluginName.trim().lowercase()
        for (commandName in commandNames) {
            if (!slashCommands.containsKey(commandName)) {
                disabledSlashCommands[commandName] = normalized
            }
        }
    }

    override suspend fun dispatchSlashCommand(interaction: ChatInputCommandInteraction): Boolean {
        val commandName = interaction.command.rootName
        val handler = slashCommands[commandName]
        if (handler != null) {
            invokeSafely("slash", commandName) { handler(interaction) }
            return true
        }
        val disabledPlugin = disabledSlashCommands[commandName] ?: return false
        runCatching {
            disabledCommandResponder(interaction, disabledPlugin)
        }.onFailure { e ->
            if (e is CancellationException) throw e
            logger.warn("Failed to respond with disabled notice for command '{}': {}", commandName, e.message)
        }
        return true
    }

    override suspend fun dispatchButton(interaction: ButtonInteraction): Boolean {
        val componentId = interaction.componentId
        val entry = findLongestPrefix(buttonPrefixes, componentId) ?: return false
        invokeSafely("button", entry.key) { entry.value(interaction) }
        return true
    }

    override suspend fun dispatchSelectMenu(interaction: SelectMenuInteraction): Boolean {
        val componentId = interaction.componentId
        val entry = findLongestPrefix(selectMenuPrefixes, componentId) ?: return false
        invokeSafely("select_menu", entry.key) { entry.value(interaction) }
        return true
    }

    override suspend fun dispatchModal(interaction: ModalSubmitInteraction): Boolean {
        val modalId = interaction.modalId
        val entry = findLongestPrefix(modalPrefixes, modalId) ?: return false
        invokeSafely("modal", entry.key) { entry.value(interaction) }
        return true
    }

    override fun attachTo(kord: Kord) {
        val hasValidContext =
            runCatching {
                kord.coroutineContext.fold(true) { acc, _ -> acc }
            }.getOrDefault(false)
        if (!hasValidContext) {
            logger.debug("Skipping InteractionRouter Kord listener attachment: Kord coroutineContext is unavailable")
            return
        }
        if (!attached.compareAndSet(false, true)) {
            logger.warn("InteractionRouter is already attached to a Kord instance; ignoring duplicate attachTo call")
            return
        }
        attachListener("slash") { kord.on<ChatInputCommandInteractionCreateEvent> { dispatchSlashCommand(interaction) } }
        attachListener("button") { kord.on<ButtonInteractionCreateEvent> { dispatchButton(interaction) } }
        attachListener("select_menu") { kord.on<SelectMenuInteractionCreateEvent> { dispatchSelectMenu(interaction) } }
        attachListener("modal") { kord.on<ModalSubmitInteractionCreateEvent> { dispatchModal(interaction) } }
    }

    internal fun registerSlashCommandInternal(
        commandName: String,
        ownerPlugin: String?,
        handler: suspend (ChatInputCommandInteraction) -> Unit,
    ) {
        val normalized = commandName.trim()
        require(normalized.isNotEmpty()) { "Slash command name must not be blank" }
        val existing = slashCommands.putIfAbsent(normalized, handler)
        require(existing == null) { "Duplicate slash command registration for '$normalized'" }
        disabledSlashCommands.remove(normalized)
        if (ownerPlugin != null) {
            bucketFor(ownerPlugin).slashCommands.add(normalized)
        }
    }

    internal fun registerButtonPrefixInternal(
        prefix: String,
        ownerPlugin: String?,
        handler: suspend (ButtonInteraction) -> Unit,
    ) {
        registerPrefix(buttonPrefixes, prefix, "button", handler)
        if (ownerPlugin != null) {
            bucketFor(ownerPlugin).buttonPrefixes.add(prefix)
        }
    }

    internal fun registerSelectMenuPrefixInternal(
        prefix: String,
        ownerPlugin: String?,
        handler: suspend (SelectMenuInteraction) -> Unit,
    ) {
        registerPrefix(selectMenuPrefixes, prefix, "select menu", handler)
        if (ownerPlugin != null) {
            bucketFor(ownerPlugin).selectMenuPrefixes.add(prefix)
        }
    }

    internal fun registerModalPrefixInternal(
        prefix: String,
        ownerPlugin: String?,
        handler: suspend (ModalSubmitInteraction) -> Unit,
    ) {
        registerPrefix(modalPrefixes, prefix, "modal", handler)
        if (ownerPlugin != null) {
            bucketFor(ownerPlugin).modalPrefixes.add(prefix)
        }
    }

    private fun bucketFor(ownerPlugin: String): PluginRouteBucket = pluginRoutes.computeIfAbsent(ownerPlugin) { PluginRouteBucket() }

    private fun <T> registerPrefix(
        registry: ConcurrentHashMap<String, suspend (T) -> Unit>,
        prefix: String,
        kind: String,
        handler: suspend (T) -> Unit,
    ) {
        require(prefix.isNotBlank()) { "Interaction $kind prefix must not be blank" }
        val existing = registry.putIfAbsent(prefix, handler)
        require(existing == null) { "Duplicate $kind prefix registration for '$prefix'" }
    }

    private fun <T> findLongestPrefix(
        registry: Map<String, T>,
        id: String,
    ): Map.Entry<String, T>? =
        registry.entries
            .asSequence()
            .filter { id.startsWith(it.key) }
            .maxByOrNull { it.key.length }

    private fun attachListener(
        kind: String,
        attach: () -> Unit,
    ) {
        try {
            attach()
        } catch (e: Exception) {
            logger.warn("Could not attach {} interaction listener to Kord: {}", kind, e.message)
        }
    }

    private suspend fun invokeSafely(
        kind: String,
        routeKey: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            JsonLogger.error(
                layer = "PLUGIN",
                component = "InteractionRouter",
                operation = "dispatch_$kind",
                data = mapOf("route" to routeKey),
                errorMessage = e.message,
            )
            throw e
        }
    }

    private class PluginRouteBucket {
        val slashCommands: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val buttonPrefixes: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val selectMenuPrefixes: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val modalPrefixes: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    }
}

/**
 * Lightweight delegating [InteractionRouter] view attributing all registrations to [ownerPlugin]
 * without inheriting route state. Implements [InteractionRouter] directly rather than delegating
 * `by parent`: `by parent` would route [registerCommand] to the parent and bypass plugin
 * attribution, and would silently skip attribution on future interface methods. Inheriting the
 * [InteractionRouter.registerCommand] default lets it flow through [registerSlashCommand] and
 * attribute to [ownerPlugin].
 */
private class PluginScopedInteractionRouter(
    private val parent: DefaultInteractionRouter,
    private val ownerPlugin: String,
) : InteractionRouter {
    override fun registerSlashCommand(
        commandName: String,
        handler: suspend (ChatInputCommandInteraction) -> Unit,
    ) {
        parent.registerSlashCommandInternal(commandName, ownerPlugin, handler)
    }

    override fun registerButtonPrefix(
        prefix: String,
        handler: suspend (ButtonInteraction) -> Unit,
    ) {
        parent.registerButtonPrefixInternal(prefix, ownerPlugin, handler)
    }

    override fun registerSelectMenuPrefix(
        prefix: String,
        handler: suspend (SelectMenuInteraction) -> Unit,
    ) {
        parent.registerSelectMenuPrefixInternal(prefix, ownerPlugin, handler)
    }

    override fun registerModalPrefix(
        prefix: String,
        handler: suspend (ModalSubmitInteraction) -> Unit,
    ) {
        parent.registerModalPrefixInternal(prefix, ownerPlugin, handler)
    }

    override fun scopedForPlugin(pluginName: String): InteractionRouter = parent.scopedForPlugin(pluginName)

    override fun unregisterPlugin(
        pluginName: String,
        recordDisabledNotice: Boolean,
    ): Set<String> = parent.unregisterPlugin(pluginName, recordDisabledNotice)

    override fun disabledCommandsFor(pluginName: String): Set<String> = parent.disabledCommandsFor(pluginName)

    override fun restoreDisabledCommands(
        pluginName: String,
        commandNames: Set<String>,
    ) = parent.restoreDisabledCommands(pluginName, commandNames)

    override suspend fun dispatchSlashCommand(interaction: ChatInputCommandInteraction): Boolean = parent.dispatchSlashCommand(interaction)

    override suspend fun dispatchButton(interaction: ButtonInteraction): Boolean = parent.dispatchButton(interaction)

    override suspend fun dispatchSelectMenu(interaction: SelectMenuInteraction): Boolean = parent.dispatchSelectMenu(interaction)

    override suspend fun dispatchModal(interaction: ModalSubmitInteraction): Boolean = parent.dispatchModal(interaction)

    override fun attachTo(kord: Kord) = parent.attachTo(kord)
}
