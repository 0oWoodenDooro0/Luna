package luna.factory.domain

/**
 * Canonical status codes returned by Factory Game hardware actions (and service-layer outcomes).
 *
 * Each hardware action's legal Lua status set is declared in [companion object] so simulation
 * processors and [luna.factory.docs.PackageDocCatalog] tests share a single source of truth.
 */
enum class ActionStatus(
    val code: String,
) {
    OK("ok"),
    STRANDED("stranded"),
    BUSY("busy"),
    LOW_BATTERY("low_battery"),
    NO_VEIN("no_vein"),
    VEIN_UNSCANNED("vein_unscanned"),
    CARGO_FULL("cargo_full"),
    CARGO_MISMATCH("cargo_mismatch"),
    OUT_OF_RANGE("out_of_range"),
    CARGO_EMPTY("cargo_empty"),
    STORAGE_FULL("storage_full"),
    NO_ROVER_IN_RANGE("no_rover_in_range"),
    ROVER_STRANDED("rover_stranded"),
    ROVER_FULL("rover_full"),
    LOW_GRID_BATTERY("low_grid_battery"),
    ROVER_NOT_STRANDED("rover_not_stranded"),
    HOMESTEAD_NOT_FOUND("homestead_not_found"),
    ;

    companion object {
        val SCAN_STATUSES: Set<ActionStatus> =
            setOf(OK, STRANDED, BUSY, LOW_BATTERY, NO_VEIN)

        val MINE_STATUSES: Set<ActionStatus> =
            setOf(OK, STRANDED, BUSY, LOW_BATTERY, NO_VEIN, VEIN_UNSCANNED, CARGO_FULL, CARGO_MISMATCH)

        val UNLOAD_STATUSES: Set<ActionStatus> =
            setOf(OK, STRANDED, BUSY, OUT_OF_RANGE, CARGO_EMPTY, STORAGE_FULL)

        val CHARGE_STATUSES: Set<ActionStatus> =
            setOf(OK, BUSY, NO_ROVER_IN_RANGE, ROVER_STRANDED, ROVER_FULL, LOW_GRID_BATTERY)

        val DISPATCH_STATUSES: Set<ActionStatus> =
            setOf(OK, ROVER_NOT_STRANDED, LOW_GRID_BATTERY)
    }
}
