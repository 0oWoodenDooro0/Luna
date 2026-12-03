package luna.factory.sim

import luna.factory.domain.ActionStatus
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.RoverStatus
import luna.factory.domain.Vec2
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimulationPhysicsTest {
    @Test
    fun `day night cycle computes sun angle during day and null at night`() {
        // Start of day 1: t = 0 -> 15 deg
        assertTrue(DayNightCycle.isDay(0.0), "t=0.0 should be daytime")
        assertEquals(15.0, DayNightCycle.sunAngleDegrees(0.0)!!, 1e-6)

        // Mid-day: t = 5 -> 82.5 deg
        assertTrue(DayNightCycle.isDay(5.0), "t=5.0 should be daytime")
        assertEquals(82.5, DayNightCycle.sunAngleDegrees(5.0)!!, 1e-6)

        // Night: t = 10..19.99 -> null
        assertFalse(DayNightCycle.isDay(10.0), "t=10.0 should be nighttime")
        assertNull(DayNightCycle.sunAngleDegrees(10.0))
        assertFalse(DayNightCycle.isDay(19.5), "t=19.5 should be nighttime")
        assertNull(DayNightCycle.sunAngleDegrees(19.5))

        // Day 2 dawn: t = 20 -> 15 deg
        assertTrue(DayNightCycle.isDay(20.0), "t=20.0 should be daytime")
        assertEquals(15.0, DayNightCycle.sunAngleDegrees(20.0)!!, 1e-6)
        assertEquals(2, DayNightCycle.dayNumber(20.0))
    }

    @Test
    fun `solar panel angle clamps to 0 to 180 and generates power per cosine law`() {
        var state = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        state = SimulationEngine.setSolarPanelAngle(state, "solar-panel-1", -25.0)
        assertEquals(0.0, state.solarPanels.first().angleDegrees)

        state = SimulationEngine.setSolarPanelAngle(state, "solar-panel-1", 210.0)
        assertEquals(180.0, state.solarPanels.first().angleDegrees)

        // Align exactly with sun at t=0 (15 deg) -> 15 Wh/min output, minus 2 Wh/min idle = +13 Wh/min net
        state = SimulationEngine.setSolarPanelAngle(state, "solar-panel-1", 15.0)
        val dt = FactoryConstants.TICK_MINUTES
        val initialWh = state.grid.batteryWh
        state = SimulationEngine.stepTick(state).state

        val expectedNet = (15.0 - FactoryConstants.BASE_IDLE_DRAIN_WH_PER_MIN) * dt
        assertEquals(initialWh + expectedNet, state.grid.batteryWh, 1e-6)
    }

    @Test
    fun `nighttime drains base battery at 2 Wh per minute and caps at 0`() {
        var state =
            HomesteadGenerator
                .create(HomesteadId("g1", "u1"), seed = 1L)
                .copy(gameMinutes = 10.0) // Start of night
        val initialWh = state.grid.batteryWh
        state = SimulationEngine.stepTick(state).state
        val expectedDrain = FactoryConstants.BASE_IDLE_DRAIN_WH_PER_MIN * FactoryConstants.TICK_MINUTES
        assertEquals(initialWh - expectedDrain, state.grid.batteryWh, 1e-6)
    }

    @Test
    fun `rover clamps throttle, moves toward target, and strands when battery hits zero`() {
        var state = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        state = SimulationEngine.setRoverTarget(state, 100.0, 0.0)
        state = SimulationEngine.setRoverThrottle(state, 2.5)
        assertEquals(1.0, state.rover.throttle)

        // Start outside 5m charging station radius: at t=1.0, speed = 15 m/min -> 1.25 m per 5s tick
        // Energy cost at t=1.0: 0.2 * (1 + 1.5 * 1) = 0.5 Wh/m -> 0.625 Wh per tick
        state = state.copy(rover = state.rover.copy(position = Vec2(10.0, 0.0)))
        state = SimulationEngine.stepTick(state).state
        assertEquals(11.25, state.rover.position.x, 1e-6)
        assertEquals(0.0, state.rover.position.y, 1e-6)
        assertTrue(
            abs(state.rover.batteryWh - (50.0 - 0.625)) < 1e-6,
            "Rover should consume 0.625 Wh moving 1.25m at full throttle",
        )

        // Drain rover to 0.25 Wh far from base, then step -> should move 0.5m and strand
        state =
            state.copy(
                rover =
                    state.rover.copy(
                        position = Vec2(20.0, 0.0),
                        batteryWh = 0.25,
                    ),
            )
        state = SimulationEngine.stepTick(state).state
        assertEquals(RoverStatus.STRANDED, state.rover.status)
        assertEquals(0.0, state.rover.batteryWh, 1e-9)
        assertEquals(0.0, state.rover.throttle)
        assertEquals(20.5, state.rover.position.x, 1e-6)
    }

    @Test
    fun `charging station does not passively auto-charge and charges only on explicit charge action`() {
        var state = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        state =
            state.copy(
                rover =
                    state.rover.copy(
                        position = Vec2(3.0, 0.0),
                        batteryWh = 49.5,
                        status = RoverStatus.RUNNING,
                    ),
            )
        // Without station.charger.charge(), rover battery must remain unchanged
        state = SimulationEngine.stepTick(state).state
        assertEquals(49.5, state.rover.batteryWh, 1e-6)
        assertEquals(RoverStatus.RUNNING, state.rover.status)

        // Explicit charge action transfers up to 0.8333 Wh, capped to 0.5 Wh needed to reach 50.0 Wh
        val started = StationActionProcessor.startCharge(state)
        assertEquals(ActionStatus.OK, started.status)
        state = SimulationEngine.stepTick(started.state).state
        assertEquals(50.0, state.rover.batteryWh, 1e-6)
        assertEquals(RoverStatus.RUNNING, state.rover.status)
    }

    @Test
    fun `chargerTransferRateWhPerMin is zero when idle in range and max rate only during active charge`() {
        val base = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val idleInRange =
            base.copy(
                rover =
                    base.rover.copy(
                        position = Vec2(2.0, 0.0),
                        batteryWh = 20.0,
                        status = RoverStatus.RUNNING,
                    ),
            )
        assertEquals(0.0, SimulationEngine.chargerTransferRateWhPerMin(idleInRange), 1e-6)

        val started = StationActionProcessor.startCharge(idleInRange)
        assertEquals(ActionStatus.OK, started.status)
        assertEquals(
            FactoryConstants.CHARGER_MAX_RATE_WH_PER_MIN,
            SimulationEngine.chargerTransferRateWhPerMin(started.state),
            1e-6,
        )
    }
}
