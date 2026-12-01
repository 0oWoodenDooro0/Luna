package luna.factory.domain

/** Canonical Phase 1 physical, timing, and economic constants for Factory Game. */
object FactoryConstants {
    // Map & Veins
    const val MAP_MIN: Double = -120.0
    const val MAP_MAX: Double = 120.0
    const val INITIAL_VEIN_COUNT: Int = 12
    const val STARTER_NEARBY_VEIN_COUNT: Int = 2
    const val STARTER_VEIN_MIN_DIST_M: Double = 20.0
    const val STARTER_VEIN_MAX_DIST_M: Double = 50.0
    const val OUTER_VEIN_MIN_DIST_M: Double = 25.0
    const val MIN_VEIN_SEPARATION_M: Double = 12.0
    const val VEIN_MIN_RESERVES: Int = 24
    const val VEIN_MAX_RESERVES: Int = 40

    // Simulation Tick & Day/Night Cycle
    const val TICK_SECONDS: Double = 5.0
    const val SECONDS_PER_MINUTE: Double = 60.0
    const val TICK_MINUTES: Double = TICK_SECONDS / SECONDS_PER_MINUTE
    const val DAY_DURATION_MINUTES: Double = 10.0
    const val NIGHT_DURATION_MINUTES: Double = 10.0
    const val FULL_CYCLE_MINUTES: Double = DAY_DURATION_MINUTES + NIGHT_DURATION_MINUTES
    const val SUN_MIN_ANGLE_DEG: Double = 15.0
    const val SUN_MAX_ANGLE_DEG: Double = 150.0
    const val GAME_WEEK_DAYS: Int = 7
    const val SECTOR_RESCAN_INTERVAL_MINUTES: Double = FULL_CYCLE_MINUTES * GAME_WEEK_DAYS

    // Rover
    const val ROVER_MACHINE_ID: String = "rover"
    const val ROVER_BATTERY_CAPACITY_WH: Double = 50.0
    const val ROVER_INITIAL_BATTERY_WH: Double = 50.0
    const val ROVER_CARGO_CAPACITY: Int = 10
    const val ROVER_SCAN_RADIUS_M: Double = 25.0
    const val ROVER_INTERACT_RADIUS_M: Double = 5.0
    const val ROVER_V_MAX_M_PER_MIN: Double = 15.0
    const val ROVER_BASE_WH_PER_M: Double = 0.2
    const val ROVER_K_DRAG: Double = 1.5
    const val ROVER_SCAN_COST_WH: Double = 4.0
    const val ROVER_SCAN_TICKS: Int = 1
    const val ROVER_MINE_COST_WH: Double = 5.0
    const val ROVER_MINE_TICKS: Int = 2
    const val ROVER_MINE_YIELD: Int = 4
    const val ROVER_UNLOAD_COST_WH: Double = 0.0
    const val ROVER_UNLOAD_TICKS: Int = 1

    // Solar Panel
    const val SOLAR_PANEL_ID_PREFIX: String = "solar-panel-"
    const val SOLAR_MAX_OUTPUT_WH_PER_MIN: Double = 15.0
    const val SOLAR_MIN_ANGLE_DEG: Double = 0.0
    const val SOLAR_MAX_ANGLE_DEG: Double = 180.0
    const val SOLAR_DEFAULT_ANGLE_DEG: Double = 90.0

    // Base Grid & Charging Station & Rescue Drone
    const val STATION_MACHINE_ID: String = "station"
    const val STATION_CHARGE_TICKS: Int = 1
    const val SMALL_BATTERY_CAPACITY_WH: Double = 80.0
    const val SMALL_BATTERY_INITIAL_WH: Double = 50.0
    const val BASE_IDLE_DRAIN_WH_PER_MIN: Double = 2.0
    const val CHARGER_RADIUS_M: Double = 5.0
    const val CHARGER_MAX_RATE_WH_PER_MIN: Double = 10.0
    const val RESCUE_COST_WH: Double = 20.0
    const val RESCUE_INJECT_WH: Double = 10.0

    // Base Storage
    const val STORAGE_SLOT_COUNT: Int = 20
    const val STORAGE_SLOT_MAX_STACK: Int = 10

    // Shop
    const val SHOP_BATTERY_PRICE_CR: Long = 80L
    const val SHOP_SOLAR_PRICE_CR: Long = 120L

    // Weekly Exchange
    const val EXCHANGE_ORDER_COUNT: Int = 6
    const val EXCHANGE_ORDER_MIN_QUANTITY: Int = 5
    const val EXCHANGE_ORDER_MAX_QUANTITY: Int = 30
    const val EXCHANGE_UTC_OFFSET_HOURS: Int = 8
}
