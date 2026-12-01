package luna.factory

import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.rest.builder.interaction.attachment
import dev.kord.rest.builder.interaction.integer
import dev.kord.rest.builder.interaction.string
import dev.kord.rest.builder.interaction.subCommand
import luna.core.Command
import luna.factory.docs.MachineDocCatalog
import luna.factory.domain.OreType
import luna.factory.domain.ShopSku
import luna.factory.service.FactoryGameService

/**
 * Slash command entrypoint (`/factory`) for Factory Game.
 * Exposes `start`, `dashboard`, `edit`, `trade`, `shop`, `rescue`, `rescan`, and `docs`.
 */
class FactoryCommand(
    private var serviceProvider: () -> FactoryGameService? = { null },
    private val attachmentLoader: FirmwareAttachmentLoader = FirmwareAttachmentLoader(),
) : Command {
    override val name: String = COMMAND_NAME
    override val description: String = "行星開荒自動工廠（Factory Game）指令與機器文件"

    internal fun bindService(service: FactoryGameService) {
        serviceProvider = { service }
    }

    override suspend fun register(kord: Kord) {
        kord.createGlobalChatInputCommand(name, description) {
            subCommand(SUBCOMMAND_START, "初始化你的行星開荒基地")
            subCommand(SUBCOMMAND_DASHBOARD, "開啟基地互動式儀表板（電力、探測車、韌體、倉庫與市場）")
            subCommand(SUBCOMMAND_EDIT, "編輯機器 Lua 韌體（開啟表單或上傳 .lua 檔案）") {
                string(OPTION_MACHINE, "機器 ID（例如 rover、solar-panel-1）") {
                    required = true
                }
                attachment(OPTION_FILE, "選填：上傳 .lua 或 .txt 韌體檔案（UTF-8，上限 64 KB）") {
                    required = false
                }
            }
            subCommand(SUBCOMMAND_TRADE, "查看本週交易所需求或出售倉庫內的礦石") {
                string(OPTION_ORE, "欲出售的礦石種類") {
                    required = false
                    OreType.entries.forEach { ore ->
                        choice(ore.displayName, ore.id)
                    }
                }
                integer(OPTION_AMOUNT, "出售數量（正整數）") {
                    required = false
                    minValue = 1L
                }
            }
            subCommand(SUBCOMMAND_SHOP, "查看商店目錄或購買基地擴充設備") {
                string(OPTION_ITEM, "欲購買的設備") {
                    required = false
                    ShopSku.entries.forEach { sku ->
                        choice("${sku.displayName} (${sku.priceCr} Cr)", sku.sku)
                    }
                }
            }
            subCommand(SUBCOMMAND_RESCUE, "呼叫救援無人機拖回耗盡電力的探測車")
            subCommand(SUBCOMMAND_RESCAN, "當所有礦脈枯竭時執行緊急全區掃描")
            subCommand(SUBCOMMAND_DOCS, "查詢各機器與基地設施的規格與 Lua 模組 API 文件") {
                string(OPTION_MACHINE, "機器名稱或 ID（留空顯示所有機器清單）") {
                    required = false
                    MachineDocCatalog.all.forEach { doc ->
                        choice(doc.displayName, doc.id)
                    }
                }
            }
        }
    }

    override suspend fun handle(interaction: ChatInputCommandInteraction) {
        val subCommand = interaction.command as? SubCommand
        if (subCommand?.name == SUBCOMMAND_DOCS) {
            val response = interaction.deferEphemeralResponse()
            response.respond {
                content = resolveDocsResponse(subCommand.strings[OPTION_MACHINE])
            }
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
                    val response = interaction.deferEphemeralResponse()
                    response.respond {
                        content = resolved.message
                    }
                    return
                }

                is FactoryContextResolution.Resolved -> {
                    resolved.context
                }
            }

        when (subCommand?.name) {
            SUBCOMMAND_START -> {
                handleStart(interaction, service, guildId, userId)
            }

            SUBCOMMAND_DASHBOARD -> {
                handleDashboard(interaction, service, guildId, userId)
            }

            SUBCOMMAND_EDIT -> {
                handleEdit(interaction, subCommand, service, guildId, userId)
            }

            SUBCOMMAND_TRADE -> {
                handleTrade(interaction, subCommand, service, guildId, userId)
            }

            SUBCOMMAND_SHOP -> {
                handleShop(interaction, subCommand, service, guildId, userId)
            }

            SUBCOMMAND_RESCUE -> {
                handleRescue(interaction, service, guildId, userId)
            }

            SUBCOMMAND_RESCAN -> {
                handleRescan(interaction, service, guildId, userId)
            }

            else -> {
                interaction.deferEphemeralResponse().respond {
                    content = "未知的子指令，請使用 `/factory docs` 查看機器文件。"
                }
            }
        }
    }

    private suspend fun handleStart(
        interaction: ChatInputCommandInteraction,
        service: FactoryGameService,
        guildId: String,
        userId: String,
    ) {
        val response = interaction.deferEphemeralResponse()
        val outcome = service.startHomestead(guildId, userId)
        response.respond {
            content = FactoryDashboardFormatter.formatStartOutcome(outcome)
        }
    }

    private suspend fun handleDashboard(
        interaction: ChatInputCommandInteraction,
        service: FactoryGameService,
        guildId: String,
        userId: String,
    ) {
        val response = interaction.deferEphemeralResponse()
        val snapshot = service.getDashboardSnapshot(guildId, userId)
        if (snapshot == null) {
            response.respond { content = FactoryInteractionHandler.HOMESTEAD_NOT_FOUND_ERROR }
        } else {
            response.respond {
                FactoryInteractionHandler.populateDashboardMessage(this, snapshot)
            }
        }
    }

    private suspend fun handleEdit(
        interaction: ChatInputCommandInteraction,
        subCommand: SubCommand,
        service: FactoryGameService,
        guildId: String,
        userId: String,
    ) {
        val machineId = subCommand.strings[OPTION_MACHINE]?.trim().orEmpty()
        val attachment = subCommand.attachments[OPTION_FILE]
        if (attachment == null) {
            FactoryInteractionHandler.openFirmwareModal(interaction, service, guildId, userId, machineId)
            return
        }

        val response = interaction.deferEphemeralResponse()
        if (service.getFirmware(guildId, userId, machineId) == null) {
            response.respond {
                content = "❌ 找不到機器 `$machineId`（請先確認已執行 `/factory start` 且機器 ID 正確）。"
            }
            return
        }

        val loaded =
            attachmentLoader.load(
                FirmwareAttachmentMeta(
                    filename = attachment.filename,
                    contentType = attachment.contentType,
                    sizeBytes = attachment.size,
                    url = attachment.url,
                ),
            )
        when (loaded) {
            is FirmwareLoadResult.Failure -> {
                response.respond { content = "❌ ${loaded.userMessage}" }
            }

            is FirmwareLoadResult.Success -> {
                val outcome = service.updateFirmware(guildId, userId, machineId, loaded.source)
                response.respond {
                    content = FactoryDashboardFormatter.formatFirmwareOutcome(outcome)
                }
            }
        }
    }

    private suspend fun handleTrade(
        interaction: ChatInputCommandInteraction,
        subCommand: SubCommand,
        service: FactoryGameService,
        guildId: String,
        userId: String,
    ) {
        val response = interaction.deferEphemeralResponse()
        val snapshot = service.getDashboardSnapshot(guildId, userId)
        if (snapshot == null) {
            response.respond { content = FactoryInteractionHandler.HOMESTEAD_NOT_FOUND_ERROR }
            return
        }

        val oreQuery = subCommand.strings[OPTION_ORE]?.trim()
        val amount = subCommand.integers[OPTION_AMOUNT]
        if (oreQuery == null && amount == null) {
            response.respond {
                content =
                    FactoryDashboardFormatter.formatTradeOverview(
                        snapshot.weeklyDemand,
                        snapshot.state.storage,
                    )
            }
            return
        }
        if (oreQuery == null || amount == null) {
            response.respond { content = "⚠️ 出售礦石時請同時指定 `ore` 與 `amount`。" }
            return
        }

        val ore = OreType.fromId(oreQuery)
        if (ore == null) {
            response.respond { content = "❌ 未知的礦石種類 `$oreQuery`。" }
            return
        }
        val outcome = service.tradeOre(guildId, userId, ore, amount.toInt())
        response.respond {
            content = FactoryDashboardFormatter.formatTradeOutcome(outcome)
        }
    }

    private suspend fun handleShop(
        interaction: ChatInputCommandInteraction,
        subCommand: SubCommand,
        service: FactoryGameService,
        guildId: String,
        userId: String,
    ) {
        val response = interaction.deferEphemeralResponse()
        val homestead = service.getHomestead(guildId, userId)
        if (homestead == null) {
            response.respond { content = FactoryInteractionHandler.HOMESTEAD_NOT_FOUND_ERROR }
            return
        }

        val itemQuery = subCommand.strings[OPTION_ITEM]?.trim()
        if (itemQuery == null) {
            response.respond {
                content = FactoryDashboardFormatter.formatShopCatalog(homestead.credits)
            }
            return
        }

        val sku = ShopSku.fromSku(itemQuery)
        if (sku == null) {
            response.respond { content = "❌ 未知的商店商品 `$itemQuery`。" }
            return
        }
        val outcome = service.buyShopItem(guildId, userId, sku)
        response.respond {
            content = FactoryDashboardFormatter.formatPurchaseOutcome(outcome)
        }
    }

    private suspend fun handleRescue(
        interaction: ChatInputCommandInteraction,
        service: FactoryGameService,
        guildId: String,
        userId: String,
    ) {
        val response = interaction.deferEphemeralResponse()
        val outcome = service.dispatchRescue(guildId, userId)
        response.respond {
            content = FactoryDashboardFormatter.formatRescueOutcome(outcome)
        }
    }

    private suspend fun handleRescan(
        interaction: ChatInputCommandInteraction,
        service: FactoryGameService,
        guildId: String,
        userId: String,
    ) {
        val response = interaction.deferEphemeralResponse()
        val outcome = service.manualRescan(guildId, userId)
        response.respond {
            content = FactoryDashboardFormatter.formatRescanOutcome(outcome)
        }
    }

    internal fun resolveDocsResponse(machineQuery: String?): String {
        val query = machineQuery?.trim().orEmpty()
        if (query.isEmpty()) {
            return MachineDocCatalog.listOverviewForDiscord()
        }
        val doc = MachineDocCatalog.findByIdOrAlias(query)
        if (doc == null) {
            val validIds = MachineDocCatalog.all.joinToString("、") { "`${it.id}`" }
            return "找不到機器「$query」。可查詢的機器 ID：$validIds。"
        }
        return MachineDocCatalog.formatForDiscord(doc)
    }

    companion object {
        const val COMMAND_NAME: String = "factory"
        const val SUBCOMMAND_START: String = "start"
        const val SUBCOMMAND_DASHBOARD: String = "dashboard"
        const val SUBCOMMAND_EDIT: String = "edit"
        const val SUBCOMMAND_TRADE: String = "trade"
        const val SUBCOMMAND_SHOP: String = "shop"
        const val SUBCOMMAND_RESCUE: String = "rescue"
        const val SUBCOMMAND_RESCAN: String = "rescan"
        const val SUBCOMMAND_DOCS: String = "docs"

        const val OPTION_MACHINE: String = "machine"
        const val OPTION_FILE: String = "file"
        const val OPTION_ORE: String = "ore"
        const val OPTION_AMOUNT: String = "amount"
        const val OPTION_ITEM: String = "item"
    }
}
