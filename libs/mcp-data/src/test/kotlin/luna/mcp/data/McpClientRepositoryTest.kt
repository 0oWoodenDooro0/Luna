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
