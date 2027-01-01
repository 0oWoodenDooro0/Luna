package luna.mcp.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import luna.mcp.data.McpClientRecord
import luna.mcp.data.McpClientRepository
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exhaustive finite-state property verification for [McpOAuthProvider] + [SqliteMcpOAuthTokenStore].
 *
 * Explores every reachable abstract state in a 2-client, `maxTokens = 2` (LRU-evicting) model via
 * BFS and replays each shortest path + transition against the real production provider and SQLite
 * store, checking preconditions/refusals, per-field postconditions, cache/DB agreement invariants,
 * cross-tenant isolation, and liveness.
 */
class McpOAuthStateMachinePropertyTest {
    private lateinit var sqlite: SqliteRuntime
    private lateinit var clientRepository: McpClientRepository

    @BeforeTest
    fun setUp() {
        val dbName = "test_oauth_props_${UUID.randomUUID()}"
        val database = Database.connect("jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1;", driver = "org.h2.Driver")
        sqlite = SqliteRuntime.fromDatabase(database, ioDispatcher = Dispatchers.Unconfined)
        clientRepository = McpClientRepository(sqlite)
        // Ensure token table exists once before table resets.
        McpOAuthProvider(clientRepository = clientRepository)
    }

    @AfterTest
    fun tearDown() {
        sqlite.shutdown()
    }

    private enum class Action {
        ISSUE_C1,
        ISSUE_C2,
        VALIDATE_C1,
        REFRESH_C1,
        REFRESH_C1_WRONG_CLIENT,
        EXPIRE_CLOCK,
        ROTATE_C1_SECRET,
        REVOKE_C1,
    }

    private enum class TokenSlot {
        NONE,
        LIVE,
        EXPIRED,
        SECRET_STALE,
    }

    private data class AbstractState(
        val c1ActiveCount: Int, // capped at 2 in model to keep state space finite while exercising LRU
        val c1Slot: TokenSlot,
        val c2Slot: TokenSlot,
        val hasDeadC1Token: Boolean,
        val hasDeadC1Refresh: Boolean,
    )

    private data class TrackedToken(
        val token: String,
        val refreshToken: String,
        val clientId: String,
        val issuedAt: Long,
        val expiresAt: Long,
    )

    private class ModelOracle {
        val liveByToken = linkedMapOf<String, TrackedToken>()
        val deadTokens = linkedSetOf<String>()
        val deadRefreshTokens = linkedSetOf<String>()
        val clientUpdatedAt = mutableMapOf("c1" to 1_000L, "c2" to 1_000L)
        var latestC1Token: TrackedToken? = null
        var latestC2Token: TrackedToken? = null
        var clockMs: Long = 1_000L

        fun toAbstractState(): AbstractState {
            val c1Live = liveByToken.values.filter { it.clientId == "c1" }
            val c1Slot = slotFor(latestC1Token, "c1")
            val c2Slot = slotFor(latestC2Token, "c2")
            return AbstractState(
                c1ActiveCount = c1Live.size.coerceAtMost(2),
                c1Slot = c1Slot,
                c2Slot = c2Slot,
                hasDeadC1Token = deadTokens.isNotEmpty(),
                hasDeadC1Refresh = deadRefreshTokens.isNotEmpty(),
            )
        }

        private fun slotFor(
            tok: TrackedToken?,
            clientId: String,
        ): TokenSlot {
            if (tok == null || tok.token !in liveByToken) return TokenSlot.NONE
            if (tok.issuedAt < clientUpdatedAt.getValue(clientId)) return TokenSlot.SECRET_STALE
            if (clockMs > tok.expiresAt) return TokenSlot.EXPIRED
            return TokenSlot.LIVE
        }
    }

    @Test
    fun `exhaustive BFS over 2-client LRU OAuth token state space preserves all six properties`() =
        runBlocking {
            val initialState =
                AbstractState(
                    c1ActiveCount = 0,
                    c1Slot = TokenSlot.NONE,
                    c2Slot = TokenSlot.NONE,
                    hasDeadC1Token = false,
                    hasDeadC1Refresh = false,
                )

            val visited = linkedMapOf<AbstractState, List<Action>>(initialState to emptyList())
            val queue = ArrayDeque<Pair<AbstractState, List<Action>>>()
            queue.add(initialState to emptyList())

            var transitionsChecked = 0
            var livenessReissueObserved = false
            var livenessRefreshAfterExpiryObserved = false
            var livenessRevokeDrainsAllObserved = false

            while (queue.isNotEmpty()) {
                val (state, path) = queue.removeFirst()
                for (action in Action.entries) {
                    val outcome = replayAndApply(path, action)
                    transitionsChecked++

                    if (state.c1Slot == TokenSlot.NONE && action == Action.ISSUE_C1 && outcome.nextState.c1Slot == TokenSlot.LIVE) {
                        livenessReissueObserved = true
                    }
                    if (state.c1Slot == TokenSlot.EXPIRED && action == Action.REFRESH_C1 && outcome.nextState.c1Slot == TokenSlot.LIVE) {
                        livenessRefreshAfterExpiryObserved = true
                    }
                    if (state.c1ActiveCount > 0 && action == Action.REVOKE_C1 && outcome.nextState.c1ActiveCount == 0) {
                        livenessRevokeDrainsAllObserved = true
                    }

                    if (outcome.nextState !in visited) {
                        visited[outcome.nextState] = path + action
                        queue.add(outcome.nextState to (path + action))
                    }
                }
            }

            LoggerFactory
                .getLogger(McpOAuthStateMachinePropertyTest::class.java)
                .info(
                    "McpOAuthStateMachinePropertyTest explored {} reachable abstract states and {} transitions",
                    visited.size,
                    transitionsChecked,
                )
            assertTrue(
                visited.size >= 20,
                "BFS must explore a rich reachable state space (explored=${visited.size})",
            )
            assertTrue(
                transitionsChecked == visited.size * Action.entries.size,
                "every action must be checked from every reachable state (states=${visited.size}, transitions=$transitionsChecked)",
            )
            assertTrue(livenessReissueObserved, "liveness: issuing from NONE must reach LIVE")
            assertTrue(
                livenessRefreshAfterExpiryObserved,
                "liveness: refreshing an expired access token must reach LIVE",
            )
            assertTrue(
                livenessRevokeDrainsAllObserved,
                "liveness: revoking a client with live tokens must drain all its tokens",
            )
        }

