package luna.plugin

import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.core.entity.interaction.SelectMenuInteraction
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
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
}
