package luna.factory.sim

import luna.factory.domain.ActionStatus
import luna.factory.domain.BaseStorage
import luna.factory.domain.CargoSlot
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.OreType
import luna.factory.domain.OreVein
import luna.factory.domain.RoverStatus
import luna.factory.domain.StorageSlot
import luna.factory.domain.TimedActionResult
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimedActionsAndRescueTest {
    @Test
    fun `scan deducts 4 Wh immediately, pauses movement, and reveals veins within 25m after 1 tick`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val veins =
            listOf(
                OreVein("v-near", Vec2(30.0, 0.0), OreType.IRON, 30, 30, scanned = false),
                OreVein("v-far", Vec2(80.0, 0.0), OreType.QUARTZ, 30, 30, scanned = false),
            )
        var state =
            base.copy(
                veins = veins,
                rover = base.rover.copy(position = Vec2(10.0, 0.0), target = Vec2(50.0, 0.0), throttle = 1.0),
            )

        val start = RoverActionProcessor.startScan(state)
        assertTrue(start.ok, "Valid scan should start")
        state = start.state
        assertEquals(46.0, state.rover.batteryWh, 1e-6)
        assertNotNull(state.rover.activeAction)

        // 1 tick completes scan; rover position must NOT advance while action is running
        val tick = SimulationEngine.stepTick(state)
        state = tick.state
        assertEquals(Vec2(10.0, 0.0), state.rover.position)
        assertNull(state.rover.activeAction)
        val result = tick.completedRoverAction as TimedActionResult.ScanCompleted
        assertEquals(ActionStatus.OK, result.status)
        assertEquals(1, result.revealed.size)
        assertEquals("v-near", result.revealed.first().id)
        assertTrue(state.veins.first { it.id == "v-near" }.scanned, "Near vein should be marked scanned")
        assertFalse(state.veins.first { it.id == "v-far" }.scanned, "Far vein should remain unscanned")
    }

    @Test
    fun `mine rejects invalid preconditions without spending energy and mines 4 units over 2 ticks when valid`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val unscannedVein = OreVein("v1", Vec2(12.0, 0.0), OreType.IRON, 10, 30, scanned = false)
        var state = base.copy(veins = listOf(unscannedVein), rover = base.rover.copy(position = Vec2(10.0, 0.0)))

        // Unscanned vein -> reject with 0 energy spent and status = "vein_unscanned"
        val failUnscanned = RoverActionProcessor.startMine(state)
        assertFalse(failUnscanned.ok, "Mining unscanned vein must be rejected")
        assertEquals(ActionStatus.VEIN_UNSCANNED, failUnscanned.status)
        assertEquals(50.0, failUnscanned.state.rover.batteryWh, 1e-6)
        assertNull(failUnscanned.state.rover.activeAction)

        // Mark scanned, mine takes 2 ticks and 5 Wh
        state = state.copy(veins = listOf(unscannedVein.copy(scanned = true)))
        val start = RoverActionProcessor.startMine(state)
        assertTrue(start.ok, "Mining scanned vein within 5m should start")
        state = start.state
        assertEquals(45.0, state.rover.batteryWh, 1e-6)

        // Tick 1: still in progress
        val tick1 = SimulationEngine.stepTick(state)
        assertNull(tick1.completedRoverAction)
        assertNotNull(tick1.state.rover.activeAction)

        // Tick 2: completes with 4 iron
        val tick2 = SimulationEngine.stepTick(tick1.state)
        val mineRes = tick2.completedRoverAction as TimedActionResult.MineCompleted
        assertEquals(ActionStatus.OK, mineRes.status)
        assertEquals(OreType.IRON, mineRes.item)
        assertEquals(4, mineRes.mined)
        assertEquals(4, tick2.state.rover.cargo.count)
        assertEquals(
            6,
            tick2.state.veins
                .first()
                .remaining,
        )

        // Different ore in cargo -> reject without spending energy
        val copperVein = OreVein("v2", Vec2(12.0, 0.0), OreType.COPPER, 20, 30, scanned = true)
        val mismatchState = tick2.state.copy(veins = listOf(copperVein))
        val failMismatch = RoverActionProcessor.startMine(mismatchState)
        assertFalse(failMismatch.ok, "Mining different ore than cargo must be rejected")
        assertEquals(ActionStatus.CARGO_MISMATCH, failMismatch.status)
        assertEquals(45.0, failMismatch.state.rover.batteryWh, 1e-6)
    }

    @Test
    fun `unload rejects full storage without dropping items and unloads into base storage when space exists`() {
        val fullSlots = List(FactoryConstants.STORAGE_SLOT_COUNT) { StorageSlot(OreType.COPPER, 10) }
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val roverWithIron =
            base.rover.copy(
                position = Vec2(2.0, 0.0),
                cargo = CargoSlot(item = OreType.IRON, count = 6),
            )
        val fullState = base.copy(rover = roverWithIron, storage = BaseStorage(fullSlots))

        val rejected = RoverActionProcessor.startUnload(fullState)
        assertFalse(rejected.ok, "Unload into full storage must reject")
        assertEquals(ActionStatus.STORAGE_FULL, rejected.status)
        assertEquals(6, rejected.state.rover.cargo.count)

        // With empty storage, unload completes in 1 tick
        val validState = base.copy(rover = roverWithIron)
        val started = RoverActionProcessor.startUnload(validState)
        assertTrue(started.ok, "Unload into empty storage within 5m should start")
        val tick = SimulationEngine.stepTick(started.state)
        val unloadRes = tick.completedRoverAction as TimedActionResult.UnloadCompleted
        assertEquals(ActionStatus.OK, unloadRes.status)
        assertEquals(6, unloadRes.unloaded)
        assertTrue(tick.state.rover.cargo.isEmpty, "Rover cargo should be empty after full unload")
        assertEquals(6, tick.state.storage.countOf(OreType.IRON))
    }

    @Test
    fun `rescue drone requires stranded rover and 20 Wh base battery, drags to origin with cargo intact`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        // Not stranded -> reject
        val notStranded = StationActionProcessor.dispatchRescue(base)
        assertFalse(notStranded.ok, "Rescue must reject when rover is not stranded")
        assertEquals(ActionStatus.ROVER_NOT_STRANDED, notStranded.status)

        // Stranded but base battery < 20 Wh -> reject
        val strandedLowGrid =
            base.copy(
                rover =
                    base.rover.copy(
                        position = Vec2(60.0, 40.0),
                        batteryWh = 0.0,
                        status = RoverStatus.STRANDED,
                        cargo = CargoSlot(OreType.QUARTZ, 5),
                    ),
                grid = base.grid.copy(batteryWh = 15.0),
            )
        val lowGridRes = StationActionProcessor.dispatchRescue(strandedLowGrid)
        assertFalse(lowGridRes.ok, "Rescue must reject when base battery < 20 Wh")
        assertEquals(ActionStatus.LOW_GRID_BATTERY, lowGridRes.status)

        // Stranded and base battery >= 20 Wh -> rescue succeeds
        val strandedOk = strandedLowGrid.copy(grid = base.grid.copy(batteryWh = 40.0))
        val rescued = StationActionProcessor.dispatchRescue(strandedOk)
        assertEquals(ActionStatus.OK, rescued.status)
        assertEquals(20.0, rescued.state.grid.batteryWh, 1e-6)
        assertEquals(Vec2.ORIGIN, rescued.state.rover.position)
        assertEquals(10.0, rescued.state.rover.batteryWh, 1e-6)
        assertEquals(RoverStatus.RUNNING, rescued.state.rover.status)
        assertEquals(OreType.QUARTZ, rescued.state.rover.cargo.item)
        assertEquals(5, rescued.state.rover.cargo.count)
    }

    @Test
    fun `parked rover reaching 0 Wh from scan outside charger transitions to STRANDED and can be rescued`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val vein = OreVein("v-near", Vec2(35.0, 0.0), OreType.IRON, 20, 20, scanned = false)
        val initial =
            base.copy(
                veins = listOf(vein),
                rover =
                    base.rover.copy(
                        position = Vec2(25.0, 0.0),
                        target = Vec2(50.0, 0.0),
                        throttle = 0.5,
                        batteryWh = TimedActionType.SCAN.energyCostWh,
                    ),
            )

        val scanStart = RoverActionProcessor.startScan(initial)
        assertTrue(scanStart.ok, "Scan with exact 4 Wh should start")
        assertEquals(0.0, scanStart.state.rover.batteryWh, 1e-6)

        val tick = SimulationEngine.stepTick(scanStart.state)
        assertTrue(tick.completedRoverAction is TimedActionResult.ScanCompleted, "Scan should complete on tick 1")
        assertEquals(RoverStatus.STRANDED, tick.state.rover.status)
        assertEquals(0.0, tick.state.rover.throttle, 1e-6)
        assertNull(tick.state.rover.target)

        val rescued = StationActionProcessor.dispatchRescue(tick.state)
        assertTrue(rescued.ok, "Stranded rover after scan should be rescuable")
        assertEquals(RoverStatus.RUNNING, rescued.state.rover.status)
        assertEquals(Vec2.ORIGIN, rescued.state.rover.position)
    }

    @Test
    fun `parked rover reaching 0 Wh from mine outside charger transitions to STRANDED and can be rescued`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val vein = OreVein("v1", Vec2(27.0, 0.0), OreType.COPPER, 20, 20, scanned = true)
        val initial =
            base.copy(
                veins = listOf(vein),
                rover =
                    base.rover.copy(
                        position = Vec2(25.0, 0.0),
                        target = Vec2(40.0, 0.0),
                        throttle = 0.8,
                        batteryWh = TimedActionType.MINE.energyCostWh,
                    ),
            )

        val mineStart = RoverActionProcessor.startMine(initial)
        assertTrue(mineStart.ok, "Mine with exact 5 Wh should start")
        assertEquals(0.0, mineStart.state.rover.batteryWh, 1e-6)

        // Tick 1: mine still in progress
        val tick1 = SimulationEngine.stepTick(mineStart.state)
        assertNull(tick1.completedRoverAction)
        assertEquals(RoverStatus.RUNNING, tick1.state.rover.status)

        // Tick 2: mine completes and rover becomes STRANDED
        val tick2 = SimulationEngine.stepTick(tick1.state)
        assertTrue(tick2.completedRoverAction is TimedActionResult.MineCompleted, "Mine should complete on tick 2")
        assertEquals(RoverStatus.STRANDED, tick2.state.rover.status)
        assertEquals(0.0, tick2.state.rover.throttle, 1e-6)
        assertNull(tick2.state.rover.target)
        assertEquals(4, tick2.state.rover.cargo.count)

        val rescued = StationActionProcessor.dispatchRescue(tick2.state)
        assertTrue(rescued.ok, "Stranded rover after mine should be rescuable")
        assertEquals(RoverStatus.RUNNING, rescued.state.rover.status)
        assertEquals(4, rescued.state.rover.cargo.count)
    }

    @Test
    fun `station charge transfers energy over 1 tick and enforces boundary status codes`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)

        // Rover full -> rover_full
        val fullRes = StationActionProcessor.startCharge(base)
        assertEquals(ActionStatus.ROVER_FULL, fullRes.status)

        // Rover out of range -> no_rover_in_range
        val farState = base.copy(rover = base.rover.copy(position = Vec2(10.0, 0.0), batteryWh = 20.0))
        assertEquals(ActionStatus.NO_ROVER_IN_RANGE, StationActionProcessor.startCharge(farState).status)

        // Rover stranded -> rover_stranded
        val strandedState = base.copy(rover = base.rover.copy(batteryWh = 0.0, status = RoverStatus.STRANDED))
        assertEquals(ActionStatus.ROVER_STRANDED, StationActionProcessor.startCharge(strandedState).status)

        // Low grid battery -> low_grid_battery
        val lowGridState =
            base.copy(
                rover = base.rover.copy(batteryWh = 20.0),
                grid = base.grid.copy(batteryWh = 0.0),
            )
        assertEquals(ActionStatus.LOW_GRID_BATTERY, StationActionProcessor.startCharge(lowGridState).status)

        // Valid charge -> 1 tick transfers 10 Wh/min * 5/60 min = 0.8333 Wh
        val validState = base.copy(rover = base.rover.copy(position = Vec2(2.0, 0.0), batteryWh = 20.0))
        val started = StationActionProcessor.startCharge(validState)
        assertEquals(ActionStatus.OK, started.status)
        assertEquals(ActionStatus.BUSY, StationActionProcessor.startCharge(started.state).status)

        val tick = SimulationEngine.stepTick(started.state)
        val chargeRes = tick.completedStationAction as TimedActionResult.ChargeCompleted
        assertEquals(ActionStatus.OK, chargeRes.status)
        val expectedTransfer = FactoryConstants.CHARGER_MAX_RATE_WH_PER_MIN * FactoryConstants.TICK_MINUTES
        assertEquals(expectedTransfer, chargeRes.transferred, 1e-6)
        assertEquals(20.0 + expectedTransfer, tick.state.rover.batteryWh, 1e-6)
        assertNull(tick.state.station.activeAction)
    }
}
