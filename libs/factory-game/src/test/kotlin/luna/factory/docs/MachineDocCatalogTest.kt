package luna.factory.docs

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MachineDocCatalogTest {
    @Test
    fun `catalog loads bundled markdown for all six phase 1 machines within discord 2000 char limit`() {
        val ids = MachineDocCatalog.all.map { it.id }
        assertEquals(
            listOf("rover", "solar-panel", "small-battery", "charging-station", "base-storage", "exchange-shop"),
            ids,
        )

        val overview = MachineDocCatalog.listOverviewForDiscord()
        assertTrue(
            overview.length <= MachineDocCatalog.DISCORD_MESSAGE_LIMIT,
            "Overview must fit within Discord's 2000-char limit",
        )
        for (doc in MachineDocCatalog.all) {
            val rawMarkdown = MachineDocCatalog.loadMarkdown(doc)
            assertTrue(rawMarkdown.isNotBlank(), "Bundled markdown for '${doc.id}' must not be blank")
            assertTrue(rawMarkdown.contains("`${doc.id}`"), "Bundled markdown should include machine id '${doc.id}'")

            val formatted = MachineDocCatalog.formatForDiscord(doc)
            assertTrue(
                formatted.length <= MachineDocCatalog.DISCORD_MESSAGE_LIMIT,
                "Machine doc '${doc.id}' must fit within Discord's 2000-char limit",
            )
            assertTrue(formatted.contains(doc.id), "Formatted doc should include machine id '${doc.id}'")
        }
    }

    @Test
    fun `rover doc exposes nav sub-module setTarget and setThrottle without yield or moveTo`() {
        val rover = assertNotNull(MachineDocCatalog.findByIdOrAlias("rover"))
        val formatted = MachineDocCatalog.formatForDiscord(rover)

        assertTrue(formatted.contains("rover.nav"), "Rover doc must document the rover.nav module namespace")
        assertTrue(formatted.contains("rover.nav.setTarget(x, y)"), "Rover doc must document rover.nav.setTarget(x, y)")
        assertTrue(formatted.contains("rover.nav.setThrottle(throttle)"), "Rover doc must document rover.nav.setThrottle")
        assertTrue(
            formatted.contains("不提供") && formatted.contains("`yield`") && formatted.contains("`moveTo`"),
            "Rover doc must explicitly note absence of yield/wait/step/moveTo",
        )
    }

    @Test
    fun `lookup resolves case-insensitive ids and aliases and rejects unknown queries`() {
        assertEquals("rover", MachineDocCatalog.findByIdOrAlias("ROVER")?.id)
        assertEquals("rover", MachineDocCatalog.findByIdOrAlias("探測車")?.id)
        assertEquals("solar-panel", MachineDocCatalog.findByIdOrAlias("solar")?.id)
        assertEquals("exchange-shop", MachineDocCatalog.findByIdOrAlias("交易所")?.id)
        assertNull(MachineDocCatalog.findByIdOrAlias("nonexistent-machine"))
        assertNull(MachineDocCatalog.findByIdOrAlias("   "))
    }

    @Test
    fun `formatForDiscord truncates gracefully with ellipsis when exceeding custom limit`() {
        val rover = assertNotNull(MachineDocCatalog.findByIdOrAlias("rover"))
        val truncated = MachineDocCatalog.formatForDiscord(rover, maxLength = 80)

        assertEquals(80, truncated.length)
        assertTrue(truncated.endsWith("..."), "Truncated Discord payload must end with ellipsis")
    }
}
