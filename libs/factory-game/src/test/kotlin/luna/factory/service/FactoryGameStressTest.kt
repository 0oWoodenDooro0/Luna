package luna.factory.service

import luna.factory.domain.FactoryConstants
import luna.factory.domain.ShopSku
import luna.factory.lua.MachineExecutionState
import luna.factory.storage.FactoryGameDatabase
import luna.factory.storage.FactoryGameRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class FactoryGameStressTest {
    private val baseTime: Instant = Instant.parse("2026-01-05T08:00:00Z")

    private val autonomousRoverScript =
        """
        while true do
          local slot = rover.cargo.getSlot()
          local bat = rover.battery.getLevel()
          if slot.count >= slot.max or bat < 18 then
            rover.nav.setTarget(0, 0)
            rover.nav.setThrottle(0.35)
            if rover.nav.distanceTo(0, 0) <= 5 then
              rover.nav.setThrottle(0)
              if slot.count > 0 then rover.cargo.unload() end
            end
          else
            local veins = rover.scanner.getKnownVeins()
            local v = veins[1]
            if v ~= nil then
              rover.nav.setTarget(v.x, v.y)
              rover.nav.setThrottle(0.6)
              if rover.nav.distanceTo(v.x, v.y) <= 25 then
                rover.scanner.scan()
              end
              if rover.nav.distanceTo(v.x, v.y) <= 5 then
                rover.nav.setThrottle(0)
                rover.drill.mine()
              end
            end
          end
        end
        """.trimIndent()

    private val sunTrackerScript =
        """
        while true do
          local sun = solar.sensor.getSunAngle()
          if sun ~= nil then
            solar.panel.setAngle(sun)
          else
            solar.panel.setAngle(15)
          end
        end
        """.trimIndent()

    private fun seedPlayers(
        repo: FactoryGameRepository,
        playerCount: Int,
    ) {
        // Seed 20 players with enough credits to buy a 2nd solar panel (3 machines per player = 60 Lua 5.4 VMs)
        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { bootstrap ->
            repeat(playerCount) { idx ->
                val userId = "player-${idx + 1}"
                val created = bootstrap.startHomestead("guild-stress", userId)
                repo.save(created.state.copy(credits = 150L))
            }
        }
    }

    private fun runCohortWorkload(
        repo: FactoryGameRepository,
        playerCount: Int,
        ticksToRun: Int,
        onTickDurationNs: ((Int, Long) -> Unit)? = null,
        onBeforeClose: ((FactoryGameService) -> Unit)? = null,
    ) {
        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            repeat(playerCount) { idx ->
                val userId = "player-${idx + 1}"
                val buy = service.buyShopItem("guild-stress", userId, ShopSku.SOLAR)
                assertTrue(buy.ok, "Player $userId should buy second solar panel")

                when {
                    idx < 12 -> {
                        assertTrue(
                            service.updateFirmware("guild-stress", userId, FactoryConstants.ROVER_MACHINE_ID, autonomousRoverScript).ok,
                            "Autonomous rover script should load",
                        )
                        assertTrue(
                            service.updateFirmware("guild-stress", userId, "solar-panel-1", sunTrackerScript).ok,
                            "Solar-1 script should load",
                        )
                        assertTrue(
                            service.updateFirmware("guild-stress", userId, "solar-panel-2", sunTrackerScript).ok,
                            "Solar-2 script should load",
                        )
                    }

                    idx < 16 -> {
                        val busyLoop =
                            if (idx % 2 == 0) {
                                "while true do end"
                            } else {
                                "while true do pcall(function() while true do end end) end"
                            }
                        assertTrue(
                            service.updateFirmware("guild-stress", userId, FactoryConstants.ROVER_MACHINE_ID, busyLoop).ok,
                            "Busy-loop rover script should load",
                        )
                        assertTrue(
                            service.updateFirmware("guild-stress", userId, "solar-panel-1", sunTrackerScript).ok,
                            "Solar-1 script should load alongside busy loop",
                        )
                    }

                    else -> {
                        assertTrue(
                            service
                                .updateFirmware(
                                    "guild-stress",
                                    userId,
                                    FactoryConstants.ROVER_MACHINE_ID,
                                    "local boom = nil; return boom.field",
                                ).ok,
                            "Erroring rover script should load",
                        )
                        assertTrue(
                            service.updateFirmware("guild-stress", userId, "solar-panel-1", sunTrackerScript).ok,
                            "Healthy sibling solar-1 should load",
                        )
                    }
                }
            }

            repeat(ticksToRun) { tick ->
                val now = baseTime.plusSeconds((tick + 1) * 5L)
                val startNs = if (onTickDurationNs != null) System.nanoTime() else 0L
                val stepped = service.stepAllTicks(now)
                if (onTickDurationNs != null) {
                    onTickDurationNs(tick, System.nanoTime() - startNs)
                }
                assertEquals(playerCount, stepped)
            }

            onBeforeClose?.invoke(service)
        }
    }

    @Test
    fun `20 players x 3 machines multi-cohort isolation holds across 50 ticks`() {
        val repo = FactoryGameRepository(FactoryGameDatabase.openInMemory("factory_stress_isolation_20p"))
        val playerCount = 20
        val ticksToRun = 50

        seedPlayers(repo, playerCount)
        runCohortWorkload(
            repo = repo,
            playerCount = playerCount,
            ticksToRun = ticksToRun,
            onBeforeClose = { service ->
                // Verify isolation & expected runtime states across all 3 player cohorts
                val healthySnap = service.getDashboardSnapshot("guild-stress", "player-1", baseTime)!!
                assertTrue(
                    healthySnap.state.veins.any { it.scanned },
                    "Healthy autonomous player should have scanned at least one vein",
                )
                assertEquals(
                    MachineExecutionState.RUNNING,
                    healthySnap.machines.first { it.machineId == "solar-panel-1" }.status,
                )

                val throttledSnap = service.getDashboardSnapshot("guild-stress", "player-13", baseTime)!!
                assertEquals(
                    MachineExecutionState.THROTTLED,
                    throttledSnap.machines.first { it.machineId == FactoryConstants.ROVER_MACHINE_ID }.status,
                )
                assertEquals(
                    MachineExecutionState.RUNNING,
                    throttledSnap.machines.first { it.machineId == "solar-panel-1" }.status,
                )

                val errorSnap = service.getDashboardSnapshot("guild-stress", "player-17", baseTime)!!
                assertEquals(
                    MachineExecutionState.ERROR,
                    errorSnap.machines.first { it.machineId == FactoryConstants.ROVER_MACHINE_ID }.status,
                )
                assertEquals(
                    MachineExecutionState.RUNNING,
                    errorSnap.machines.first { it.machineId == "solar-panel-1" }.status,
                )
            },
        )
    }

    @Test
    @Tag("perf")
    fun `20 players x 3 machines stress test meets latency, thread, and heap budgets`() {
        val repo = FactoryGameRepository(FactoryGameDatabase.openInMemory("factory_stress_perf_20p"))
        val playerCount = 20
        val ticksToRun = 50

        seedPlayers(repo, playerCount)

        System.gc()
        val threadsBefore = Thread.activeCount()
        val heapBeforeBytes = usedHeapBytes()
        val tickDurationsNs = LongArray(ticksToRun)
        var threadDelta = 0

        runCohortWorkload(
            repo = repo,
            playerCount = playerCount,
            ticksToRun = ticksToRun,
            onTickDurationNs = { tick, durationNs -> tickDurationsNs[tick] = durationNs },
            onBeforeClose = {
                threadDelta = Thread.activeCount() - threadsBefore
            },
        )

        assertTrue(
            threadDelta <= 4,
            "Expected zero OS-thread explosion for 60 Lua coroutines (thread delta=$threadDelta)",
        )

        System.gc()
        val heapAfterBytes = usedHeapBytes()
        val heapDeltaMb = (heapAfterBytes - heapBeforeBytes) / (1024.0 * 1024.0)
        val totalHeapMb = heapAfterBytes / (1024.0 * 1024.0)

        val sortedMs = tickDurationsNs.map { it / 1_000_000.0 }.sorted()
        val avgMs = sortedMs.average()
        val p95Ms = sortedMs[((sortedMs.size - 1) * 0.95).toInt()]
        val maxMs = sortedMs.last()

        println(
            "FACTORY_STRESS_METRICS: players=$playerCount machines=${playerCount * 3} ticks=$ticksToRun " +
                "avgTickMs=${"%.2f".format(avgMs)} p95TickMs=${"%.2f".format(p95Ms)} maxTickMs=${"%.2f".format(maxMs)} " +
                "heapDeltaMb=${"%.2f".format(heapDeltaMb)} totalHeapMb=${"%.2f".format(totalHeapMb)} " +
                "threadsBefore=$threadsBefore threadsAfter=${Thread.activeCount()}",
        )

        assertTrue(avgMs < 150.0, "Average tick latency (${"%.2f".format(avgMs)} ms) must stay well under 5000ms budget")
        assertTrue(maxMs < 1000.0, "Max tick latency (${"%.2f".format(maxMs)} ms) must stay under 1000ms")
        assertTrue(totalHeapMb < 256.0, "Total JVM heap (${"%.2f".format(totalHeapMb)} MiB) must fit comfortably within -Xmx384m")
    }

    private fun usedHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }
}
