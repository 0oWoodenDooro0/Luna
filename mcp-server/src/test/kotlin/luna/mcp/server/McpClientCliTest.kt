package luna.mcp.server

import kotlinx.coroutines.test.runTest
import luna.mcp.data.McpClientRecord
import luna.mcp.data.McpClientRepository
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpClientCliTest {
    private lateinit var sqlite: SqliteRuntime
    private lateinit var repository: McpClientRepository
    private lateinit var outBuffer: ByteArrayOutputStream
    private lateinit var errBuffer: ByteArrayOutputStream
    private lateinit var out: PrintStream
    private lateinit var err: PrintStream

    @BeforeTest
    fun setUp() {
        val dbName = "test_cli_${UUID.randomUUID()}"
        val database = Database.connect("jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1;", driver = "org.h2.Driver")
        sqlite = SqliteRuntime.fromDatabase(database)
        repository = McpClientRepository(sqlite)
        outBuffer = ByteArrayOutputStream()
        errBuffer = ByteArrayOutputStream()
        out = PrintStream(outBuffer, true, StandardCharsets.UTF_8)
        err = PrintStream(errBuffer, true, StandardCharsets.UTF_8)
    }

    private suspend fun runCli(
        vararg args: String,
        tokenRevoker: (suspend (String) -> Unit)? = null,
    ): Int = McpClientCli(repository, tokenRevoker).execute(args.toList(), out, err)

    private fun outText(): String = outBuffer.toString(StandardCharsets.UTF_8)

    private fun errText(): String = errBuffer.toString(StandardCharsets.UTF_8)

    private fun secretFromOut(prefix: String = "client_secret:"): String =
        outText()
            .lineSequence()
            .first { it.startsWith(prefix) }
            .substringAfter(prefix)
            .trim()

    @Test
    fun `create prints client id and secret once and persists a verifiable secret hash`() =
        runTest {
            val exit = runCli("create", "--user-id", "user-1", "--name", "My Client")

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "create should exit 0 on success")
            val text = outText()
            val clientIdLine = text.lineSequence().first { it.startsWith("client_id:") }
            val clientId = clientIdLine.substringAfter("client_id:").trim()
            val secret = secretFromOut()
            assertTrue(clientId.isNotBlank(), "create should print a non-blank client_id")
            assertTrue(secret.isNotBlank(), "create should print a non-blank client_secret")
            assertEquals(1, text.split(secret).size - 1, "the client secret should be printed exactly once")
            assertTrue(errText().isBlank(), "create success should not write to stderr")

            val record = repository.findByClientId(clientId)
            assertNotNull(record, "create should persist the client record")
            assertEquals("user-1", record.userId, "create should persist the given user id")
            assertEquals("My Client", record.clientName, "create should persist the given client name")
            assertTrue(
                McpOAuthSecurity.verifySecret(secret, record.secretSalt, record.secretHash),
                "the printed secret should verify against the persisted salt and hash",
            )
            assertFalse(
                McpOAuthSecurity.verifySecret("wrong-secret", record.secretSalt, record.secretHash),
                "an unrelated secret should not verify against the persisted hash",
            )
        }

    @Test
    fun `create accepts a 33-char LINE user id`() =
        runTest {
            val lineUserId = "U0123456789abcdef0123456789abcdef"
            assertEquals(33, lineUserId.length, "LINE user id fixture must be 33 characters long")

            val exit = runCli("create", "--user-id", lineUserId, "--name", "LINE Client")

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "create should accept a 33-char LINE user id")
            val record = repository.findByUserId(lineUserId)
            assertNotNull(record, "create should persist a client for a 33-char LINE user id")
        }

    @Test
    fun `create accepts a 36-char UUID user id`() =
        runTest {
            val uuidUserId = UUID.randomUUID().toString()
            assertEquals(36, uuidUserId.length, "UUID fixture must be 36 characters long")

            val exit = runCli("create", "--user-id", uuidUserId, "--name", "UUID Client")

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "create should accept a 36-char UUID user id")
            val record = repository.findByUserId(uuidUserId)
            assertNotNull(record, "create should persist a client for a 36-char UUID user id")
        }

    @Test
    fun `create fails cleanly on duplicate user id`() =
        runTest {
            val first = runCli("create", "--user-id", "dup-user", "--name", "First Client")
            assertEquals(McpClientCli.EXIT_SUCCESS, first, "the first create should succeed")
            val firstClientId = repository.findByUserId("dup-user")?.clientId
            assertNotNull(firstClientId, "the first create should persist a client")

            val second = runCli("create", "--user-id", "dup-user", "--name", "Second Client")

            assertTrue(second != McpClientCli.EXIT_SUCCESS, "duplicate user id create should exit non-zero")
            assertTrue(errText().contains("dup-user"), "duplicate user id error should name the user id")
            assertEquals(
                firstClientId,
                repository.findByUserId("dup-user")?.clientId,
                "duplicate create should not replace the existing client",
            )
        }

    @Test
    fun `create fails on blank user id`() =
        runTest {
            val exit = runCli("create", "--user-id", "   ", "--name", "Client")

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "blank user id should exit non-zero")
            assertTrue(errText().isNotBlank(), "blank user id failure should report on stderr")
            assertTrue(repository.listAllClients().isEmpty(), "failed create should not persist a client")
        }

    @Test
    fun `create fails on blank name`() =
        runTest {
            val exit = runCli("create", "--user-id", "user-blank-name", "--name", "")

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "blank name should exit non-zero")
            assertTrue(errText().isNotBlank(), "blank name failure should report on stderr")
            assertTrue(repository.listAllClients().isEmpty(), "failed create should not persist a client")
        }

    @Test
    fun `create fails on overlong user id beyond 128 characters`() =
        runTest {
            val overlongUserId = "U".repeat(129)

            val exit = runCli("create", "--user-id", overlongUserId, "--name", "Client")

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "overlong user id should exit non-zero")
            assertTrue(errText().isNotBlank(), "overlong user id failure should report on stderr")
            assertTrue(repository.listAllClients().isEmpty(), "failed create should not persist a client")
        }

    @Test
    fun `create fails on overlong client name beyond 64 characters`() =
        runTest {
            val overlongName = "n".repeat(65)

            val exit = runCli("create", "--user-id", "user-overlong-name", "--name", overlongName)

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "overlong client name should exit non-zero")
            assertTrue(errText().isNotBlank(), "overlong client name failure should report on stderr")
            assertTrue(repository.listAllClients().isEmpty(), "failed create should not persist a client")
        }

    @Test
    fun `create fails when required flags are missing or valueless`() =
        runTest {
            val missingUserId = runCli("create", "--name", "Client")
            assertTrue(missingUserId != McpClientCli.EXIT_SUCCESS, "missing --user-id should exit non-zero")

            val missingName = runCli("create", "--user-id", "user-missing-name")
            assertTrue(missingName != McpClientCli.EXIT_SUCCESS, "missing --name should exit non-zero")

            val valuelessFlag = runCli("create", "--user-id", "user-valueless", "--name")
            assertTrue(valuelessFlag != McpClientCli.EXIT_SUCCESS, "valueless --name should exit non-zero")

            assertTrue(errText().isNotBlank(), "flag validation failures should report on stderr")
            assertTrue(repository.listAllClients().isEmpty(), "failed create should not persist a client")
        }

    @Test
    fun `list prints clients with identifiers and timestamps but never secrets`() =
        runTest {
            runCli("create", "--user-id", "user-list-1", "--name", "First Client")
            runCli("create", "--user-id", "user-list-2", "--name", "Second Client")
            outBuffer.reset()

            val exit = runCli("list")

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "list should exit 0 on success")
            val text = outText()
            assertTrue(text.contains("client_id"), "list output should include the client_id header")
            assertTrue(text.contains("user-list-1"), "list output should include the first user id")
            assertTrue(text.contains("user-list-2"), "list output should include the second user id")
            assertTrue(text.contains("First Client"), "list output should include the first client name")
            assertTrue(text.contains("Second Client"), "list output should include the second client name")
            val first = repository.findByUserId("user-list-1")
            assertNotNull(first, "the first client should exist for secret leak checks")
            assertFalse(text.contains(first.secretHash), "list must never print the secret hash")
            assertFalse(text.contains(first.secretSalt), "list must never print the secret salt")
        }

    @Test
    fun `list prints created and updated timestamps in ISO-8601 form`() =
        runTest {
            val fixedMillis = 1_700_000_000_000L
            repository.createClient(
                McpClientRecord(
                    clientId = "client-fixed-ts",
                    userId = "user-fixed-ts",
                    clientName = "Fixed Timestamp Client",
                    secretHash = "hash",
                    secretSalt = "salt",
                    createdAt = fixedMillis,
                    updatedAt = fixedMillis + 5_000L,
                ),
            )

            val exit = runCli("list")

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "list should exit 0 on success")
            val text = outText()
            assertTrue(
                text.contains("2023-11-14T22:13:20Z"),
                "list output should include the created_at timestamp in ISO-8601 form",
            )
            assertTrue(
                text.contains("2023-11-14T22:13:25Z"),
                "list output should include the updated_at timestamp in ISO-8601 form",
            )
        }

    @Test
    fun `list reports when no clients exist`() =
        runTest {
            val exit = runCli("list")

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "list on an empty database should exit 0")
            assertTrue(
                outText().contains("No MCP clients"),
                "list on an empty database should report that no clients exist",
            )
        }

    @Test
    fun `reset secret rotates the hash and prints the new secret once`() =
        runTest {
            runCli("create", "--user-id", "user-reset", "--name", "Reset Client")
            val clientId = repository.findByUserId("user-reset")?.clientId
            assertNotNull(clientId, "the seeded client should exist before reset")
            val oldSecret = secretFromOut()
            outBuffer.reset()

            val exit = runCli("reset-secret", "--client-id", clientId)

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "reset-secret should exit 0 on success")
            val text = outText()
            val newSecret = secretFromOut()
            assertTrue(newSecret.isNotBlank(), "reset-secret should print a non-blank client_secret")
            assertTrue(newSecret != oldSecret, "reset-secret should rotate to a different secret")
            assertEquals(1, text.split(newSecret).size - 1, "the new secret should be printed exactly once")
            val record = repository.findByClientId(clientId)
            assertNotNull(record, "the client record should still exist after reset")
            assertFalse(
                McpOAuthSecurity.verifySecret(oldSecret, record.secretSalt, record.secretHash),
                "the old secret should no longer verify after reset",
            )
            assertTrue(
                McpOAuthSecurity.verifySecret(newSecret, record.secretSalt, record.secretHash),
                "the new secret should verify against the rotated salt and hash",
            )
        }

    @Test
    fun `reset secret fails on unknown client id`() =
        runTest {
            val exit = runCli("reset-secret", "--client-id", "no-such-client")

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "reset-secret on an unknown client id should exit non-zero")
            assertTrue(
                errText().contains("no-such-client"),
                "reset-secret failure should name the unknown client id",
            )
        }

    @Test
    fun `reset secret revokes tokens issued under the previous secret`() =
        runTest {
            runCli("create", "--user-id", "user-reset-revoke", "--name", "Reset Revoke Client")
            val clientId = repository.findByUserId("user-reset-revoke")?.clientId
            assertNotNull(clientId, "the seeded client should exist before reset")
            val revoked = mutableListOf<String>()
            val revoker: (suspend (String) -> Unit) = { revoked.add(it) }

            val exit = runCli("reset-secret", "--client-id", clientId, tokenRevoker = revoker)

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "reset-secret should exit 0 on success")
            assertEquals(
                listOf(clientId),
                revoked,
                "reset-secret should revoke tokens issued under the previous secret",
            )
        }

    @Test
    fun `reset secret warns but succeeds when token revocation fails`() =
        runTest {
            runCli("create", "--user-id", "user-reset-warn", "--name", "Reset Warn Client")
            val clientId = repository.findByUserId("user-reset-warn")?.clientId
            assertNotNull(clientId, "the seeded client should exist before reset")
            val revoker: (suspend (String) -> Unit) = { throw IllegalStateException("revoker down") }

            val exit = runCli("reset-secret", "--client-id", clientId, tokenRevoker = revoker)

            assertEquals(
                McpClientCli.EXIT_SUCCESS,
                exit,
                "reset-secret should still exit 0 when best-effort token revocation fails",
            )
            assertTrue(
                outText().contains("client_secret"),
                "reset-secret should still print the new secret on stdout",
            )
            assertTrue(
                errText().contains("token revocation failed"),
                "reset-secret should warn on stderr when token revocation fails",
            )
        }

    @Test
    fun `revoke deletes the client record and revokes its tokens`() =
        runTest {
            runCli("create", "--user-id", "user-revoke", "--name", "Revoke Client")
            val clientId = repository.findByUserId("user-revoke")?.clientId
            assertNotNull(clientId, "the seeded client should exist before revoke")
            val revoked = mutableListOf<String>()
            val revoker: (suspend (String) -> Unit) = { revoked.add(it) }

            val exit = runCli("revoke", "--client-id", clientId, tokenRevoker = revoker)

            assertEquals(McpClientCli.EXIT_SUCCESS, exit, "revoke should exit 0 on success")
            assertNull(repository.findByClientId(clientId), "revoke should delete the client record")
            assertEquals(listOf(clientId), revoked, "revoke should revoke tokens for the revoked client id")
            assertTrue(outText().contains(clientId), "revoke should confirm the revoked client id on stdout")
        }

    @Test
    fun `revoke fails on unknown client id`() =
        runTest {
            var revokerCalled = false
            val revoker: (suspend (String) -> Unit) = { revokerCalled = true }

            val exit = runCli("revoke", "--client-id", "no-such-client", tokenRevoker = revoker)

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "revoke on an unknown client id should exit non-zero")
            assertTrue(
                errText().contains("no-such-client"),
                "revoke failure should name the unknown client id",
            )
            assertFalse(revokerCalled, "revoke should not revoke tokens for an unknown client id")
        }

    @Test
    fun `unknown subcommand prints usage and exits non-zero`() =
        runTest {
            val exit = runCli("bogus")

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "unknown subcommand should exit non-zero")
            assertTrue(errText().contains("Usage"), "unknown subcommand should print usage on stderr")
        }

    @Test
    fun `client without a subcommand prints usage and exits non-zero`() =
        runTest {
            val exit = runCli()

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "missing subcommand should exit non-zero")
            assertTrue(errText().contains("Usage"), "missing subcommand should print usage on stderr")
        }
}
