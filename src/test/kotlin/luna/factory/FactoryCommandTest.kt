package luna.factory

import dev.kord.common.entity.DiscordModal
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.DeferredEphemeralMessageInteractionResponseBehavior
import dev.kord.core.entity.Attachment
import dev.kord.core.entity.User
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FactoryCommandTest {
    private var service: FactoryGameService? = null

    @AfterEach
    fun tearDown() {
        service?.close()
    }

    private fun createService(): FactoryGameService {
        val db = FactoryGameDatabase.openInMemory("factory_cmd_test_${System.nanoTime()}")
        return FactoryGameService(FactoryGameRepository(db)).also { service = it }
    }

    private class CapturedResponses(
        var modify: MultipartInteractionResponseModifyRequest? = null,
        var modal: DiscordModal? = null,
    )

    private fun mockSubCommandInteraction(
        subCommandName: String,
        guildId: Snowflake? = Snowflake(1001L),
        userId: Snowflake = Snowflake(2002L),
        strings: Map<String, String> = emptyMap(),
        integers: Map<String, Long> = emptyMap(),
        attachments: Map<String, Attachment> = emptyMap(),
    ): Pair<ChatInputCommandInteraction, CapturedResponses> {
        val captured = CapturedResponses()
        val modifySlot = slot<MultipartInteractionResponseModifyRequest>()
        val modalSlot = slot<DiscordModal>()

        val mockInteractionService = mockk<InteractionService>(relaxed = true)
        coEvery {
            mockInteractionService.modifyInteractionResponse(any(), any(), capture(modifySlot))
        } answers {
            captured.modify = modifySlot.captured
            mockk(relaxed = true)
        }
        coEvery {
            mockInteractionService.createModalInteractionResponse(any(), any(), capture(modalSlot))
        } answers {
            captured.modal = modalSlot.captured
            Unit
        }

        val mockRestClient =
            mockk<RestClient>(relaxed = true) {
                every { interaction } returns mockInteractionService
            }
        val mockKord =
            mockk<Kord>(relaxed = true) {
                every { rest } returns mockRestClient
            }
        val mockDeferred =
            mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true) {
                every { kord } returns mockKord
                every { applicationId } returns Snowflake(999L)
                every { token } returns "tok"
            }
        val mockUser =
            mockk<User>(relaxed = true) {
                every { id } returns userId
            }
        val mockSubCommand =
            mockk<SubCommand>(relaxed = true) {
                every { name } returns subCommandName
                every { this@mockk.strings } returns strings
                every { this@mockk.integers } returns integers
                every { this@mockk.attachments } returns attachments
            }
        val interaction =
            mockk<ChatInputCommandInteraction>(relaxed = true) {
                every { kord } returns mockKord
                every { id } returns Snowflake(555L)
                every { token } returns "tok"
                every { user } returns mockUser
                every { command } returns mockSubCommand
                every { data.guildId.value } returns guildId
                coEvery { deferEphemeralResponse() } returns mockDeferred
            }
        return interaction to captured
    }

    @Test
    fun `gameplay subcommands reject DM invocations while docs works in DMs`() =
        runTest {
            val svc = createService()
            val command = FactoryCommand(serviceProvider = { svc })

            val (startDm, startCaptured) = mockSubCommandInteraction("start", guildId = null)
            command.handle(startDm)
            val startMsg =
                startCaptured.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
            assertTrue(startMsg.contains("伺服器"), "DM /factory start should be rejected with guild-only message")

            val (docsDm, docsCaptured) =
                mockSubCommandInteraction("docs", guildId = null, strings = mapOf("machine" to "rover"))
            command.handle(docsDm)
            val docsMsg =
                docsCaptured.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
            assertTrue(docsMsg.contains("rover.nav"), "DM /factory docs should work and return rover docs")
        }

    @Test
    fun `start, dashboard, trade, shop, rescue, and rescan work end-to-end against FactoryGameService`() =
        runTest {
            val svc = createService()
            val command = FactoryCommand(serviceProvider = { svc })

            // 1. start
            val (startIx, startCap) = mockSubCommandInteraction("start")
            command.handle(startIx)
            assertTrue(
                startCap.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("已建立"),
                "start should create homestead",
            )

            // 2. dashboard
            val (dashIx, dashCap) = mockSubCommandInteraction("dashboard")
            command.handle(dashIx)
            val dashEmbed =
                dashCap.modify
                    ?.request
                    ?.embeds
                    ?.value
                    ?.firstOrNull()
            assertNotNull(dashEmbed, "dashboard should include an embed")
            assertTrue(
                dashEmbed.title.value
                    .orEmpty()
                    .contains("Factory"),
                "dashboard embed title should mention Factory",
            )
            val components =
                dashCap.modify
                    ?.request
                    ?.components
                    ?.value
                    .orEmpty()
            assertTrue(components.size >= 2, "dashboard should include button row and select menu row")

            // 3. trade invalid ore / no stock
            val (tradeIx, tradeCap) =
                mockSubCommandInteraction("trade", strings = mapOf("ore" to "iron"), integers = mapOf("amount" to 5L))
            command.handle(tradeIx)
            assertTrue(
                tradeCap.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("失敗"),
                "trade with empty storage should fail cleanly",
            )

            // 4. shop insufficient credits
            val (shopIx, shopCap) = mockSubCommandInteraction("shop", strings = mapOf("item" to "battery"))
            command.handle(shopIx)
            assertTrue(
                shopCap.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("失敗"),
                "shop without credits should fail cleanly",
            )

            // 5. rescue when not stranded
            val (rescueIx, rescueCap) = mockSubCommandInteraction("rescue")
            command.handle(rescueIx)
            assertTrue(
                rescueCap.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("無法出動"),
                "rescue when not stranded should fail cleanly",
            )

            // 6. rescan when active veins remain
            val (rescanIx, rescanCap) = mockSubCommandInteraction("rescan")
            command.handle(rescanIx)
            assertTrue(
                rescanCap.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("無法執行"),
                "rescan with active veins should fail cleanly",
            )
        }

    @Test
    fun `edit without file opens pre-filled modal and edit with lua file updates firmware`() =
        runTest {
            val svc = createService()
            svc.startHomestead("1001", "2002")
            svc.updateFirmware("1001", "2002", "rover", "-- initial\nrover.nav.setThrottle(0.5)")

            val loader =
                FirmwareAttachmentLoader { _, _ ->
                    "-- updated\nrover.nav.setThrottle(1.0)".toByteArray(Charsets.UTF_8)
                }
            val command = FactoryCommand(serviceProvider = { svc }, attachmentLoader = loader)

            // Without file -> Modal
            val (modalIx, modalCap) =
                mockSubCommandInteraction("edit", strings = mapOf("machine" to "rover"))
            command.handle(modalIx)
            val modal = assertNotNull(modalCap.modal, "edit without file should open a Discord Modal")
            assertEquals("factory:modal:edit:rover", modal.customId, "Modal customId should target rover")

            // With file -> upload & hot-reload
            val attachment =
                mockk<Attachment>(relaxed = true) {
                    every { filename } returns "rover.lua"
                    every { contentType } returns "text/x-lua"
                    every { size } returns 40
                    every { url } returns "https://cdn.discordapp.com/attachments/1/2/rover.lua"
                }
            val (fileIx, fileCap) =
                mockSubCommandInteraction(
                    "edit",
                    strings = mapOf("machine" to "rover"),
                    attachments = mapOf("file" to attachment),
                )
            command.handle(fileIx)
            assertTrue(
                fileCap.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
                    .contains("已更新"),
                "Valid .lua file should update firmware",
            )
            assertEquals("-- updated\nrover.nav.setThrottle(1.0)", svc.getFirmware("1001", "2002", "rover"))
        }

    @Test
    fun `edit with invalid lua syntax preserves existing firmware and reports diagnostic`() =
        runTest {
            val svc = createService()
            svc.startHomestead("1001", "2002")
            svc.updateFirmware("1001", "2002", "rover", "rover.nav.setThrottle(0.5)")

            val loader =
                FirmwareAttachmentLoader { _, _ ->
                    "if true then\n  -- missing end".toByteArray(Charsets.UTF_8)
                }
            val command = FactoryCommand(serviceProvider = { svc }, attachmentLoader = loader)

            val attachment =
                mockk<Attachment>(relaxed = true) {
                    every { filename } returns "broken.lua"
                    every { contentType } returns "text/x-lua"
                    every { size } returns 28
                    every { url } returns "https://cdn.discordapp.com/attachments/1/2/broken.lua"
                }
            val (fileIx, fileCap) =
                mockSubCommandInteraction(
                    "edit",
                    strings = mapOf("machine" to "rover"),
                    attachments = mapOf("file" to attachment),
                )
            command.handle(fileIx)

            val msg =
                fileCap.modify
                    ?.request
                    ?.content
                    ?.value
                    .orEmpty()
            assertTrue(msg.contains("更新失敗"), "Syntax error should report failure")
            assertEquals("rover.nav.setThrottle(0.5)", svc.getFirmware("1001", "2002", "rover"))
        }
}
