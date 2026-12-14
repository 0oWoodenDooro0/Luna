package luna.plugin

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.core.entity.interaction.SelectMenuInteraction
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import luna.core.Command
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InteractionRouterTest {
    @Test
    fun `routes slash command by root name and returns false when unmatched`() =
        runTest {
            val router = InteractionRouter()
            val handled = mutableListOf<String>()
            router.registerSlashCommand("factory") { interaction ->
                handled.add(interaction.command.rootName)
            }

            val matched = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { matched.command.rootName } returns "factory"

            val unmatched = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { unmatched.command.rootName } returns "other"

            assertTrue(router.dispatchSlashCommand(matched), "Registered slash command should be dispatched")
            assertFalse(router.dispatchSlashCommand(unmatched), "Unregistered slash command should not be dispatched")
            assertEquals(listOf("factory"), handled)
        }

    @Test
    fun `routes button, select menu, and modal interactions by longest matching prefix`() =
        runTest {
            val router = InteractionRouter()
            val calls = mutableListOf<String>()

            router.registerButtonPrefix("factory:") { calls.add("btn:broad:${it.componentId}") }
            router.registerButtonPrefix("factory:edit:") { calls.add("btn:narrow:${it.componentId}") }
            router.registerSelectMenuPrefix("factory:select:") { calls.add("select:${it.componentId}") }
            router.registerModalPrefix("factory:modal:") { calls.add("modal:${it.modalId}") }

            val narrowButton = mockk<ButtonInteraction>(relaxed = true)
            every { narrowButton.componentId } returns "factory:edit:rover-1"

            val broadButton = mockk<ButtonInteraction>(relaxed = true)
            every { broadButton.componentId } returns "factory:refresh"

            val selectMenu = mockk<SelectMenuInteraction>(relaxed = true)
            every { selectMenu.componentId } returns "factory:select:machine"

            val modal = mockk<ModalSubmitInteraction>(relaxed = true)
            every { modal.modalId } returns "factory:modal:firmware"

            val unmatchedModal = mockk<ModalSubmitInteraction>(relaxed = true)
            every { unmatchedModal.modalId } returns "other:modal"

            assertTrue(router.dispatchButton(narrowButton), "Narrow button prefix should match")
            assertTrue(router.dispatchButton(broadButton), "Broad button prefix should match")
            assertTrue(router.dispatchSelectMenu(selectMenu), "Select menu prefix should match")
            assertTrue(router.dispatchModal(modal), "Modal prefix should match")
            assertFalse(router.dispatchModal(unmatchedModal), "Unregistered modal prefix should return false")

            assertEquals(
                listOf(
                    "btn:narrow:factory:edit:rover-1",
                    "btn:broad:factory:refresh",
                    "select:factory:select:machine",
                    "modal:factory:modal:firmware",
                ),
                calls,
            )
        }

    @Test
    fun `rejects blank or duplicate command and prefix registrations`() {
        val router = InteractionRouter()
        router.registerSlashCommand("factory") {}
        router.registerButtonPrefix("factory:") {}
        router.registerSelectMenuPrefix("factory:") {}
        router.registerModalPrefix("factory:") {}

        assertFailsWith<IllegalArgumentException> { router.registerSlashCommand("   ") {} }
        assertFailsWith<IllegalArgumentException> { router.registerSlashCommand("factory") {} }
        assertFailsWith<IllegalArgumentException> { router.registerButtonPrefix("") {} }
        assertFailsWith<IllegalArgumentException> { router.registerButtonPrefix("factory:") {} }
        assertFailsWith<IllegalArgumentException> { router.registerSelectMenuPrefix("factory:") {} }
        assertFailsWith<IllegalArgumentException> { router.registerModalPrefix("factory:") {} }
    }

    @Test
    fun `registerCommand dispatches command and emits structured COMMAND success telemetry`() =
        runTest {
            val router = InteractionRouter()
            val handled = mutableListOf<String>()
            val command =
                object : Command {
                    override val name: String = "shorten"
                    override val description: String = "Shorten URL"

                    override suspend fun register(kord: Kord) = Unit

                    override suspend fun handle(interaction: ChatInputCommandInteraction) {
                        handled.add(interaction.command.rootName)
                    }
                }

            router.registerCommand(command, component = "ShortenCommand", includeOptions = true)

            val interaction = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { interaction.command.rootName } returns "shorten"
            every { interaction.user.id } returns Snowflake(12345uL)
            every { interaction.command.options } returns mapOf("url" to mockk(relaxed = true))

            val events =
                captureJsonLogs {
                    assertTrue(router.dispatchSlashCommand(interaction), "Registered command should be dispatched")
                }

            assertEquals(listOf("shorten"), handled)
            assertEquals(1, events.size, "Expected exactly one COMMAND success log entry")
            val args = events.single().argumentArray.joinToString(" | ")
            assertTrue(args.contains("layer=COMMAND"), "Log must use COMMAND layer: $args")
            assertTrue(args.contains("component=ShortenCommand"), "Log must include component name: $args")
            assertTrue(args.contains("operation=handle"), "Log must use handle operation: $args")
            assertTrue(args.contains("status=SUCCESS"), "Log must record SUCCESS status: $args")
            assertTrue(args.contains("userId=12345"), "Log data must include userId: $args")
            assertTrue(args.contains("command=shorten"), "Log data must include command name: $args")
            assertTrue(args.contains("options="), "Log data must include options when includeOptions=true: $args")
        }

    @Test
    fun `registerCommand omits options by default and defaults component to command class name or command name`() =
        runTest {
            val router = InteractionRouter()
            val namedCommand = SampleCommand("preview")
            val anonymousCommand =
                object : Command {
                    override val name: String = "anon"
                    override val description: String = "Anonymous command"

                    override suspend fun register(kord: Kord) = Unit

                    override suspend fun handle(interaction: ChatInputCommandInteraction) = Unit
                }

            router.registerCommand(namedCommand)
            router.registerCommand(anonymousCommand)

            val namedIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { namedIx.command.rootName } returns "preview"
            every { namedIx.user.id } returns Snowflake(1uL)
            every { namedIx.command.options } returns mapOf("url" to mockk(relaxed = true))

            val anonIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { anonIx.command.rootName } returns "anon"
            every { anonIx.user.id } returns Snowflake(2uL)

            val events =
                captureJsonLogs {
                    assertTrue(router.dispatchSlashCommand(namedIx), "Named command should be dispatched")
                    assertTrue(router.dispatchSlashCommand(anonIx), "Anonymous command should be dispatched")
                }

            assertEquals(2, events.size, "Expected two COMMAND success log entries")
            val namedArgs = events[0].argumentArray.joinToString(" | ")
            assertTrue(namedArgs.contains("component=SampleCommand"), "Named command must use simpleName: $namedArgs")
            assertFalse(namedArgs.contains("options="), "Default includeOptions=false must omit options: $namedArgs")

            val anonArgs = events[1].argumentArray.joinToString(" | ")
            assertTrue(anonArgs.contains("component=anon"), "Anonymous command must fall back to command name: $anonArgs")
        }

    @Test
    fun `registerCommand logs COMMAND error telemetry and rethrows exception on failure`() =
        runTest {
            val router = InteractionRouter()
            val failingCommand =
                SampleCommand("mcp") {
                    throw IllegalStateException("webhook quota exceeded")
                }
            router.registerCommand(failingCommand)

            val interaction = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { interaction.command.rootName } returns "mcp"
            every { interaction.user.id } returns Snowflake(42uL)

            val events =
                captureJsonLogs {
                    val ex =
                        assertFailsWith<IllegalStateException> {
                            router.dispatchSlashCommand(interaction)
                        }
                    assertEquals("webhook quota exceeded", ex.message)
                }

            val commandErrors =
                events.filter { event ->
                    val args = event.argumentArray.joinToString(" | ")
                    args.contains("layer=COMMAND") && args.contains("status=FAILURE")
                }
            assertEquals(1, commandErrors.size, "Expected one COMMAND FAILURE log entry")
            val args = commandErrors.single().argumentArray.joinToString(" | ")
            assertTrue(args.contains("component=SampleCommand"), "Error log must include component: $args")
            assertTrue(args.contains("operation=handle"), "Error log must include operation: $args")
            assertTrue(args.contains("userId=42"), "Error log must include userId: $args")
            assertTrue(args.contains("command=mcp"), "Error log must include command name: $args")
            assertTrue(args.contains("error_message=webhook quota exceeded"), "Error log must include error message: $args")
        }

    @Test
    fun `registerCommand rethrows CancellationException without emitting error telemetry`() =
        runTest {
            val router = InteractionRouter()
            val cancelledCommand =
                SampleCommand("schedule") {
                    throw CancellationException("scope cancelled")
                }
            router.registerCommand(cancelledCommand)

            val interaction = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { interaction.command.rootName } returns "schedule"
            every { interaction.user.id } returns Snowflake(99uL)

            val events =
                captureJsonLogs {
                    assertFailsWith<CancellationException> {
                        router.dispatchSlashCommand(interaction)
                    }
                }

            assertTrue(events.isEmpty(), "CancellationException must not emit JsonLogger error telemetry: $events")
        }

    @Test
    fun `registerCommand rejects blank or duplicate command names`() {
        val router = InteractionRouter()
        router.registerCommand(SampleCommand("memory"))

        assertFailsWith<IllegalArgumentException> { router.registerCommand(SampleCommand("   ")) }
        assertFailsWith<IllegalArgumentException> { router.registerCommand(SampleCommand("memory")) }
    }

    @Test
    fun `scopedForPlugin tracks routes and unregisterPlugin removes only that plugin's routes`() =
        runTest {
            val disabledReplies = mutableListOf<Pair<String, String>>()
            val router =
                InteractionRouter(
                    disabledCommandResponder = { interaction, pluginName ->
                        disabledReplies.add(interaction.command.rootName to pluginName)
                    },
                )
            val calls = mutableListOf<String>()

            router.registerSlashCommand("plugin") { calls.add("host:plugin") }

            val pluginARouter = router.scopedForPlugin("undercover")
            pluginARouter.registerSlashCommand("undercover") { calls.add("a:undercover") }
            pluginARouter.registerButtonPrefix("undercover:btn:") { calls.add("a:btn") }
            pluginARouter.registerSelectMenuPrefix("undercover_vote") { calls.add("a:select") }
            pluginARouter.registerModalPrefix("undercover:modal:") { calls.add("a:modal") }

            val pluginBRouter = router.scopedForPlugin("curtly")
            pluginBRouter.registerSlashCommand("shorten") { calls.add("b:shorten") }

            val removed = router.unregisterPlugin("undercover")
            assertEquals(setOf("undercover"), removed)

            val hostIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { hostIx.command.rootName } returns "plugin"
            val aCmdIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { aCmdIx.command.rootName } returns "undercover"
            val bCmdIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { bCmdIx.command.rootName } returns "shorten"
            val aBtnIx = mockk<ButtonInteraction>(relaxed = true)
            every { aBtnIx.componentId } returns "undercover:btn:go"
            val aSelectIx = mockk<SelectMenuInteraction>(relaxed = true)
            every { aSelectIx.componentId } returns "undercover_vote"
            val aModalIx = mockk<ModalSubmitInteraction>(relaxed = true)
            every { aModalIx.modalId } returns "undercover:modal:1"

            assertTrue(router.dispatchSlashCommand(hostIx), "Host route must remain active after plugin unregister")
            assertTrue(router.dispatchSlashCommand(bCmdIx), "Sibling plugin route must remain active")
            assertTrue(
                router.dispatchSlashCommand(aCmdIx),
                "Disabled plugin slash command should be handled by disabled notice responder",
            )
            assertFalse(router.dispatchButton(aBtnIx), "Unregistered plugin button route must stop matching")
            assertFalse(router.dispatchSelectMenu(aSelectIx), "Unregistered plugin select menu route must stop matching")
            assertFalse(router.dispatchModal(aModalIx), "Unregistered plugin modal route must stop matching")

            assertEquals(listOf("host:plugin", "b:shorten"), calls)
            assertEquals(listOf("undercover" to "undercover"), disabledReplies)

            // Re-enabling plugin allows clean re-registration and clears disabled notice
            pluginARouter.registerSlashCommand("undercover") { calls.add("a:undercover:reloaded") }
            assertTrue(router.dispatchSlashCommand(aCmdIx), "Re-registered plugin command must dispatch again")
            assertEquals(listOf("host:plugin", "b:shorten", "a:undercover:reloaded"), calls)
            assertEquals(1, disabledReplies.size, "Disabled notice must not fire once command is re-registered")
        }

    @Test
    fun `scoped registerCommand attributes command to owning plugin and unregister triggers disabled notice`() =
        runTest {
            val disabledReplies = mutableListOf<Pair<String, String>>()
            val router =
                InteractionRouter(
                    disabledCommandResponder = { interaction, pluginName ->
                        disabledReplies.add(interaction.command.rootName to pluginName)
                    },
                )
            val handled = mutableListOf<String>()
            router.scopedForPlugin("undercover").registerCommand(
                SampleCommand("undercover") { handled.add(it.command.rootName) },
            )

            val ix = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { ix.command.rootName } returns "undercover"
            every { ix.user.id } returns Snowflake(77uL)
            assertTrue(router.dispatchSlashCommand(ix), "Scoped-registered command must dispatch while plugin is active")
            assertEquals(listOf("undercover"), handled)

            val removed = router.unregisterPlugin("undercover")
            assertEquals(setOf("undercover"), removed, "unregisterPlugin must remove the scoped-attributed command")

            assertTrue(router.dispatchSlashCommand(ix), "Disabled plugin command must be handled by disabled notice responder")
            assertEquals(listOf("undercover" to "undercover"), disabledReplies)
        }

    @Test
    fun `scopedForPlugin rejects blank plugin names`() {
        val router = InteractionRouter()

        assertFailsWith<IllegalArgumentException> { router.scopedForPlugin("   ") }
        assertFailsWith<IllegalArgumentException> { router.scopedForPlugin("") }
    }

    @Test
    fun `host router unregisters, records, restores, and dispatches plugin routes cleanly`() =
        runTest {
            val disabledReplies = mutableListOf<Pair<String, String>>()
            val router =
                InteractionRouter(
                    disabledCommandResponder = { interaction, pluginName ->
                        disabledReplies.add(interaction.command.rootName to pluginName)
                    },
                )
            val calls = mutableListOf<String>()
            router.scopedForPlugin("curtly").registerSlashCommand("shorten") { calls.add("shorten") }
            router.registerButtonPrefix("host:btn:") { calls.add("host:btn") }

            val removedWithoutNotice = router.unregisterPlugin("curtly", recordDisabledNotice = false)
            assertEquals(setOf("shorten"), removedWithoutNotice, "unregisterPlugin must remove the scoped-attributed command")
            assertTrue(
                router.disabledCommandsFor("curtly").isEmpty(),
                "recordDisabledNotice=false must not record a disabled command",
            )

            val shortenIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { shortenIx.command.rootName } returns "shorten"
            assertFalse(
                router.dispatchSlashCommand(shortenIx),
                "Unregistered command must not dispatch when no disabled notice was recorded",
            )

            router.restoreDisabledCommands("curtly", setOf("shorten"))
            assertEquals(setOf("shorten"), router.disabledCommandsFor("curtly"))
            assertTrue(
                router.dispatchSlashCommand(shortenIx),
                "Restored disabled command must hit the disabled notice responder",
            )
            assertEquals(listOf("shorten" to "curtly"), disabledReplies)

            val hostBtn = mockk<ButtonInteraction>(relaxed = true)
            every { hostBtn.componentId } returns "host:btn:go"
            assertTrue(router.dispatchButton(hostBtn), "Host button route must stay active")
            val unregisteredBtn = mockk<ButtonInteraction>(relaxed = true)
            every { unregisteredBtn.componentId } returns "curtly:btn:go"
            assertFalse(router.dispatchButton(unregisteredBtn), "Unregistered button prefix must return false")

            assertEquals(listOf("host:btn"), calls)
        }

    @Test
    fun `InteractionRouter factory returns DefaultInteractionRouter and DefaultInteractionRouter works directly`() =
        runTest {
            val routed: InteractionRouter = InteractionRouter()
            assertTrue(routed is DefaultInteractionRouter, "InteractionRouter() factory must return a DefaultInteractionRouter")

            val direct = DefaultInteractionRouter()
            direct.registerSlashCommand("direct") { }
            val ix = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { ix.command.rootName } returns "direct"
            assertTrue(direct.dispatchSlashCommand(ix), "DefaultInteractionRouter must dispatch its own registrations")
            assertFailsWith<IllegalArgumentException> {
                direct.registerSlashCommand("direct") { }
            }
        }

    @Test
    fun `scopedForPlugin returns a registration-only InteractionRegistrar without host lifecycle methods`() {
        val router = InteractionRouter()
        val scoped = router.scopedForPlugin("undercover")

        assertTrue(scoped is InteractionRegistrar, "Scoped handle must be an InteractionRegistrar")
        assertFalse(scoped is InteractionRouter, "Scoped handle must not expose host lifecycle or dispatch methods")
        assertFalse(scoped is DefaultInteractionRouter, "Scoped handle must not subclass DefaultInteractionRouter")

        val declaredFields = scoped.javaClass.declaredFields.associateBy({ it.name }) { it.type }
        assertEquals(setOf("parent", "ownerPlugin"), declaredFields.keys, "Scoped view must declare only parent and ownerPlugin fields")
        assertEquals(DefaultInteractionRouter::class.java, declaredFields["parent"], "parent field must reference the default router")
        assertEquals(String::class.java, declaredFields["ownerPlugin"], "ownerPlugin field must hold the normalized plugin name")
    }

    private class SampleCommand(
        override val name: String,
        private val onHandle: suspend (ChatInputCommandInteraction) -> Unit = {},
    ) : Command {
        override val description: String = "Sample command"

        override suspend fun register(kord: Kord) = Unit

        override suspend fun handle(interaction: ChatInputCommandInteraction) = onHandle(interaction)
    }

    private suspend fun captureJsonLogs(block: suspend () -> Unit): List<ILoggingEvent> {
        val jsonLogger = LoggerFactory.getLogger("JSON_LOGGER") as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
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
