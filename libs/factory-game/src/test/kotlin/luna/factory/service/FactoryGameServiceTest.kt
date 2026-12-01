package luna.factory.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import luna.factory.domain.FactoryConstants
import luna.factory.domain.RoverStatus
import luna.factory.domain.ShopSku
import luna.factory.domain.Vec2
import luna.factory.lua.MachineExecutionState
import luna.factory.lua.MachineKind
import luna.factory.storage.FactoryGameDatabase
import luna.factory.storage.FactoryGameRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class FactoryGameServiceTest {
    private val baseTime: Instant = Instant.parse("2026-01-05T08:00:00Z")

    private fun openRepo(name: String): FactoryGameRepository = FactoryGameRepository(FactoryGameDatabase.openInMemory(name))

    @Test
    fun `startHomestead creates persisted homestead and reload resumes in place without offline catch-up`() {
        val repo = openRepo("svc_restart_test")
        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            val created = service.startHomestead("g1", "u1")
            assertTrue(created.created, "First startHomestead should create new homestead")
            val duplicate = service.startHomestead("g1", "u1")
            assertFalse(duplicate.created, "Second startHomestead should return existing homestead")

            val fwRes =
                service.updateFirmware(
                    "g1",
                    "u1",
                    "solar-panel-1",
                    "while true do solar.panel.setAngle(45) end",
                )
            assertTrue(fwRes.ok, "Valid firmware update should succeed")

            service.stepAllTicks(baseTime)
            val beforeClose = service.getHomestead("g1", "u1")!!
            assertEquals(45.0, beforeClose.solarPanels.first().angleDegrees, 1e-6)
        }

        // Simulate bot restart 10 hours later: must resume in place with NO offline catch-up
        val tenHoursLater = baseTime.plusSeconds(36_000)
        FactoryGameService(repo, Clock.fixed(tenHoursLater, ZoneOffset.UTC)).use { restarted ->
            val loaded = restarted.getHomestead("g1", "u1")
            assertNotNull(loaded, "Homestead should be reloaded from SQLite")
            assertEquals(FactoryConstants.TICK_MINUTES, loaded!!.gameMinutes, 1e-6)
            assertEquals(45.0, loaded.solarPanels.first().angleDegrees, 1e-6)
        }
    }

    @Test
    fun `syntax error on firmware update preserves previous running firmware and runtime error isolates to failing machine`() {
        val repo = openRepo("svc_isolation_test")
        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            service.startHomestead("g1", "u1")
            val goodSolar = "while true do solar.panel.setAngle(60) end"
            assertTrue(service.updateFirmware("g1", "u1", "solar-panel-1", goodSolar).ok, "Initial solar firmware should save")

            // Syntax error rejected; old firmware preserved
            val badSyntax = service.updateFirmware("g1", "u1", "solar-panel-1", "while true do broken(")
            assertFalse(badSyntax.ok, "Syntax error must be rejected")
            assertNotNull(badSyntax.error, "Syntax error must include diagnostics")
            assertEquals(goodSolar, service.getFirmware("g1", "u1", "solar-panel-1"))

            // Put a runtime error in rover; solar panel must keep running unaffected
            assertTrue(service.updateFirmware("g1", "u1", "rover", "local x = nil; return x + 1").ok, "Syntactically valid rover script should save")
            service.stepAllTicks(baseTime)

            val snap = service.getDashboardSnapshot("g1", "u1", baseTime)!!
            val roverStatus = snap.machines.first { it.machineId == "rover" }
            val solarStatus = snap.machines.first { it.machineId == "solar-panel-1" }
            assertEquals(MachineExecutionState.ERROR, roverStatus.status)
            assertNotNull(roverStatus.lastError, "Failing rover must report runtime error")
            assertEquals(MachineExecutionState.RUNNING, solarStatus.status)
            assertNull(solarStatus.lastError, "Sibling solar panel must remain healthy")
            assertEquals(
                60.0,
                snap.state.solarPanels
                    .first()
                    .angleDegrees,
                1e-6,
            )
        }
    }

    @Test
    fun `shop purchase creates independent solar panel and periodic flush persists every 60s`() {
        val repo = openRepo("svc_shop_flush_test")
        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            val created = service.startHomestead("g1", "u1")
            // Give player credits via direct repo seed and reload via new service
            repo.save(created.state.copy(credits = 200L))
        }

        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            val buy = service.buyShopItem("g1", "u1", ShopSku.SOLAR)
            assertTrue(buy.ok, "Buying solar panel with 200 Cr should succeed")
            assertEquals("solar-panel-2", buy.createdMachineId)

            val snap = service.getDashboardSnapshot("g1", "u1", baseTime)!!
            assertEquals(2, snap.state.solarPanels.size)
            assertEquals("", service.getFirmware("g1", "u1", "solar-panel-2"))

            // Step ticks before and at 60s periodic flush boundary
            service.stepAllTicks(baseTime.plusSeconds(5))
            service.stepAllTicks(baseTime.plusSeconds(65))
            val persisted = repo.load(snap.state.id)!!
            assertEquals(2 * FactoryConstants.TICK_MINUTES, persisted.gameMinutes, 1e-6)
        }
    }

    @Test
    fun `dispatchRescue, manualRescan, and startLoop work cleanly`() =
        runBlocking {
            val repo = openRepo("svc_loop_test")
            FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
                service.startHomestead("g1", "u1")

                val rescueFail = service.dispatchRescue("g1", "u1")
                assertFalse(rescueFail.ok, "Dispatching rescue when rover is not stranded should fail")

                val rescanFail = service.manualRescan("g1", "u1")
                assertFalse(rescanFail.ok, "Manual rescan while veins remain should fail")

                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val job = service.startLoop(scope, tickIntervalMs = 20L)
                delay(75L)
                scope.cancel()
                job.join()

                val afterLoop = service.getHomestead("g1", "u1")!!
                assertTrue(afterLoop.gameMinutes > 0.0, "Background loop should advance simulation ticks")
            }
        }

    @Test
    fun `rescued rover resumes Lua execution after stranding on scan`() {
        val repo = openRepo("svc_rescue_resume_test")
        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { seed ->
            val created = seed.startHomestead("g1", "u1")
            val vein = created.state.veins.first()
            repo.save(
                created.state.copy(
                    rover =
                        created.state.rover.copy(
                            position = vein.position,
                            batteryWh = FactoryConstants.ROVER_SCAN_COST_WH,
                            firmware =
                                """
                                while true do
                                  local res = rover.scanner.scan()
                                  if res.status == "ok" then
                                    rover.nav.setTarget(12, 34)
                                  end
                                end
                                """.trimIndent(),
                        ),
                ),
            )
        }

        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            // Tick 1: rover calls scan() (deducts 4 Wh -> 0 Wh), scan completes at end of tick -> STRANDED
            service.stepAllTicks(baseTime.plusSeconds(5))
            val stranded = service.getHomestead("g1", "u1")!!
            assertEquals(RoverStatus.STRANDED, stranded.rover.status)
            assertNull(stranded.rover.target)

            // Tick 2: extra STRANDED tick must preserve undelivered scan result
            service.stepAllTicks(baseTime.plusSeconds(10))
            assertEquals(RoverStatus.STRANDED, service.getHomestead("g1", "u1")!!.rover.status)

            // Rescue rover back to base; next tick should deliver scan result and resume Lua
            val rescue = service.dispatchRescue("g1", "u1")
            assertTrue(rescue.ok, "Rescue should succeed when rover is stranded and base has >= 20 Wh")

            service.stepAllTicks(baseTime.plusSeconds(15))
            val resumed = service.getHomestead("g1", "u1")!!
            assertNotNull(resumed.rover.target)
            assertEquals(12.0, resumed.rover.target!!.x, 1e-6)
            assertEquals(34.0, resumed.rover.target!!.y, 1e-6)
        }
    }

    @Test
    fun `station is included in dashboard and ticks station firmware to charge rover`() {
        val repo = openRepo("svc_station_tick_test")
        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            val created = service.startHomestead("g1", "u1")
            repo.save(
                created.state.copy(
                    rover = created.state.rover.copy(position = Vec2.ORIGIN, batteryWh = 20.0),
                ),
            )
        }

        FactoryGameService(repo, Clock.fixed(baseTime, ZoneOffset.UTC)).use { service ->
            val snapshot = service.getDashboardSnapshot("g1", "u1")!!
            assertTrue(
                snapshot.machines.any { it.machineId == FactoryConstants.STATION_MACHINE_ID && it.kind == MachineKind.STATION },
                "Dashboard snapshot must include programmable station",
            )
            assertEquals("", service.getFirmware("g1", "u1", FactoryConstants.STATION_MACHINE_ID))

            val update =
                service.updateFirmware(
                    "g1",
                    "u1",
                    FactoryConstants.STATION_MACHINE_ID,
                    "while true do station.charger.charge() end",
                )
            assertTrue(update.ok, "Station firmware update should succeed")

            service.stepAllTicks(baseTime.plusSeconds(5))
            val afterTick = service.getHomestead("g1", "u1")!!
            val expectedTransfer = FactoryConstants.CHARGER_MAX_RATE_WH_PER_MIN * FactoryConstants.TICK_MINUTES
            assertEquals(20.0 + expectedTransfer, afterTick.rover.batteryWh, 1e-6)
        }
    }
}
