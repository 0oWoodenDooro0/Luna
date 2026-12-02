package luna.factory.docs

import luna.factory.domain.ActionStatus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackageDocCatalogTest {
    @Test
    fun `catalog loads bundled lua basics and all six package docs within discord 2000 char limit`() {
        val ids = PackageDocCatalog.all.map { it.id }
        assertEquals(
            listOf("rover", "solar", "grid", "station", "base", "market"),
            ids,
        )

        val luaBasicsRaw = PackageDocCatalog.loadLuaBasicsMarkdown()
        assertTrue(luaBasicsRaw.isNotBlank(), "Bundled Lua basics doc must not be blank")
        assertTrue(luaBasicsRaw.contains("Lua 5.4"), "Lua basics doc must introduce Lua 5.4")
        val luaBasicsDiscord = PackageDocCatalog.formatLuaBasicsForDiscord()
        assertTrue(
            luaBasicsDiscord.length <= PackageDocCatalog.DISCORD_MESSAGE_LIMIT,
            "Lua basics doc must fit within Discord's 2000-char limit",
        )
        assertEquals(luaBasicsRaw, luaBasicsDiscord, "Lua basics doc should not be truncated at default Discord limit")

        for (doc in PackageDocCatalog.all) {
            val rawMarkdown = PackageDocCatalog.loadMarkdown(doc)
            assertTrue(rawMarkdown.isNotBlank(), "Bundled markdown for '${doc.id}' must not be blank")
            assertTrue(rawMarkdown.contains("package `${doc.id}`"), "Package doc should declare 'package `${doc.id}`'")
            assertTrue(rawMarkdown.contains("## Index"), "Package doc '${doc.id}' should include an Index section")
            assertTrue(rawMarkdown.contains("## Functions"), "Package doc '${doc.id}' should include a Functions section")

            val formatted = PackageDocCatalog.formatForDiscord(doc)
            assertTrue(
                formatted.length <= PackageDocCatalog.DISCORD_MESSAGE_LIMIT,
                "Package doc '${doc.id}' must fit within Discord's 2000-char limit",
            )
            assertTrue(formatted.contains(doc.id), "Formatted doc should include package id '${doc.id}'")
        }
    }

    @Test
    fun `rover package doc exposes nav sub-module setTarget and setThrottle without yield or moveTo`() {
        val rover = assertNotNull(PackageDocCatalog.findByIdOrAlias("rover"))
        val raw = PackageDocCatalog.loadMarkdown(rover)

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
        assertEquals("rover", PackageDocCatalog.findByIdOrAlias("ROVER")?.id)
        assertEquals("rover", PackageDocCatalog.findByIdOrAlias("探測車")?.id)
        assertEquals("solar", PackageDocCatalog.findByIdOrAlias("solar-panel")?.id)
        assertEquals("grid", PackageDocCatalog.findByIdOrAlias("battery")?.id)
        assertEquals("station", PackageDocCatalog.findByIdOrAlias("charging-station")?.id)
        assertEquals("base", PackageDocCatalog.findByIdOrAlias("storage")?.id)
        assertEquals("market", PackageDocCatalog.findByIdOrAlias("交易所")?.id)
        assertNull(PackageDocCatalog.findByIdOrAlias("nonexistent-package"))
        assertNull(PackageDocCatalog.findByIdOrAlias("   "))
    }

    @Test
    fun `formatForDiscord truncates gracefully with ellipsis when exceeding custom limit`() {
        val rover = assertNotNull(PackageDocCatalog.findByIdOrAlias("rover"))
        val truncated = PackageDocCatalog.formatForDiscord(rover, maxLength = 80)

        assertEquals(80, truncated.length)
        assertTrue(truncated.endsWith("..."), "Truncated Discord payload must end with ellipsis")
    }

    @Test
    fun `paginateForDiscord splits docs cleanly across pages without dropping content`() {
        val rover = assertNotNull(PackageDocCatalog.findByIdOrAlias("rover"))
        val rawRover = PackageDocCatalog.loadMarkdown(rover)
        val pages = PackageDocCatalog.paginateMarkdown(rawRover, maxLength = 500)

        assertTrue(pages.size >= 2, "Rover doc should split into multiple pages under 500-char limit")
        pages.forEachIndexed { idx, page ->
            assertTrue(page.isNotBlank(), "Page $idx must not be blank")
            assertTrue(
                page.length <= 500,
                "Page $idx length ${page.length} must fit within 500-char limit",
            )
        }
        val combined = pages.joinToString("\n\n")
        assertTrue(combined.contains("rover.drill.mine()"), "Paginated rover doc must preserve rover.drill.mine()")

        val solar = assertNotNull(PackageDocCatalog.findByIdOrAlias("solar"))
        assertEquals(1, PackageDocCatalog.paginateForDiscord(solar).size, "Short package doc should stay single-page")
        assertEquals(1, PackageDocCatalog.paginateLuaBasicsForDiscord().size, "Lua basics doc should stay single-page")
    }

    @Test
    fun `player docs omit examples, legacy ok-error fields, canDispatch, shop prices, and internal formulas`() {
        val luaBasics = PackageDocCatalog.loadLuaBasicsMarkdown()
        assertTrue(luaBasics.contains("getComponent("), "lua-basics must document getComponent(id)")
        assertTrue(luaBasics.contains("status"), "lua-basics must document action status contract")
        assertFalse(luaBasics.contains("## Example"), "lua-basics must not contain ## Example")
        assertFalse(luaBasics.contains("rover."), "lua-basics must not contain rover.* gameplay API examples")
        assertFalse(luaBasics.contains("station."), "lua-basics must not contain station.* gameplay API examples")

        for (doc in PackageDocCatalog.all) {
            val raw = PackageDocCatalog.loadMarkdown(doc)
            assertFalse(raw.contains("## Example"), "Package '${doc.id}' must not contain ## Example")
            assertFalse(raw.contains("canDispatch"), "Package '${doc.id}' must not reference removed canDispatch()")
            assertFalse(raw.contains("{ ok"), "Package '${doc.id}' must not use legacy '{ ok' return shape")
            assertFalse(raw.contains("ok: boolean"), "Package '${doc.id}' must not use legacy 'ok: boolean' return shape")
            assertFalse(raw.contains("80 Cr"), "Package '${doc.id}' must not expose shop prices")
            assertFalse(raw.contains("120 Cr"), "Package '${doc.id}' must not expose shop prices")
            assertFalse(raw.contains("whPerMeter"), "Package '${doc.id}' must not expose internal formulas")
            assertTrue(raw.contains("getComponent("), "Package '${doc.id}' must reflect getComponent(id) access")
        }
    }

    @Test
    fun `rover and station docs match exact per-action ActionStatus contracts`() {
        val roverRaw = PackageDocCatalog.loadMarkdown(assertNotNull(PackageDocCatalog.findByIdOrAlias("rover")))
        assertEquals(
            ActionStatus.SCAN_STATUSES.map { it.code }.toSet(),
            extractActionStatusCodes(roverRaw, "scan"),
            "rover.md scan() status union must match ActionStatus.SCAN_STATUSES",
        )
        assertEquals(
            ActionStatus.MINE_STATUSES.map { it.code }.toSet(),
            extractActionStatusCodes(roverRaw, "mine"),
            "rover.md mine() status union must match ActionStatus.MINE_STATUSES",
        )
        assertEquals(
            ActionStatus.UNLOAD_STATUSES.map { it.code }.toSet(),
            extractActionStatusCodes(roverRaw, "unload"),
            "rover.md unload() status union must match ActionStatus.UNLOAD_STATUSES",
        )

        val stationRaw = PackageDocCatalog.loadMarkdown(assertNotNull(PackageDocCatalog.findByIdOrAlias("station")))
        assertTrue(stationRaw.contains("station.charger.charge()"), "Station doc must document station.charger.charge()")
        assertTrue(stationRaw.contains("station.rescue.dispatch()"), "Station doc must document station.rescue.dispatch()")
        assertEquals(
            ActionStatus.CHARGE_STATUSES.map { it.code }.toSet(),
            extractActionStatusCodes(stationRaw, "charge"),
            "station.md charge() status union must match ActionStatus.CHARGE_STATUSES",
        )
        assertEquals(
            ActionStatus.DISPATCH_STATUSES.map { it.code }.toSet(),
            extractActionStatusCodes(stationRaw, "dispatch"),
            "station.md dispatch() status union must match ActionStatus.DISPATCH_STATUSES",
        )
    }

    private fun extractActionStatusCodes(
        markdown: String,
        functionName: String,
    ): Set<String> {
        val lineRegex = Regex("""-\s+`$functionName\(\)\s*->\s*\{\s*status:\s*([^,}]+)""")
        val match =
            assertNotNull(
                lineRegex.find(markdown),
                "Expected signature line with status union for $functionName()",
            )
        return Regex(""""([a-z_]+)"""").findAll(match.groupValues[1]).map { it.groupValues[1] }.toSet()
    }

    @Test
    fun `paginateMarkdown handles oversized blocks, oversized lines, blank input, and invalid maxLength`() {
        val error =
            runCatching { PackageDocCatalog.paginateMarkdown("hello", maxLength = 3) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException, "maxLength < 4 must throw IllegalArgumentException")

        assertEquals(listOf(""), PackageDocCatalog.paginateMarkdown("   "))

        val oversizedLine = "a".repeat(25)
        val linePages = PackageDocCatalog.paginateMarkdown(oversizedLine, maxLength = 10)
        assertEquals(listOf("aaaaaaaaaa", "aaaaaaaaaa", "aaaaa"), linePages)

        val oversizedBlock = "line1\nline2\nline3\nline4"
        val blockPages = PackageDocCatalog.paginateMarkdown(oversizedBlock, maxLength = 11)
        assertEquals(listOf("line1\nline2", "line3\nline4"), blockPages)
    }
}
