package luna.plugin

import dev.kord.common.entity.Snowflake
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import luna.core.AdminConfig
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Exhaustive explicit-state model check over the real [AdminConfig], [PluginStateStorage],
 * [InteractionRouter], and [PluginLoader] state machine (ADR-0038).
 */
class PluginLifecyclePropertyTest {
    private data class ModelState(
        val alphaEnabled: Boolean,
        val betaEnabled: Boolean,
        val alphaDisabledNotice: Boolean,
        val betaDisabledNotice: Boolean,
    )

    private sealed interface Action {
        data class Toggle(
            val plugin: String,
            val targetEnabled: Boolean,
            val failInit: Boolean = false,
        ) : Action

        data object Restart : Action
    }

    @Test
    fun `exhaustive state-space check verifies authorization, rollback, router parity, and restart recovery`() =
        runTest {
            val operatorId = Snowflake(1001uL)
            val outsiderId = Snowflake(2002uL)
            val configuredAdmin = AdminConfig(setOf(operatorId))
            val unconfiguredAdmin = AdminConfig(emptySet())

            // Exhaustive authorization check across configured/unconfigured x operator/outsider
            assertTrue(configuredAdmin.isAdmin(operatorId), "Configured operator must be authorized")
            assertFalse(configuredAdmin.isAdmin(outsiderId), "Outsider must be rejected by configured allowlist")
            assertFalse(unconfiguredAdmin.isAdmin(operatorId), "Unconfigured allowlist must fail closed for operator")
            assertFalse(unconfiguredAdmin.isAdmin(outsiderId), "Unconfigured allowlist must fail closed for outsider")

            val actions =
                listOf(
                    Action.Toggle("alpha", targetEnabled = true, failInit = false),
                    Action.Toggle("alpha", targetEnabled = true, failInit = true),
                    Action.Toggle("alpha", targetEnabled = false),
                    Action.Toggle("beta", targetEnabled = true),
                    Action.Toggle("beta", targetEnabled = false),
                    Action.Restart,
                )

            val initialState =
                ModelState(
                    alphaEnabled = false,
                    betaEnabled = false,
                    alphaDisabledNotice = false,
                    betaDisabledNotice = false,
                )

            // BFS over all reachable states replaying trace from initial state against real collaborators
            val visited = linkedMapOf<ModelState, List<Action>>(initialState to emptyList())
            val queue = ArrayDeque<ModelState>()
            queue.add(initialState)

            var transitionsChecked = 0

            while (queue.isNotEmpty()) {
                val state = queue.removeFirst()
                val pathToState = visited.getValue(state)

                for (action in actions) {
                    val trace = pathToState + action
                    val nextState = executeAndVerifyTrace(trace)
                    transitionsChecked++

                    // Postcondition checks for the final step
                    when (action) {
                        is Action.Toggle -> {
                            if (action.failInit && action.targetEnabled) {
                                val alreadyOn =
                                    if (action.plugin == "alpha") state.alphaEnabled else state.betaEnabled
                                assertEquals(
                                    state,
                                    nextState,
                                    "Failed enable rollback must leave state unchanged (trace=$trace)",
                                )
                                assertEquals(alreadyOn, if (action.plugin == "alpha") nextState.alphaEnabled else nextState.betaEnabled)
                            } else if (action.plugin == "alpha") {
                                assertEquals(action.targetEnabled, nextState.alphaEnabled, "Alpha enabled mismatch (trace=$trace)")
                                assertEquals(state.betaEnabled, nextState.betaEnabled, "Beta must be unchanged when toggling alpha (trace=$trace)")
                            } else {
                                assertEquals(action.targetEnabled, nextState.betaEnabled, "Beta enabled mismatch (trace=$trace)")
                                assertEquals(state.alphaEnabled, nextState.alphaEnabled, "Alpha must be unchanged when toggling beta (trace=$trace)")
                            }
                        }

                        Action.Restart -> {
                            assertEquals(state.alphaEnabled, nextState.alphaEnabled, "Restart must preserve alpha enabled (trace=$trace)")
                            assertEquals(state.betaEnabled, nextState.betaEnabled, "Restart must preserve beta enabled (trace=$trace)")
                            assertFalse(nextState.alphaDisabledNotice, "Fresh router after restart has no stale disabled notice")
                            assertFalse(nextState.betaDisabledNotice, "Fresh router after restart has no stale disabled notice")
                        }
                    }

                    if (nextState !in visited) {
                        visited[nextState] = trace
                        queue.add(nextState)
                    }
                }
            }

            // Liveness: all 4 persisted combinations (alphaEnabled x betaEnabled) must be reachable
            val reachableEnabledPairs = visited.keys.map { it.alphaEnabled to it.betaEnabled }.toSet()
            assertEquals(
                setOf(false to false, false to true, true to false, true to true),
                reachableEnabledPairs,
                "All 4 (alpha, beta) persisted enabled states must be reachable",
            )
            assertTrue(visited.size >= 8, "Expected exhaustive exploration of reachable states, visited=${visited.size}")
            assertTrue(transitionsChecked == visited.size * actions.size, "Every action must be checked from every visited state")
        }

