package luna.assistant.memory

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import luna.assistant.db.AssistantDatabase
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AssistantMemoryToolHandlerTest {
    private lateinit var tempDir: Path
    private lateinit var db: AssistantDatabase

    @BeforeTest
    fun setUp() {
        tempDir =
            java.nio.file.Files
                .createTempDirectory("luna-memory-tool-test")
                .createDirectories()
        db = AssistantDatabase.connect(dbPath = tempDir.resolve("assistant.db").toString())
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    private fun memoryStore(): SqlitePersonalMemoryStore = SqlitePersonalMemoryStore(db)

    private fun handler(): AssistantMemoryToolHandler =
        AssistantMemoryToolHandler(
            memoryStore = memoryStore(),
            conversationRepository = SqliteConversationRepository(db.sqlite),
        )

    private fun unquoteId(id: String): String = id.trim('"')

    @Test
    fun `declarations expose the four memory tools`() {
        val declarations = handler().toolDeclarations()

        val names = declarations.map { it.name }.toSet()
        assertEquals(
            setOf("memory_save", "memory_search", "memory_forget", "history_search"),
            names,
            "the handler should declare exactly the four memory tools",
        )
        assertTrue(
            declarations.all { !it.description.isNullOrBlank() },
            "each declaration should carry a description",
        )
    }

    @Test
    fun `memory_save persists a fact scoped to the active principal`() =
        runTest {
            val store = memoryStore()
            val handler = handler()

            val result =
                handler.execute(
                    toolName = "memory_save",
                    arguments =
                        buildJsonObject {
                            put("category", "preference")
                            put("content", "Prefers aisle seats on flights")
                            put("importance", 8)
                        },
                    assistantUserId = USER,
                )

            val success = result as MemoryToolResult.Success
            val saved = store.listMemories(USER)
            assertEquals(1, saved.size, "the fact should be persisted for the active principal")
            assertEquals("preference", saved.first().category, "category should round-trip")
            assertEquals(8, saved.first().importance, "importance should round-trip")
            assertEquals(
                unquoteId(success.payload["id"]?.toString() ?: ""),
                saved.first().id,
                "payload id should match the stored id",
            )
        }

    @Test
    fun `memory_search finds saved facts`() =
        runTest {
            val handler = handler()
            handler.execute(
                toolName = "memory_save",
                arguments =
                    buildJsonObject {
                        put("category", "fact")
                        put("content", "User adopted a corgi named Biscuit")
                    },
                assistantUserId = USER,
            )

            val result =
                handler.execute(
                    toolName = "memory_search",
                    arguments = buildJsonObject { put("query", "corgi") },
                    assistantUserId = USER,
                )

            val success = result as MemoryToolResult.Success
            val hits = success.payload["hits"] as? JsonArray
            assertEquals(1, hits?.size, "the corgi fact should be found")
        }

    @Test
    fun `memory_forget soft-deletes a fact`() =
        runTest {
            val store = memoryStore()
            val handler = handler()
            val save =
                handler.execute(
                    toolName = "memory_save",
                    arguments =
                        buildJsonObject {
                            put("category", "fact")
                            put("content", "Temporary fact")
                        },
                    assistantUserId = USER,
                ) as MemoryToolResult.Success
            val memoryId = unquoteId(save.payload["id"]?.toString() ?: "")

            val result =
                handler.execute(
                    toolName = "memory_forget",
                    arguments = buildJsonObject { put("memory_id", memoryId) },
                    assistantUserId = USER,
                )

            val success = result as MemoryToolResult.Success
            assertEquals(true, (success.payload["forgotten"] as? JsonPrimitive)?.boolean, "forget should report success")
            assertEquals(0, store.listMemories(USER).size, "the fact should be gone")
        }

    @Test
    fun `history_search finds persisted transcript turns`() =
        runTest {
            val repository = SqliteConversationRepository(db.sqlite)
            repository.appendMessage(
                USER,
                ConversationTurnDraft(
                    channel = "test",
                    role = MessageRole.USER,
                    content = "Book a table at Luigi's tonight",
                    sessionId = "session-1",
                ),
            )
            val handler = handler()

            val result =
                handler.execute(
                    toolName = "history_search",
                    arguments = buildJsonObject { put("query", "Luigi") },
                    assistantUserId = USER,
                )

            val success = result as MemoryToolResult.Success
            val messages = success.payload["messages"] as? JsonArray
            assertEquals(1, messages?.size, "the Luigi turn should be found")
        }

    @Test
    fun `tools reject blank principals and unknown tool names`() =
        runTest {
            val handler = handler()

            val blankPrincipal =
                handler.execute(
                    toolName = "memory_search",
                    arguments = buildJsonObject { put("query", "x") },
                    assistantUserId = "  ",
                )
            assertTrue(blankPrincipal is MemoryToolResult.Failure, "blank principals should be rejected")

            val unknown =
                handler.execute(
                    toolName = "teleport",
                    arguments = buildJsonObject {},
                    assistantUserId = USER,
                )
            assertTrue(unknown is MemoryToolResult.Failure, "unknown tool names should be rejected")
        }

    @Test
    fun `memory_save rejects missing content`() =
        runTest {
            val handler = handler()

            val result =
                handler.execute(
                    toolName = "memory_save",
                    arguments = buildJsonObject { put("category", "preference") },
                    assistantUserId = USER,
                )

            assertTrue(result is MemoryToolResult.Failure, "memory_save without content should fail")
        }

    private companion object {
        const val USER = "user-memory-tool"
    }
}
