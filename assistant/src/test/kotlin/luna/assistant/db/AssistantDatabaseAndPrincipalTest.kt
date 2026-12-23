package luna.assistant.db

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssistantDatabaseAndPrincipalTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `connect initializes all tables and FTS5 and fails open when vec0 is missing`() {
        val dbPath = tempDir.resolve("assistant.db").toString()
        val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = "/nonexistent/vec0.so")
        db.use {
            assertFalse(db.isVectorSearchAvailable, "Vector search should be disabled when vec0.so is missing")

            val tables =
                db.sqlite.readBlocking {
                    val conn = java.sql.DriverManager.getConnection("jdbc:sqlite:$dbPath")
                    conn.use { c ->
                        c.createStatement().use { stmt ->
                            val rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")
                            buildSet {
                                while (rs.next()) {
                                    add(rs.getString("name"))
                                }
                            }
                        }
                    }
                }

            val expectedTables =
                listOf(
                    "assistant_principals",
                    "channel_identities",
                    "assistant_messages",
                    "assistant_messages_fts",
                    "assistant_summaries",
                    "personal_memories",
                    "personal_memories_fts",
                    "mcp_bindings",
                    "assistant_scheduled_prompts",
                )
            for (expected in expectedTables) {
                assertTrue(expected in tables, "Expected table '$expected' to exist in SQLite schema, found: $tables")
            }
            assertFalse(
                "magic_link_tokens" in tables,
                "Magic Link token table must no longer be created, found: $tables",
            )
        }
    }

    @Test
    fun `resolveOrCreate provisions principal idempotently and isolates distinct identities`() =
        runTest {
            val dbPath = tempDir.resolve("principals.db").toString()
            val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = null)
            db.use {
                val repo = SqlitePrincipalRepository(db.sqlite)

                val alice1 = repo.resolveOrCreate(channel = "line", externalUserId = "U1234567890abcdef1234567890abcdef", displayName = "Alice")
                assertNotNull(UUID.fromString(alice1.id), "Principal id must be a valid UUID")

                val alice2 = repo.resolveOrCreate(channel = "line", externalUserId = "U1234567890abcdef1234567890abcdef", displayName = "Alice Updated")
                assertEquals(alice1.id, alice2.id, "Repeated resolveOrCreate for same channel/user must return same principal")

                val bob = repo.resolveOrCreate(channel = "line", externalUserId = "U9999999999abcdef1234567890abcdef", displayName = "Bob")
                assertNotEquals(alice1.id, bob.id, "Different externalUserId must get a distinct principal")

                val discordSameExternal = repo.resolveOrCreate(channel = "discord", externalUserId = "U1234567890abcdef1234567890abcdef")
                assertNotEquals(alice1.id, discordSameExternal.id, "Different channel with same externalUserId must get a distinct principal")

                val foundAlice = repo.findPrincipal(alice1.id)
                assertNotNull(foundAlice, "Expected findPrincipal to return existing principal")
                assertEquals(alice1.id, foundAlice.id)
                assertNull(repo.findPrincipal(UUID.randomUUID().toString()), "Unknown principal id must return null")

                val identities = repo.listIdentities(alice1.id)
                assertEquals(1, identities.size)
                assertEquals("line", identities.first().channel)
                assertEquals("U1234567890abcdef1234567890abcdef", identities.first().externalUserId)
                assertEquals("Alice Updated", identities.first().displayName)
                assertTrue(repo.listIdentities(UUID.randomUUID().toString()).isEmpty(), "Unknown principal must have no identities")
            }
        }

    @Test
    fun `resolveOrCreate rejects blank channel or externalUserId`() =
        runTest {
            val dbPath = tempDir.resolve("principals-invalid.db").toString()
            val db = AssistantDatabase.connect(dbPath = dbPath, vecExtensionPath = null)
            db.use {
                val repo = SqlitePrincipalRepository(db.sqlite)
                assertThrows<IllegalArgumentException> {
                    repo.resolveOrCreate(channel = "   ", externalUserId = "U123")
                }
                assertThrows<IllegalArgumentException> {
                    repo.resolveOrCreate(channel = "line", externalUserId = "")
                }
            }
        }
}
