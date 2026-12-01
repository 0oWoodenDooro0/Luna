package luna.factory

import dev.kord.common.entity.ButtonStyle
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.TextInputStyle
import dev.kord.core.behavior.interaction.ModalParentInteractionBehavior
import dev.kord.core.behavior.interaction.modal
import dev.kord.core.behavior.interaction.respondEphemeral
import dev.kord.core.behavior.interaction.response.edit
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.core.entity.interaction.SelectMenuInteraction
import dev.kord.rest.builder.component.option
import dev.kord.rest.builder.message.MessageBuilder
import dev.kord.rest.builder.message.actionRow
import dev.kord.rest.builder.message.embed
import luna.factory.docs.MachineDocCatalog
import luna.factory.service.DashboardSnapshot
import luna.factory.service.FactoryGameService
import luna.plugin.InteractionRouter

internal data class FactoryInteractionContext(
    val service: FactoryGameService,
    val guildId: String,
    val userId: String,
)

internal sealed interface FactoryContextResolution {
    data class Resolved(
        val context: FactoryInteractionContext,
    ) : FactoryContextResolution

    data class Error(
        val message: String,
    ) : FactoryContextResolution
}

internal fun resolveFactoryContext(
    guildId: Snowflake?,
    userId: Snowflake,
    serviceProvider: () -> FactoryGameService?,
): FactoryContextResolution {
    val resolvedGuildId =
        guildId?.toString()
            ?: return FactoryContextResolution.Error(FactoryInteractionHandler.GUILD_ONLY_ERROR)
    val service =
        serviceProvider()
            ?: return FactoryContextResolution.Error(FactoryInteractionHandler.SERVICE_UNAVAILABLE_ERROR)
    return FactoryContextResolution.Resolved(
        FactoryInteractionContext(
            service = service,
            guildId = resolvedGuildId,
            userId = userId.toString(),
        ),
    )
}

/**
 * Handles `factory:` Discord Button, Select Menu, and Modal Submit interactions,
 * and provides shared dashboard/modal builders for [FactoryCommand].
 */
