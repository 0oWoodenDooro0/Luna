package luna.mcp.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import luna.mcp.data.McpClientRecord
import luna.mcp.data.McpClientRepository
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpOAuthPersistenceConcurrencyTest {
    private lateinit var executor: java.util.concurrent.ExecutorService
    private lateinit var dispatcher: HookableIoDispatcher
    private lateinit var database: Database
    private lateinit var sqlite: SqliteRuntime
    private lateinit var clientRepository: McpClientRepository

    @BeforeTest
    fun setUp() {
        executor =
            Executors.newFixedThreadPool(4) { runnable ->
                Thread(runnable, "oauth-test-io").apply { isDaemon = true }
            }
        dispatcher = HookableIoDispatcher(executor)
        val dbName = "test_oauth_concurrency_${UUID.randomUUID()}"
        database = Database.connect("jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1;", driver = "org.h2.Driver")
        sqlite = SqliteRuntime.fromDatabase(database, ioDispatcher = dispatcher)
        clientRepository = McpClientRepository(sqlite)
    }

    @AfterTest
    fun tearDown() {
        sqlite.shutdown()
        executor.shutdownNow()
    }

    private suspend fun registerClient(clientId: String = "client-1") {
        val now = System.currentTimeMillis()
        clientRepository.createClient(
            McpClientRecord(
                clientId = clientId,
                userId = "user-$clientId",
                clientName = "Client $clientId",
                secretHash = "hash",
                secretSalt = "salt",
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    @Test
    fun `SQLite token lookups run on SqliteRuntime ioDispatcher without holding provider lock`() =
        runBlocking {
            registerClient("client-io")
            val seedProvider = McpOAuthProvider(clientRepository = clientRepository)
            val issued = seedProvider.issueAccessToken("client-io")

            // Fresh provider forces a SQLite read on getClientIdFromToken.
            val provider = McpOAuthProvider(clientRepository = clientRepository)
            val enteredIo = CompletableDeferred<String>()
            val releaseIo = CompletableDeferred<Unit>()
            dispatcher.setNextDispatchHook {
                enteredIo.complete(Thread.currentThread().name)
                runBlocking { releaseIo.await() }
            }

            val callerThreadName = Thread.currentThread().name
            val validationJob = async(Dispatchers.Default) { provider.getClientIdFromToken(issued.token) }

            val ioThreadName = withTimeout(5_000) { enteredIo.await() }
            assertEquals("oauth-test-io", ioThreadName, "SQLite I/O must execute on SqliteRuntime's ioDispatcher")
            assertNotEquals(callerThreadName, ioThreadName, "SQLite I/O must not run on the caller thread")

            // While SQLite I/O is paused, lock-guarded in-memory operations must complete immediately.
            val authCode =
                withTimeout(1_000) {
                    provider.issueAuthorizationCode(
                        clientId = "client-io",
                        redirectUri = "http://localhost:8080/callback",
                        codeChallenge = null,
                        codeChallengeMethod = null,
                    )
                }
            val consumed = withTimeout(1_000) { provider.consumeAuthorizationCode(authCode) }
            assertNotNull(consumed, "consumeAuthorizationCode must not block behind in-flight SQLite I/O")

            releaseIo.complete(Unit)
            assertEquals("client-io", withTimeout(5_000) { validationJob.await() })
        }

    @Test
    fun `concurrent refreshAccessToken calls on the same refresh token succeed and converge cache with SQLite`() =
        runBlocking {
            registerClient("client-concurrent-refresh")
            val provider = McpOAuthProvider(clientRepository = clientRepository)
            val initial = provider.issueAccessToken("client-concurrent-refresh")

            val refreshedTokens =
                (1..8)
                    .map {
                        async(Dispatchers.Default) {
                            provider.refreshAccessToken(initial.refreshToken, "client-concurrent-refresh")
                        }
                    }.awaitAll()

            assertTrue(
                refreshedTokens.all { it != null },
                "every concurrent refresh on the same valid refresh token must succeed without UNIQUE conflicts",
            )
            val distinctTokens = refreshedTokens.filterNotNull().map { it.token }.distinct()
            assertEquals(8, distinctTokens.size, "each concurrent refresh must mint a distinct access token")

            val reloaded = McpOAuthProvider(clientRepository = clientRepository)
            val validInSqlite = distinctTokens.filter { reloaded.getClientIdFromToken(it) != null }
            assertEquals(1, validInSqlite.size, "SQLite must retain exactly one winning access token for the refresh token")
            val winner = validInSqlite.single()

            assertEquals(
                "client-concurrent-refresh",
                provider.getClientIdFromToken(winner),
                "in-memory provider must accept the winning access token",
            )
            assertNull(
                provider.getClientIdFromToken(initial.token),
                "initial access token must be invalidated after refresh",
            )
            val staleWinnersInMemory =
                distinctTokens
                    .filter { it != winner }
                    .filter { provider.getClientIdFromToken(it) != null }
            assertEquals(
                emptyList(),
                staleWinnersInMemory,
                "in-memory cache must not accept any superseded access token after concurrent refreshes",
            )
        }

    @Test
    fun `SQLite write failure during refreshAccessToken leaves existing cached and persisted token intact`() =
        runBlocking {
            registerClient("client-write-fail")
            var failNextRotation = false
            val provider =
                McpOAuthProvider(
                    config = McpOAuthConfig(),
                    clientRepository = clientRepository,
                    maxCodes = McpOAuthProvider.MAX_AUTH_CODES,
                    maxTokens = McpOAuthProvider.MAX_ACCESS_TOKENS,
                    nowMillis = System::currentTimeMillis,
                    tokenStoreFactory = { repo ->
                        val delegate = SqliteMcpOAuthTokenStore(repo.sqlite)
                        object : McpOAuthTokenStore by delegate {
                            override suspend fun rotateAccessToken(
                                refreshToken: String,
                                newAccessToken: AccessToken,
                            ): TokenRotationResult? {
                                if (failNextRotation) {
                                    failNextRotation = false
                                    throw IllegalStateException("simulated SQLite write failure")
                                }
                                return delegate.rotateAccessToken(refreshToken, newAccessToken)
                            }
                        }
                    },
                )
            val initial = provider.issueAccessToken("client-write-fail")

            failNextRotation = true
            assertFailsWith<IllegalStateException> {
                provider.refreshAccessToken(initial.refreshToken, "client-write-fail")
            }

            assertEquals(
                "client-write-fail",
                provider.getClientIdFromToken(initial.token),
                "existing access token must remain valid when refresh persistence fails",
            )
            val reloaded = McpOAuthProvider(clientRepository = clientRepository)
            assertEquals(
                "client-write-fail",
                reloaded.getClientIdFromToken(initial.token),
                "SQLite must still hold the original access token after a failed refresh write",
            )
        }

    @Test
    fun `concurrent revokeClientTokens during getClientIdFromToken never resurrects revoked token into cache`() =
        runBlocking {
            registerClient("client-revoke-race")
            val provider = McpOAuthProvider(clientRepository = clientRepository)
            val issued = provider.issueAccessToken("client-revoke-race")

            // Pause getClientIdFromToken before its findByClientId SQLite read completes (dispatch #1 for a cached token).
            val enteredValidationRead = CompletableDeferred<Unit>()
            val resumeValidationRead = CompletableDeferred<Unit>()
            val intercepted = AtomicInteger(0)
            dispatcher.setDispatchInterceptor { block ->
                if (intercepted.incrementAndGet() == 1) {
                    enteredValidationRead.complete(Unit)
                    runBlocking { resumeValidationRead.await() }
                    block.run()
                } else {
                    block.run()
                }
            }

            val validateJob = async(Dispatchers.Default) { provider.getClientIdFromToken(issued.token) }
            withTimeout(5_000) { enteredValidationRead.await() }

            // Revoke finishes completely while getClientIdFromToken is still in flight.
            provider.revokeClientTokens("client-revoke-race")
            resumeValidationRead.complete(Unit)

            val racingResult = withTimeout(5_000) { validateJob.await() }
            dispatcher.clearHooks()

            assertNull(racingResult, "in-flight validation racing with revocation must reject the revoked token")
            assertNull(
                provider.getClientIdFromToken(issued.token),
                "subsequent validation must not observe a revoked token resurrected into in-memory cache",
            )
            assertFalse(
                provider.isValidAccessToken(issued.token),
                "isValidAccessToken must remain false after revocation completes",
            )
        }

    @Test
    fun `concurrent revokeClientTokens during refreshAccessToken never resurrects revoked token in SQLite or cache`() =
        runBlocking {
            registerClient("client-refresh-revoke-race")
            val provider = McpOAuthProvider(clientRepository = clientRepository)
            val issued = provider.issueAccessToken("client-refresh-revoke-race")

            // Dispatch #1 of refreshAccessToken (for a cached token) is clientRepository.findByClientId.
            val enteredFindClient = CompletableDeferred<Unit>()
            val resumeFindClient = CompletableDeferred<Unit>()
            val intercepted = AtomicInteger(0)
            dispatcher.setDispatchInterceptor { block ->
                if (intercepted.incrementAndGet() == 1) {
                    enteredFindClient.complete(Unit)
                    runBlocking { resumeFindClient.await() }
                    block.run()
                } else {
                    block.run()
                }
            }

            val refreshJob =
                async(Dispatchers.Default) {
                    provider.refreshAccessToken(issued.refreshToken, "client-refresh-revoke-race")
                }
            withTimeout(5_000) { enteredFindClient.await() }

            // Revoke all tokens while refreshAccessToken is paused between findByClientId and DB rotation.
            provider.revokeClientTokens("client-refresh-revoke-race")
            resumeFindClient.complete(Unit)

            val refreshed = withTimeout(5_000) { refreshJob.await() }
            dispatcher.clearHooks()

            assertNull(
                refreshed,
                "refreshAccessToken must return null when the refresh token was revoked before persistence",
            )
            assertNull(
                provider.getClientIdFromToken(issued.token),
                "revoked token must not remain valid in memory",
            )
            val reloaded = McpOAuthProvider(clientRepository = clientRepository)
            assertNull(
                reloaded.refreshAccessToken(issued.refreshToken, "client-refresh-revoke-race"),
                "revoked refresh token must not exist in SQLite",
            )
        }

    @Test
    fun `concurrent revokeClientTokens during issueAccessToken never leaves cache diverging from SQLite`() =
        runBlocking {
            registerClient("client-issue-revoke-race")
            val insertCommitted = CompletableDeferred<Unit>()
            val resumeAfterInsert = CompletableDeferred<Unit>()
            val provider =
                McpOAuthProvider(
                    config = McpOAuthConfig(),
                    clientRepository = clientRepository,
                    maxCodes = McpOAuthProvider.MAX_AUTH_CODES,
                    maxTokens = McpOAuthProvider.MAX_ACCESS_TOKENS,
                    nowMillis = System::currentTimeMillis,
                    tokenStoreFactory = { repo ->
                        val delegate = SqliteMcpOAuthTokenStore(repo.sqlite)
                        object : McpOAuthTokenStore by delegate {
                            override suspend fun insert(accessToken: AccessToken): Long {
                                // Let SQLite insert commit and release writeMutex, then pause before cache update.
                                val seq = delegate.insert(accessToken)
                                insertCommitted.complete(Unit)
                                resumeAfterInsert.await()
                                return seq
                            }
                        }
                    },
                )

            val issueJob = async(Dispatchers.Default) { provider.issueAccessToken("client-issue-revoke-race") }
            withTimeout(5_000) { insertCommitted.await() }

            // Revoke runs after SQLite insert committed, deleting the row from SQLite.
            provider.revokeClientTokens("client-issue-revoke-race")
            resumeAfterInsert.complete(Unit)

            val issued = withTimeout(5_000) { issueJob.await() }

            val reloaded = McpOAuthProvider(clientRepository = clientRepository)
            assertNull(
                reloaded.getClientIdFromToken(issued.token),
                "SQLite must not retain the token deleted by revokeClientTokens",
            )
            assertNull(
                provider.getClientIdFromToken(issued.token),
                "in-memory provider must agree with SQLite and must not cache a token invalidated mid-flight",
            )
        }

    @Test
    fun `out-of-order concurrent refresh cache updates keep the latest SQLite winner cached`() =
        runBlocking {
            registerClient("client-ooo-refresh")
            val firstRotationCommitted = CompletableDeferred<Unit>()
            val resumeFirstRefresh = CompletableDeferred<Unit>()
            val rotationCount = AtomicInteger(0)

            val provider =
                McpOAuthProvider(
                    config = McpOAuthConfig(),
                    clientRepository = clientRepository,
                    maxCodes = McpOAuthProvider.MAX_AUTH_CODES,
                    maxTokens = McpOAuthProvider.MAX_ACCESS_TOKENS,
                    nowMillis = System::currentTimeMillis,
                    tokenStoreFactory = { repo ->
                        val delegate = SqliteMcpOAuthTokenStore(repo.sqlite)
                        object : McpOAuthTokenStore by delegate {
                            override suspend fun rotateAccessToken(
                                refreshToken: String,
                                newAccessToken: AccessToken,
                            ): TokenRotationResult? {
                                val callIndex = rotationCount.incrementAndGet()
                                val result = delegate.rotateAccessToken(refreshToken, newAccessToken)
                                if (callIndex == 1) {
                                    // Pause Call 1 after DB commit so Call 2 commits AND updates cache first.
                                    firstRotationCommitted.complete(Unit)
                                    resumeFirstRefresh.await()
                                }
                                return result
                            }
                        }
                    },
                )

            val initial = provider.issueAccessToken("client-ooo-refresh")
            val firstRefreshJob =
                async(Dispatchers.Default) {
                    provider.refreshAccessToken(initial.refreshToken, "client-ooo-refresh")
                }
            withTimeout(5_000) { firstRotationCommitted.await() }

            // Call 2 commits second (higher writeSequence) and updates in-memory cache before Call 1 resumes.
            val secondRefresh = provider.refreshAccessToken(initial.refreshToken, "client-ooo-refresh")
            assertNotNull(secondRefresh, "second concurrent refresh must succeed")
            resumeFirstRefresh.complete(Unit)
            val firstRefresh = withTimeout(5_000) { firstRefreshJob.await() }
            assertNotNull(firstRefresh, "first concurrent refresh must return its minted token")

            assertEquals(
                "client-ooo-refresh",
                provider.getClientIdFromToken(secondRefresh.token),
                "later SQLite winner must remain valid in cache",
            )
            assertNull(
                provider.getClientIdFromToken(firstRefresh.token),
                "earlier refresh finishing cache update out-of-order must not overwrite or resurrect superseded token",
            )
            val reloaded = McpOAuthProvider(clientRepository = clientRepository)
            assertEquals("client-ooo-refresh", reloaded.getClientIdFromToken(secondRefresh.token))
            assertNull(reloaded.getClientIdFromToken(firstRefresh.token))
        }

    @Test
    fun `SQLite write failure during issueAccessToken does not cache unpersisted token`() =
        runBlocking {
            registerClient("client-issue-fail")
            var capturedAttemptedToken: String? = null
            val provider =
                McpOAuthProvider(
                    config = McpOAuthConfig(),
                    clientRepository = clientRepository,
                    maxCodes = McpOAuthProvider.MAX_AUTH_CODES,
                    maxTokens = McpOAuthProvider.MAX_ACCESS_TOKENS,
                    nowMillis = System::currentTimeMillis,
                    tokenStoreFactory = { repo ->
                        val delegate = SqliteMcpOAuthTokenStore(repo.sqlite)
                        object : McpOAuthTokenStore by delegate {
                            override suspend fun insert(accessToken: AccessToken): Long {
                                capturedAttemptedToken = accessToken.token
                                throw IllegalStateException("simulated insert failure")
                            }
                        }
                    },
                )

            assertFailsWith<IllegalStateException> {
                provider.issueAccessToken("client-issue-fail")
            }

            val attempted = assertNotNull(capturedAttemptedToken, "insert must have been invoked before failing")
            assertNull(
                provider.getClientIdFromToken(attempted),
                "unpersisted token must never enter in-memory cache when SQLite insert fails",
            )
        }

    private class HookableIoDispatcher(
        private val executor: java.util.concurrent.ExecutorService,
    ) : CoroutineDispatcher() {
        private val nextHook = AtomicReference<(() -> Unit)?>(null)
        private val interceptor = AtomicReference<((Runnable) -> Unit)?>(null)

        fun setNextDispatchHook(hook: () -> Unit) {
            nextHook.set(hook)
        }

        fun setDispatchInterceptor(fn: (Runnable) -> Unit) {
            interceptor.set(fn)
        }

        fun clearHooks() {
            nextHook.set(null)
            interceptor.set(null)
        }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            executor.execute {
                val oneShot = nextHook.getAndSet(null)
                if (oneShot != null) {
                    oneShot()
                }
                val activeInterceptor = interceptor.get()
                if (activeInterceptor != null) {
                    activeInterceptor(block)
                } else {
                    block.run()
                }
            }
        }
    }
}
