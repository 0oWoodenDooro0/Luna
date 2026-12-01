package luna.factory.lua

import luna.factory.domain.HomesteadState
import luna.factory.domain.RoverStatus
import luna.factory.domain.TimedActionResult
import org.slf4j.LoggerFactory
import party.iroiro.luajava.LuaException
import party.iroiro.luajava.lua54.Lua54
import java.time.Instant

/** Programmable machine categories in Factory Game Phase 1. */
enum class MachineKind {
    ROVER,
    SOLAR_PANEL,
    STATION,
}

/** Runtime execution state of a programmable machine's Lua coroutine. */
enum class MachineExecutionState {
    IDLE,
    RUNNING,
    WAITING_ACTION,
    THROTTLED,
    ERROR,
}

/** Mutable per-tick bridge context shared between a homestead's Lua runtimes and the simulation engine. */
class MachineExecutionContext(
    var state: HomesteadState,
    var now: Instant,
) {
    var hardwareCallCount: Int = 0
        private set

    fun resetTickCounters() {
        hardwareCallCount = 0
    }

    fun recordHardwareCall() {
        hardwareCallCount++
    }
}

/**
 * Sandboxed Lua 5.4 C-stack coroutine runtime for a single programmable machine.
 *
 * Preempts tight loops via `debug.sethook` instruction count (`10,000` instructions/tick)
 * and suspends transparently across ticks for Timed Hardware Actions.
 */
