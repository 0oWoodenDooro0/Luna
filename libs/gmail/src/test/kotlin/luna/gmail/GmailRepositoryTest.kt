package luna.gmail

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class GmailRepositoryTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var dbPath: Path
    private lateinit var sqlite: SqliteRuntime
    private lateinit var repository: GmailRepository

    @BeforeEach
    fun setUp() {
        dbPath = tempDir.resolve("gmail.db")
        sqlite = GmailDatabase.connect(dbPath.toString())
        repository = GmailRepository(sqlite)
    }

    @AfterEach
    fun tearDown() {
        sqlite.close()
    }

    private fun sampleBinding(
        ownerId: String = "owner-1",
        email: String = "user@example.com",
        createdAtMs: Long = 1_000L,
        updatedAtMs: Long = 1_000L,
    ) = GmailAccountBinding(
        ownerId = ownerId,
        email = email,
        encryptedRefreshToken = "v1:encrypted-refresh",
        encryptedAccessToken = "v1:encrypted-access",
        accessTokenExpiresAtMs = 2_000L,
        scope = "https://www.googleapis.com/auth/gmail.modify",
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
    )

    private fun sampleState(
        startTokenHash: String = "hash-1",
        oauthState: String = "state-1",
        ownerId: String = "owner-1",
        expiresAtMs: Long = 600_000L,
        createdAtMs: Long = 0L,
    ) = GmailOAuthStateRecord(
        startTokenHash = startTokenHash,
        oauthState = oauthState,
        ownerId = ownerId,
        codeVerifier = "verifier-1",
        expiresAtMs = expiresAtMs,
        consumedAtMs = null,
        createdAtMs = createdAtMs,
    )

    @Test
    fun `connect configures SQLite WAL mode and creates the gmail schema`() =
        runTest {
            sqlite.use { opened ->
                var journalMode = ""
                opened.read {
                    exec("PRAGMA journal_mode;") { rs ->
                        if (rs.next()) journalMode = rs.getString(1)
                    }
                }
                assertEquals("wal", journalMode.lowercase(), "Gmail store must run in WAL mode")

                var accountTables = 0
                var stateTables = 0
                opened.read {
                    exec("SELECT name FROM sqlite_master WHERE type='table' AND name='gmail_accounts';") { rs ->
                        if (rs.next()) accountTables += 1
                    }
                    exec("SELECT name FROM sqlite_master WHERE type='table' AND name='gmail_oauth_states';") { rs ->
                        if (rs.next()) stateTables += 1
                    }
                }
                assertEquals(1, accountTables, "gmail_accounts table must exist after connect")
                assertEquals(1, stateTables, "gmail_oauth_states table must exist after connect")
            }
        }

    @Test
    fun `upsertBinding inserts a new binding and findBinding returns it`() =
        runTest {
            val binding = sampleBinding()
            repository.upsertBinding(binding)

            val found = repository.findBinding("owner-1")
            assertNotNull(found, "Binding inserted via upsert must be findable by owner id")
            assertEquals("user@example.com", found!!.email, "Stored email must match the inserted binding")
            assertEquals("v1:encrypted-refresh", found.encryptedRefreshToken, "Stored refresh token must match")
            assertEquals("v1:encrypted-access", found.encryptedAccessToken, "Stored access token must match")
        }

    @Test
    fun `re-binding the same owner overwrites the existing binding without duplicating rows`() =
        runTest {
            repository.upsertBinding(sampleBinding(email = "first@example.com"))
            repository.upsertBinding(
                sampleBinding(
                    email = "second@example.com",
                    createdAtMs = 5_000L,
                    updatedAtMs = 5_000L,
                ),
            )

            val found = repository.findBinding("owner-1")
            assertNotNull(found, "Re-bound owner must still resolve to exactly one binding")
            assertEquals("second@example.com", found!!.email, "Re-bind must overwrite the stored email")

            var rowCount = 0
            sqlite.read {
                exec("SELECT COUNT(*) FROM gmail_accounts WHERE owner_id='owner-1';") { rs ->
                    if (rs.next()) rowCount = rs.getInt(1)
                }
            }
            assertEquals(1, rowCount, "gmail_accounts must hold exactly one row per owner_id after re-bind")
        }

    @Test
    fun `findBinding returns null for an unknown owner and deleteBinding removes the row`() =
        runTest {
            assertNull(repository.findBinding("nobody"), "Unknown owner must resolve to no binding")

            repository.upsertBinding(sampleBinding())
            val deleted = repository.deleteBinding("owner-1")
            assertTrue(deleted, "deleteBinding must report true when a binding row was removed")
            assertNull(repository.findBinding("owner-1"), "Binding must be gone after deleteBinding")

            val deletedAgain = repository.deleteBinding("owner-1")
            assertTrue(!deletedAgain, "deleteBinding must report false when no binding row exists")
        }

    @Test
    fun `bindings are isolated per owner id`() =
        runTest {
            repository.upsertBinding(sampleBinding(ownerId = "owner-a", email = "a@example.com"))
            repository.upsertBinding(sampleBinding(ownerId = "owner-b", email = "b@example.com"))

            val bindingA = repository.findBinding("owner-a")
            val bindingB = repository.findBinding("owner-b")
            assertNotNull(bindingA, "Owner A binding must be present")
            assertNotNull(bindingB, "Owner B binding must be present")
            assertEquals("a@example.com", bindingA!!.email, "Owner A must only see their own email")
            assertEquals("b@example.com", bindingB!!.email, "Owner B must only see their own email")

            repository.deleteBinding("owner-a")
            assertNull(repository.findBinding("owner-a"), "Owner A binding must be deleted")
            assertNotNull(repository.findBinding("owner-b"), "Owner B binding must survive owner A disconnect")
        }

    @Test
    fun `insertState persists a state record retrievable by start token hash`() =
        runTest {
            repository.insertState(sampleState())

            val found = repository.findStateByStartTokenHash("hash-1")
            assertNotNull(found, "Inserted state must be retrievable by start token hash")
            assertEquals("state-1", found!!.oauthState, "Stored oauth state must match")
            assertEquals("owner-1", found.ownerId, "Stored owner id must match")
            assertEquals("verifier-1", found.codeVerifier, "Stored PKCE code verifier must match")
            assertNull(repository.findStateByStartTokenHash("unknown-hash"), "Unknown hash must resolve to no state")
        }

    @Test
    fun `consumeState atomically marks a state consumed and rejects replay`() =
        runTest {
            repository.insertState(sampleState(expiresAtMs = 600_000L))

            val consumed = repository.consumeState("state-1", nowMs = 1_000L)
            assertNotNull(consumed, "First consumption of an unexpired state must succeed")
            assertEquals(1_000L, consumed!!.consumedAtMs, "consumed_at_ms must be stamped with the consume time")

            val replay = repository.consumeState("state-1", nowMs = 2_000L)
            assertNull(replay, "Replaying an already-consumed state must be rejected")
        }

    @Test
    fun `consumeState rejects expired and unknown states`() =
        runTest {
            repository.insertState(sampleState(startTokenHash = "hash-expired", oauthState = "state-expired", expiresAtMs = 5_000L))

            val expired = repository.consumeState("state-expired", nowMs = 5_000L)
            assertNull(expired, "State expiring exactly at nowMs must be rejected (strictly-greater expiry)")

            val unknown = repository.consumeState("state-unknown", nowMs = 1_000L)
            assertNull(unknown, "Unknown oauth state must be rejected")
        }

    @Test
    fun `concurrent consumers of the same state yield exactly one winner`() =
        runTest {
            repository.insertState(sampleState(expiresAtMs = 600_000L))

            val results =
                (1..8)
                    .map {
                        async { repository.consumeState("state-1", nowMs = 1_000L) }
                    }.awaitAll()

            val winners = results.count { it != null }
            assertEquals(1, winners, "Exactly one concurrent consumer must win the single-use state")
        }

    @Test
    fun `deleteExpiredStates removes expired rows while keeping live and recently consumed states`() =
        runTest {
            repository.insertState(sampleState(startTokenHash = "h-expired", oauthState = "s-expired", expiresAtMs = 1_000L))
            repository.insertState(
                sampleState(startTokenHash = "h-consumed", oauthState = "s-consumed", expiresAtMs = 600_000L).copy(consumedAtMs = 500L),
            )
            repository.insertState(sampleState(startTokenHash = "h-live", oauthState = "s-live", expiresAtMs = 600_000L))

            val deleted = repository.deleteExpiredStates(nowMs = 2_000L)
            assertEquals(1, deleted, "deleteExpiredStates must remove exactly the one expired row")

            assertNull(repository.findStateByStartTokenHash("h-expired"), "Expired state must be pruned")
            assertNotNull(repository.findStateByStartTokenHash("h-live"), "Unexpired unconsumed state must survive pruning")
            assertNotNull(
                repository.findStateByStartTokenHash("h-consumed"),
                "Recently consumed state must survive until expiry so replays report 'already used'",
            )
        }

    @Test
    fun `updateTokens refreshes cached access token and conditionally rotates the refresh token`() =
        runTest {
            repository.upsertBinding(sampleBinding())

            val updated =
                repository.updateTokens(
                    ownerId = "owner-1",
                    encryptedAccessToken = "v1:access-2",
                    accessTokenExpiresAtMs = 9_000L,
                    encryptedRefreshToken = "v1:refresh-2",
                    scope = "https://www.googleapis.com/auth/gmail.modify https://www.googleapis.com/auth/userinfo.email",
                    updatedAtMs = 8_000L,
                )
            assertTrue(updated, "updateTokens must report a row update for a bound owner")

            val found = repository.findBinding("owner-1")
            assertNotNull(found, "Binding must exist after updateTokens")
            assertEquals("v1:access-2", found!!.encryptedAccessToken, "Access token must be refreshed")
            assertEquals(9_000L, found.accessTokenExpiresAtMs, "Expiry must be refreshed")
            assertEquals("v1:refresh-2", found.encryptedRefreshToken, "Rotated refresh token must be stored")
            assertEquals(1_000L, found.createdAtMs, "createdAtMs must be preserved across token updates")

            val keepRefresh =
                repository.updateTokens(
                    ownerId = "owner-1",
                    encryptedAccessToken = "v1:access-3",
                    accessTokenExpiresAtMs = 12_000L,
                    encryptedRefreshToken = null,
                    scope = null,
                    updatedAtMs = 11_000L,
                )
            assertTrue(keepRefresh, "Second updateTokens must also succeed")
            val afterKeep = repository.findBinding("owner-1")
            assertEquals("v1:refresh-2", afterKeep!!.encryptedRefreshToken, "Null refresh token must keep the stored value")
            assertEquals("v1:access-3", afterKeep.encryptedAccessToken, "Access token must update on second write")

            val missingOwner =
                repository.updateTokens(
                    ownerId = "owner-missing",
                    encryptedAccessToken = "v1:x",
                    accessTokenExpiresAtMs = 1L,
                    encryptedRefreshToken = null,
                    scope = null,
                    updatedAtMs = 2L,
                )
            assertTrue(!missingOwner, "updateTokens must report false for an unbound owner")
        }
}
