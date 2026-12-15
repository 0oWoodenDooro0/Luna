package luna.assistant.memory

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import luna.gemini.GeminiEmbeddingClient
import luna.gemini.GeminiInteractionTool
import org.slf4j.LoggerFactory

/**
 * Outcome of one [AssistantMemoryToolHandler] tool execution.
 */
sealed interface MemoryToolResult {
    data class Success(
        val payload: JsonObject,
    ) : MemoryToolResult

    data class Failure(
        val message: String,
    ) : MemoryToolResult
}

/**
 * Gemini function-tool surface for `Personal Memory` and transcript search: `memory_save`,
 * `memory_search`, `memory_forget`, and `history_search`. Every execution is strictly scoped
 * to the active [Assistant Principal] (`assistantUserId`); no tool can read or mutate another
 * principal's data. Embedding degradation fails open: saves and searches proceed without
 * vector recall, logged with `WARN` `status=DEGRADED`.
 */
class AssistantMemoryToolHandler(
    private val memoryStore: PersonalMemoryStore,
    private val conversationRepository: ConversationRepository,
    private val embeddingClient: GeminiEmbeddingClient? = null,
) {
    /** Gemini [GeminiInteractionTool] declarations for the four memory tools. */
    fun toolDeclarations(): List<GeminiInteractionTool> =
        listOf(
            GeminiInteractionTool.function(
                name = TOOL_MEMORY_SAVE,
                description =
                    "Save a durable fact about the user (preference, plan, name, date, " +
                        "commitment) to Personal Memory for future conversations.",
                parameters =
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "category",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "Short fact category, e.g. preference, fact, plan.")
                                    },
                                )
                                put(
                                    "content",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "The durable fact, stated concisely in third person.")
                                    },
                                )
                                put(
                                    "importance",
                                    buildJsonObject {
                                        put("type", "integer")
                                        put("description", "Relevance 1-10 (default 5).")
                                    },
                                )
                            },
                        )
                        put(
                            "required",
                            buildJsonArray {
                                add(JsonPrimitive("category"))
                                add(JsonPrimitive("content"))
                            },
                        )
                    },
            ),
            GeminiInteractionTool.function(
                name = TOOL_MEMORY_SEARCH,
                description =
                    "Search the user's Personal Memory for durable facts relevant to a query. " +
                        "Use before answering questions about the user's preferences, history, or plans.",
                parameters =
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "query",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "Natural-language search query.")
                                    },
                                )
                                put(
                                    "limit",
                                    buildJsonObject {
                                        put("type", "integer")
                                        put("description", "Maximum results (default 10, max 50).")
                                    },
                                )
                            },
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("query")) })
                    },
            ),
            GeminiInteractionTool.function(
                name = TOOL_MEMORY_FORGET,
                description =
                    "Soft-delete one Personal Memory fact by id (as returned by memory_save or " +
                        "memory_search). The fact stops being recalled but is retained for audit.",
                parameters =
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "memory_id",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "Id of the memory to forget.")
                                    },
                                )
                            },
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("memory_id")) })
                    },
            ),
            GeminiInteractionTool.function(
                name = TOOL_HISTORY_SEARCH,
                description =
                    "Full-text search the user's past conversation transcript. Use to recall what " +
                        "was said earlier when Personal Memory does not cover it.",
                parameters =
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "query",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "Search terms; FTS5 MATCH semantics with LIKE fallback.")
                                    },
                                )
                                put(
                                    "limit",
                                    buildJsonObject {
                                        put("type", "integer")
                                        put("description", "Maximum results (default 10, max 50).")
                                    },
                                )
                            },
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("query")) })
                    },
            ),
        )

    /**
     * Executes one declared tool strictly scoped to [assistantUserId]. Blank principals and
     * unknown tool names fail with [MemoryToolResult.Failure]; storage degradation also fails
     * open as a [MemoryToolResult.Failure] with a `WARN` `status=DEGRADED` log.
     */
    suspend fun execute(
        toolName: String,
        arguments: JsonObject,
        assistantUserId: String,
    ): MemoryToolResult {
        val userId = assistantUserId.trim()
        if (userId.isEmpty()) {
            return MemoryToolResult.Failure("assistantUserId must not be blank")
        }
        return when (toolName.trim()) {
            TOOL_MEMORY_SAVE -> memorySave(arguments, userId)
            TOOL_MEMORY_SEARCH -> memorySearch(arguments, userId)
            TOOL_MEMORY_FORGET -> memoryForget(arguments, userId)
            TOOL_HISTORY_SEARCH -> historySearch(arguments, userId)
            else -> MemoryToolResult.Failure("unknown tool '$toolName'")
        }
    }

    private suspend fun memorySave(
        arguments: JsonObject,
        userId: String,
    ): MemoryToolResult {
        val category = arguments.stringArg("category")
        val content = arguments.stringArg("content")
        if (category == null || content == null) {
            return MemoryToolResult.Failure("memory_save requires non-blank 'category' and 'content'")
        }
        val importance = arguments.intArg("importance", DEFAULT_IMPORTANCE).coerceIn(MIN_IMPORTANCE, MAX_IMPORTANCE)
        val embedding = embedDocument(content)
        return runCatching {
            memoryStore.saveMemory(
                assistantUserId = userId,
                draft =
                    PersonalMemoryDraft(
                        category = category,
                        content = content,
                        source = TOOL_SOURCE,
                        importance = importance,
                    ),
                embedding = embedding,
            )
        }.onFailure { error ->
            logger.warn("status=DEGRADED memory_save failed for principal {}: {}", userId, error.message)
        }.fold(
            onSuccess = { record ->
                MemoryToolResult.Success(
                    buildJsonObject {
                        put("id", record.id)
                        put("category", record.category)
                        put("content", record.content)
                        put("importance", record.importance)
                    },
                )
            },
            onFailure = { error -> MemoryToolResult.Failure("memory_save failed: ${error.message}") },
        )
    }

    private suspend fun memorySearch(
        arguments: JsonObject,
        userId: String,
    ): MemoryToolResult {
        val query = arguments.stringArg("query") ?: return MemoryToolResult.Failure("memory_search requires non-blank 'query'")
        val limit = arguments.intArg("limit", DEFAULT_RESULT_LIMIT).coerceIn(1, MAX_RESULT_LIMIT)
        val embedding = embedQuery(query)
        return runCatching { memoryStore.searchMemories(userId, query, limit, embedding) }
            .onFailure { error ->
                logger.warn("status=DEGRADED memory_search failed for principal {}: {}", userId, error.message)
            }.fold(
                onSuccess = { hits ->
                    MemoryToolResult.Success(
                        buildJsonObject {
                            put(
                                "hits",
                                buildJsonArray {
                                    for (hit in hits) {
                                        add(
                                            buildJsonObject {
                                                put("id", hit.memory.id)
                                                put("category", hit.memory.category)
                                                put("content", hit.memory.content)
                                                put("importance", hit.memory.importance)
                                                put("score", hit.score)
                                            },
                                        )
                                    }
                                },
                            )
                        },
                    )
                },
                onFailure = { error -> MemoryToolResult.Failure("memory_search failed: ${error.message}") },
            )
    }

    private suspend fun memoryForget(
        arguments: JsonObject,
        userId: String,
    ): MemoryToolResult {
        val memoryId = arguments.stringArg("memory_id") ?: return MemoryToolResult.Failure("memory_forget requires non-blank 'memory_id'")
        return runCatching { memoryStore.forgetMemory(userId, memoryId) }
            .onFailure { error ->
                logger.warn("status=DEGRADED memory_forget failed for principal {}: {}", userId, error.message)
            }.fold(
                onSuccess = { forgotten ->
                    MemoryToolResult.Success(
                        buildJsonObject {
                            put("memory_id", memoryId)
                            put("forgotten", forgotten)
                        },
                    )
                },
                onFailure = { error -> MemoryToolResult.Failure("memory_forget failed: ${error.message}") },
            )
    }

    private suspend fun historySearch(
        arguments: JsonObject,
        userId: String,
    ): MemoryToolResult {
        val query = arguments.stringArg("query") ?: return MemoryToolResult.Failure("history_search requires non-blank 'query'")
        val limit = arguments.intArg("limit", DEFAULT_RESULT_LIMIT).coerceIn(1, MAX_RESULT_LIMIT)
        return runCatching { conversationRepository.searchHistory(userId, query, limit) }
            .onFailure { error ->
                logger.warn("status=DEGRADED history_search failed for principal {}: {}", userId, error.message)
            }.fold(
                onSuccess = { records ->
                    MemoryToolResult.Success(
                        buildJsonObject {
                            put(
                                "messages",
                                buildJsonArray {
                                    for (record in records) {
                                        add(
                                            buildJsonObject {
                                                put("id", record.id)
                                                put("role", record.role.wireName)
                                                put("content", record.content)
                                                put("createdAt", record.createdAt)
                                            },
                                        )
                                    }
                                },
                            )
                        },
                    )
                },
                onFailure = { error -> MemoryToolResult.Failure("history_search failed: ${error.message}") },
            )
    }

    private suspend fun embedDocument(content: String): FloatArray? {
        val client = embeddingClient ?: return null
        return runCatching { client.embedDocuments(listOf(content)).firstOrNull() }
            .onFailure { error ->
                logger.warn("status=DEGRADED document embedding failed; saving without vector: {}", error.message)
            }.getOrNull()
    }

    private suspend fun embedQuery(query: String): FloatArray? {
        val client = embeddingClient ?: return null
        return runCatching { client.embedQuery(query) }
            .onFailure { error ->
                logger.warn("status=DEGRADED query embedding failed; searching without vector recall: {}", error.message)
            }.getOrNull()
    }

    private fun JsonObject.stringArg(name: String): String? = (this[name] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.intArg(
        name: String,
        default: Int,
    ): Int = (this[name] as? JsonPrimitive)?.intOrNull ?: default

    companion object {
        const val TOOL_MEMORY_SAVE = "memory_save"
        const val TOOL_MEMORY_SEARCH = "memory_search"
        const val TOOL_MEMORY_FORGET = "memory_forget"
        const val TOOL_HISTORY_SEARCH = "history_search"

        /** Source marker for facts saved through the tool surface. */
        const val TOOL_SOURCE = "tool"

        const val DEFAULT_RESULT_LIMIT = 10
        const val MAX_RESULT_LIMIT = 50
        private const val DEFAULT_IMPORTANCE = 5
        private const val MIN_IMPORTANCE = 1
        private const val MAX_IMPORTANCE = 10

        private val logger = LoggerFactory.getLogger(AssistantMemoryToolHandler::class.java)
    }
}