    private data class StepOutcome(
        val nextState: AbstractState,
    )

    private suspend fun replayAndApply(
        prefix: List<Action>,
        nextAction: Action,
    ): StepOutcome {
        val clock = AtomicLong(1_000L)
        resetDatabase(initialUpdatedAt = 1_000L)

        // Small maxTokens = 2 forces real LRU eviction while SQLite retains ground truth.
        val provider =
            McpOAuthProvider(
                config = McpOAuthConfig(tokenExpirationSeconds = 60L),
                clientRepository = clientRepository,
                maxCodes = 4,
                maxTokens = 2,
                nowMillis = { clock.get() },
                tokenStoreFactory = { repo -> SqliteMcpOAuthTokenStore(repo.sqlite) },
            )
        val oracle = ModelOracle()

        for (step in prefix) {
            executeStep(provider, oracle, clock, step, checkInvariants = false)
        }
        executeStep(provider, oracle, clock, nextAction, checkInvariants = true)
        return StepOutcome(nextState = oracle.toAbstractState())
    }

    private suspend fun executeStep(
        provider: McpOAuthProvider,
        oracle: ModelOracle,
        clock: AtomicLong,
        action: Action,
        checkInvariants: Boolean,
    ) {
        when (action) {
            Action.ISSUE_C1 -> {
                clock.addAndGet(10L)
                oracle.clockMs = clock.get()
                val issued = provider.issueAccessToken("c1")
                val tracked = TrackedToken(issued.token, issued.refreshToken, "c1", issued.issuedAt, issued.expiresAt)
                oracle.liveByToken[tracked.token] = tracked
                oracle.latestC1Token = tracked
            }

            Action.ISSUE_C2 -> {
                clock.addAndGet(10L)
                oracle.clockMs = clock.get()
                val issued = provider.issueAccessToken("c2")
                val tracked = TrackedToken(issued.token, issued.refreshToken, "c2", issued.issuedAt, issued.expiresAt)
                oracle.liveByToken[tracked.token] = tracked
                oracle.latestC2Token = tracked
            }

            Action.VALIDATE_C1 -> {
                val target = oracle.latestC1Token
                val expected =
                    if (target == null || target.token !in oracle.liveByToken) {
                        null
                    } else if (oracle.clockMs > target.expiresAt || target.issuedAt < oracle.clientUpdatedAt.getValue("c1")) {
                        oracle.liveByToken.remove(target.token)
                        oracle.deadTokens.add(target.token)
                        oracle.deadRefreshTokens.add(target.refreshToken)
                        null
                    } else {
                        "c1"
                    }
                val actual = provider.getClientIdFromToken(target?.token ?: "unknown-token")
                assertEquals(expected, actual, "VALIDATE_C1 postcondition mismatch")
            }

            Action.REFRESH_C1 -> {
                val target = oracle.latestC1Token
                val rt = target?.refreshToken ?: oracle.deadRefreshTokens.firstOrNull() ?: "unknown-rt"
                val liveMatch = oracle.liveByToken.values.find { it.refreshToken == rt }
                clock.addAndGet(10L)
                oracle.clockMs = clock.get()

                val refreshed = provider.refreshAccessToken(rt, "c1")
                if (liveMatch == null) {
                    assertNull(refreshed, "REFRESH_C1 refusal: missing/revoked refresh token must return null")
                } else if (liveMatch.issuedAt < oracle.clientUpdatedAt.getValue("c1")) {
                    assertNull(refreshed, "REFRESH_C1 refusal: secret-rotated refresh token must return null")
                    oracle.liveByToken.remove(liveMatch.token)
                    oracle.deadTokens.add(liveMatch.token)
                    oracle.deadRefreshTokens.add(rt)
                } else {
                    val minted = assertNotNull(refreshed, "REFRESH_C1 postcondition: valid refresh token must mint new token")
                    assertEquals("c1", minted.clientId, "REFRESH_C1 postcondition: clientId preserved")
                    assertEquals(rt, minted.refreshToken, "REFRESH_C1 postcondition: refreshToken preserved")
                    oracle.liveByToken.remove(liveMatch.token)
                    oracle.deadTokens.add(liveMatch.token)
                    val tracked = TrackedToken(minted.token, minted.refreshToken, "c1", minted.issuedAt, minted.expiresAt)
                    oracle.liveByToken[tracked.token] = tracked
                    oracle.latestC1Token = tracked
                }
            }

            Action.REFRESH_C1_WRONG_CLIENT -> {
                val rt = oracle.latestC1Token?.refreshToken ?: "unknown-rt"
                val refused = provider.refreshAccessToken(rt, "c2")
                assertNull(refused, "REFRESH_C1_WRONG_CLIENT refusal: mismatched clientId must return null")
            }

            Action.EXPIRE_CLOCK -> {
                // Advance past the 60s token TTL so existing access tokens expire while refresh tokens remain usable.
                clock.addAndGet(70_000L)
                oracle.clockMs = clock.get()
            }

            Action.ROTATE_C1_SECRET -> {
                clock.addAndGet(100L)
                oracle.clockMs = clock.get()
                clientRepository.updateSecret("c1", "new-hash-${clock.get()}", "new-salt", clock.get())
                oracle.clientUpdatedAt["c1"] = clock.get()
            }

            Action.REVOKE_C1 -> {
                provider.revokeClientTokens("c1")
                val c1Tokens =
                    oracle.liveByToken.values
                        .filter { it.clientId == "c1" }
                        .toList()
                for (tok in c1Tokens) {
                    oracle.liveByToken.remove(tok.token)
                    oracle.deadTokens.add(tok.token)
                    oracle.deadRefreshTokens.add(tok.refreshToken)
                }
                oracle.latestC1Token = null
            }
        }

        if (checkInvariants) {
            verifyAllInvariants(provider, oracle, clock)
        }
    }

