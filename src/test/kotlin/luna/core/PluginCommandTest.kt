package luna.core

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.DeferredEphemeralMessageInteractionResponseBehavior
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.rest.json.request.ApplicationCommandCreateRequest
import dev.kord.rest.json.request.MultipartInteractionResponseModifyRequest
import dev.kord.rest.service.InteractionService
import dev.kord.rest.service.RestClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import luna.plugin.DefaultPluginContext
import luna.plugin.LunaPlugin
import luna.plugin.PluginContext
import luna.plugin.PluginLoader
import luna.plugin.PluginStateStorage
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PluginCommandTest {
    private val adminUserId = Snowflake(111111111111111111uL)
    private val outsiderUserId = Snowflake(999999999999999999uL)

    private fun createInMemorySqlite(): SqliteRuntime =
        SqliteRuntime.fromDatabase(
            Database.connect(
                "jdbc:h2:mem:plugin_cmd_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                driver = "org.h2.Driver",
            ),
        )

    private fun setupEphemeralInteraction(
        userId: Snowflake,
        subCommandName: String,
        strings: Map<String, String> = emptyMap(),
        booleans: Map<String, Boolean> = emptyMap(),
    ): Pair<ChatInputCommandInteraction, () -> String?> {
        val capturedModify = slot<MultipartInteractionResponseModifyRequest>()
        var capturedContent: String? = null

        val mockInteractionService = mockk<InteractionService>(relaxed = true)
        coEvery {
            mockInteractionService.modifyInteractionResponse(any(), any(), capture(capturedModify))
        } answers {
            capturedContent = capturedModify.captured.request.content.value
            mockk(relaxed = true)
        }

        val mockRestClient =
            mockk<RestClient>(relaxed = true) {
                every { interaction } returns mockInteractionService
            }
        val mockKord =
            mockk<Kord>(relaxed = true) {
                every { rest } returns mockRestClient
            }

        val mockResponse =
            mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true) {
                every { kord } returns mockKord
                every { applicationId } returns Snowflake(999uL)
                every { token } returns "ephemeral-token"
            }

        val mockSubCommand =
            mockk<SubCommand>(relaxed = true) {
                every { name } returns subCommandName
                every { rootName } returns "plugin"
                every { this@mockk.strings } returns strings
                every { this@mockk.booleans } returns booleans
            }

        val mockInteraction =
            mockk<ChatInputCommandInteraction>(relaxed = true) {
                every { user.id } returns userId
                every { command } returns mockSubCommand
                coEvery { deferEphemeralResponse() } returns mockResponse
            }

        return mockInteraction to { capturedContent }
    }

    @Test
    fun `rejects all users fail-closed when LUNA_ADMIN_DISCORD_USER_IDS is unconfigured`() =
        runTest {
            val sqlite = createInMemorySqlite()
            val plugin = samplePlugin("undercover")
            val loader = PluginLoader(plugins = listOf(plugin))
            val context = DefaultPluginContext(kord = mockk(relaxed = true), routing = mockk(relaxed = true), sqlite = sqlite)
            loader.initializePlugins(context)

            val command = PluginCommand(adminConfig = AdminConfig(emptySet()), pluginLoader = loader)
            val (interaction, content) =
                setupEphemeralInteraction(
                    userId = adminUserId,
                    subCommandName = "toggle",
                    strings = mapOf("plugin" to "undercover"),
                    booleans = mapOf("enabled" to true),
                )

            command.handle(interaction)

            coVerify(exactly = 1) { interaction.deferEphemeralResponse() }
            val reply = content()
            assertNotNull(reply)
            assertTrue(reply.contains("LUNA_ADMIN_DISCORD_USER_IDS"), "Unconfigured rejection must mention env key: $reply")
            assertTrue(loader.plugins.isEmpty(), "Rejected call must not enable plugin")
        }

    @Test
    fun `rejects non-operator user and does not mutate plugin state`() =
        runTest {
            val sqlite = createInMemorySqlite()
            val plugin = samplePlugin("undercover")
            val loader = PluginLoader(plugins = listOf(plugin))
            val context = DefaultPluginContext(kord = mockk(relaxed = true), routing = mockk(relaxed = true), sqlite = sqlite)
            loader.initializePlugins(context)

            val command = PluginCommand(adminConfig = AdminConfig(setOf(adminUserId)), pluginLoader = loader)
            val (interaction, content) =
                setupEphemeralInteraction(
                    userId = outsiderUserId,
                    subCommandName = "toggle",
                    strings = mapOf("plugin" to "undercover"),
                    booleans = mapOf("enabled" to true),
                )

            command.handle(interaction)

            val reply = content()
            assertNotNull(reply)
            assertTrue(reply.contains("沒有權限"), "Unauthorized reply must deny permission: $reply")
            assertTrue(loader.plugins.isEmpty(), "Unauthorized user must not enable plugin")
        }

    @Test
    fun `authorized operator can list, enable, repeat-enable, and disable plugins with SQLite persistence`() =
        runTest {
            val sqlite = createInMemorySqlite()
            val storage = PluginStateStorage(sqlite)
            val loader = PluginLoader(plugins = listOf(samplePlugin("chatter"), samplePlugin("undercover")))
            val context = DefaultPluginContext(kord = mockk(relaxed = true), routing = mockk(relaxed = true), sqlite = sqlite)
            loader.initializePlugins(context, storage)

            val command = PluginCommand(adminConfig = AdminConfig(setOf(adminUserId)), pluginLoader = loader)

            // 1. /plugin list (both disabled)
            val (listIx1, listContent1) = setupEphemeralInteraction(adminUserId, "list")
            command.handle(listIx1)
            val listReply1 = requireNotNull(listContent1())
            assertTrue(listReply1.contains("chatter"), "List must show chatter: $listReply1")
            assertTrue(listReply1.contains("undercover"), "List must show undercover: $listReply1")
            assertTrue(listReply1.contains("0 / 共 2"), "Initial enabled count must be 0/2: $listReply1")

            // 2. /plugin toggle undercover true
            val (enableIx, enableContent) =
                setupEphemeralInteraction(
                    userId = adminUserId,
                    subCommandName = "toggle",
                    strings = mapOf("plugin" to "undercover"),
                    booleans = mapOf("enabled" to true),
                )
            command.handle(enableIx)
            val enableReply = requireNotNull(enableContent())
            assertTrue(enableReply.contains("已即時啟用") && enableReply.contains("undercover"), "Enable reply mismatch: $enableReply")
            assertTrue(storage.isEnabled("undercover"), "Enabled state must be persisted in SQLite")
            assertEquals(listOf("undercover"), loader.plugins.map { it.name })

            // 2b. /plugin list includes last update metadata (timestamp + operator ID) for toggled plugin
            val (listIx2, listContent2) = setupEphemeralInteraction(adminUserId, "list")
            command.handle(listIx2)
            val listReply2 = requireNotNull(listContent2())
            assertTrue(listReply2.contains("1 / 共 2"), "Updated enabled count must be 1/2: $listReply2")
            assertTrue(listReply2.contains("最後更新：<t:"), "List must include last update timestamp: $listReply2")
            assertTrue(listReply2.contains(adminUserId.toString()), "List must include operator ID: $listReply2")
            assertTrue(listReply2.contains("（預設）"), "Unmodified plugin must show default marker: $listReply2")

            // 3. Repeat enable reports already in state
            val (repeatIx, repeatContent) =
                setupEphemeralInteraction(
                    userId = adminUserId,
                    subCommandName = "toggle",
                    strings = mapOf("plugin" to "undercover"),
                    booleans = mapOf("enabled" to true),
                )
            command.handle(repeatIx)
            assertTrue(requireNotNull(repeatContent()).contains("已經是啟用"), "Repeat enable must report already enabled")

            // 4. /plugin toggle undercover false
            val (disableIx, disableContent) =
                setupEphemeralInteraction(
                    userId = adminUserId,
                    subCommandName = "toggle",
                    strings = mapOf("plugin" to "undercover"),
                    booleans = mapOf("enabled" to false),
                )
            command.handle(disableIx)
            val disableReply = requireNotNull(disableContent())
            assertTrue(disableReply.contains("已即時停用") && disableReply.contains("undercover"), "Disable reply mismatch: $disableReply")
            assertFalse(storage.isEnabled("undercover"), "Disabled state must be persisted in SQLite")
            assertTrue(loader.plugins.isEmpty(), "Active plugins list must be empty after disable")
        }

    @Test
    fun `toggle redacts secrets in failure message and handles unknown plugin names`() =
        runTest {
            val sqlite = createInMemorySqlite()
            val secretToken = "sk-super-secret-token-12345"
            val brokenPlugin =
                object : LunaPlugin {
                    override val name: String = "broken"

                    override suspend fun initialize(context: PluginContext): Unit = throw IllegalStateException("Auth failed with Bearer $secretToken")
                }
            val loader = PluginLoader(plugins = listOf(brokenPlugin))
            val context = DefaultPluginContext(kord = mockk(relaxed = true), routing = mockk(relaxed = true), sqlite = sqlite)
            loader.initializePlugins(context)

            val redactor = SecretRedactor(explicitSecrets = listOf(secretToken), redactInlineKeyValues = true)
            val command =
                PluginCommand(
                    adminConfig = AdminConfig(setOf(adminUserId)),
                    pluginLoader = loader,
                    secretRedactor = redactor,
                )

            val (failIx, failContent) =
                setupEphemeralInteraction(
                    userId = adminUserId,
                    subCommandName = "toggle",
                    strings = mapOf("plugin" to "broken"),
                    booleans = mapOf("enabled" to true),
                )
            command.handle(failIx)
            val failReply = requireNotNull(failContent())
            assertTrue(failReply.contains("失敗"), "Failed toggle must report failure: $failReply")
            assertFalse(failReply.contains(secretToken), "Failure reply must redact secret values: $failReply")

            val (missingIx, missingContent) =
                setupEphemeralInteraction(
                    userId = adminUserId,
                    subCommandName = "toggle",
                    strings = mapOf("plugin" to "nonexistent"),
                    booleans = mapOf("enabled" to true),
                )
            command.handle(missingIx)
            val missingReply = requireNotNull(missingContent())
            assertTrue(missingReply.contains("找不到外掛") && missingReply.contains("broken"), "NotFound reply must list available plugins: $missingReply")
        }

    @Test
    fun `register creates global plugin slash command with list and toggle subcommands and discovered plugin choices`() =
        runTest {
            val capturedRequest = slot<ApplicationCommandCreateRequest>()
            val mockInteractionService = mockk<InteractionService>(relaxed = true)
            coEvery {
                mockInteractionService.createGlobalApplicationCommand(any(), capture(capturedRequest))
            } returns mockk(relaxed = true)
            val mockRest =
                mockk<RestClient>(relaxed = true) {
                    every { interaction } returns mockInteractionService
                }
            val mockKord =
                mockk<Kord>(relaxed = true) {
                    every { selfId } returns Snowflake(123456uL)
                    every { rest } returns mockRest
                }

            val loader = PluginLoader(plugins = listOf(samplePlugin("chatter"), samplePlugin("curtly")))
            val command = PluginCommand(adminConfig = AdminConfig(setOf(adminUserId)), pluginLoader = loader)

            command.register(mockKord)

            assertTrue(capturedRequest.isCaptured, "register() must create global /plugin command")
            assertEquals("plugin", capturedRequest.captured.name)
            val subCommands =
                capturedRequest.captured.options.value
                    .orEmpty()
            assertEquals(listOf("list", "toggle"), subCommands.map { it.name })
            val toggleOptions =
                subCommands
                    .last()
                    .options.value
                    .orEmpty()
            val pluginOption = toggleOptions.first { it.name == "plugin" }
            val choices =
                pluginOption.choices.value
                    .orEmpty()
                    .map { it.name }
            assertEquals(listOf("chatter", "curtly"), choices)
        }

    private fun samplePlugin(pluginName: String): LunaPlugin =
        object : LunaPlugin {
            override val name: String = pluginName

            override suspend fun initialize(context: PluginContext) = Unit
        }
}
