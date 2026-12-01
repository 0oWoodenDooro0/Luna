package luna.factory

import dev.kord.common.Color
import dev.kord.rest.builder.message.EmbedBuilder
import luna.factory.domain.FactoryConstants
import luna.factory.domain.OreType
import luna.factory.domain.WeeklyExchangeDemand
import luna.factory.lua.MachineExecutionState
import luna.factory.service.DashboardSnapshot
import luna.factory.service.FirmwareUpdateOutcome
import luna.factory.service.MachineRuntimeStatus
import luna.factory.service.StartHomesteadOutcome
import luna.factory.sim.EconomyProcessor
import luna.factory.sim.PurchaseOutcome
import java.util.Locale

/** Pure Discord Embed & message formatting helpers for Factory Game commands. */
object FactoryDashboardFormatter {
    const val DISCORD_MESSAGE_LIMIT: Int = 2000
    private const val EMBED_FIELD_LIMIT: Int = 1024

    fun populateDashboardEmbed(
        embed: EmbedBuilder,
        snapshot: DashboardSnapshot,
    ) {
        val state = snapshot.state
        val phaseLabel =
            if (snapshot.isDay) {
                "白天（太陽角度 ${formatOneDecimal(snapshot.sunAngleDegrees ?: 0.0)}°）"
            } else {
                "夜晚（太陽能無輸出）"
            }

        embed.title = "Factory Game 基地儀表板"
        embed.color = if (snapshot.isDay) Color(0xF5A623) else Color(0x3B5998)
        embed.description =
            "第 **${snapshot.dayNumber}** 天 · `${formatOneDecimal(snapshot.cycleMinute)} / 20.0 min` · $phaseLabel\n" +
            "信用點數：**${state.credits} Cr**"

        embed.field {
            name = "基地電網與儲能"
            inline = true
            value =
                truncate(
                    buildString {
                        appendLine(
                            "電池：`${formatOneDecimal(state.grid.batteryWh)} / ${formatOneDecimal(state.grid.capacityWh)} Wh` (${state.grid.batteryCount} 座)",
                        )
                        appendLine("太陽能發電：`+${formatOneDecimal(snapshot.totalSolarOutputWhPerMin)} Wh/min`")
                        val flowSign = if (snapshot.netGridFlowWhPerMin >= 0) "+" else ""
                        appendLine("淨電力流：`$flowSign${formatOneDecimal(snapshot.netGridFlowWhPerMin)} Wh/min`")
                        append("充電站傳輸：`${formatOneDecimal(snapshot.chargerTransferRateWhPerMin)} Wh/min`")
                    },
                    EMBED_FIELD_LIMIT,
                )
        }

        embed.field {
            name = "探測車遙測 (rover)"
            inline = true
            value =
                truncate(
                    buildString {
                        val rover = state.rover
                        appendLine("座標：`(${formatOneDecimal(rover.position.x)}, ${formatOneDecimal(rover.position.y)})`")
                        appendLine("電量：`${formatOneDecimal(rover.batteryWh)} / ${formatOneDecimal(FactoryConstants.ROVER_BATTERY_CAPACITY_WH)} Wh`")
                        appendLine("狀態：`${rover.status.id}`")
                        val cargoText =
                            if (rover.cargo.isEmpty) {
                                "空"
                            } else {
                                "${rover.cargo.item?.displayName} × ${rover.cargo.count}/${rover.cargo.max}"
                            }
                        appendLine("貨艙：$cargoText")
                        val actionText =
                            rover.activeAction?.let { "${it.type.id}（剩餘 ${it.remainingTicks} tick）" } ?: "無"
                        append("動作：$actionText")
                    },
                    EMBED_FIELD_LIMIT,
                )
        }

        embed.field {
            name = "機器與韌體狀態"
            inline = false
            value = truncate(formatMachinesField(snapshot), EMBED_FIELD_LIMIT)
        }

        embed.field {
            name = "基地倉庫 & 礦脈"
            inline = true
            value = truncate(formatStorageAndVeinsField(snapshot), EMBED_FIELD_LIMIT)
        }

        embed.field {
            name = "本週交易所 (Week ${snapshot.weeklyDemand.week})"
            inline = true
            value = truncate(formatWeeklyOrdersField(snapshot.weeklyDemand), EMBED_FIELD_LIMIT)
        }
    }

