package luna.chatter.memory

import org.slf4j.LoggerFactory
import java.sql.Connection

/**
 * Handles SQLite schema initialization and idempotent table-rebuild migration
 * from legacy `channel`-scoped `chatter_memories` to `guild`-scoped `chatter_memories`
 * with nullable `expires_at` support.
 */
internal object ChatterMemorySchemaMigrator {
    private val logger = LoggerFactory.getLogger(ChatterMemorySchemaMigrator::class.java)

    /**
     * Ensures `chatter_memory_cursors`, `chatter_memories`, indexes, and FTS5 triggers exist,
     * migrating legacy `channel`-scoped tables if detected.
     *
     * @return `true` if a legacy table-rebuild migration was performed.
     */
    fun initializeAndMigrateBaseSchema(conn: Connection): Boolean {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS chatter_memory_cursors (
                    channel_id TEXT PRIMARY KEY,
                    guild_id TEXT NOT NULL,
                    last_summarized_message_id TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
        }

        val existingTableSql =
            conn
                .prepareStatement(
                    "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'chatter_memories'",
                ).use { ps ->
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getString("sql") else null }
                }

        if (existingTableSql == null) {
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """
                    CREATE TABLE chatter_memories (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        guild_id TEXT NOT NULL,
                        scope TEXT NOT NULL CHECK(scope IN ('user', 'guild')),
                        target_user_id TEXT,
                        content TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL,
                        last_accessed_at INTEGER NOT NULL,
                        expires_at INTEGER,
                        importance INTEGER NOT NULL DEFAULT 3 CHECK(importance BETWEEN 1 AND 5),
                        keywords TEXT NOT NULL DEFAULT '',
                        heat_score REAL NOT NULL DEFAULT 0.0
                    );
                    """.trimIndent(),
                )
            }
            createMemoriesIndexesAndFts(conn)
            ensureUnderstandingsSchema(conn)
            ensureRelationshipsSchema(conn)
            ensureLtmFactsSchema(conn)
            return false
        }

        val columns =
            conn.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA table_info(chatter_memories)").use { rs ->
                    buildSet {
                        while (rs.next()) {
                            add(rs.getString("name"))
                        }
                    }
                }
            }

        val hasChannelId = columns.contains("channel_id")
        val hasExpiresAt = columns.contains("expires_at")
        val hasChannelCheck = existingTableSql.contains("'channel'")
        val hasImportance = columns.contains("importance")
        val hasKeywords = columns.contains("keywords")
        val hasHeatScore = columns.contains("heat_score")

        if (!hasChannelId && hasExpiresAt && !hasChannelCheck) {
            if (!hasImportance) {
                conn.createStatement().use { stmt ->
                    stmt.execute(
                        "ALTER TABLE chatter_memories ADD COLUMN importance INTEGER NOT NULL DEFAULT 3 CHECK(importance BETWEEN 1 AND 5);",
                    )
                }
            }
            if (!hasKeywords) {
                conn.createStatement().use { stmt ->
                    stmt.execute("ALTER TABLE chatter_memories ADD COLUMN keywords TEXT NOT NULL DEFAULT '';")
                }
            }
            if (!hasHeatScore) {
                conn.createStatement().use { stmt ->
                    stmt.execute("ALTER TABLE chatter_memories ADD COLUMN heat_score REAL NOT NULL DEFAULT 0.0;")
                }
            }
            createMemoriesIndexesAndFts(conn)
            ensureUnderstandingsSchema(conn)
            ensureRelationshipsSchema(conn)
            ensureLtmFactsSchema(conn)
            return false
        }

        logger.info(
            "Migrating chatter_memories schema to guild scope with expires_at, importance, keywords, heat_score " +
                "(hasChannelId={}, hasExpiresAt={}, hasChannelCheck={}, hasImportance={}, hasKeywords={}, hasHeatScore={})",
            hasChannelId,
            hasExpiresAt,
            hasChannelCheck,
            hasImportance,
            hasKeywords,
            hasHeatScore,
        )

        val expiresSelectExpr = if (hasExpiresAt) "expires_at" else "NULL"
        val importanceSelectExpr = if (hasImportance) "importance" else "3"
        val keywordsSelectExpr = if (hasKeywords) "keywords" else "''"
        val heatScoreSelectExpr = if (hasHeatScore) "heat_score" else "0.0"
        conn.createStatement().use { stmt ->
            stmt.execute("DROP TRIGGER IF EXISTS chatter_memories_ai;")
            stmt.execute("DROP TRIGGER IF EXISTS chatter_memories_ad;")
            stmt.execute("DROP TRIGGER IF EXISTS chatter_memories_au;")
            stmt.execute("DROP INDEX IF EXISTS idx_chatter_memories_guild_user;")
            stmt.execute("DROP INDEX IF EXISTS idx_chatter_memories_guild_channel;")
            stmt.execute("DROP INDEX IF EXISTS idx_chatter_memories_guild_scope;")
            stmt.execute("DROP INDEX IF EXISTS idx_chatter_memories_expires_at;")
            stmt.execute("DROP INDEX IF EXISTS idx_chatter_memories_hot;")
            stmt.execute(
                """
                CREATE TABLE chatter_memories_new (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    guild_id TEXT NOT NULL,
                    scope TEXT NOT NULL CHECK(scope IN ('user', 'guild')),
                    target_user_id TEXT,
                    content TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    last_accessed_at INTEGER NOT NULL,
                    expires_at INTEGER,
                    importance INTEGER NOT NULL DEFAULT 3 CHECK(importance BETWEEN 1 AND 5),
                    keywords TEXT NOT NULL DEFAULT '',
                    heat_score REAL NOT NULL DEFAULT 0.0
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                INSERT INTO chatter_memories_new(
                    id, guild_id, scope, target_user_id, content, created_at, updated_at, last_accessed_at, expires_at, importance, keywords, heat_score
                )
                SELECT
                    id,
                    guild_id,
                    CASE WHEN scope = 'channel' THEN 'guild' ELSE scope END,
                    CASE WHEN scope = 'channel' THEN NULL ELSE target_user_id END,
                    content,
                    created_at,
                    updated_at,
                    last_accessed_at,
                    $expiresSelectExpr,
                    $importanceSelectExpr,
                    $keywordsSelectExpr,
                    $heatScoreSelectExpr
                FROM chatter_memories;
                """.trimIndent(),
            )
            stmt.execute("DROP TABLE chatter_memories;")
            stmt.execute("ALTER TABLE chatter_memories_new RENAME TO chatter_memories;")
        }

        createMemoriesIndexesAndFts(conn)
        ensureUnderstandingsSchema(conn)
        ensureRelationshipsSchema(conn)
        ensureLtmFactsSchema(conn)
        conn.createStatement().use { stmt ->
            stmt.execute("INSERT INTO chatter_memories_fts(chatter_memories_fts) VALUES('rebuild');")
        }
        return true
    }

    private fun ensureUnderstandingsSchema(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS chatter_understandings (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    guild_id TEXT NOT NULL,
                    scope TEXT NOT NULL CHECK(scope IN ('user', 'guild')),
                    target_user_id TEXT,
                    subject TEXT NOT NULL,
                    content TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    last_accessed_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_chatter_understandings_guild_user
                    ON chatter_understandings(guild_id, scope, target_user_id, updated_at, last_accessed_at);
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_chatter_understandings_guild_scope
                    ON chatter_understandings(guild_id, scope, updated_at, last_accessed_at);
                """.trimIndent(),
            )
        }
    }

    private fun ensureRelationshipsSchema(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS chatter_relationships (
                    guild_id TEXT NOT NULL,
                    user_id TEXT NOT NULL,
                    affinity_score INTEGER NOT NULL DEFAULT 0,
                    tone_style TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    last_interaction_at INTEGER NOT NULL,
                    PRIMARY KEY (guild_id, user_id)
                );
                """.trimIndent(),
            )
        }
    }

    private fun ensureLtmFactsSchema(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS ltm_facts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    guild_id TEXT NOT NULL,
                    scope TEXT NOT NULL CHECK(scope IN ('user', 'guild')),
                    target_user_id TEXT,
                    content TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    last_accessed_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_ltm_facts_guild_user
                    ON ltm_facts(guild_id, scope, target_user_id, updated_at, last_accessed_at);
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_ltm_facts_guild_scope
                    ON ltm_facts(guild_id, scope, updated_at, last_accessed_at);
                """.trimIndent(),
            )
        }
    }

    private val VECTOR_DIMENSION_REGEX = Regex("""float\[(\d+)]""")

    fun initializeVectorSchemaFailOpen(
        conn: Connection,
        embeddingDimension: Int,
        logger: org.slf4j.Logger,
    ): Boolean {
        val vecAvailable =
            runCatching {
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT vec_version();").use { rs -> rs.next() }
                }
                true
            }.getOrElse { error ->
                logger.warn(
                    "sqlite-vec is unavailable on this SQLite connection; SqliteChatterMemoryStore running in lexical FTS5/LIKE fallback mode: {}",
                    error.message,
                )
                false
            }
        if (!vecAvailable) return false

        val existingVecSql =
            conn
                .prepareStatement(
                    "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'chatter_memories_vec'",
                ).use { ps ->
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getString("sql") else null }
                }
        if (existingVecSql != null && !isVectorDimensionCompatible(existingVecSql, embeddingDimension, logger)) {
            return false
        }

        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS chatter_memories_vec USING vec0(
                    memory_id INTEGER PRIMARY KEY,
                    embedding float[$embeddingDimension] distance_metric=cosine
                );
                """.trimIndent(),
            )
        }
        return true
    }

    fun isVectorDimensionCompatible(
        existingTableSql: String,
        expectedDimension: Int,
        logger: org.slf4j.Logger,
    ): Boolean {
        val match = VECTOR_DIMENSION_REGEX.find(existingTableSql) ?: return true
        val existingDimension = match.groupValues[1].toIntOrNull() ?: return true
        if (existingDimension != expectedDimension) {
            logger.warn(
                "chatter_memories_vec embedding dimension mismatch (expected {}, found {}); degrading to lexical FTS5/LIKE fallback mode",
                expectedDimension,
                existingDimension,
            )
            return false
        }
        return true
    }

    private fun createMemoriesIndexesAndFts(conn: Connection) {
        val ftsColumns =
            conn.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA table_info(chatter_memories_fts)").use { rs ->
                    buildSet {
                        while (rs.next()) add(rs.getString("name"))
                    }
                }
            }
        val ftsNeedsRebuild = ftsColumns.isNotEmpty() && !ftsColumns.contains("keywords")

        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_chatter_memories_guild_user
                    ON chatter_memories(guild_id, scope, target_user_id, updated_at, last_accessed_at);
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_chatter_memories_guild_scope
                    ON chatter_memories(guild_id, scope, updated_at, last_accessed_at);
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_chatter_memories_expires_at
                    ON chatter_memories(expires_at)
                    WHERE expires_at IS NOT NULL;
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_chatter_memories_hot
                    ON chatter_memories(heat_score DESC, updated_at DESC, id DESC)
                    WHERE heat_score > 0.0;
                """.trimIndent(),
            )
            if (ftsNeedsRebuild) {
                stmt.execute("DROP TRIGGER IF EXISTS chatter_memories_ai;")
                stmt.execute("DROP TRIGGER IF EXISTS chatter_memories_ad;")
                stmt.execute("DROP TRIGGER IF EXISTS chatter_memories_au;")
                stmt.execute("DROP TABLE IF EXISTS chatter_memories_fts;")
            }
            stmt.execute(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS chatter_memories_fts USING fts5(
                    content,
                    keywords,
                    content='chatter_memories',
                    content_rowid='id',
                    tokenize='trigram'
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TRIGGER IF NOT EXISTS chatter_memories_ai AFTER INSERT ON chatter_memories BEGIN
                    INSERT INTO chatter_memories_fts(rowid, content, keywords) VALUES (new.id, new.content, new.keywords);
                END;
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TRIGGER IF NOT EXISTS chatter_memories_ad AFTER DELETE ON chatter_memories BEGIN
                    INSERT INTO chatter_memories_fts(chatter_memories_fts, rowid, content, keywords)
                    VALUES('delete', old.id, old.content, old.keywords);
                END;
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TRIGGER IF NOT EXISTS chatter_memories_au AFTER UPDATE ON chatter_memories BEGIN
                    INSERT INTO chatter_memories_fts(chatter_memories_fts, rowid, content, keywords)
                    VALUES('delete', old.id, old.content, old.keywords);
                    INSERT INTO chatter_memories_fts(rowid, content, keywords) VALUES (new.id, new.content, new.keywords);
                END;
                """.trimIndent(),
            )
            if (ftsNeedsRebuild) {
                stmt.execute("INSERT INTO chatter_memories_fts(chatter_memories_fts) VALUES('rebuild');")
            }
        }
    }
}