class MachineLuaRuntime(
    val machineId: String,
    val kind: MachineKind,
    firmware: String,
    private val instructionBudget: Int = DEFAULT_INSTRUCTION_BUDGET,
) : AutoCloseable {
    var firmware: String = firmware
        private set

    var status: MachineExecutionState = if (firmware.isBlank()) MachineExecutionState.IDLE else MachineExecutionState.RUNNING
        private set

    var lastError: String? = null
        private set

    private var lua: Lua54? = null
    private var activeContext: MachineExecutionContext? = null
    private var closed: Boolean = false

    fun reloadFirmware(newFirmware: String) {
        closeLuaState()
        firmware = newFirmware
        lastError = null
        status = if (newFirmware.isBlank()) MachineExecutionState.IDLE else MachineExecutionState.RUNNING
    }

    fun step(
        context: MachineExecutionContext,
        completedAction: TimedActionResult? = null,
    ) {
        if (closed || firmware.isBlank() || status == MachineExecutionState.ERROR) return
        if (kind == MachineKind.ROVER && context.state.rover.status == RoverStatus.STRANDED) return
        if (status == MachineExecutionState.WAITING_ACTION && completedAction == null) return

        activeContext = context
        context.resetTickCounters()
        try {
            val state = ensureInitialized() ?: return
            val resumingWithResult = status == MachineExecutionState.WAITING_ACTION && completedAction != null
            resumeCoroutine(state, context, if (resumingWithResult) completedAction else null)
        } finally {
            activeContext = null
        }
    }

    override fun close() {
        closed = true
        closeLuaState()
    }

    private fun ensureInitialized(): Lua54? {
        val existing = lua
        if (existing != null) return existing

        val state = LuaSandbox.createSandboxedState()
        try {
            val ctxProvider: () -> MachineExecutionContext = {
                activeContext ?: error("MachineExecutionContext accessed outside step()")
            }
            LuaBaseTelemetryBindings.registerGetComponent(state, ctxProvider)
            when (kind) {
                MachineKind.ROVER -> LuaMachineBindings.registerRover(state, ctxProvider)
                MachineKind.SOLAR_PANEL -> LuaMachineBindings.registerSolarPanel(state, machineId, ctxProvider)
                MachineKind.STATION -> LuaMachineBindings.registerStation(state, ctxProvider)
            }

            // Compile firmware chunk and create coroutine with instruction-count hook
            val registryIdx = state.luaNatives.getRegistryIndex()
            state.getField(registryIdx, LuaSandbox.HOST_HARNESS_REGISTRY_KEY)
            state.getField(-1, "startCoroutine")
            state.remove(-2) // pop harness
            state.load(firmware)
            state.push(instructionBudget.toLong())
            state.pCall(2, 1)
            state.setField(registryIdx, COROUTINE_REGISTRY_KEY)

            lua = state
            return state
        } catch (e: LuaException) {
            state.close()
            markError(e.message ?: "Failed to initialize firmware", activeContext)
            return null
        } catch (e: Throwable) {
            state.close()
            markError(e.message ?: "Unexpected Lua initialization error", activeContext)
            return null
        }
    }

    private fun resumeCoroutine(
        state: Lua54,
        context: MachineExecutionContext,
        actionResult: TimedActionResult?,
    ) {
        val registryIdx = state.luaNatives.getRegistryIndex()
        val baseTop = state.top

        state.getField(registryIdx, LuaSandbox.HOST_HARNESS_REGISTRY_KEY)
        state.getField(-1, "resume")
        state.getField(registryIdx, COROUTINE_REGISTRY_KEY)

        val argCount =
            if (actionResult != null) {
                LuaStackHelpers.pushTimedActionResult(state, actionResult)
                2
            } else {
                1
            }

        try {
            state.pCall(argCount, 2)
        } catch (e: LuaException) {
            state.top = baseTop
            markError(e.message ?: "Coroutine resume failed", context)
            closeLuaState()
            return
        }

        val ok = state.toBoolean(-2)
        val payload = if (state.isString(-1)) state.toString(-1) else null
        state.top = baseTop

        if (!ok) {
            if (payload == LuaSandbox.HARD_PREEMPT_SENTINEL) {
                // Tight busy loop exhausted instruction budget without yielding; throttle and reset coroutine cleanly.
                status =
                    if (context.hardwareCallCount == 0) {
                        MachineExecutionState.THROTTLED
                    } else {
                        MachineExecutionState.RUNNING
                    }
                closeLuaState()
                return
            }
            markError(payload ?: "Lua runtime error", context)
            closeLuaState()
            return
        }

        val coStatus = queryCoroutineStatus(state)
        status =
            when {
                coStatus == "dead" -> MachineExecutionState.IDLE
                payload == ACTION_YIELD_TAG -> MachineExecutionState.WAITING_ACTION
                payload == PREEMPT_YIELD_TAG && context.hardwareCallCount == 0 -> MachineExecutionState.THROTTLED
                else -> MachineExecutionState.RUNNING
            }
    }

    private fun queryCoroutineStatus(state: Lua54): String {
        val registryIdx = state.luaNatives.getRegistryIndex()
        val baseTop = state.top
        state.getField(registryIdx, LuaSandbox.HOST_HARNESS_REGISTRY_KEY)
        state.getField(-1, "status")
        state.getField(registryIdx, COROUTINE_REGISTRY_KEY)
        state.pCall(1, 1)
        val result = state.toString(-1) ?: "dead"
        state.top = baseTop
        return result
    }

    private fun markError(
        message: String,
        context: MachineExecutionContext?,
    ) {
        status = MachineExecutionState.ERROR
        lastError = message
        val id = context?.state?.id
        logger.warn(
            "Factory Game Lua machine error guildId={} userId={} machineId={} error={}",
            id?.guildId ?: "unknown",
            id?.userId ?: "unknown",
            machineId,
            message,
        )
    }

    private fun closeLuaState() {
        lua?.runCatching { close() }
        lua = null
    }

    companion object {
        const val DEFAULT_INSTRUCTION_BUDGET: Int = 10_000
        private const val COROUTINE_REGISTRY_KEY: String = "__luna_factory_machine_co"
        private const val ACTION_YIELD_TAG: String = "__action__"
        private const val PREEMPT_YIELD_TAG: String = "__preempt__"
        private val logger = LoggerFactory.getLogger(MachineLuaRuntime::class.java)
    }
}
