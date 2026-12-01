package luna.factory.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreType
import luna.factory.domain.RoverStatus
import luna.factory.domain.ShopSku
import luna.factory.domain.TimedActionResult
import luna.factory.lua.LuaSandbox
import luna.factory.lua.MachineExecutionContext
import luna.factory.lua.MachineKind
import luna.factory.lua.MachineLuaRuntime
import luna.factory.sim.ActionStartOutcome
import luna.factory.sim.DayNightCycle
import luna.factory.sim.EconomyProcessor
import luna.factory.sim.HomesteadGenerator
import luna.factory.sim.PurchaseOutcome
import luna.factory.sim.RescanOutcome
import luna.factory.sim.RoverActionProcessor
import luna.factory.sim.SectorRescanProcessor
import luna.factory.sim.SimulationEngine
import luna.factory.sim.TradeOutcome
import luna.factory.sim.WeeklyExchangeSchedule
import luna.factory.storage.FactoryGameRepository
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Facade coordinating Factory Game homesteads, sandboxed Lua 5.4 machine runtimes,
 * the 5-second simulation tick loop, and 60-second periodic + immediate-mutation SQLite persistence.
 */
class FactoryGameService(
    private val repository: FactoryGameRepository,
    private val clock: Clock = Clock.systemUTC(),
) : AutoCloseable {
    private class ActiveHomestead(
        var state: HomesteadState,
        val roverRuntime: MachineLuaRuntime,
        val solarRuntimes: MutableMap<String, MachineLuaRuntime>,
        var pendingRoverAction: TimedActionResult? = null,
        var dirty: Boolean = false,
    ) : AutoCloseable {
        override fun close() {
            roverRuntime.close()
            for (runtime in solarRuntimes.values) {
                runtime.close()
            }
            solarRuntimes.clear()
        }
    }

    private val lock = ReentrantLock()
    private val homesteads = LinkedHashMap<HomesteadId, ActiveHomestead>()
    private var lastPeriodicFlush: Instant = clock.instant()
    private var closed: Boolean = false

    init {
        for (persisted in repository.loadAll()) {
            homesteads[persisted.id] = buildActiveHomestead(persisted)
        }
    }

    fun startHomestead(
        guildId: String,
        userId: String,
    ): StartHomesteadOutcome =
        lock.withLock {
            val id = HomesteadId(guildId, userId)
            val existing = homesteads[id]
            if (existing != null) {
                return StartHomesteadOutcome(state = existing.state, created = false)
            }
            val created = HomesteadGenerator.create(id)
            homesteads[id] = buildActiveHomestead(created)
            repository.save(created)
            StartHomesteadOutcome(state = created, created = true)
        }

    fun getHomestead(
        guildId: String,
        userId: String,
    ): HomesteadState? =
        lock.withLock {
            homesteads[HomesteadId(guildId, userId)]?.state
        }

    fun getFirmware(
        guildId: String,
        userId: String,
        machineId: String,
    ): String? =
        lock.withLock {
            val active = homesteads[HomesteadId(guildId, userId)] ?: return null
            when {
                machineId == FactoryConstants.ROVER_MACHINE_ID -> {
                    active.state.rover.firmware
                }

                else -> {
                    active.state.solarPanels
                        .firstOrNull { it.id == machineId }
                        ?.firmware
                }
            }
        }

    fun getDashboardSnapshot(
        guildId: String,
        userId: String,
        now: Instant = clock.instant(),
    ): DashboardSnapshot? =
        lock.withLock {
            val active = homesteads[HomesteadId(guildId, userId)] ?: return null
            val state = active.state
            val machines =
                buildList {
                    add(
                        MachineRuntimeStatus(
                            machineId = active.roverRuntime.machineId,
                            kind = MachineKind.ROVER,
                            status = active.roverRuntime.status,
                            lastError = active.roverRuntime.lastError,
                            firmwareLength = state.rover.firmware.length,
                        ),
                    )
                    for (panel in state.solarPanels) {
                        val rt = active.solarRuntimes[panel.id]
                        if (rt != null) {
                            add(
                                MachineRuntimeStatus(
                                    machineId = rt.machineId,
                                    kind = MachineKind.SOLAR_PANEL,
                                    status = rt.status,
                                    lastError = rt.lastError,
                                    firmwareLength = panel.firmware.length,
                                ),
                            )
                        }
                    }
                }
            DashboardSnapshot(
                state = state,
                dayNumber = DayNightCycle.dayNumber(state.gameMinutes),
                cycleMinute = DayNightCycle.cycleMinute(state.gameMinutes),
                isDay = DayNightCycle.isDay(state.gameMinutes),
                sunAngleDegrees = DayNightCycle.sunAngleDegrees(state.gameMinutes),
                totalSolarOutputWhPerMin = SimulationEngine.totalSolarOutputWhPerMin(state),
                netGridFlowWhPerMin = SimulationEngine.netGridFlowWhPerMin(state),
                chargerTransferRateWhPerMin = SimulationEngine.chargerTransferRateWhPerMin(state),
                canDispatchRescue = RoverActionProcessor.canDispatchRescue(state),
                weeklyDemand = WeeklyExchangeSchedule.demandFor(guildId, now),
                machines = machines,
            )
        }

    fun updateFirmware(
        guildId: String,
        userId: String,
        machineId: String,
        source: String,
    ): FirmwareUpdateOutcome {
        // Validate syntax before acquiring lock or mutating running firmware
        val syntax = LuaSandbox.validateSyntax(source)
        if (!syntax.ok) {
            return FirmwareUpdateOutcome(ok = false, machineId = machineId, error = syntax.error)
        }

        return lock.withLock {
            val active =
                homesteads[HomesteadId(guildId, userId)]
                    ?: return FirmwareUpdateOutcome(ok = false, machineId = machineId, error = "Homestead not found")

            when {
                machineId == FactoryConstants.ROVER_MACHINE_ID -> {
                    active.state = active.state.copy(rover = active.state.rover.copy(firmware = source))
                    active.roverRuntime.reloadFirmware(source)
                    active.dirty = false
                    repository.save(active.state)
                    FirmwareUpdateOutcome(ok = true, machineId = machineId)
                }

                active.solarRuntimes.containsKey(machineId) -> {
                    val updatedPanels =
                        active.state.solarPanels.map { panel ->
                            if (panel.id == machineId) panel.copy(firmware = source) else panel
                        }
                    active.state = active.state.copy(solarPanels = updatedPanels)
                    active.solarRuntimes.getValue(machineId).reloadFirmware(source)
                    active.dirty = false
                    repository.save(active.state)
                    FirmwareUpdateOutcome(ok = true, machineId = machineId)
                }

                else -> {
                    FirmwareUpdateOutcome(ok = false, machineId = machineId, error = "Unknown machine '$machineId'")
                }
            }
        }
    }

    fun tradeOre(
        guildId: String,
        userId: String,
        ore: OreType,
        amount: Int,
        now: Instant = clock.instant(),
    ): TradeOutcome =
        lock.withLock {
            val active =
                homesteads[HomesteadId(guildId, userId)]
                    ?: return TradeOutcome(
                        ok = false,
                        state = HomesteadState(HomesteadId(guildId, userId)),
                        error = "Homestead not found",
                    )
            val outcome = EconomyProcessor.tradeOre(active.state, ore, amount, now)
            if (outcome.ok) {
                active.state = outcome.state
                active.dirty = false
                repository.save(active.state)
            }
            outcome
        }

    fun buyShopItem(
        guildId: String,
        userId: String,
        sku: ShopSku,
    ): PurchaseOutcome =
        lock.withLock {
            val active =
                homesteads[HomesteadId(guildId, userId)]
                    ?: return PurchaseOutcome(
                        ok = false,
                        state = HomesteadState(HomesteadId(guildId, userId)),
                        error = "Homestead not found",
                    )
            val outcome = EconomyProcessor.buyShopItem(active.state, sku)
            if (outcome.ok) {
                active.state = outcome.state
                val newId = outcome.createdMachineId
                if (newId != null) {
                    active.solarRuntimes[newId] = MachineLuaRuntime(newId, MachineKind.SOLAR_PANEL, "")
                }
                active.dirty = false
                repository.save(active.state)
            }
            outcome
        }

    fun dispatchRescue(
        guildId: String,
        userId: String,
    ): ActionStartOutcome =
        lock.withLock {
            val active =
                homesteads[HomesteadId(guildId, userId)]
                    ?: return ActionStartOutcome(
                        ok = false,
                        state = HomesteadState(HomesteadId(guildId, userId)),
                        error = "Homestead not found",
                    )
            val outcome = RoverActionProcessor.dispatchRescue(active.state)
            if (outcome.ok) {
                active.state = outcome.state
                active.dirty = false
                repository.save(active.state)
            }
            outcome
        }

    fun manualRescan(
        guildId: String,
        userId: String,
    ): RescanOutcome =
        lock.withLock {
            val active =
                homesteads[HomesteadId(guildId, userId)]
                    ?: return RescanOutcome(
                        ok = false,
                        state = HomesteadState(HomesteadId(guildId, userId)),
                        error = "Homestead not found",
                    )
            val outcome = SectorRescanProcessor.manualRescan(active.state)
            if (outcome.ok) {
                active.state = outcome.state
                active.dirty = false
                repository.save(active.state)
            }
            outcome
        }

    fun stepAllTicks(now: Instant = clock.instant()): Int =
        lock.withLock {
            if (closed) return 0
            var stepped = 0
            for (active in homesteads.values) {
                stepHomesteadLocked(active, now)
                stepped++
            }
            if (Duration.between(lastPeriodicFlush, now) >= PERIODIC_FLUSH_INTERVAL) {
                flushDirtyLocked()
                lastPeriodicFlush = now
            }
            stepped
        }

    fun startLoop(
        scope: CoroutineScope,
        tickIntervalMs: Long = DEFAULT_TICK_INTERVAL_MS,
    ): Job =
        scope.launch {
            while (isActive) {
                delay(tickIntervalMs)
                try {
                    stepAllTicks(clock.instant())
                } catch (e: Throwable) {
                    logger.error("Factory Game tick loop iteration failed", e)
                }
            }
        }

    fun flushAll() {
        lock.withLock {
            flushDirtyLocked()
            lastPeriodicFlush = clock.instant()
        }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            runCatching { flushDirtyLocked() }
                .onFailure { logger.warn("Failed to flush Factory Game state on shutdown", it) }
            for (active in homesteads.values) {
                active.close()
            }
            homesteads.clear()
        }
    }

    private fun stepHomesteadLocked(
        active: ActiveHomestead,
        now: Instant,
    ) {
        val ctx = MachineExecutionContext(active.state, now)

        // 1. Step each Solar Panel coroutine
        for (panel in active.state.solarPanels) {
            active.solarRuntimes[panel.id]?.step(ctx)
        }

        // 2. Step Rover coroutine (delivering any Timed Hardware Action result from previous tick)
        if (ctx.state.rover.status != RoverStatus.STRANDED) {
            val pending = active.pendingRoverAction
            active.pendingRoverAction = null
            active.roverRuntime.step(ctx, pending)
        }

        // 3. Advance continuous 5-second physics & action timers
        val tickResult = SimulationEngine.stepTick(ctx.state)
        active.state = tickResult.state
        if (tickResult.completedAction != null) {
            active.pendingRoverAction = tickResult.completedAction
        }
        active.dirty = true
    }

    private fun flushDirtyLocked() {
        val dirtyStates = homesteads.values.filter { it.dirty }.map { it.state }
        if (dirtyStates.isEmpty()) return
        repository.saveAll(dirtyStates)
        for (active in homesteads.values) {
            active.dirty = false
        }
    }

    private fun buildActiveHomestead(state: HomesteadState): ActiveHomestead {
        val roverRuntime =
            MachineLuaRuntime(
                machineId = FactoryConstants.ROVER_MACHINE_ID,
                kind = MachineKind.ROVER,
                firmware = state.rover.firmware,
            )
        val solarRuntimes = LinkedHashMap<String, MachineLuaRuntime>(state.solarPanels.size)
        for (panel in state.solarPanels) {
            solarRuntimes[panel.id] =
                MachineLuaRuntime(
                    machineId = panel.id,
                    kind = MachineKind.SOLAR_PANEL,
                    firmware = panel.firmware,
                )
        }
        return ActiveHomestead(
            state = state,
            roverRuntime = roverRuntime,
            solarRuntimes = solarRuntimes,
        )
    }

    companion object {
        const val DEFAULT_TICK_INTERVAL_MS: Long = 5_000L
        val PERIODIC_FLUSH_INTERVAL: Duration = Duration.ofSeconds(60)
        private val logger = LoggerFactory.getLogger(FactoryGameService::class.java)
    }
}