class FactoryInteractionHandler(
    private val serviceProvider: () -> FactoryGameService?,
) {
    fun registerRoutes(router: InteractionRouter) {
        router.registerButtonPrefix(BUTTON_PREFIX) { handleButton(it) }
        router.registerSelectMenuPrefix(SELECT_PREFIX) { handleSelectMenu(it) }
        router.registerModalPrefix(MODAL_PREFIX) { handleModalSubmit(it) }
    }

    suspend fun handleButton(interaction: ButtonInteraction) {
        if (interaction.componentId.startsWith(BTN_DOCS_PREFIX)) {
            handleDocsPageButton(interaction)
            return
        }

        val (service, guildId, userId) =
            when (
                val resolved =
                    resolveFactoryContext(
                        interaction.data.guildId.value,
                        interaction.user.id,
                        serviceProvider,
                    )
            ) {
                is FactoryContextResolution.Error -> {
                    interaction.deferEphemeralResponse().respond {
                        content = resolved.message
                    }
                    return
                }

                is FactoryContextResolution.Resolved -> {
                    resolved.context
                }
            }

        when (interaction.componentId) {
            BTN_REFRESH -> {
                val response = interaction.deferEphemeralMessageUpdate()
                val snapshot = service.getDashboardSnapshot(guildId, userId)
                if (snapshot == null) {
                    response.edit { content = HOMESTEAD_NOT_FOUND_ERROR }
                } else {
                    response.edit { populateDashboardMessage(this, snapshot) }
                }
            }

            else -> {
                interaction.deferEphemeralResponse().respond {
                    content = "未知的 Factory 按鈕操作。"
                }
            }
        }
    }

    private suspend fun handleDocsPageButton(interaction: ButtonInteraction) {
        val parts = interaction.componentId.removePrefix(BTN_DOCS_PREFIX).split(":")
        val direction = parts.getOrNull(0)
        val docId = parts.getOrNull(1)
        val currentPage = parts.getOrNull(2)?.toIntOrNull()
        val pages = docId?.let { resolveDocsPages(it) }
        if (pages == null || currentPage == null || (direction != "prev" && direction != "next")) {
            interaction.deferEphemeralResponse().respond {
                content = "無效的文件分頁操作。"
            }
            return
        }
        val targetPage = if (direction == "prev") currentPage - 1 else currentPage + 1
        interaction.deferEphemeralMessageUpdate().edit {
            populateDocsMessage(this, docId, pages, targetPage)
        }
    }

    suspend fun handleSelectMenu(interaction: SelectMenuInteraction) {
        if (interaction.componentId != SELECT_EDIT_MACHINE) return
        val (service, guildId, userId) =
            when (
                val resolved =
                    resolveFactoryContext(
                        interaction.data.guildId.value,
                        interaction.user.id,
                        serviceProvider,
                    )
            ) {
                is FactoryContextResolution.Error -> {
                    interaction.respondEphemeral {
                        content = resolved.message
                    }
                    return
                }

                is FactoryContextResolution.Resolved -> {
                    resolved.context
                }
            }
        val machineId =
            interaction.values
                .firstOrNull()
                ?.trim()
                .orEmpty()
        if (machineId.isEmpty()) {
            interaction.respondEphemeral { content = "未選擇機器。" }
            return
        }
        openFirmwareModal(interaction, service, guildId, userId, machineId)
    }

    suspend fun handleModalSubmit(interaction: ModalSubmitInteraction) {
        val response = interaction.deferEphemeralResponse()
        val (service, guildId, userId) =
            when (
                val resolved =
                    resolveFactoryContext(
                        interaction.data.guildId.value,
                        interaction.user.id,
                        serviceProvider,
                    )
            ) {
                is FactoryContextResolution.Error -> {
                    response.respond {
                        content = resolved.message
                    }
                    return
                }

                is FactoryContextResolution.Resolved -> {
                    resolved.context
                }
            }

        val machineId = interaction.modalId.removePrefix(MODAL_EDIT_PREFIX)
        if (machineId.isBlank() || machineId == interaction.modalId) {
            response.respond { content = "無效的韌體編輯表單識別碼。" }
            return
        }

        val source = interaction.textInputs[MODAL_INPUT_FIRMWARE]?.value.orEmpty()
        val outcome = service.updateFirmware(guildId, userId, machineId, source)
        response.respond {
            content = FactoryDashboardFormatter.formatFirmwareOutcome(outcome)
        }
    }

    companion object {
        const val BUTTON_PREFIX: String = "factory:btn:"
        const val SELECT_PREFIX: String = "factory:select:"
        const val MODAL_PREFIX: String = "factory:modal:"

        const val BTN_REFRESH: String = "factory:btn:refresh"
        const val BTN_DOCS_PREFIX: String = "factory:btn:docs:"
        const val DOC_ID_LUA_BASICS: String = "lua-basics"
        const val SELECT_EDIT_MACHINE: String = "factory:select:edit"
        const val MODAL_EDIT_PREFIX: String = "factory:modal:edit:"
        const val MODAL_INPUT_FIRMWARE: String = "firmware"
        const val MODAL_MAX_CHARS: Int = 4000

        const val GUILD_ONLY_ERROR: String = "⚠️ `/factory` 遊戲指令僅限在 Discord 伺服器中使用（`/factory docs` 可於私訊使用）。"
        const val SERVICE_UNAVAILABLE_ERROR: String = "⚠️ Factory Game 服務尚未就緒，請稍後再試。"
        const val HOMESTEAD_NOT_FOUND_ERROR: String = "ℹ️ 你尚未建立基地，請先執行 `/factory start`。"

        fun resolveDocsPages(docId: String): List<String>? =
            if (docId == DOC_ID_LUA_BASICS) {
                MachineDocCatalog.paginateLuaBasicsForDiscord()
            } else {
                MachineDocCatalog.findByIdOrAlias(docId)?.let { MachineDocCatalog.paginateForDiscord(it) }
            }

        fun populateDocsMessage(
            builder: MessageBuilder,
            docId: String,
            pages: List<String>,
            pageIndex: Int,
        ) {
            val safeIndex = pageIndex.coerceIn(0, pages.lastIndex)
            builder.content = pages[safeIndex]
            if (pages.size > 1) {
                builder.actionRow {
                    interactionButton(ButtonStyle.Secondary, "${BTN_DOCS_PREFIX}prev:$docId:$safeIndex") {
                        label = "上一頁"
                        disabled = safeIndex == 0
                    }
                    interactionButton(ButtonStyle.Secondary, "${BTN_DOCS_PREFIX}page:$docId:$safeIndex") {
                        label = "${safeIndex + 1} / ${pages.size}"
                        disabled = true
                    }
                    interactionButton(ButtonStyle.Secondary, "${BTN_DOCS_PREFIX}next:$docId:$safeIndex") {
                        label = "下一頁"
                        disabled = safeIndex >= pages.lastIndex
                    }
                }
            }
        }

        fun populateDashboardMessage(
            builder: MessageBuilder,
            snapshot: DashboardSnapshot,
        ) {
            builder.content = ""
            builder.embed {
                FactoryDashboardFormatter.populateDashboardEmbed(this, snapshot)
            }
            builder.actionRow {
                interactionButton(ButtonStyle.Secondary, BTN_REFRESH) {
                    label = "重新整理"
                }
            }
            if (snapshot.machines.isNotEmpty()) {
                builder.actionRow {
                    stringSelect(SELECT_EDIT_MACHINE) {
                        placeholder = "選擇機器以編輯 Lua 韌體..."
                        snapshot.machines.take(25).forEach { machine ->
                            option(machine.machineId, machine.machineId) {
                                description = "${machine.kind.name.lowercase()} · ${machine.status.name.lowercase()}"
                            }
                        }
                    }
                }
            }
        }

        suspend fun openFirmwareModal(
            interaction: ModalParentInteractionBehavior,
            service: FactoryGameService,
            guildId: String,
            userId: String,
            machineId: String,
        ) {
            val currentFirmware = service.getFirmware(guildId, userId, machineId)
            if (currentFirmware == null) {
                interaction.respondEphemeral {
                    content = "❌ 找不到機器 `$machineId`（請先確認已執行 `/factory start` 且機器 ID 正確）。"
                }
                return
            }
            if (currentFirmware.length > MODAL_MAX_CHARS) {
                interaction.respondEphemeral {
                    content =
                        "⚠️ `$machineId` 目前韌體長度為 `${currentFirmware.length}` 字元，超過 Discord Modal 的 `4,000` 字元上限。\n" +
                        "請改用 `/factory edit machine:$machineId file:<.lua>` 上傳檔案。"
                }
                return
            }

            interaction.modal("編輯韌體：$machineId", "$MODAL_EDIT_PREFIX$machineId") {
                actionRow {
                    textInput(TextInputStyle.Paragraph, MODAL_INPUT_FIRMWARE, "Lua 5.4 韌體程式碼") {
                        placeholder = "-- 輸入 Lua 腳本（最多 4,000 字元）"
                        allowedLength = 0..MODAL_MAX_CHARS
                        required = false
                        if (currentFirmware.isNotEmpty()) {
                            value = currentFirmware
                        }
                    }
                }
            }
        }
    }
}
