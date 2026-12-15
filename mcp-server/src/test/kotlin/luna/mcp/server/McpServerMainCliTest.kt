package luna.mcp.server

import kotlinx.coroutines.runBlocking
import luna.mcp.data.McpClientRepository
import luna.mcp.data.McpDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.UUID
import kotlin.io.path.deleteExisting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpServerMainCliTest {
    private fun createTempDbPath(): Path = Files.createTempDirectory("mcp_main_cli_${UUID.randomUUID()}").resolve("mcp.db")

    private fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        Files
            .walk(root)
            .sorted(Comparator.reverseOrder<Path>())
            .forEach { runCatching { it.deleteExisting() } }
    }

    @Test
    fun `runClientCli create list and revoke round-trip through a real sqlite database`() {
        val dbPath = createTempDbPath()
        val lineUserId = "U0123456789abcdef0123456789abcdef"
        try {
            val createExit =
                McpServerMain.runClientCli(
                    arrayOf("client", "create", "--user-id", lineUserId, "--name", "CLI Client"),
                    dbPath.toString(),
                )
            assertEquals(McpClientCli.EXIT_SUCCESS, createExit, "runClientCli create should exit 0 on success")

            val listExit = McpServerMain.runClientCli(arrayOf("client", "list"), dbPath.toString())
            assertEquals(McpClientCli.EXIT_SUCCESS, listExit, "runClientCli list should exit 0 on success")

            val verificationSqlite = McpDatabase.connect(dbPath.toString())
            val verificationRepository = McpClientRepository(verificationSqlite)
            val record = runBlocking { verificationRepository.findByUserId(lineUserId) }
            assertNotNull(record, "runClientCli create should persist the client in the sqlite database")
            runBlocking { verificationRepository.sqlite.shutdown() }

            val revokeExit =
                McpServerMain.runClientCli(
                    arrayOf("client", "revoke", "--client-id", record.clientId),
                    dbPath.toString(),
                )
            assertEquals(McpClientCli.EXIT_SUCCESS, revokeExit, "runClientCli revoke should exit 0 on success")

            val afterSqlite = McpDatabase.connect(dbPath.toString())
            val afterRepository = McpClientRepository(afterSqlite)
            val after = runBlocking { afterRepository.findByClientId(record.clientId) }
            assertNull(after, "runClientCli revoke should delete the client record")
            runBlocking { afterRepository.sqlite.shutdown() }
        } finally {
            deleteRecursively(dbPath.parent)
        }
    }

    @Test
    fun `runClientCli reset secret on an unknown client exits non-zero`() {
        val dbPath = createTempDbPath()
        try {
            val exit = McpServerMain.runClientCli(arrayOf("client", "reset-secret", "--client-id", "missing-client"), dbPath.toString())

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "runClientCli reset-secret on an unknown client should exit non-zero")
        } finally {
            deleteRecursively(dbPath.parent)
        }
    }

    @Test
    fun `runClientCli without a subcommand exits non-zero`() {
        val dbPath = createTempDbPath()
        try {
            val exit = McpServerMain.runClientCli(arrayOf("client"), dbPath.toString())

            assertTrue(exit != McpClientCli.EXIT_SUCCESS, "runClientCli without a subcommand should exit non-zero")
        } finally {
            deleteRecursively(dbPath.parent)
        }
    }
}