    fun formatStartOutcome(outcome: StartHomesteadOutcome): String =
        truncate(
            if (outcome.created) {
                "🚀 已建立你的行星開荒基地！\n" +
                    "初始配置：探測車 `rover`、充電救援站 `station`、太陽能板 `solar-panel-1`、小型電池 `1` 座、倉庫 `20` 格與 `12` 處未知礦脈。\n" +
                    "使用 `/factory dashboard` 查看狀態，或 `/factory edit machine:rover` 撰寫第一支控制腳本！"
            } else {
                "ℹ️ 你的基地已存在（目前信用點數：**${outcome.state.credits} Cr**）。請使用 `/factory dashboard` 查看基地狀態。"
            },
        )

    fun formatShopCatalog(credits: Long): String =
        truncate(
            buildString {
                appendLine("🛒 **基地商店目錄**（目前餘額：**$credits Cr**）")
                EconomyProcessor.shopCatalog().forEach { item ->
                    appendLine("- **${item.name}** (`${item.sku}`): **${item.price} Cr**")
                }
                append("使用 `/factory shop item:<battery|solar>` 購買擴充設備。")
            },
        )

    fun formatPurchaseOutcome(outcome: PurchaseOutcome): String =
        truncate(
            if (outcome.ok) {
                val extra = outcome.createdMachineId?.let { "，新增可程式化機器 `$it`" }.orEmpty()
                "✅ 購買成功$extra！（剩餘信用點數：**${outcome.state.credits} Cr**）"
            } else {
                "❌ 購買失敗：${outcome.error ?: "未知錯誤"}"
            },
        )

    fun formatFirmwareOutcome(outcome: FirmwareUpdateOutcome): String =
        truncate(
            if (outcome.ok) {
                "✅ 已更新 `${outcome.machineId}` 的韌體並重新啟動協程。"
            } else {
                "❌ `${outcome.machineId}` 韌體更新失敗（原有運行中韌體已保留）：\n```text\n${outcome.error ?: "語法錯誤"}\n```"
            },
        )

    fun truncate(
        text: String,
        limit: Int = DISCORD_MESSAGE_LIMIT,
    ): String {
        if (text.length <= limit) return text
        return text.take((limit - 3).coerceAtLeast(0)) + "..."
    }

    private fun formatMachinesField(snapshot: DashboardSnapshot): String {
        val panelAngles = snapshot.state.solarPanels.associate { it.id to it.angleDegrees }
        return snapshot.machines
            .joinToString("\n") { machine ->
                formatMachineLine(machine, panelAngles[machine.machineId])
            }.ifEmpty { "無已註冊機器" }
    }

    private fun formatMachineLine(
        machine: MachineRuntimeStatus,
        angleDegrees: Double?,
    ): String {
        val badge =
            when (machine.status) {
                MachineExecutionState.IDLE -> "IDLE"
                MachineExecutionState.RUNNING -> "RUNNING"
                MachineExecutionState.WAITING_ACTION -> "WAITING"
                MachineExecutionState.THROTTLED -> "THROTTLED"
                MachineExecutionState.ERROR -> "ERROR"
            }
        val angleInfo = angleDegrees?.let { " · 角度 ${formatOneDecimal(it)}°" }.orEmpty()
        val errorInfo = machine.lastError?.let { " — `$it`" }.orEmpty()
        return "• `${machine.machineId}` $badge (${machine.firmwareLength} chars$angleInfo)$errorInfo"
    }

    private fun formatStorageAndVeinsField(snapshot: DashboardSnapshot): String {
        val storage = snapshot.state.storage
        val usedSlots = FactoryConstants.STORAGE_SLOT_COUNT - storage.freeSlotCount
        val oreSummary =
            OreType.entries
                .mapNotNull { ore ->
                    val count = storage.countOf(ore)
                    if (count > 0) "${ore.displayName}: $count" else null
                }.joinToString("、")
                .ifEmpty { "無礦石" }
        val activeVeins = snapshot.state.veins.count { !it.isDepleted }
        val scannedVeins = snapshot.state.veins.count { !it.isDepleted && it.scanned }
        return "格位：`$usedSlots / ${FactoryConstants.STORAGE_SLOT_COUNT}`\n" +
            "庫存：$oreSummary\n" +
            "礦脈：`$activeVeins` 處活躍（已掃描 `$scannedVeins`）"
    }

    private fun formatWeeklyOrdersField(demand: WeeklyExchangeDemand): String =
        demand.orders.joinToString("\n") { order ->
            "• #${order.id} ${order.ore.displayName} × ${order.required} → **${order.rewardCr} Cr**"
        }

    private fun formatOneDecimal(value: Double): String = String.format(Locale.US, "%.1f", value)
}
