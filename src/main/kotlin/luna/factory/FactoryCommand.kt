package luna.factory

import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.rest.builder.interaction.attachment
import dev.kord.rest.builder.interaction.string
import dev.kord.rest.builder.interaction.subCommand
import luna.core.Command
import luna.factory.docs.PackageDocCatalog
import luna.factory.domain.ShopSku
import luna.factory.service.FactoryGameService

/**
 * Slash command entrypoint (`/factory`) for Factory Game.
 * Exposes `start`, `dashboard`, `edit`, `shop`, and `docs`.
 */
class FactoryCommand(
    private var serviceProvider: () -> FactoryGameService? = { null },
    private val attachmentLoader: FirmwareAttachmentLoader = FirmwareAttachmentLoader(),
) : Command {
    override val name: String = COMMAND_NAME
    override val description: String = "行星開荒自動工廠（Factory Game）指令與文件"

    internal fun bindService(service: FactoryGameService) {
        serviceProvider = { service }
    }

    override suspend fun register(kord: Kord) {
        kord.createGlobalChatInputCommand(name, description) {
            subCommand(SUBCOMMAND_START, "初始化你的行星開荒基地")
            subCommand(SUBCOMMAND_DASHBOARD, "開啟基地互動式儀表板（電力、探測車、韌體、倉庫與市場）")
            subCommand(SUBCOMMAND_EDIT, "編輯機器 Lua 韌體（開啟表單或上傳 .lua 檔案）") {
                string(OPTION_MACHINE, "機器 ID（例如 rover、station、solar-panel-1）") {
                    required = true
                }
                attachment(OPTION_FILE, "選填：上傳 .lua 或 .txt 韌體檔案（UTF-8，上限 64 KB）") {
                    required = false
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
            subCommand(SUBCOMMAND_DOCS, "查詢 Lua 5.4 基礎語法介紹或各套件 API 文件") {
                string(OPTION_PACKAGE, "套件名稱（留空顯示 Lua 基礎語法介紹）") {
                    required = false
                    PackageDocCatalog.all.forEach { doc ->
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
            val query = subCommand.strings[OPTION_PACKAGE]?.trim().orEmpty()
            if (query.isEmpty()) {
                val pages = PackageDocCatalog.paginateLuaBasicsForDiscord()
                response.respond {
                    FactoryInteractionHandler.populateDocsMessage(
                        this,
                        FactoryInteractionHandler.DOC_ID_LUA_BASICS,
                        pages,
                        pageIndex = 0,
                    )
                }
                return
            }
            val doc = PackageDocCatalog.findByIdOrAlias(query)
            if (doc == null) {
                response.respond {
                    content = unknownPackageMessage(query)
                }
                return
            }
            val pages = PackageDocCatalog.paginateForDiscord(doc)
            response.respond {
                FactoryInteractionHandler.populateDocsMessage(this, doc.id, pages, pageIndex = 0)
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

            SUBCOMMAND_SHOP -> {
                handleShop(interaction, subCommand, service, guildId, userId)
            }

            else -> {
                interaction.deferEphemeralResponse().respond {
                    content = "未知的子指令，請使用 `/factory docs` 查看 Lua 基礎語法與套件文件。"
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

    internal fun resolveDocsResponse(packageQuery: String?): String {
        val query = packageQuery?.trim().orEmpty()
        if (query.isEmpty()) {
            return PackageDocCatalog.formatLuaBasicsForDiscord()
        }
        val doc = PackageDocCatalog.findByIdOrAlias(query) ?: return unknownPackageMessage(query)
        return PackageDocCatalog.formatForDiscord(doc)
    }

    private fun unknownPackageMessage(query: String): String {
        val validIds = PackageDocCatalog.all.joinToString("、") { "`${it.id}`" }
        return "找不到套件「$query」。可查詢的套件：$validIds。"
    }

    companion object {
        const val COMMAND_NAME: String = "factory"
        const val SUBCOMMAND_START: String = "start"
        const val SUBCOMMAND_DASHBOARD: String = "dashboard"
        const val SUBCOMMAND_EDIT: String = "edit"
        const val SUBCOMMAND_SHOP: String = "shop"
        const val SUBCOMMAND_DOCS: String = "docs"

        const val OPTION_MACHINE: String = "machine"
        const val OPTION_FILE: String = "file"
        const val OPTION_ITEM: String = "item"
        const val OPTION_PACKAGE: String = "package"
    }
}
