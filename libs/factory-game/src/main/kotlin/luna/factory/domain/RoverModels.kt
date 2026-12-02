package luna.factory.domain

/** Operational power status of the Rover. */
enum class RoverStatus(
    val id: String,
) {
    RUNNING("running"),
    CHARGING("charging"),
    STRANDED("stranded"),
    ;

    companion object {
        private val byId: Map<String, RoverStatus> = entries.associateBy { it.id }

        fun fromId(id: String): RoverStatus? = byId[id.lowercase()]
    }
}

/** Single-slot Rover cargo hold (`1 × 10` same-ore stack). */
data class CargoSlot(
    val item: OreType? = null,
    val count: Int = 0,
    val max: Int = FactoryConstants.ROVER_CARGO_CAPACITY,
) {
    val isEmpty: Boolean get() = item == null || count <= 0
    val isFull: Boolean get() = count >= max
    val freeSpace: Int get() = (max - count).coerceAtLeast(0)
}

/** Types of multi-tick Timed Hardware Actions supported by programmable machines. */
enum class TimedActionType(
    val id: String,
    val durationTicks: Int,
    val energyCostWh: Double,
) {
    SCAN("scan", FactoryConstants.ROVER_SCAN_TICKS, FactoryConstants.ROVER_SCAN_COST_WH),
    MINE("mine", FactoryConstants.ROVER_MINE_TICKS, FactoryConstants.ROVER_MINE_COST_WH),
    UNLOAD("unload", FactoryConstants.ROVER_UNLOAD_TICKS, FactoryConstants.ROVER_UNLOAD_COST_WH),
    CHARGE("charge", FactoryConstants.STATION_CHARGE_TICKS, 0.0),
    ;

    companion object {
        private val byId: Map<String, TimedActionType> = entries.associateBy { it.id }

        fun fromId(id: String): TimedActionType? = byId[id.lowercase()]
    }
}

/** In-flight Timed Hardware Action state persisted across ticks and restarts. */
data class TimedActionState(
    val type: TimedActionType,
    val remainingTicks: Int,
    val targetVeinId: String? = null,
)

/** Structured result returned when a Timed Hardware Action completes or fails preconditions. */
sealed class TimedActionResult {
    abstract val status: ActionStatus

    data class ScanCompleted(
        override val status: ActionStatus,
        val revealed: List<OreVein> = emptyList(),
    ) : TimedActionResult()

    data class MineCompleted(
        override val status: ActionStatus,
        val item: OreType? = null,
        val mined: Int = 0,
    ) : TimedActionResult()

    data class UnloadCompleted(
        override val status: ActionStatus,
        val unloaded: Int = 0,
    ) : TimedActionResult()

    data class ChargeCompleted(
        override val status: ActionStatus,
        val transferred: Double = 0.0,
    ) : TimedActionResult()
}

/** Complete state of a player's Rover. */
data class RoverState(
    val position: Vec2 = Vec2.ORIGIN,
    val target: Vec2? = null,
    val throttle: Double = 0.0,
    val batteryWh: Double = FactoryConstants.ROVER_INITIAL_BATTERY_WH,
    val status: RoverStatus = RoverStatus.RUNNING,
    val cargo: CargoSlot = CargoSlot(),
    val activeAction: TimedActionState? = null,
    val firmware: String = "",
) {
    val isMoving: Boolean
        get() =
            status != RoverStatus.STRANDED &&
                activeAction == null &&
                target != null &&
                throttle > 0.0 &&
                position.distanceTo(target) > 0.0
}
