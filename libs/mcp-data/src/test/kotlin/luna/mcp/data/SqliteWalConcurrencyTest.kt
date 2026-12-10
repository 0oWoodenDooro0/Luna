package luna.mcp.data

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqliteWalConcurrencyTest {
    private lateinit var tempDbFile: File

    @BeforeEach
    fun setUp() {
        tempDbFile = File.createTempFile("mcp_data_wal_test_", ".db")
    }

    @AfterEach
    fun tearDown() {
        tempDbFile.delete()
        File("${tempDbFile.absolutePath}-wal").delete()
        File("${tempDbFile.absolutePath}-shm").delete()
    }

    @Test
    fun `McpDatabase connect initializes with WAL mode and 5000ms busy timeout`() =
        runTest {
            val sqlite = McpDatabase.connect(tempDbFile.absolutePath)
            sqlite.use { runtime ->
                val clientRepo = McpClientRepository(runtime)
                val webhookRepo = McpWebhookRepository(runtime)

                var journalMode = ""
                var busyTimeout = -1
                runtime.read {
                    exec("PRAGMA journal_mode;") { rs ->
                        if (rs.next()) journalMode = rs.getString(1)
                    }
                    exec("PRAGMA busy_timeout;") { rs ->
                        if (rs.next()) busyTimeout = rs.getInt(1)
                    }
                }
                assertEquals("wal", journalMode.lowercase())
                assertEquals(5000, busyTimeout)

                assertTrue(webhookRepo.getAllWebhooks().isEmpty(), "Fresh database should have no webhooks")
                assertEquals(null, clientRepo.findByClientId("non-existent"))
            }
            assertTrue(sqlite.isClosed, "SqliteRuntime should be closed after use block exits")
            assertFailsWith<IllegalStateException> {
                sqlite.read { }
            }
        }

    @Test
    fun `simulated multi-process concurrent reads and writes complete without locking errors`() =
        runBlocking {
            // Process 1 (Luna Host) independent SqliteRuntime and repositories
            McpDatabase.connect(tempDbFile.absolutePath).use { process1Sqlite ->
                val process1ClientRepo = McpClientRepository(process1Sqlite)
                val process1WebhookRepo = McpWebhookRepository(process1Sqlite)

                // Process 2 (MCP Server) independent SqliteRuntime and repositories
                McpDatabase.connect(tempDbFile.absolutePath).use { process2Sqlite ->
                    val process2ClientRepo = McpClientRepository(process2Sqlite)
                    val process2WebhookRepo = McpWebhookRepository(process2Sqlite)

                    val threadCount = 4
                    val iterationsPerThread = 10
                    val executor = Executors.newFixedThreadPool(threadCount)

                    try {
                        val tasks =
                            (0 until threadCount).map { threadIndex ->
                                Callable {
                                    runBlocking {
                                        val clientRepo = if (threadIndex % 2 == 0) process1ClientRepo else process2ClientRepo
                                        val webhookRepo = if (threadIndex % 2 == 0) process1WebhookRepo else process2WebhookRepo

                                        for (i in 0 until iterationsPerThread) {
                                            val clientId = "client-$threadIndex-$i"
                                            val userId = "user-$threadIndex-$i"
                                            val now = System.currentTimeMillis()

                                            // 1. Write client record
                                            clientRepo.createClient(
                                                McpClientRecord(
                                                    clientId = clientId,
                                                    userId = userId,
                                                    clientName = "Client $threadIndex-$i",
                                                    secretHash = "hash-$i",
                                                    secretSalt = "salt-$i",
                                                    createdAt = now,
                                                    updatedAt = now,
                                                ),
                                            )

                                            // 2. Write webhook record
                                            webhookRepo.addWebhook(
                                                McpWebhookRecord(
                                                    id = "wh-$threadIndex-$i",
                                                    clientId = clientId,
                                                    tag = "tag-$i",
                                                    guildId = "guild-1",
                                                    channelId = "channel-1",
                                                    webhookUrl = "https://discord.com/api/webhooks/$threadIndex/$i",
                                                    isAutoProvisioned = true,
                                                    createdAt = now,
                                                ),
                                            )

                                            // 3. Read back client and webhook
                                            val foundClient = clientRepo.findByClientId(clientId)
                                            checkNotNull(foundClient) { "Client $clientId should exist" }

                                            val foundWebhook = webhookRepo.findByClientAndTag(clientId, "tag-$i")
                                            checkNotNull(foundWebhook) { "Webhook $clientId:tag-$i should exist" }

                                            // 4. Update secret
                                            clientRepo.updateSecret(clientId, "new-hash-$i", "new-salt-$i", now + 10)
                                        }
                                        true
                                    }
                                }
                            }

                        val futures = executor.invokeAll(tasks)
                        for (future in futures) {
                            assertTrue(future.get(10, TimeUnit.SECONDS), "Thread execution must succeed")
                        }

                        val allWebhooks = process2WebhookRepo.getAllWebhooks()
                        assertEquals(threadCount * iterationsPerThread, allWebhooks.size)
                    } finally {
                        executor.shutdown()
                        executor.awaitTermination(5, TimeUnit.SECONDS)
                    }
                }
            }
        }
}
