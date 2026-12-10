package luna.undercover

import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.OptionalSnowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.DeferredEphemeralMessageInteractionResponseBehavior
import dev.kord.core.cache.data.InteractionData
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SelectMenuInteraction
import dev.kord.core.event.Event
import dev.kord.rest.json.request.MultipartInteractionResponseModifyRequest
import dev.kord.rest.service.InteractionService
import dev.kord.rest.service.RestClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import luna.core.Command
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UndercoverPluginTest {
    private val guildId = Snowflake(123456789L)
    private val player1Id = Snowflake(1001L)
    private val player2Id = Snowflake(1002L)
    private val player3Id = Snowflake(1003L)

    private var testJob = Job()

    private fun createTestSqlite(): SqliteRuntime = mockk(relaxed = true)

    @BeforeEach
    fun setUp() {
        testJob = Job()
        UndercoverManager.activeGames.clear()
    }

    @AfterEach
    fun tearDown() {
        testJob.cancel()
        UndercoverManager.activeGames.clear()
    }

    private fun createMockKord(eventFlow: MutableSharedFlow<Event>): Kord =
        mockk<Kord>(relaxed = true) {
            every { events } returns eventFlow
            every { coroutineContext } returns Dispatchers.Unconfined + testJob
        }

    @Test
    fun `initialize registers undercover and reveal commands to kord`() =
        runTest {
            val mockUndercoverCommand =
                mockk<Command>(relaxed = true) {
                    every { name } returns "undercover"
                }
            val mockRevealCommand =
                mockk<Command>(relaxed = true) {
                    every { name } returns "reveal"
                }

            val eventFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventFlow)

            val plugin =
                UndercoverPlugin(
                    undercoverCommand = mockUndercoverCommand,
                    revealCommand = mockRevealCommand,
                )

            val router = InteractionRouter()
            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = createTestSqlite(),
                    interactionRouter = router,
                )

            plugin.initialize(context)

            coVerify(exactly = 1) { mockUndercoverCommand.register(mockKord) }
            coVerify(exactly = 1) { mockRevealCommand.register(mockKord) }
            assertEquals(0, eventFlow.subscriptionCount.value)

            val undercoverInteraction =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "undercover"
                }
            val revealInteraction =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "reveal"
                }

            assertTrue(
                router.dispatchSlashCommand(undercoverInteraction),
                "undercover command should route through InteractionRouter",
            )
            assertTrue(
                router.dispatchSlashCommand(revealInteraction),
                "reveal command should route through InteractionRouter",
            )
            coVerify(exactly = 1) { mockUndercoverCommand.handle(undercoverInteraction) }
            coVerify(exactly = 1) { mockRevealCommand.handle(revealInteraction) }
        }

    @Test
    fun `voting listener responds with warning when no active game exists`() =
        runTest {
            val eventFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventFlow)
            val router = InteractionRouter()

            val plugin = UndercoverPlugin()
            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = createTestSqlite(),
                    interactionRouter = router,
                )
            plugin.initialize(context)

            val modifySlot = slot<MultipartInteractionResponseModifyRequest>()
            val mockInteractionService = mockk<InteractionService>(relaxed = true)
            coEvery {
                mockInteractionService.modifyInteractionResponse(any(), any(), capture(modifySlot))
            } returns mockk(relaxed = true)
            val mockRestClient =
                mockk<RestClient>(relaxed = true) {
                    every { interaction } returns mockInteractionService
                }
            every { mockKord.rest } returns mockRestClient

            val mockData =
                mockk<InteractionData>(relaxed = true) {
                    every { guildId } returns OptionalSnowflake.Value(this@UndercoverPluginTest.guildId)
                }
            val mockResponse =
                mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true) {
                    every { kord } returns mockKord
                    every { applicationId } returns Snowflake(999L)
                    every { token } returns "tok"
                }
            val mockInteraction =
                mockk<SelectMenuInteraction>(relaxed = true) {
                    every { componentId } returns UndercoverPlugin.VOTE_COMPONENT_ID
                    every { data } returns mockData
                    every { user.id } returns player1Id
                    every { values } returns listOf(player2Id.toString())
                }
            coEvery { mockInteraction.deferEphemeralResponse() } returns mockResponse

            assertTrue(
                router.dispatchSelectMenu(mockInteraction),
                "undercover_vote select menu should route through InteractionRouter",
            )

            coVerify(exactly = 1) { mockInteraction.deferEphemeralResponse() }
            assertTrue(modifySlot.isCaptured, "No-active-game vote should send an interaction response")
            assertEquals("目前沒有正在進行的遊戲！", modifySlot.captured.request.content.value)
        }

    @Test
    fun `voting listener responds with warning when user is not a player in active game`() =
        runTest {
            UndercoverManager.activeGames[guildId] =
                UndercoverGame(
                    players = mapOf(player1Id to "Alice", player2Id to "Bob"),
                    spy = player2Id,
                    votes = mutableMapOf(),
                )

            val nonPlayerId = Snowflake(9999L)
            val eventFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventFlow)
            val router = InteractionRouter()

            val plugin = UndercoverPlugin()
            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = createTestSqlite(),
                    interactionRouter = router,
                )
            plugin.initialize(context)

            val mockData =
                mockk<InteractionData>(relaxed = true) {
                    every { guildId } returns OptionalSnowflake.Value(this@UndercoverPluginTest.guildId)
                }
            val mockResponse = mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true)
            val mockInteraction =
                mockk<SelectMenuInteraction>(relaxed = true) {
                    every { componentId } returns UndercoverPlugin.VOTE_COMPONENT_ID
                    every { data } returns mockData
                    every { user.id } returns nonPlayerId
                    every { values } returns listOf(player2Id.toString())
                }
            coEvery { mockInteraction.deferEphemeralResponse() } returns mockResponse

            assertTrue(
                router.dispatchSelectMenu(mockInteraction),
                "undercover_vote select menu should route through InteractionRouter",
            )

            val game = UndercoverManager.activeGames[guildId]
            assertNotNull(game)
            assertTrue(game.votes.isEmpty(), "Non-player vote should not be recorded")
            coVerify(exactly = 1) { mockInteraction.deferEphemeralResponse() }
        }

    @Test
    fun `voting listener records vote when player in active game submits valid vote`() =
        runTest {
            UndercoverManager.activeGames[guildId] =
                UndercoverGame(
                    players =
                        mapOf(
                            player1Id to "Alice",
                            player2Id to "Bob",
                            player3Id to "Charlie",
                        ),
                    spy = player2Id,
                    votes = mutableMapOf(),
                )

            val eventFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventFlow)
            val router = InteractionRouter()

            val plugin = UndercoverPlugin()
            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = createTestSqlite(),
                    interactionRouter = router,
                )
            plugin.initialize(context)

            val mockData =
                mockk<InteractionData>(relaxed = true) {
                    every { guildId } returns OptionalSnowflake.Value(this@UndercoverPluginTest.guildId)
                }
            val mockResponse = mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true)
            val mockInteraction =
                mockk<SelectMenuInteraction>(relaxed = true) {
                    every { componentId } returns UndercoverPlugin.VOTE_COMPONENT_ID
                    every { data } returns mockData
                    every { user.id } returns player1Id
                    every { values } returns listOf(player2Id.toString())
                }
            coEvery { mockInteraction.deferEphemeralResponse() } returns mockResponse

            assertTrue(
                router.dispatchSelectMenu(mockInteraction),
                "undercover_vote select menu should route through InteractionRouter",
            )

            val game = UndercoverManager.activeGames[guildId]
            assertNotNull(game)
            assertEquals(player2Id, game.votes[player1Id])
            coVerify(exactly = 1) { mockInteraction.deferEphemeralResponse() }
        }

    @Test
    fun `voting listener ignores events with different componentId`() =
        runTest {
            val eventFlow = MutableSharedFlow<Event>()
            val mockKord = createMockKord(eventFlow)
            val router = InteractionRouter()

            val plugin = UndercoverPlugin()
            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = createTestSqlite(),
                    interactionRouter = router,
                )
            plugin.initialize(context)

            val mockInteraction =
                mockk<SelectMenuInteraction>(relaxed = true) {
                    every { componentId } returns "other_component"
                }

            assertFalse(
                router.dispatchSelectMenu(mockInteraction),
                "Unrelated select menu componentId should not match UndercoverPlugin route",
            )

            val prefixedInteraction =
                mockk<SelectMenuInteraction>(relaxed = true) {
                    every { componentId } returns "${UndercoverPlugin.VOTE_COMPONENT_ID}_other"
                }
            router.dispatchSelectMenu(prefixedInteraction)

            coVerify(exactly = 0) { mockInteraction.deferEphemeralResponse() }
            coVerify(exactly = 0) { prefixedInteraction.deferEphemeralResponse() }
        }

    @Test
    fun `shutdown clears active games`() =
        runTest {
            UndercoverManager.activeGames[guildId] =
                UndercoverGame(
                    players = mapOf(player1Id to "Alice"),
                    spy = player1Id,
                    votes = mutableMapOf(),
                )

            val plugin = UndercoverPlugin()
            plugin.shutdown()

            assertTrue(UndercoverManager.activeGames.isEmpty())
        }
}
