package luna.factory

import dev.kord.common.entity.DiscordModal
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.DeferredEphemeralMessageInteractionResponseBehavior
import dev.kord.core.behavior.interaction.response.EphemeralMessageInteractionResponseBehavior
import dev.kord.core.entity.User
import dev.kord.core.entity.component.TextInputComponent
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.core.entity.interaction.SelectMenuInteraction
import dev.kord.rest.json.request.InteractionResponseCreateRequest
import dev.kord.rest.json.request.MultipartInteractionResponseModifyRequest
import dev.kord.rest.service.InteractionService
import dev.kord.rest.service.RestClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import luna.factory.service.FactoryGameService
import luna.factory.storage.FactoryGameDatabase
import luna.factory.storage.FactoryGameRepository
import luna.plugin.InteractionRouter
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FactoryInteractionHandlerTest {
    private var service: FactoryGameService? = null

    @AfterEach
    fun tearDown() {
        service?.close()
    }

    private fun createService(): FactoryGameService {
        val db = FactoryGameDatabase.openInMemory("factory_ix_test_${System.nanoTime()}")
        return FactoryGameService(FactoryGameRepository(db)).also { service = it }
    }

    private class Captured(
        var modify: MultipartInteractionResponseModifyRequest? = null,
        var modal: DiscordModal? = null,
    )

    private fun setupMockRest(): Triple<Kord, DeferredEphemeralMessageInteractionResponseBehavior, Captured> {
        val captured = Captured()
        val modifySlot = slot<MultipartInteractionResponseModifyRequest>()
        val modalSlot = slot<DiscordModal>()
        val interactionService = mockk<InteractionService>(relaxed = true)
        coEvery {
            interactionService.modifyInteractionResponse(any(), any(), capture(modifySlot))
        } answers {
            captured.modify = modifySlot.captured
            mockk(relaxed = true)
        }
        coEvery {
            interactionService.createModalInteractionResponse(any(), any(), capture(modalSlot))
        } answers {
            captured.modal = modalSlot.captured
            Unit
        }
        val restClient =
            mockk<RestClient>(relaxed = true) {
                every { interaction } returns interactionService
            }
        val kord =
            mockk<Kord>(relaxed = true) {
                every { rest } returns restClient
            }
        val deferred =
            mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true) {
                every { this@mockk.kord } returns kord
                every { applicationId } returns Snowflake(999L)
                every { token } returns "tok"
            }
        return Triple(kord, deferred, captured)
    }

    @Test
    fun `dashboard buttons refresh, rescue, and rescan dispatch via InteractionRouter`() =
        runTest {
            val svc = createService()
            svc.startHomestead("1001", "2002")
            val handler = FactoryInteractionHandler(serviceProvider = { svc })
            val router = InteractionRouter()
            handler.registerRoutes(router)

            val (kord, deferred, captured) = setupMockRest()
            val mockUser = mockk<User>(relaxed = true) { every { id } returns Snowflake(2002L) }

            val updateDeferred =
                mockk<EphemeralMessageInteractionResponseBehavior>(relaxed = true) {
                    every { this@mockk.kord } returns kord
                    every { applicationId } returns Snowflake(999L)
                    every { token } returns "tok"
                }

            val refreshBtn =
                mockk<ButtonInteraction>(relaxed = true) {
                    every { this@mockk.kord } returns kord
                    every { user } returns mockUser
                    every { componentId } returns FactoryInteractionHandler.BTN_REFRESH
                    every { data.guildId.value } returns Snowflake(1001L)
                    coEvery { deferEphemeralMessageUpdate() } returns updateDeferred
                }
            assertTrue(router.dispatchButton(refreshBtn), "Refresh button should route via InteractionRouter")
            assertNotNull(
                captured.modify
                    ?.request
                    ?.embeds
                    ?.value
                    ?.firstOrNull(),
                "Refresh should render updated embed",
            )

            val rescueBtn =
                mockk<ButtonInteraction>(relaxed = true) {
                    every { this@mockk.kord } returns kord
                    every { user } returns mockUser
                    every { componentId } returns FactoryInteractionHandler.BTN_RESCUE
                    every { data.guildId.value } returns Snowflake(1001L)
                    coEvery { deferEphemeralResponse() } returns deferred
                }
            assertTrue(router.dispatchButton(rescueBtn), "Rescue button should route via InteractionRouter")
            assertTrue(
                captured.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("無法出動"),
                "Rescue on non-stranded rover should report error",
            )

            val rescanBtn =
                mockk<ButtonInteraction>(relaxed = true) {
                    every { this@mockk.kord } returns kord
                    every { user } returns mockUser
                    every { componentId } returns FactoryInteractionHandler.BTN_RESCAN
                    every { data.guildId.value } returns Snowflake(1001L)
                    coEvery { deferEphemeralResponse() } returns deferred
                }
            assertTrue(router.dispatchButton(rescanBtn), "Rescan button should route via InteractionRouter")
            assertTrue(
                captured.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("無法執行"),
                "Rescan with active veins should report error",
            )
        }

    @Test
    fun `select menu opens pre-filled modal and modal submit updates firmware or preserves on syntax error`() =
        runTest {
            val svc = createService()
            svc.startHomestead("1001", "2002")
            svc.updateFirmware("1001", "2002", "rover", "rover.nav.setThrottle(0.25)")

            val handler = FactoryInteractionHandler(serviceProvider = { svc })
            val router = InteractionRouter()
            handler.registerRoutes(router)

            val (kord, deferred, captured) = setupMockRest()
            val mockUser = mockk<User>(relaxed = true) { every { id } returns Snowflake(2002L) }

            val selectIx =
                mockk<SelectMenuInteraction>(relaxed = true) {
                    every { this@mockk.kord } returns kord
                    every { id } returns Snowflake(777L)
                    every { token } returns "tok"
                    every { user } returns mockUser
                    every { componentId } returns FactoryInteractionHandler.SELECT_EDIT_MACHINE
                    every { values } returns listOf("rover")
                    every { data.guildId.value } returns Snowflake(1001L)
                }
            assertTrue(router.dispatchSelectMenu(selectIx), "Select menu should route via InteractionRouter")
            val modal = assertNotNull(captured.modal, "Select menu should open Modal")
            assertEquals("factory:modal:edit:rover", modal.customId)

            // Valid modal submit
            val validInput = mockk<TextInputComponent>(relaxed = true) { every { value } returns "rover.nav.setThrottle(0.9)" }
            val validModal =
                mockk<ModalSubmitInteraction>(relaxed = true) {
                    every { this@mockk.kord } returns kord
                    every { user } returns mockUser
                    every { modalId } returns "factory:modal:edit:rover"
                    every { textInputs } returns mapOf(FactoryInteractionHandler.MODAL_INPUT_FIRMWARE to validInput)
                    every { data.guildId.value } returns Snowflake(1001L)
                    coEvery { deferEphemeralResponse() } returns deferred
                }
            assertTrue(router.dispatchModal(validModal), "Modal submit should route via InteractionRouter")
            assertTrue(
                captured.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("已更新"),
                "Valid modal submit should update firmware",
            )
            assertEquals("rover.nav.setThrottle(0.9)", svc.getFirmware("1001", "2002", "rover"))

            // Invalid syntax modal submit -> preserves existing firmware
            val badInput = mockk<TextInputComponent>(relaxed = true) { every { value } returns "function broken(" }
            val badModal =
                mockk<ModalSubmitInteraction>(relaxed = true) {
                    every { this@mockk.kord } returns kord
                    every { user } returns mockUser
                    every { modalId } returns "factory:modal:edit:rover"
                    every { textInputs } returns mapOf(FactoryInteractionHandler.MODAL_INPUT_FIRMWARE to badInput)
                    every { data.guildId.value } returns Snowflake(1001L)
                    coEvery { deferEphemeralResponse() } returns deferred
                }
            assertTrue(router.dispatchModal(badModal), "Bad modal submit should route via InteractionRouter")
            assertTrue(
                captured.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("更新失敗"),
                "Bad syntax should report error",
            )
            assertEquals("rover.nav.setThrottle(0.9)", svc.getFirmware("1001", "2002", "rover"))
        }
}
