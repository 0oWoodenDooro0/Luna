package luna.factory

import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.core.entity.interaction.SelectMenuInteraction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import luna.config.EnvReader
import luna.core.Command
import luna.factory.service.FactoryGameService
import luna.factory.storage.FactoryGameDatabase
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FactoryGamePluginTest {
    @Test
    fun `plugin defaults to disabled, wires service loop and interactionRouter routes, and shuts down cleanly`() =
        runTest {
            val mockCommand = mockk<Command>(relaxed = true)
            every { mockCommand.name } returns "factory"

            var openedPath: Path? = null
            val fakeDb = mockk<Database>(relaxed = true)
            val fakeJob = Job()
            val mockService =
                mockk<FactoryGameService>(relaxed = true) {
                    every { startLoop(any(), any()) } returns fakeJob
                }

            val plugin =
                FactoryGamePlugin(
                    factoryCommand = mockCommand,
                    databaseOpener = { path ->
                        openedPath = path
                        fakeDb
                    },
                    serviceBuilder = { mockService },
                )

            assertFalse(plugin.defaultEnabled, "FactoryGamePlugin should default to opt-in disabled")

            val router = InteractionRouter()
            val pluginScope = CoroutineScope(SupervisorJob())
            val dataDir = Path.of("/tmp/luna-factory-test")
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    interactionRouter = router,
                    pluginScope = pluginScope,
                    dataDir = dataDir,
                )

            plugin.initialize(context)

            assertEquals(dataDir.resolve("factory-game.db"), openedPath)
            assertNotNull(plugin.gameService, "FactoryGameService should be initialized")
            verify(exactly = 1) { mockService.startLoop(pluginScope, any()) }
            coVerify(exactly = 1) { mockCommand.register(context.kord) }

            val slashIx = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { slashIx.command.rootName } returns "factory"
            coEvery { mockCommand.handle(slashIx) } returns Unit
            assertTrue(router.dispatchSlashCommand(slashIx), "Factory command should route via InteractionRouter")
            coVerify(exactly = 1) { mockCommand.handle(slashIx) }

            // Verify factory: button, select menu, and modal prefixes are registered
            val btnIx =
                mockk<ButtonInteraction>(relaxed = true) {
                    every { componentId } returns "factory:btn:rescue"
                    every { data.guildId.value } returns null
                }
            assertTrue(router.dispatchButton(btnIx), "factory:btn: prefix should be registered on InteractionRouter")

            val selectIx =
                mockk<SelectMenuInteraction>(relaxed = true) {
                    every { componentId } returns "factory:select:edit"
                    every { data.guildId.value } returns null
                }
            assertTrue(router.dispatchSelectMenu(selectIx), "factory:select: prefix should be registered on InteractionRouter")

            val modalIx =
                mockk<ModalSubmitInteraction>(relaxed = true) {
                    every { modalId } returns "factory:modal:edit:rover"
                    every { data.guildId.value } returns null
                }
            assertTrue(router.dispatchModal(modalIx), "factory:modal: prefix should be registered on InteractionRouter")

            // Verify clean shutdown cancels tick job and closes service
            plugin.shutdown()
            assertTrue(fakeJob.isCancelled, "shutdown() should cancel the simulation tick job")
            assertNull(plugin.tickJob, "tickJob should be cleared on shutdown")
            assertNull(plugin.gameService, "gameService should be cleared on shutdown")
            verify(exactly = 1) { mockService.close() }
            pluginScope.cancel()
        }

    @Test
    fun `plugin respects FACTORY_GAME_DB_PATH env override`() {
        val plugin =
            FactoryGamePlugin(
                databaseOpener = { mockk(relaxed = true) },
                serviceBuilder = { mockk(relaxed = true) },
            )
        val context =
            DefaultPluginContext(
                kord = mockk(relaxed = true),
                routing = mockk(relaxed = true),
                database = mockk(relaxed = true),
                env = EnvReader.of(mapOf("FACTORY_GAME_DB_PATH" to "/var/data/custom-factory.db")),
                dataDir = Path.of("/tmp/ignored"),
            )

        assertEquals(Path.of("/var/data/custom-factory.db"), plugin.resolveDatabasePath(context))
    }

    @Test
    fun `plugin wires real FactoryGameRepository and FactoryGameService on in-memory SQLite`() =
        runTest {
            val inMemoryDb = FactoryGameDatabase.openInMemory("factory_plugin_real_test_${System.nanoTime()}")
            val plugin = FactoryGamePlugin(databaseOpener = { inMemoryDb })
            val pluginScope = CoroutineScope(SupervisorJob())
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    interactionRouter = InteractionRouter(),
                    pluginScope = pluginScope,
                    dataDir = Path.of("/tmp/luna-factory-real-test"),
                )

            plugin.initialize(context)
            val service = assertNotNull(plugin.gameService, "Real FactoryGameService should be created")
            val outcome = service.startHomestead("guild-1", "user-1")
            assertTrue(outcome.created, "Service wired by plugin should create homesteads")

            plugin.shutdown()
            pluginScope.cancel()
        }

    @Test
    fun `factory docs command resolves overview, specific machine doc, and unknown machine error`() {
        val command = FactoryCommand()

        val overview = command.resolveDocsResponse(null)
        assertTrue(overview.contains("rover"), "Overview should list rover")
        assertTrue(overview.contains("solar-panel"), "Overview should list solar-panel")
        assertTrue(overview.contains("exchange-shop"), "Overview should list exchange-shop")

        val roverDoc = command.resolveDocsResponse("rover")
        assertTrue(roverDoc.contains("rover.nav"), "Rover doc should include rover.nav namespace")
        assertTrue(roverDoc.contains("rover.nav.setTarget(x, y)"), "Rover doc should include setTarget")
        assertTrue(roverDoc.contains("rover.nav.setThrottle(throttle)"), "Rover doc should include setThrottle")

        val unknownDoc = command.resolveDocsResponse("warp-drive")
        assertTrue(unknownDoc.contains("找不到機器"), "Unknown machine query should return a clear error")
        assertTrue(unknownDoc.contains("`rover`"), "Unknown machine error should list valid machine IDs")
    }
}
