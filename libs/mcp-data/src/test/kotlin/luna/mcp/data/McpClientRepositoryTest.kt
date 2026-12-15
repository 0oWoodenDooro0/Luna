package luna.mcp.data

import kotlinx.coroutines.test.runTest
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpClientRepositoryTest {
    private lateinit var sqlite: SqliteRuntime
    private lateinit var repository: McpClientRepository

    @BeforeEach
    fun setUp() {
        val dbName = "test_client_${UUID.randomUUID()}"
        val database = Database.connect("jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1;", driver = "org.h2.Driver")
        sqlite = SqliteRuntime.fromDatabase(database)
        repository = McpClientRepository(sqlite)
    }

    @Test
    fun `createClient inserts client and findByClientId retrieves it`() =
        runTest {
            val now = System.currentTimeMillis()
            val record =
                McpClientRecord(
                    clientId = "client-1",
                    userId = "user-1",
                    clientName = "Alice Client",
                    secretHash = "hash123",
                    secretSalt = "salt123",
                    createdAt = now,
                    updatedAt = now,
                )

            repository.createClient(record)

            val found = repository.findByClientId("client-1")
            assertNotNull(found)
            assertEquals("client-1", found.clientId)
            assertEquals("user-1", found.userId)
            assertEquals("Alice Client", found.clientName)
            assertEquals("hash123", found.secretHash)
            assertEquals("salt123", found.secretSalt)
            assertEquals(now, found.createdAt)
            assertEquals(now, found.updatedAt)
        }

    @Test
    fun `findByUserId retrieves client by user_id`() =
        runTest {
            val now = System.currentTimeMillis()
            val record =
                McpClientRecord(
                    clientId = "client-2",
                    userId = "user-unique-2",
                    clientName = "Bob Client",
                    secretHash = "hash-b",
                    secretSalt = "salt-b",
                    createdAt = now,
                    updatedAt = now,
                )

            repository.createClient(record)

            val found = repository.findByUserId("user-unique-2")
            assertNotNull(found)
            assertEquals("client-2", found.clientId)
            assertEquals("user-unique-2", found.userId)
        }

    @Test
    fun `findByClientId and findByUserId return null when not found`() =
        runTest {
            assertNull(repository.findByClientId("non-existent"))
            assertNull(repository.findByUserId("non-existent"))
        }

    @Test
    fun `inserting duplicate user_id throws unique constraint violation`() =
        runTest {
            val now = System.currentTimeMillis()
            val record1 =
                McpClientRecord(
                    clientId = "client-dup-1",
                    userId = "same-user",
                    clientName = "Client 1",
                    secretHash = "hash1",
                    secretSalt = "salt1",
                    createdAt = now,
                    updatedAt = now,
                )
            val record2 =
                McpClientRecord(
                    clientId = "client-dup-2",
                    userId = "same-user",
                    clientName = "Client 2",
                    secretHash = "hash2",
                    secretSalt = "salt2",
                    createdAt = now + 100,
                    updatedAt = now + 100,
                )

            repository.createClient(record1)

            assertFailsWith<Exception> {
                repository.createClient(record2)
            }
        }

    @Test
    fun `updateSecret updates secret credentials and timestamp`() =
        runTest {
            val now = System.currentTimeMillis()
            val record =
                McpClientRecord(
                    clientId = "client-upd",
                    userId = "user-upd",
                    clientName = "Update Client",
                    secretHash = "old-hash",
                    secretSalt = "old-salt",
                    createdAt = now,
                    updatedAt = now,
                )
            repository.createClient(record)

            val updatedTime = now + 5000
            val success = repository.updateSecret("client-upd", "new-hash", "new-salt", updatedTime)
            assertTrue(success, "updateSecret should return true for an existing client")

            val updated = repository.findByClientId("client-upd")
            assertNotNull(updated)
            assertEquals("new-hash", updated.secretHash)
            assertEquals("new-salt", updated.secretSalt)
            assertEquals(updatedTime, updated.updatedAt)
        }

    @Test
    fun `updateSecret returns false for non-existent client`() =
        runTest {
            val success = repository.updateSecret("non-existent", "new-hash", "new-salt", System.currentTimeMillis())
            assertFalse(success, "updateSecret should return false for a non-existent client")
        }

    @Test
    fun `deleteClient removes client and returns true`() =
        runTest {
            val now = System.currentTimeMillis()
            val record =
                McpClientRecord(
                    clientId = "client-del",
                    userId = "user-del",
                    clientName = "Delete Client",
                    secretHash = "hash",
                    secretSalt = "salt",
                    createdAt = now,
                    updatedAt = now,
                )
            repository.createClient(record)

            val deleted = repository.deleteClient("client-del")
            assertTrue(deleted, "deleteClient should return true for an existing client")
            assertNull(repository.findByClientId("client-del"))
        }

    @Test
    fun `deleteClient returns false for non-existent client`() =
        runTest {
            val deleted = repository.deleteClient("non-existent")
            assertFalse(deleted, "deleteClient should return false for a non-existent client")
        }

    @Test
    fun `createClient persists a 33-char LINE user id and findByUserId round-trips it`() =
        runTest {
            val lineUserId = "U0123456789abcdef0123456789abcdef"
            assertEquals(33, lineUserId.length, "LINE user id fixture must be 33 characters long")
            val now = System.currentTimeMillis()
            repository.createClient(
                McpClientRecord(
                    clientId = "client-line-33",
                    userId = lineUserId,
                    clientName = "LINE Client",
                    secretHash = "hash-line",
                    secretSalt = "salt-line",
                    createdAt = now,
                    updatedAt = now,
                ),
            )

            val found = repository.findByUserId(lineUserId)
            assertNotNull(found, "createClient should persist a 33-char LINE user id")
            assertEquals(lineUserId, found.userId, "findByUserId should round-trip the full 33-char LINE user id")
        }

    @Test
    fun `createClient persists a 36-char UUID user id and findByUserId round-trips it`() =
        runTest {
            val uuidUserId = UUID.randomUUID().toString()
            assertEquals(36, uuidUserId.length, "UUID fixture must be 36 characters long")
            val now = System.currentTimeMillis()
            repository.createClient(
                McpClientRecord(
                    clientId = "client-uuid-36",
                    userId = uuidUserId,
                    clientName = "UUID Client",
                    secretHash = "hash-uuid",
                    secretSalt = "salt-uuid",
                    createdAt = now,
                    updatedAt = now,
                ),
            )

            val found = repository.findByUserId(uuidUserId)
            assertNotNull(found, "createClient should persist a 36-char UUID user id")
            assertEquals(uuidUserId, found.userId, "findByUserId should round-trip the full 36-char UUID user id")
        }

    @Test
    fun `listAllClients returns every client ordered by createdAt`() =
        runTest {
            val base = System.currentTimeMillis()
            repository.createClient(
                McpClientRecord(
                    clientId = "client-list-b",
                    userId = "user-list-b",
                    clientName = "Second Client",
                    secretHash = "hash-b",
                    secretSalt = "salt-b",
                    createdAt = base + 100,
                    updatedAt = base + 100,
                ),
            )
            repository.createClient(
                McpClientRecord(
                    clientId = "client-list-a",
                    userId = "user-list-a",
                    clientName = "First Client",
                    secretHash = "hash-a",
                    secretSalt = "salt-a",
                    createdAt = base,
                    updatedAt = base,
                ),
            )

            val clients = repository.listAllClients()
            assertEquals(2, clients.size, "listAllClients should return every inserted client")
            assertEquals(
                listOf("client-list-a", "client-list-b"),
                clients.map { it.clientId },
                "listAllClients should order clients by createdAt ascending",
            )
        }

    @Test
    fun `listAllClients returns an empty list when no clients exist`() =
        runTest {
            val clients = repository.listAllClients()
            assertTrue(clients.isEmpty(), "listAllClients should return an empty list for a fresh database")
        }

    @Test
    fun `legacy sqlite database with varchar 32 user_id still accepts a 33-char LINE user id`() =
        runTest {
            val tempFile = File.createTempFile("mcp_legacy_user_id_", ".db")
            val sqlite = SqliteRuntime.open(dbPath = tempFile.absolutePath)
            try {
                sqlite.writeBlocking {
                    exec(
                        """
                        CREATE TABLE mcp_clients (
                            client_id VARCHAR(64) NOT NULL PRIMARY KEY,
                            user_id VARCHAR(32),
                            client_name VARCHAR(64),
                            secret_hash VARCHAR(128),
                            secret_salt VARCHAR(64),
                            created_at BIGINT NOT NULL,
                            updated_at BIGINT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    exec("CREATE UNIQUE INDEX uq_mcp_clients_user_id ON mcp_clients (user_id)")
                }
                val legacyRepository = McpClientRepository(sqlite)
                val lineUserId = "U0123456789abcdef0123456789abcdef"
                val now = System.currentTimeMillis()
                legacyRepository.createClient(
                    McpClientRecord(
                        clientId = "client-legacy",
                        userId = lineUserId,
                        clientName = "Legacy Client",
                        secretHash = "hash-legacy",
                        secretSalt = "salt-legacy",
                        createdAt = now,
                        updatedAt = now,
                    ),
                )

                val found = legacyRepository.findByUserId(lineUserId)
                assertNotNull(found, "a legacy varchar(32) database should still accept a 33-char LINE user id")
                assertEquals(lineUserId, found.userId, "legacy database should round-trip the full 33-char LINE user id")
            } finally {
                sqlite.shutdown()
                tempFile.delete()
                File("${tempFile.absolutePath}-wal").delete()
                File("${tempFile.absolutePath}-shm").delete()
            }
        }

    @Test
    fun `create factory method connects to sqlite database file`() =
        runTest {
            val tempFile = File.createTempFile("mcp_client_test_", ".db")
            try {
                val repo = McpClientRepository.create(tempFile.absolutePath)
                repo.sqlite.use {
                    val now = System.currentTimeMillis()
                    repo.createClient(
                        McpClientRecord(
                            clientId = "sqlite-c1",
                            userId = "sqlite-u1",
                            clientName = "SQLite Client",
                            secretHash = "h",
                            secretSalt = "s",
                            createdAt = now,
                            updatedAt = now,
                        ),
                    )
                    val found = repo.findByClientId("sqlite-c1")
                    assertNotNull(found)
                    assertEquals("sqlite-u1", found.userId)
                }
            } finally {
                tempFile.delete()
                File("${tempFile.absolutePath}-wal").delete()
                File("${tempFile.absolutePath}-shm").delete()
            }
        }
}
