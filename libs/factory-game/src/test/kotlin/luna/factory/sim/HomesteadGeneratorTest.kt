package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.OreType
import luna.factory.domain.RoverStatus
import luna.factory.domain.Vec2
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomesteadGeneratorTest {
    @Test
    fun `creates initial homestead with starter machines, empty storage, and 12 unknown veins`() {
        val id = HomesteadId(guildId = "guild-1", userId = "user-1")
        val homestead = HomesteadGenerator.create(id = id, seed = 42L)

        assertEquals(id, homestead.id)
        assertEquals(0.0, homestead.gameMinutes)
        assertEquals(0L, homestead.credits)

        // Rover at (0, 0) with 50 Wh, empty cargo, running
        assertEquals(Vec2(0.0, 0.0), homestead.rover.position)
        assertNull(homestead.rover.target)
        assertEquals(0.0, homestead.rover.throttle)
        assertEquals(FactoryConstants.ROVER_INITIAL_BATTERY_WH, homestead.rover.batteryWh)
        assertEquals(RoverStatus.RUNNING, homestead.rover.status)
        assertNull(homestead.rover.cargo.item)
        assertEquals(0, homestead.rover.cargo.count)

        // 1 Solar panel at 90 degrees with blank firmware
        assertEquals(1, homestead.solarPanels.size)
        val panel = homestead.solarPanels.first()
        assertEquals("solar-panel-1", panel.id)
        assertEquals(FactoryConstants.SOLAR_DEFAULT_ANGLE_DEG, panel.angleDegrees)
        assertEquals("", panel.firmware)

        // Programmable station with blank firmware
        assertEquals("", homestead.station.firmware)
        assertNull(homestead.station.activeAction)

        // 1 Small battery (50 / 80 Wh)
        assertEquals(1, homestead.grid.batteryCount)
        assertEquals(FactoryConstants.SMALL_BATTERY_INITIAL_WH, homestead.grid.batteryWh)
        assertEquals(FactoryConstants.SMALL_BATTERY_CAPACITY_WH, homestead.grid.capacityWh)

        // Empty 20-slot Base Storage
        assertEquals(FactoryConstants.STORAGE_SLOT_COUNT, homestead.storage.slots.size)
        assertEquals(FactoryConstants.STORAGE_SLOT_COUNT, homestead.storage.freeSlotCount)

        // 12 unknown veins, with >= 2 iron/copper veins within 20..50m
        assertEquals(FactoryConstants.INITIAL_VEIN_COUNT, homestead.veins.size)
        for (vein in homestead.veins) {
            assertFalse(vein.scanned, "Initial veins must start unscanned")
            assertTrue(
                vein.position.x in FactoryConstants.MAP_MIN..FactoryConstants.MAP_MAX &&
                    vein.position.y in FactoryConstants.MAP_MIN..FactoryConstants.MAP_MAX,
                "Vein ${vein.id} must be within [-120, 120]^2",
            )
            assertTrue(
                vein.remaining in FactoryConstants.VEIN_MIN_RESERVES..FactoryConstants.VEIN_MAX_RESERVES,
                "Vein ${vein.id} reserves ${vein.remaining} out of expected range",
            )
        }

        val nearbyStarterVeins =
            homestead.veins.filter { vein ->
                val dist = vein.position.distanceTo(Vec2.ORIGIN)
                dist in FactoryConstants.STARTER_VEIN_MIN_DIST_M..FactoryConstants.STARTER_VEIN_MAX_DIST_M &&
                    (vein.oreType == OreType.IRON || vein.oreType == OreType.COPPER)
            }
        assertTrue(
            nearbyStarterVeins.size >= FactoryConstants.STARTER_NEARBY_VEIN_COUNT,
            "Expected >= 2 nearby iron/copper veins in 20..50m, found ${nearbyStarterVeins.size}",
        )
    }

    @Test
    fun `homestead generation is deterministic for the same seed`() {
        val id = HomesteadId(guildId = "guild-1", userId = "user-1")
        val first = HomesteadGenerator.create(id = id, seed = 12345L)
        val second = HomesteadGenerator.create(id = id, seed = 12345L)

        assertEquals(first.veins, second.veins)
    }
}
