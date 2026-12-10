package luna.core

import kotlinx.coroutines.runBlocking
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class UserStorageTest {
    @TempDir
    lateinit var tempDir: Path

    private fun createH2Runtime(): SqliteRuntime =
        SqliteRuntime.fromDatabase(
            Database.connect(
                "jdbc:h2:mem:user_storage_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
                driver = "org.h2.Driver",
            ),
        )

    @Test
    fun `register, authenticate, findById, and upsertDiscordUser persist through SqliteRuntime`(): Unit =
        runBlocking {
            val storage = UserStorage(createH2Runtime())

            val registered = storage.register("  alice  ", "secret123")
            assertEquals("alice", registered.username)

            val authenticated = storage.authenticate("alice", "secret123")
            assertNotNull(authenticated)
            assertEquals(registered.id, authenticated.id)

            assertNull(storage.authenticate("alice", "wrong-password"))
            assertNull(storage.authenticate("unknown-user", "secret123"))

            val found = storage.findById(registered.id)
            assertNotNull(found)
            assertEquals("alice", found.username)
            assertNull(storage.findById("nonexistent-id"))

            val discordUser1 = storage.upsertDiscordUser("discord-42", "AliceDiscord")
            assertEquals("discord-42", discordUser1.id)
            assertEquals("AliceDiscord", discordUser1.username)
            assertEquals("DISCORD_OAUTH2", discordUser1.passwordHash)

            val discordUser2 = storage.upsertDiscordUser("discord-42", "RenamedIgnored")
            assertEquals("discord-42", discordUser2.id)
            assertEquals("AliceDiscord", discordUser2.username)
        }

    @Test
    fun `register rejects short username, short password, and duplicate usernames`(): Unit =
        runBlocking {
            val storage = UserStorage(createH2Runtime())

            assertFailsWith<IllegalArgumentException> {
                storage.register("ab", "secret123")
            }
            assertFailsWith<IllegalArgumentException> {
                storage.register("valid_user", "12345")
            }

            storage.register("valid_user", "secret123")
            assertFailsWith<IllegalArgumentException> {
                storage.register("valid_user", "another123")
            }
        }

    @Test
    fun `AuthService delegates suspend auth operations over file-backed SQLite WAL runtime and rejects after shutdown`(): Unit =
        runBlocking {
            val dbPath = tempDir.resolve("user-storage.db").toString()
            SqliteRuntime.open(dbPath = dbPath, maxReaders = 2).use { runtime ->
                val storage = UserStorage(runtime)
                val authService = AuthService(storage)

                val session = authService.register("wal_user", "password123")
                assertEquals("wal_user", session.username)

                val loginSession = authService.authenticate("wal_user", "password123")
                assertNotNull(loginSession)
                assertEquals(session.userId, loginSession.userId)

                val user = authService.findById(session.userId)
                assertNotNull(user)
                assertEquals("wal_user", user.username)

                runtime.shutdown()

                assertFailsWith<IllegalStateException> {
                    storage.findById(session.userId)
                }
                assertFailsWith<IllegalStateException> {
                    storage.register("after_close", "password123")
                }
            }
        }
}