    private suspend fun executeAndVerifyTrace(trace: List<Action>): ModelState {
        val db =
            Database.connect(
                "jdbc:h2:mem:prop_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                driver = "org.h2.Driver",
            )
        val sqlite = SqliteRuntime.fromDatabase(db)
        val storage = PluginStateStorage(sqlite)

        val failAlphaInit = AtomicBoolean(false)
        val alphaScopes = mutableListOf<CoroutineScope>()
        val betaScopes = mutableListOf<CoroutineScope>()
        val activeCalls = mutableListOf<String>()
        val disabledNotices = mutableListOf<String>()

        fun buildRuntime(): Pair<PluginLoader, InteractionRouter> {
            val router =
                InteractionRouter(
                    disabledCommandResponder = { ix, _ -> disabledNotices.add(ix.command.rootName) },
                )
            val alpha =
                object : LunaPlugin {
                    override val name: String = "alpha"

                    override suspend fun initialize(context: PluginContext) {
                        alphaScopes.add(context.pluginScope)
                        context.interactionRouter.registerSlashCommand("cmd-alpha") {
                            activeCalls.add("alpha")
                        }
                        if (failAlphaInit.get()) {
                            throw IllegalStateException("injected init failure")
                        }
                    }
                }
            val beta =
                object : LunaPlugin {
                    override val name: String = "beta"

                    override suspend fun initialize(context: PluginContext) {
                        betaScopes.add(context.pluginScope)
                        context.interactionRouter.registerSlashCommand("cmd-beta") {
                            activeCalls.add("beta")
                        }
                    }
                }
            val loader = PluginLoader(plugins = listOf(alpha, beta), slashCommandRemover = { _, _ -> })
            return loader to router
        }

        var (loader, router) = buildRuntime()
        loader.initializePlugins(
            DefaultPluginContext(
                kord = mockk(relaxed = true),
                routing = mockk(relaxed = true),
                sqlite = sqlite,
                interactionRouter = router,
            ),
            storage,
        )
        loader.startPlugins()

        for (step in trace) {
            when (step) {
                is Action.Toggle -> {
                    failAlphaInit.set(step.failInit)
                    val res = loader.setPluginEnabled(step.plugin, step.targetEnabled, updatedBy = "1001")
                    if (step.failInit && step.targetEnabled && step.plugin == "alpha") {
                        if (loader.plugins.none { it.name == "alpha" }) {
                            assertIs<PluginToggleResult.Failed>(res)
                        } else {
                            assertIs<PluginToggleResult.Changed>(res)
                        }
                    } else {
                        assertIs<PluginToggleResult.Changed>(res)
                    }
                    failAlphaInit.set(false)
                }

                Action.Restart -> {
                    loader.shutdownPlugins()
                    val rebuilt = buildRuntime()
                    loader = rebuilt.first
                    router = rebuilt.second
                    loader.initializePlugins(
                        DefaultPluginContext(
                            kord = mockk(relaxed = true),
                            routing = mockk(relaxed = true),
                            sqlite = sqlite,
                            interactionRouter = router,
                        ),
                        storage,
                    )
                    loader.startPlugins()
                }
            }
        }

        // Invariant 1: SQLite persisted state == runtime active set
        val alphaPersisted = storage.isEnabled("alpha")
        val betaPersisted = storage.isEnabled("beta")
        val activeNames = loader.plugins.map { it.name }.toSet()
        assertEquals(alphaPersisted, "alpha" in activeNames, "Alpha active state must match SQLite (trace=$trace)")
        assertEquals(betaPersisted, "beta" in activeNames, "Beta active state must match SQLite (trace=$trace)")

        // Invariant 2: Scope liveness parity
        if (alphaPersisted) {
            assertTrue(alphaScopes.last().isActive, "Active alpha must have live scope (trace=$trace)")
        } else {
            assertTrue(alphaScopes.all { !it.isActive }, "Inactive alpha must have no live scope (trace=$trace)")
        }
        if (betaPersisted) {
            assertTrue(betaScopes.last().isActive, "Active beta must have live scope (trace=$trace)")
        } else {
            assertTrue(betaScopes.all { !it.isActive }, "Inactive beta must have no live scope (trace=$trace)")
        }

        // Invariant 3: Router dispatch parity
        activeCalls.clear()
        disabledNotices.clear()
        val alphaIx = mockk<ChatInputCommandInteraction>(relaxed = true)
        every { alphaIx.command.rootName } returns "cmd-alpha"
        val betaIx = mockk<ChatInputCommandInteraction>(relaxed = true)
        every { betaIx.command.rootName } returns "cmd-beta"

        val alphaDispatched = router.dispatchSlashCommand(alphaIx)
        val betaDispatched = router.dispatchSlashCommand(betaIx)

        val alphaHitHandler = "alpha" in activeCalls
        val betaHitHandler = "beta" in activeCalls
        val alphaHitDisabledNotice = "cmd-alpha" in disabledNotices
        val betaHitDisabledNotice = "cmd-beta" in disabledNotices

        assertEquals(alphaPersisted, alphaHitHandler, "Alpha handler dispatch parity failed (trace=$trace)")
        assertEquals(betaPersisted, betaHitHandler, "Beta handler dispatch parity failed (trace=$trace)")
        assertEquals(alphaPersisted || alphaHitDisabledNotice, alphaDispatched, "Alpha dispatch bool mismatch")
        assertEquals(betaPersisted || betaHitDisabledNotice, betaDispatched, "Beta dispatch bool mismatch")

        loader.shutdownPlugins()

        return ModelState(
            alphaEnabled = alphaPersisted,
            betaEnabled = betaPersisted,
            alphaDisabledNotice = alphaHitDisabledNotice,
            betaDisabledNotice = betaHitDisabledNotice,
        )
    }
}
