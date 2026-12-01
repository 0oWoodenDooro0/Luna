package luna.factory.sim

import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.OreType
import luna.factory.domain.ShopSku
import org.junit.jupiter.api.Test
import java.time.Instant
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
    fun `weekly exchange rotates on Monday 00_00 UTC+8 and selects 3 of 4 ores`() {
        val offset = ZoneOffset.ofHours(FactoryConstants.EXCHANGE_UTC_OFFSET_HOURS)
        val sundayNight = ZonedDateTime.of(2026, 11, 29, 23, 59, 0, 0, offset).toInstant()
        val mondayMidnight = ZonedDateTime.of(2026, 11, 30, 0, 0, 0, 0, offset).toInstant()
        val wednesday = ZonedDateTime.of(2026, 12, 2, 12, 0, 0, 0, offset).toInstant()

        val dSun = WeeklyExchangeSchedule.demandFor("guild-1", sundayNight)
        val dMon = WeeklyExchangeSchedule.demandFor("guild-1", mondayMidnight)
        val dWed = WeeklyExchangeSchedule.demandFor("guild-1", wednesday)

        assertEquals(FactoryConstants.EXCHANGE_ORE_SELECTION_COUNT, dMon.prices.size)
        assertEquals(dMon, dWed, "Same week should return identical demand")
        assertNotEquals(dSun.week, dMon.week, "Week index should increment at Monday 00:00 UTC+8")
    }

    @Test
    fun `trade accepts listed ore and rejects unlisted ore or insufficient stock`() {
        val now = Instant.parse("2026-12-01T00:00:00Z")
        val demand = WeeklyExchangeSchedule.demandFor("g1", now)
        val listedOre = demand.prices.keys.first()
        val unlistedOre = OreType.entries.first { it !in demand.prices.keys }

        var state = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val (loadedStorage, _) = StorageProcessor.deposit(state.storage, listedOre, 5)
        val (loadedBoth, _) = StorageProcessor.deposit(loadedStorage, unlistedOre, 5)
        state = state.copy(storage = loadedBoth)

        val badOre = EconomyProcessor.tradeOre(state, unlistedOre, 2, now)
        assertFalse(badOre.ok, "Unlisted ore must be rejected by Weekly Exchange")
        assertEquals(0L, badOre.state.credits)

        val tooMuch = EconomyProcessor.tradeOre(state, listedOre, 10, now)
        assertFalse(tooMuch.ok, "Selling more ore than stored must be rejected")

        val valid = EconomyProcessor.tradeOre(state, listedOre, 3, now)
        assertTrue(valid.ok, "Selling listed ore in stock should succeed")
        val expectedCredits = 3L * demand.prices.getValue(listedOre)
        assertEquals(expectedCredits, valid.state.credits)
        assertEquals(2, valid.state.storage.countOf(listedOre))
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
