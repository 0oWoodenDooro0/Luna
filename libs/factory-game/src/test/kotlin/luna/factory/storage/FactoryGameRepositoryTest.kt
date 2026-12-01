package luna.factory.storage

import luna.factory.domain.CargoSlot
import luna.factory.domain.HomesteadId
import luna.factory.domain.OreType
import luna.factory.domain.RoverStatus
import luna.factory.domain.SolarPanelState
import luna.factory.domain.TimedActionState
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2
import luna.factory.sim.HomesteadGenerator
import luna.factory.sim.StorageProcessor
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FactoryGameRepositoryTest {
    @Test
    fun `saves and reloads complete homestead snapshot across database reconnects with zero offline catch-up`(
        @TempDir tempDir: Path,
    ) {
        val dbPath = tempDir.resolve("factory-reconnect.db")
        val id = HomesteadId(guildId = "guild-42", userId = "user-99")
        val base = HomesteadGenerator.create(id, seed = 77L)
        val (loadedStorage, _) = StorageProcessor.deposit(base.storage, OreType.QUARTZ, 14)

        val mutated =
            base.copy(
                gameMinutes = 55.25,
                lastRescanGameMinutes = 0.0,
                credits = 240L,
                rover =
                    base.rover.copy(
                        position = Vec2(12.5, -34.75),
                        target = Vec2(35.0, 25.0),
                        throttle = 0.6,
                        batteryWh = 31.5,
                        status = RoverStatus.RUNNING,
                        cargo = CargoSlot(item = OreType.IRON, count = 7),
                        activeAction = TimedActionState(TimedActionType.MINE, remainingTicks = 2, targetVeinId = "vein-1"),
                        firmware = "while true do rover.nav.setThrottle(0.5) end",
                    ),
                solarPanels =
                    listOf(
                        SolarPanelState("solar-panel-1", angleDegrees = 45.0, firmware = "-- p1"),
                        SolarPanelState("solar-panel-2", angleDegrees = 120.0, firmware = "-- p2"),
                    ),
                grid = base.grid.copy(batteryCount = 2, batteryWh = 112.5),
                storage = loadedStorage,
                veins =
                    base.veins.mapIndexed { idx, v ->
                        if (idx == 0) v.copy(scanned = true, remaining = 19) else v
                    },
            )

        // Session 1: write and close
        val db1 = FactoryGameDatabase.open(dbPath)
        val repo1 = FactoryGameRepository(db1)
        repo1.save(mutated)

        // Session 2: reconnect to same file
        val db2 = FactoryGameDatabase.open(dbPath)
        val repo2 = FactoryGameRepository(db2)
        val reloaded = repo2.load(id)

        assertNotNull(reloaded, "Reloaded homestead should exist after reconnect")
        assertEquals(mutated, reloaded)
        assertEquals(55.25, reloaded.gameMinutes)
        assertEquals(2, reloaded.solarPanels.size)
        assertEquals(14, reloaded.storage.countOf(OreType.QUARTZ))
        assertTrue(reloaded.veins.first().scanned, "Scanned vein state must persist")
        assertNull(repo2.load(HomesteadId("guild-42", "unknown-user")))
    }

    @Test
    fun `loadAll returns all persisted homesteads across guilds`() {
        val db = FactoryGameDatabase.openInMemory("repo_load_all_test")
        val repo = FactoryGameRepository(db)

        val h1 = HomesteadGenerator.create(HomesteadId("g1", "u1"), seed = 1L)
        val h2 = HomesteadGenerator.create(HomesteadId("g2", "u2"), seed = 2L)
        repo.saveAll(listOf(h1, h2))

        val all = repo.loadAll()
        assertEquals(2, all.size)
        assertEquals(setOf(h1.id, h2.id), all.map { it.id }.toSet())
    }
}
