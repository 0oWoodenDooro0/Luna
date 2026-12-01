package luna.factory

import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import luna.config.EnvReader
import luna.core.Command
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FactoryGamePluginTest {
    @Test
    fun `plugin defaults to disabled and registers factory command on interactionRouter when initialized`() =
        runTest {
            val mockCommand = mockk<Command>(relaxed = true)
            every { mockCommand.name } returns "factory"

            var openedPath: Path? = null
            val fakeDb = mockk<Database>(relaxed = true)
            val plugin =
                FactoryGamePlugin(
                    factoryCommand = mockCommand,
                    databaseOpener = { path ->
                        openedPath = path
                        fakeDb
                    },
                )

            assertFalse(plugin.defaultEnabled, "FactoryGamePlugin should default to opt-in disabled")

            val router = InteractionRouter()
            val dataDir = Path.of("/tmp/luna-factory-test")
            val context =
                DefaultPluginContext(
                    kord = mockk(relaxed = true),
                    routing = mockk(relaxed = true),
                    database = mockk(relaxed = true),
                    interactionRouter = router,
                    dataDir = dataDir,
                )

            plugin.initialize(context)

            assertEquals(dataDir.resolve("factory-game.db"), openedPath)
            coVerify(exactly = 1) { mockCommand.register(context.kord) }

            val interaction = mockk<ChatInputCommandInteraction>(relaxed = true)
            every { interaction.command.rootName } returns "factory"
            coEvery { mockCommand.handle(interaction) } returns Unit

            assertTrue(router.dispatchSlashCommand(interaction), "Factory command should route via InteractionRouter")
            coVerify(exactly = 1) { mockCommand.handle(interaction) }
        }

    @Test
    fun `plugin respects FACTORY_GAME_DB_PATH env override`() {
        val plugin = FactoryGamePlugin(databaseOpener = { mockk(relaxed = true) })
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
