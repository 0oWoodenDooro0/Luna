package luna.factory.docs

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MachineDocCatalogTest {
    @Test
    fun `catalog loads bundled lua basics and all six package docs within discord 2000 char limit`() {
        val ids = MachineDocCatalog.all.map { it.id }
        assertEquals(
            listOf("rover", "solar", "grid", "station", "base", "market"),
            ids,
        )

        val luaBasicsRaw = MachineDocCatalog.loadLuaBasicsMarkdown()
        assertTrue(luaBasicsRaw.isNotBlank(), "Bundled Lua basics doc must not be blank")
        assertTrue(luaBasicsRaw.contains("Lua 5.4"), "Lua basics doc must introduce Lua 5.4")
        val luaBasicsDiscord = MachineDocCatalog.formatLuaBasicsForDiscord()
        assertTrue(
            luaBasicsDiscord.length <= MachineDocCatalog.DISCORD_MESSAGE_LIMIT,
            "Lua basics doc must fit within Discord's 2000-char limit",
        )
        assertEquals(luaBasicsRaw, luaBasicsDiscord, "Lua basics doc should not be truncated at default Discord limit")

        for (doc in MachineDocCatalog.all) {
            val rawMarkdown = MachineDocCatalog.loadMarkdown(doc)
            assertTrue(rawMarkdown.isNotBlank(), "Bundled markdown for '${doc.id}' must not be blank")
            assertTrue(rawMarkdown.contains("package `${doc.id}`"), "Package doc should declare 'package `${doc.id}`'")
            assertTrue(rawMarkdown.contains("## Index"), "Package doc '${doc.id}' should include an Index section")
            assertTrue(rawMarkdown.contains("## Functions"), "Package doc '${doc.id}' should include a Functions section")

            val formatted = MachineDocCatalog.formatForDiscord(doc)
            assertTrue(
                formatted.length <= MachineDocCatalog.DISCORD_MESSAGE_LIMIT,
                "Package doc '${doc.id}' must fit within Discord's 2000-char limit",
            )
            assertTrue(formatted.contains(doc.id), "Formatted doc should include package id '${doc.id}'")
        }
    }

    @Test
    fun `rover package doc exposes nav sub-module setTarget and setThrottle without yield or moveTo`() {
        val rover = assertNotNull(MachineDocCatalog.findByIdOrAlias("rover"))
        val raw = MachineDocCatalog.loadMarkdown(rover)

        assertTrue(raw.contains("rover.nav"), "Rover doc must document the rover.nav module namespace")
        assertTrue(raw.contains("rover.nav.setTarget(x, y)"), "Rover doc must document rover.nav.setTarget(x, y)")
        assertTrue(raw.contains("rover.nav.setThrottle(throttle)"), "Rover doc must document rover.nav.setThrottle")
        assertTrue(
            raw.contains("不提供") && raw.contains("`yield`") && raw.contains("`moveTo`"),
            "Rover doc must explicitly note absence of yield/wait/step/moveTo",
        )
    }

    @Test
    fun `lookup resolves case-insensitive package ids and legacy aliases and rejects unknown queries`() {
        assertEquals("rover", MachineDocCatalog.findByIdOrAlias("ROVER")?.id)
        assertEquals("rover", MachineDocCatalog.findByIdOrAlias("探測車")?.id)
        assertEquals("solar", MachineDocCatalog.findByIdOrAlias("solar-panel")?.id)
        assertEquals("grid", MachineDocCatalog.findByIdOrAlias("battery")?.id)
        assertEquals("station", MachineDocCatalog.findByIdOrAlias("charging-station")?.id)
        assertEquals("base", MachineDocCatalog.findByIdOrAlias("storage")?.id)
        assertEquals("market", MachineDocCatalog.findByIdOrAlias("交易所")?.id)
        assertNull(MachineDocCatalog.findByIdOrAlias("nonexistent-package"))
        assertNull(MachineDocCatalog.findByIdOrAlias("   "))
    }

    @Test
    fun `formatForDiscord truncates gracefully with ellipsis when exceeding custom limit`() {
        val rover = assertNotNull(MachineDocCatalog.findByIdOrAlias("rover"))
        val truncated = MachineDocCatalog.formatForDiscord(rover, maxLength = 80)

        assertEquals(80, truncated.length)
        assertTrue(truncated.endsWith("..."), "Truncated Discord payload must end with ellipsis")
    }

    @Test
    fun `paginateForDiscord splits rover doc cleanly across pages without losing example section`() {
        val rover = assertNotNull(MachineDocCatalog.findByIdOrAlias("rover"))
        val pages = MachineDocCatalog.paginateForDiscord(rover)

        assertTrue(pages.size >= 2, "Rover doc (>2000 chars) should split into multiple pages")
        pages.forEachIndexed { idx, page ->
            assertTrue(page.isNotBlank(), "Page $idx must not be blank")
            assertTrue(
                page.length <= MachineDocCatalog.DISCORD_MESSAGE_LIMIT,
                "Page $idx length ${page.length} must fit within Discord's 2000-char limit",
            )
        }
        val combined = pages.joinToString("\n\n")
        assertTrue(combined.contains("## Example"), "Paginated rover doc must preserve the Example section")
        assertTrue(combined.contains("rover.drill.mine()"), "Paginated rover doc must preserve code inside Example")

        val solar = assertNotNull(MachineDocCatalog.findByIdOrAlias("solar"))
        assertEquals(1, MachineDocCatalog.paginateForDiscord(solar).size, "Short package doc should stay single-page")
        assertEquals(1, MachineDocCatalog.paginateLuaBasicsForDiscord().size, "Lua basics doc should stay single-page")
    }

    @Test
    fun `paginateMarkdown handles oversized blocks, oversized lines, blank input, and invalid maxLength`() {
        val error =
            runCatching { MachineDocCatalog.paginateMarkdown("hello", maxLength = 3) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException, "maxLength < 4 must throw IllegalArgumentException")

        assertEquals(listOf(""), MachineDocCatalog.paginateMarkdown("   "))

        val oversizedLine = "a".repeat(25)
        val linePages = MachineDocCatalog.paginateMarkdown(oversizedLine, maxLength = 10)
        assertEquals(listOf("aaaaaaaaaa", "aaaaaaaaaa", "aaaaa"), linePages)

        val oversizedBlock = "line1\nline2\nline3\nline4"
        val blockPages = MachineDocCatalog.paginateMarkdown(oversizedBlock, maxLength = 11)
        assertEquals(listOf("line1\nline2", "line3\nline4"), blockPages)
    }
}
