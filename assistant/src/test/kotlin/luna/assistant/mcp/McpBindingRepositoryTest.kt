package luna.assistant.mcp

import kotlinx.coroutines.test.runTest
import luna.assistant.db.AssistantDatabase
import luna.assistant.db.McpBindingsTable
import luna.assistant.db.SqlitePrincipalRepository
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpBindingRepositoryTest {
    @TempDir
    lateinit var tempDir: Path

    private val cipher = BindingSecretCipher("0123456789abcdef0123456789abcdef")

    @Test
    fun `save list get toggle delete round-trip encrypts credentials and enforces principal isolation`() =
        runTest {
            val dbPath = tempDir.resolve("bindings.db").toString()
            val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = null)
            db.use {
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val alice = principalRepo.resolveOrCreate("line", "U_ALICE_1234567890abcdef1234567890")
                val bob = principalRepo.resolveOrCreate("line", "U_BOB_1234567890abcdef1234567890ab")
                val repo = McpBindingRepository(db.sqlite, cipher, maxBindings = 5)

                val saved =
                    repo.saveBinding(
                        assistantUserId = alice.id,
                        alias = "ledger",
                        endpointUrl = "https://mcp.example.com/mcp",
                        credentials =
                            McpCredentials(
                                authType = McpAuthType.OAUTH_CLIENT_CREDENTIALS,
                                clientId = "client-a",
                                clientSecret = "secret-a-plaintext",
                            ),
                    )
                assertEquals("ledger", saved.alias)
                assertTrue(saved.enabled, "New binding should be enabled by default")

                // Verify raw database column does not contain plaintext secret
                val rawCiphertext =
                    db.sqlite.read {
                        McpBindingsTable
                            .selectAll()
                            .where { McpBindingsTable.id eq saved.id }
                            .single()[McpBindingsTable.encryptedCredentials]
                    }
                assertFalse(
                    rawCiphertext.contains("secret-a-plaintext"),
                    "Stored encrypted_credentials column must not contain plaintext secret",
                )

                // Principal isolation: Bob sees nothing
                assertTrue(repo.listBindings(bob.id).isEmpty(), "Bob must not see Alice's bindings")
                assertNull(repo.getBinding(bob.id, "ledger"), "Bob must not read Alice's binding")
                assertFalse(repo.toggleBinding(bob.id, "ledger", false), "Bob must not toggle Alice's binding")
                assertFalse(repo.deleteBinding(bob.id, "ledger"), "Bob must not delete Alice's binding")

                // Alice reads decrypted credentials, toggles, and deletes
                val fetched = repo.getBinding(alice.id, "ledger")
                assertNotNull(fetched, "Alice should be able to fetch her binding")
                assertEquals("secret-a-plaintext", fetched.credentials.clientSecret)

                assertTrue(repo.toggleBinding(alice.id, "ledger", false), "Alice should toggle her binding off")
                assertTrue(
                    repo.listActiveBindingsWithCredentials(alice.id).isEmpty(),
                    "Disabled binding must not appear in active bindings",
                )

                assertTrue(repo.toggleBinding(alice.id, "ledger", true), "Alice should toggle her binding on")
                assertEquals(1, repo.listActiveBindingsWithCredentials(alice.id).size)

                assertTrue(repo.deleteBinding(alice.id, "ledger"), "Alice should delete her binding")
                assertTrue(repo.listBindings(alice.id).isEmpty(), "Deleted binding must no longer be listed")
            }
        }

    @Test
    fun `enforces max bindings cap, alias validation, and upsert on duplicate alias`() =
        runTest {
            val dbPath = tempDir.resolve("bindings-cap.db").toString()
            val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = null)
            db.use {
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val alice = principalRepo.resolveOrCreate("line", "U_ALICE_CAP")
                val repo = McpBindingRepository(db.sqlite, cipher, maxBindings = 2)

                val invalidAliases = listOf("", "MyServer", "-bad", "bad alias", "a".repeat(33))
                for (badAlias in invalidAliases) {
                    assertThrows<IllegalArgumentException> {
                        repo.saveBinding(
                            assistantUserId = alice.id,
                            alias = badAlias,
                            endpointUrl = "https://mcp.example.com/mcp",
                            credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
                        )
                    }
                }

                repo.saveBinding(
                    assistantUserId = alice.id,
                    alias = "srv_1",
                    endpointUrl = "https://one.example.com/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok1"),
                )
                repo.saveBinding(
                    assistantUserId = alice.id,
                    alias = "srv-2",
                    endpointUrl = "https://two.example.com/mcp",
                    credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok2"),
                )

                // Upsert existing alias succeeds even at cap
                val updated =
                    repo.saveBinding(
                        assistantUserId = alice.id,
                        alias = "srv_1",
                        endpointUrl = "https://one-updated.example.com/mcp",
                        credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok1-new"),
                    )
                assertEquals("https://one-updated.example.com/mcp", updated.endpointUrl)
                assertEquals(2, repo.listBindings(alice.id).size)

                // 3rd distinct alias exceeds cap=2
                assertThrows<MaxMcpBindingsExceededException> {
                    repo.saveBinding(
                        assistantUserId = alice.id,
                        alias = "srv_3",
                        endpointUrl = "https://three.example.com/mcp",
                        credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok3"),
                    )
                }
            }
        }

    @Test
    fun `magic link tokens are single-use and expire after ttl`() =
        runTest {
            val dbPath = tempDir.resolve("magic-links.db").toString()
            val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = null)
            db.use {
                val now = AtomicLong(1_000_000L)
                val principalRepo = SqlitePrincipalRepository(db.sqlite)
                val alice = principalRepo.resolveOrCreate("line", "U_ALICE_MAGIC")
                val repo = McpBindingRepository(db.sqlite, cipher, clockMs = { now.get() })

                val rawToken = repo.issueMagicLinkToken(alice.id, ttlMs = 300_000L)
                assertTrue(rawToken.length >= 32, "Magic link token should have high entropy")

                assertEquals(alice.id, repo.validateActiveToken(rawToken))
                assertEquals(alice.id, repo.consumeToken(rawToken))

                // Second use fails
                assertNull(repo.validateActiveToken(rawToken), "Consumed token must not validate as active")
                assertNull(repo.consumeToken(rawToken), "Consumed token must not be usable a second time")

                // Expiry check
                val expiringToken = repo.issueMagicLinkToken(alice.id, ttlMs = 60_000L)
                now.addAndGet(60_001L)
                assertNull(repo.validateActiveToken(expiringToken), "Expired token must not validate as active")
                assertNull(repo.consumeToken(expiringToken), "Expired token must not be consumable")
            }
        }
}
