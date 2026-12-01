package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.ShopSku
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class EconomyAndRescanTest {
    @Test
    fun `sector rescan runs automatically every 140 game minutes and preserves active veins`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 7L)
        // Mark first 3 veins depleted, 4th vein scanned & partially mined, rest untouched
        val modifiedVeins =
            base.veins.mapIndexed { idx, vein ->
                when {
                    idx < 3 -> vein.copy(remaining = 0)
                    idx == 3 -> vein.copy(scanned = true, remaining = 12)
                    else -> vein
                }
            }
        var state = base.copy(veins = modifiedVeins, gameMinutes = FactoryConstants.SECTOR_RESCAN_INTERVAL_MINUTES - FactoryConstants.TICK_MINUTES)

        // Manual rescan must reject while active veins exist
        val manualRejected = SectorRescanProcessor.manualRescan(state)
        assertFalse(manualRejected.ok, "Manual rescan must reject when active veins remain")

        // Step 1 tick to cross 140.0 min threshold
        val tick = SimulationEngine.stepTick(state)
        assertTrue(tick.autoRescanTriggered, "Auto rescan should trigger at 140 game minutes")
        state = tick.state
        assertEquals(FactoryConstants.INITIAL_VEIN_COUNT, state.veins.size)
        assertTrue(state.veins.none { it.isDepleted }, "Depleted veins should be pruned")
        val preserved = state.veins.first { it.id == modifiedVeins[3].id }
        assertTrue(preserved.scanned, "Active scanned vein must retain scanned status")
        assertEquals(12, preserved.remaining)
    }

    @Test
    fun `manual sector rescan succeeds when all veins are depleted`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 9L)
        val allDepleted = base.veins.map { it.copy(remaining = 0) }
        val state = base.copy(veins = allDepleted)

        val res = SectorRescanProcessor.manualRescan(state, seed = 99L)
        assertTrue(res.ok, "Manual rescan should succeed when 0 active veins remain")
        assertEquals(FactoryConstants.INITIAL_VEIN_COUNT, res.state.veins.size)
        assertTrue(res.state.veins.none { it.isDepleted }, "Replenished veins must be non-depleted")
        assertTrue(res.state.veins.none { it.scanned }, "Replenished veins must start unscanned")
    }

    @Test
    fun `weekly exchange rotates on Monday 00_00 UTC+8 and generates 6 random orders`() {
        val offset = ZoneOffset.ofHours(FactoryConstants.EXCHANGE_UTC_OFFSET_HOURS)
        val sundayNight = ZonedDateTime.of(2026, 11, 29, 23, 59, 0, 0, offset).toInstant()
        val mondayMidnight = ZonedDateTime.of(2026, 11, 30, 0, 0, 0, 0, offset).toInstant()
        val wednesday = ZonedDateTime.of(2026, 12, 2, 12, 0, 0, 0, offset).toInstant()

        val dSun = WeeklyExchangeSchedule.demandFor("guild-1", sundayNight)
        val dMon = WeeklyExchangeSchedule.demandFor("guild-1", mondayMidnight)
        val dWed = WeeklyExchangeSchedule.demandFor("guild-1", wednesday)
        val dOtherGuild = WeeklyExchangeSchedule.demandFor("guild-2", mondayMidnight)

        assertEquals(FactoryConstants.EXCHANGE_ORDER_COUNT, dMon.orders.size)
        assertEquals((1..6).toList(), dMon.orders.map { it.id })
        dMon.orders.forEach { order ->
            assertTrue(
                order.required in FactoryConstants.EXCHANGE_ORDER_MIN_QUANTITY..FactoryConstants.EXCHANGE_ORDER_MAX_QUANTITY,
                "Order #${order.id} quantity ${order.required} out of range",
            )
            assertTrue(order.rewardCr > 0L, "Order #${order.id} reward must be positive")
        }
        assertEquals(dMon, dWed, "Same week should return identical orders")
        assertNotEquals(dSun.week, dMon.week, "Week index should increment at Monday 00:00 UTC+8")
        assertNotEquals(dMon.orders, dOtherGuild.orders, "Different guilds should get distinct order rolls")
    }

    @Test
    fun `shop sells battery for 80 Cr and solar panel for 120 Cr with blank firmware`() {
        var state = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L).copy(credits = 100L)

        // Cannot afford solar (120 Cr)
        val failSolar = EconomyProcessor.buyShopItem(state, ShopSku.SOLAR)
        assertFalse(failSolar.ok, "Shop must reject purchase when credits < price")
        assertEquals(1, failSolar.state.solarPanels.size)

        // Can afford battery (80 Cr)
        val buyBattery = EconomyProcessor.buyShopItem(state, ShopSku.BATTERY)
        assertTrue(buyBattery.ok, "Shop should sell Small Battery for 80 Cr")
        state = buyBattery.state
        assertEquals(20L, state.credits)
        assertEquals(2, state.grid.batteryCount)
        assertEquals(160.0, state.grid.capacityWh, 1e-6)

        // Add credits and buy solar panel (120 Cr)
        state = state.copy(credits = 150L)
        val buySolar = EconomyProcessor.buyShopItem(state, ShopSku.SOLAR)
        assertTrue(buySolar.ok, "Shop should sell Solar Panel for 120 Cr")
        state = buySolar.state
        assertEquals(30L, state.credits)
        assertEquals(2, state.solarPanels.size)
        assertEquals("solar-panel-2", state.solarPanels[1].id)
        assertEquals("", state.solarPanels[1].firmware)
    }
}
