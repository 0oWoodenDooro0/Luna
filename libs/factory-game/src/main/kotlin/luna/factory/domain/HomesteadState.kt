package luna.factory.domain

/** Guild-scoped player homestead identifier. */
data class HomesteadId(
    val guildId: String,
    val userId: String,
)

/** Complete persisted & simulated state of one player's homestead. */
data class HomesteadState(
    val id: HomesteadId,
    val gameMinutes: Double = 0.0,
    val lastRescanGameMinutes: Double = 0.0,
    val credits: Long = 0L,
    val rover: RoverState = RoverState(),
    val station: StationState = StationState(),
    val solarPanels: List<SolarPanelState> =
        listOf(SolarPanelState(id = "${FactoryConstants.SOLAR_PANEL_ID_PREFIX}1")),
    val grid: BaseGridState = BaseGridState(),
    val storage: BaseStorage = BaseStorage(),
    val veins: List<OreVein> = emptyList(),
    val nextVeinSeq: Int = 1,
)
