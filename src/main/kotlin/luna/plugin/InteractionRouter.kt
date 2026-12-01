package luna.plugin

import dev.kord.core.Kord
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Centralized Discord interaction dispatcher shared across [LunaPlugin] instances via [PluginContext].
 * Routes Slash Commands by exact root command name and Button, Select Menu, and Modal Submit
 * interactions by longest matching custom-ID prefix.
 */
class InteractionRouter {
    private val logger = LoggerFactory.getLogger(InteractionRouter::class.java)
    private val attached = AtomicBoolean(false)

    private val slashCommands = ConcurrentHashMap<String, suspend (ChatInputCommandInteraction) -> Unit>()
    private val buttonPrefixes = ConcurrentHashMap<String, suspend (ButtonInteraction) -> Unit>()
    private val selectMenuPrefixes = ConcurrentHashMap<String, suspend (SelectMenuInteraction) -> Unit>()
    private val modalPrefixes = ConcurrentHashMap<String, suspend (ModalSubmitInteraction) -> Unit>()

    fun registerSlashCommand(
        commandName: String,
        handler: suspend (ChatInputCommandInteraction) -> Unit,
    ) {
        val normalized = commandName.trim()
        require(normalized.isNotEmpty()) { "Slash command name must not be blank" }
        val existing = slashCommands.putIfAbsent(normalized, handler)
        require(existing == null) { "Duplicate slash command registration for '$normalized'" }
    }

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
    ) {
        registerPrefix(buttonPrefixes, prefix, "button", handler)
    }

    fun registerSelectMenuPrefix(
        prefix: String,
        handler: suspend (SelectMenuInteraction) -> Unit,
    ) {
        registerPrefix(selectMenuPrefixes, prefix, "select menu", handler)
    }

    fun registerModalPrefix(
        prefix: String,
        handler: suspend (ModalSubmitInteraction) -> Unit,
    ) {
        registerPrefix(modalPrefixes, prefix, "modal", handler)
    }

    suspend fun dispatchSlashCommand(interaction: ChatInputCommandInteraction): Boolean {
        val commandName = interaction.command.rootName
        val handler = slashCommands[commandName] ?: return false
        invokeSafely("slash", commandName) { handler(interaction) }
        return true
    }

    suspend fun dispatchButton(interaction: ButtonInteraction): Boolean {
        val componentId = interaction.componentId
        val entry = findLongestPrefix(buttonPrefixes, componentId) ?: return false
        invokeSafely("button", entry.key) { entry.value(interaction) }
        return true
    }

    suspend fun dispatchSelectMenu(interaction: SelectMenuInteraction): Boolean {
        val componentId = interaction.componentId
        val entry = findLongestPrefix(selectMenuPrefixes, componentId) ?: return false
        invokeSafely("select_menu", entry.key) { entry.value(interaction) }
        return true
    }

    suspend fun dispatchModal(interaction: ModalSubmitInteraction): Boolean {
        val modalId = interaction.modalId
        val entry = findLongestPrefix(modalPrefixes, modalId) ?: return false
        invokeSafely("modal", entry.key) { entry.value(interaction) }
        return true
    }

    /**
     * Attaches Kord event listeners once so all registered plugin routes receive live Discord interactions.
     */
    fun attachTo(kord: Kord) {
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
}