    private suspend fun verifyAllInvariants(
        provider: McpOAuthProvider,
        oracle: ModelOracle,
        clock: AtomicLong,
    ) {
        val reloaded =
            McpOAuthProvider(
                config = McpOAuthConfig(tokenExpirationSeconds = 60L),
                clientRepository = clientRepository,
                maxCodes = 4,
                maxTokens = 2,
                nowMillis = { clock.get() },
                tokenStoreFactory = { repo -> SqliteMcpOAuthTokenStore(repo.sqlite) },
            )
        val rawStore = SqliteMcpOAuthTokenStore(sqlite)

        // Invariant 1 (No resurrection): every superseded/revoked/expired-deleted token is rejected everywhere.
        for (dead in oracle.deadTokens) {
            assertNull(
                rawStore.findByToken(dead),
                "no-resurrection invariant: dead token must not exist in SQLite",
            )
            assertNull(
                provider.getClientIdFromToken(dead),
                "no-resurrection invariant: dead token must be rejected by live provider",
            )
        }

        // Invariant 2 & 3 (Cache-DB agreement & cross-tenant isolation): every still-live non-expired non-rotated
        // token is accepted identically by live provider and fresh SQLite-backed provider.
        for (tok in oracle.liveByToken.values) {
            val isStaleOrExpired =
                oracle.clockMs > tok.expiresAt || tok.issuedAt < oracle.clientUpdatedAt.getValue(tok.clientId)
            if (!isStaleOrExpired) {
                assertNotNull(
                    rawStore.findByToken(tok.token),
                    "persistence invariant: active token for ${tok.clientId} must exist in SQLite",
                )
                assertEquals(
                    tok.clientId,
                    provider.getClientIdFromToken(tok.token),
                    "cache-DB agreement invariant: live provider must accept active token for ${tok.clientId}",
                )
                assertEquals(
                    tok.clientId,
                    reloaded.getClientIdFromToken(tok.token),
                    "cache-DB agreement invariant: reloaded provider must accept active token for ${tok.clientId}",
                )
            }
        }
    }

    private suspend fun resetDatabase(initialUpdatedAt: Long) {
        sqlite.write {
            McpOAuthTokensTable.deleteAll()
        }
        clientRepository.deleteClient("c1")
        clientRepository.deleteClient("c2")
        clientRepository.createClient(
            McpClientRecord(
                clientId = "c1",
                userId = "user-c1",
                clientName = "Client 1",
                secretHash = "hash-1",
                secretSalt = "salt-1",
                createdAt = initialUpdatedAt,
                updatedAt = initialUpdatedAt,
            ),
        )
        clientRepository.createClient(
            McpClientRecord(
                clientId = "c2",
                userId = "user-c2",
                clientName = "Client 2",
                secretHash = "hash-2",
                secretSalt = "salt-2",
                createdAt = initialUpdatedAt,
                updatedAt = initialUpdatedAt,
            ),
        )
    }
}
