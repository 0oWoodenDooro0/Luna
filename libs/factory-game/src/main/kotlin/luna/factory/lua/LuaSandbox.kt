package luna.factory.lua

import party.iroiro.luajava.JFunction
import party.iroiro.luajava.Lua
import party.iroiro.luajava.LuaException
import party.iroiro.luajava.lua54.Lua54

/** Result of validating Lua firmware syntax prior to saving or hot-reloading. */
data class SyntaxValidationResult(
    val ok: Boolean,
    val error: String? = null,
)

/**
 * Factory for strictly sandboxed Lua 5.4 native states (`party.iroiro.luajava`).
 *
 * Exposes only `math`, `string`, `table`, and pure base helpers while blocking
 * `io`, `os`, `debug`, `package`, `require`, `load`, `loadfile`, `dofile`,
 * `collectgarbage`, `coroutine`, `warn`, `java`, and `luajava`.
 */
object LuaSandbox {
    private val BLOCKED_GLOBALS: List<String> =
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
            "warn",
            "java",
            "luajava",
        )

    /**
     * Registry key holding privileged host-only coroutine & hook primitives
     * captured before removing `debug` and `coroutine` from `_G`.
     */
    internal const val HOST_HARNESS_REGISTRY_KEY: String = "__luna_factory_host_harness"

    /** Sentinel error tag raised when a tight loop exhausts its per-tick instruction budget without yielding. */
    internal const val HARD_PREEMPT_SENTINEL: String = "__luna_factory_hard_preempt__"

    /** Validates Lua 5.4 syntax without executing any user code. */
    fun validateSyntax(source: String): SyntaxValidationResult {
        if (source.isBlank()) {
            return SyntaxValidationResult(ok = true)
        }
        return Lua54().use { lua ->
            try {
                lua.load(source)
                lua.pop(1)
                SyntaxValidationResult(ok = true)
            } catch (e: LuaException) {
                SyntaxValidationResult(ok = false, error = e.message ?: "Lua syntax error")
            }
        }
    }

    /**
     * Creates a fresh sandboxed Lua 5.4 state with privileged host coroutine/hook
     * helpers stashed in the Lua registry (inaccessible to sandboxed user code).
     */
    fun createSandboxedState(): Lua54 {
        val lua = Lua54()
        try {
            lua.openLibrary("base")
            lua.openLibrary("math")
            lua.openLibrary("string")
            lua.openLibrary("table")
            lua.openLibrary("coroutine")
            lua.openLibrary("debug")

            installHostHarnessInRegistry(lua)
            stripUnsafeGlobals(lua)
            installSafePrint(lua)
            return lua
        } catch (e: Throwable) {
            lua.close()
            throw e
        }
    }

    private fun installHostHarnessInRegistry(lua: Lua54) {
        val bootstrap =
            """
            local _create = coroutine.create
            local _resume = coroutine.resume
            local _yield = coroutine.yield
            local _status = coroutine.status
            local _sethook = debug.sethook
            local _error = error
            local _rawPcall = pcall
            local _rawXpcall = xpcall
            local HARD_PREEMPT = "$HARD_PREEMPT_SENTINEL"

            local tickExpired = false

            -- Prevent user pcall/xpcall from swallowing hard instruction-budget preemption
            pcall = function(fn, ...)
                local ok, a, b, c, d, e = _rawPcall(fn, ...)
                if not ok and a == HARD_PREEMPT then
                    _error(HARD_PREEMPT, 0)
                end
                return ok, a, b, c, d, e
            end

            xpcall = function(fn, msgh, ...)
                local wrappedMsgh = function(err)
                    if err == HARD_PREEMPT then
                        return HARD_PREEMPT
                    end
                    return msgh(err)
                end
                local ok, a, b, c, d, e = _rawXpcall(fn, wrappedMsgh, ...)
                if not ok and a == HARD_PREEMPT then
                    _error(HARD_PREEMPT, 0)
                end
                return ok, a, b, c, d, e
            end

            return {
                create = _create,
                resume = function(co, ...)
                    tickExpired = false
                    return _resume(co, ...)
                end,
                yield = _yield,
                status = _status,
                wrapApi = function(fn)
                    return function(...)
                        if tickExpired then
                            tickExpired = false
                            _yield("__preempt__")
                        end
                        return fn(...)
                    end
                end,
                wrapAction = function(startFn)
                    return function(...)
                        if tickExpired then
                            tickExpired = false
                            _yield("__preempt__")
                        end
                        local immediate = startFn(...)
                        if immediate ~= nil then
                            return immediate
                        end
                        return _yield("__action__")
                    end
                end,
                startCoroutine = function(fn, budget)
                    local co = _create(fn)
                    local halfBudget = math.max(1, math.floor(budget / 2))
                    _sethook(co, function()
                        if tickExpired then
                            _error(HARD_PREEMPT, 0)
                        else
                            tickExpired = true
                        end
                    end, "", halfBudget)
                    return co
                end,
            }
            """.trimIndent()
        lua.load(bootstrap)
        lua.pCall(0, 1)
        lua.setField(lua.luaNatives.getRegistryIndex(), HOST_HARNESS_REGISTRY_KEY)
    }

    private fun stripUnsafeGlobals(lua: Lua54) {
        for (name in BLOCKED_GLOBALS) {
            lua.pushNil()
            lua.setGlobal(name)
        }
    }

    private fun installSafePrint(lua: Lua54) {
        lua.push(
            JFunction { l: Lua ->
                // No-op in sandbox to prevent stdout flooding from player scripts.
                l.top = 0
                0
            },
        )
        lua.setGlobal("print")
    }
}
