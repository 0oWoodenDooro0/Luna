package luna.factory.storage

import org.jetbrains.exposed.v1.core.Table

internal object FactoryHomesteadsTable : Table("factory_homesteads") {
    val guildId = varchar("guild_id", 64)
    val userId = varchar("user_id", 64)
    val gameMinutes = double("game_minutes")
    val lastRescanGameMinutes = double("last_rescan_game_minutes")
    val credits = long("credits")
    val batteryCount = integer("battery_count")
    val baseBatteryWh = double("base_battery_wh")
    val nextVeinSeq = integer("next_vein_seq")
    val roverX = double("rover_x")
    val roverY = double("rover_y")
    val roverTargetX = double("rover_target_x").nullable()
    val roverTargetY = double("rover_target_y").nullable()
    val roverThrottle = double("rover_throttle")
    val roverBatteryWh = double("rover_battery_wh")
    val roverStatus = varchar("rover_status", 16)
    val roverCargoItem = varchar("rover_cargo_item", 16).nullable()
    val roverCargoCount = integer("rover_cargo_count")
    val roverActionType = varchar("rover_action_type", 16).nullable()
    val roverActionTicks = integer("rover_action_ticks").nullable()
    val roverActionVeinId = varchar("rover_action_vein_id", 64).nullable()
    val roverFirmware = text("rover_firmware")
    val stationActionType = varchar("station_action_type", 16).nullable()
    val stationActionTicks = integer("station_action_ticks").nullable()
    val stationFirmware = text("station_firmware").default("")

    override val primaryKey = PrimaryKey(guildId, userId)
}

internal object FactorySolarPanelsTable : Table("factory_solar_panels") {
    val guildId = varchar("guild_id", 64)
    val userId = varchar("user_id", 64)
    val panelId = varchar("panel_id", 64)
    val panelOrder = integer("panel_order")
    val angleDegrees = double("angle_degrees")
    val firmware = text("firmware")

    override val primaryKey = PrimaryKey(guildId, userId, panelId)
}

internal object FactoryVeinsTable : Table("factory_veins") {
    val guildId = varchar("guild_id", 64)
    val userId = varchar("user_id", 64)
    val veinId = varchar("vein_id", 64)
    val veinOrder = integer("vein_order")
    val x = double("x")
    val y = double("y")
    val oreType = varchar("ore_type", 16)
    val remaining = integer("remaining")
    val maxReserves = integer("max_reserves")
    val scanned = bool("scanned")

    override val primaryKey = PrimaryKey(guildId, userId, veinId)
}

internal object FactoryStorageSlotsTable : Table("factory_storage_slots") {
    val guildId = varchar("guild_id", 64)
    val userId = varchar("user_id", 64)
    val slotIndex = integer("slot_index")
    val oreType = varchar("ore_type", 16).nullable()
    val count = integer("count")

    override val primaryKey = PrimaryKey(guildId, userId, slotIndex)
}
