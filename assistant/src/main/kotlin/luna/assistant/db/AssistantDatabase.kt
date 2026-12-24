package luna.assistant.db

import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.sql.Connection

/**
 * SQLite WAL database lifecycle and schema initializer for the Personal Assistant module.
 */
class AssistantDatabase(
    val sqlite: SqliteRuntime,
    val isVectorSearchAvailable: Boolean,
) : Closeable {
    override fun close() {
        sqlite.close()
    }

    companion object {
        const val DEFAULT_EMBEDDING_DIMENSIONS = 768
        private val logger = LoggerFactory.getLogger(AssistantDatabase::class.java)

        /**
         * Opens [SqliteRuntime] at [dbPath] (optionally loading `sqlite-vec` from [vecExtensionPath])
         * and initializes all assistant tables, FTS5 indexes, and fail-open `vec0` vector storage.
         */
        fun connect(
            dbPath: String = ".data/assistant.db",
            vecExtensionPath: String? = null,
            embeddingDimensions: Int = DEFAULT_EMBEDDING_DIMENSIONS,
        ): AssistantDatabase {
            val sqlite = SqliteRuntime.open(dbPath = dbPath, vecExtensionPath = vecExtensionPath)
            return try {
                val vecAvailable = initSchema(sqlite, embeddingDimensions)
                AssistantDatabase(sqlite = sqlite, isVectorSearchAvailable = vecAvailable)
            } catch (t: Throwable) {
                runCatching { sqlite.close() }
                throw t
            }
        }

        /**
         * Creates missing relational tables, FTS5 virtual tables, and fail-open `personal_memories_vec`.
         * Returns `true` if `sqlite-vec` virtual table initialization succeeded, `false` otherwise.
         */
        fun initSchema(
            sqlite: SqliteRuntime,
            embeddingDimensions: Int = DEFAULT_EMBEDDING_DIMENSIONS,
        ): Boolean =
            sqlite.writeBlocking {
                migrateScheduledPromptsColumns(jdbcConnection())

                @Suppress("DEPRECATION")
                SchemaUtils.createMissingTablesAndColumns(
                    AssistantPrincipalsTable,
                    ChannelIdentitiesTable,
                    AssistantMessagesTable,
                    AssistantSummariesTable,
                    PersonalMemoriesTable,
                    McpBindingsTable,
                    AssistantScheduledPromptsTable,
                )

                val stmt = jdbcConnection().createStatement()
                stmt.use { s ->
                    s.execute(
                        """
                        CREATE VIRTUAL TABLE IF NOT EXISTS assistant_messages_fts USING fts5(
                            message_id UNINDEXED,
                            assistant_user_id UNINDEXED,
                            content,
                            tokenize='unicode61'
                        )
                        """.trimIndent(),
                    )
                    s.execute(
                        """
                        CREATE VIRTUAL TABLE IF NOT EXISTS personal_memories_fts USING fts5(
                            memory_id UNINDEXED,
                            assistant_user_id UNINDEXED,
                            category UNINDEXED,
                            content,
                            tokenize='unicode61'
                        )
                        """.trimIndent(),
                    )
                }

                runCatching {
                    jdbcConnection().createStatement().use { s ->
                        s.execute(
                            """
                            CREATE VIRTUAL TABLE IF NOT EXISTS personal_memories_vec USING vec0(
                                memory_id TEXT PRIMARY KEY,
                                assistant_user_id TEXT,
                                embedding float[$embeddingDimensions]
                            )
                            """.trimIndent(),
                        )
                    }
                    true
                }.onFailure { error ->
                    logger.warn(
                        "status=DEGRADED sqlite-vec (vec0) unavailable; vector retrieval disabled and failing open to FTS5: {}",
                        error.message,
                    )
                }.getOrDefault(false)
            }

        private fun migrateScheduledPromptsColumns(conn: Connection) {
            val existingColumns =
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA table_info(assistant_scheduled_prompts)").use { rs ->
                        buildSet {
                            while (rs.next()) {
                                add(rs.getString("name"))
                            }
                        }
                    }
                }
            if (existingColumns.isEmpty()) return
            conn.createStatement().use { stmt ->
                if ("execution_mode" !in existingColumns) {
                    stmt.execute(
                        "ALTER TABLE assistant_scheduled_prompts ADD COLUMN execution_mode VARCHAR(16) NOT NULL DEFAULT 'PROMPT'",
                    )
                }
                if ("pipeline_json" !in existingColumns) {
                    stmt.execute("ALTER TABLE assistant_scheduled_prompts ADD COLUMN pipeline_json TEXT")
                }
            }
        }
    }
}
