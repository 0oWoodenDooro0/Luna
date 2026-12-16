package luna.gmail

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.SchemaUtils

/** Per-owner Gmail account binding store: exactly one row per `owner_id`, overwritten on re-bind. */
internal object GmailAccountsTable : Table("gmail_accounts") {
    val ownerId = varchar("owner_id", 128)
    val email = varchar("email", 320)
    val encryptedRefreshToken = text("encrypted_refresh_token")
    val encryptedAccessToken = text("encrypted_access_token").nullable()
    val accessTokenExpiresAtMs = long("access_token_expires_at_ms").nullable()
    val scope = varchar("scope", 512).nullable()
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(ownerId)
}

/** Short-lived single-use OAuth state records backing Gmail authorization links. */
internal object GmailOauthStatesTable : Table("gmail_oauth_states") {
    val startTokenHash = varchar("start_token_hash", 64)
    val oauthState = varchar("oauth_state", 128)
    val ownerId = varchar("owner_id", 128)
    val codeVerifier = varchar("code_verifier", 256)
    val expiresAtMs = long("expires_at_ms")
    val consumedAtMs = long("consumed_at_ms").nullable()
    val createdAtMs = long("created_at_ms")

    override val primaryKey = PrimaryKey(startTokenHash)

    init {
        index(isUnique = true, oauthState)
    }
}

/** Opens the isolated Gmail Store (`gmail.db`) and initializes its schema. */
object GmailDatabase {
    fun connect(dbPath: String = ".data/gmail.db"): SqliteRuntime {
        val sqlite = SqliteRuntime.open(dbPath = dbPath)
        try {
            initSchema(sqlite)
        } catch (t: Throwable) {
            runCatching { sqlite.close() }
            throw t
        }
        return sqlite
    }

    fun initSchema(sqlite: SqliteRuntime) {
        sqlite.writeBlocking {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(GmailAccountsTable, GmailOauthStatesTable)
        }
    }
}
