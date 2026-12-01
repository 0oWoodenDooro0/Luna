package luna.factory.lua

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LuaSandboxTest {
    @Test
    fun `syntax validator accepts valid lua and rejects syntax errors with diagnostics`() {
        val valid = LuaSandbox.validateSyntax("local x = 1 + 2\nwhile true do x = x + 1 end")
        assertTrue(valid.ok, "Valid Lua script should pass syntax validation")

        val invalid = LuaSandbox.validateSyntax("while true do\n  local x = (\nend")
        assertFalse(invalid.ok, "Broken Lua script should fail syntax validation")
        assertNotNull(invalid.error, "Syntax error should include diagnostic message")
    }

    @Test
    fun `sandbox blocks dangerous globals and exposes only safe standard libraries`() {
        LuaSandbox.createSandboxedState().use { lua ->
            val blocked =
                listOf(
                    "io",
                    "os",
                    "debug",
                    "package",
                    "require",
                    "load",
                    "loadfile",
                    "dofile",
                    "collectgarbage",
                    "coroutine",
                    "java",
                    "luajava",
                )
            for (name in blocked) {
                lua.getGlobal(name)
                val isNil = lua.isNil(-1)
                lua.pop(1)
                assertTrue(isNil, "Blocked global '$name' must be nil in sandbox")
            }

            val allowed = listOf("math", "string", "table", "pairs", "ipairs", "pcall", "tostring", "tonumber", "type")
            for (name in allowed) {
                lua.getGlobal(name)
                val isPresent = !lua.isNil(-1)
                lua.pop(1)
                assertTrue(isPresent, "Safe global '$name' must be available in sandbox")
            }

            lua.run("result = math.floor(math.sqrt(16)) .. ':' .. string.upper('ok')")
            lua.getGlobal("result")
            assertEquals("4:OK", lua.toString(-1))
            lua.pop(1)
        }
    }
}
