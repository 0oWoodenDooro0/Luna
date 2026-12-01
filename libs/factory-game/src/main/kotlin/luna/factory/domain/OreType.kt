package luna.factory.domain

/** Supported Phase 1 mineral ore types. */
enum class OreType(
    val id: String,
    val displayName: String,
    val basePriceCr: Long,
) {
    IRON("iron", "Iron Ore", 15L),
    COPPER("copper", "Copper Ore", 20L),
    COAL("coal", "Coal", 14L),
    QUARTZ("quartz", "Quartz", 32L),
    ;

    companion object {
        private val byId: Map<String, OreType> = entries.associateBy { it.id }

        fun fromId(id: String): OreType? = byId[id.lowercase()]
    }
}
