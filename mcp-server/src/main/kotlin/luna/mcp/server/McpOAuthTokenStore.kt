package luna.mcp.server

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.util.concurrent.atomic.AtomicLong

object McpOAuthTokensTable : Table("mcp_oauth_tokens") {
    val token = varchar("token", 128)
    val refreshToken = varchar("refresh_token", 128).uniqueIndex()
    val clientId = varchar("client_id", 64).index()
    val expiresAt = long("expires_at")
    val issuedAt = long("issued_at")

    override val primaryKey = PrimaryKey(token)
}

internal data class TokenRotationResult(
    val replacedToken: String,
    val writeSequence: Long,
)

/**
 * Off-dispatcher persistence seam for [McpOAuthProvider] access/refresh tokens.
 *
 * All suspending operations execute SQLite I/O on [SqliteRuntime]'s IO dispatcher without holding
 * [McpOAuthProvider]'s in-memory monitor lock.
 */
internal interface McpOAuthTokenStore {
    suspend fun insert(accessToken: AccessToken): Long

    suspend fun findByToken(token: String): AccessToken?

    suspend fun findByRefreshToken(refreshToken: String): AccessToken?

    /**
     * Atomically replaces the persisted access token for [refreshToken] with [newAccessToken] inside
     * a single serialized write transaction. Returns `null` if no persisted row exists for
     * [refreshToken] or its owner does not match [newAccessToken.clientId], preventing resurrection
     * of revoked tokens and avoiding `UNIQUE` constraint conflicts under concurrent refreshes.
     */
    suspend fun rotateAccessToken(
        refreshToken: String,
        newAccessToken: AccessToken,
    ): TokenRotationResult?

    suspend fun deleteByToken(token: String)

    suspend fun deleteByRefreshToken(refreshToken: String)

    suspend fun deleteByClientId(clientId: String)
}

internal class SqliteMcpOAuthTokenStore(
    private val sqlite: SqliteRuntime,
) : McpOAuthTokenStore {
    private val writeSequence = AtomicLong(0L)

    init {
        sqlite.writeBlocking {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(McpOAuthTokensTable)
        }
    }

    override suspend fun insert(accessToken: AccessToken): Long =
        sqlite.write {
            McpOAuthTokensTable.insert { row ->
                row[McpOAuthTokensTable.token] = accessToken.token
                row[McpOAuthTokensTable.refreshToken] = accessToken.refreshToken
                row[McpOAuthTokensTable.clientId] = accessToken.clientId
                row[McpOAuthTokensTable.expiresAt] = accessToken.expiresAt
                row[McpOAuthTokensTable.issuedAt] = accessToken.issuedAt
            }
            writeSequence.incrementAndGet()
        }

    override suspend fun findByToken(token: String): AccessToken? =
        sqlite.read {
            McpOAuthTokensTable
                .selectAll()
                .where { McpOAuthTokensTable.token eq token }
                .singleOrNull()
                ?.toAccessToken()
        }

    override suspend fun findByRefreshToken(refreshToken: String): AccessToken? =
        sqlite.read {
            McpOAuthTokensTable
                .selectAll()
                .where { McpOAuthTokensTable.refreshToken eq refreshToken }
                .singleOrNull()
                ?.toAccessToken()
        }

    override suspend fun rotateAccessToken(
        refreshToken: String,
        newAccessToken: AccessToken,
    ): TokenRotationResult? =
        sqlite.write {
            val existingRow =
                McpOAuthTokensTable
                    .selectAll()
                    .where { McpOAuthTokensTable.refreshToken eq refreshToken }
                    .singleOrNull()
                    ?: return@write null
            if (existingRow[McpOAuthTokensTable.clientId] != newAccessToken.clientId) {
                return@write null
            }
            val replacedToken = existingRow[McpOAuthTokensTable.token]
            McpOAuthTokensTable.deleteWhere { McpOAuthTokensTable.refreshToken eq refreshToken }
            McpOAuthTokensTable.insert { row ->
                row[McpOAuthTokensTable.token] = newAccessToken.token
                row[McpOAuthTokensTable.refreshToken] = newAccessToken.refreshToken
                row[McpOAuthTokensTable.clientId] = newAccessToken.clientId
                row[McpOAuthTokensTable.expiresAt] = newAccessToken.expiresAt
                row[McpOAuthTokensTable.issuedAt] = newAccessToken.issuedAt
            }
            TokenRotationResult(
                replacedToken = replacedToken,
                writeSequence = writeSequence.incrementAndGet(),
            )
        }

    override suspend fun deleteByToken(token: String) {
        sqlite.write {
            McpOAuthTokensTable.deleteWhere { McpOAuthTokensTable.token eq token }
        }
    }

    override suspend fun deleteByRefreshToken(refreshToken: String) {
        sqlite.write {
            McpOAuthTokensTable.deleteWhere { McpOAuthTokensTable.refreshToken eq refreshToken }
        }
    }

    override suspend fun deleteByClientId(clientId: String) {
        sqlite.write {
            McpOAuthTokensTable.deleteWhere { McpOAuthTokensTable.clientId eq clientId }
        }
    }

    private fun ResultRow.toAccessToken(): AccessToken =
        AccessToken(
            token = this[McpOAuthTokensTable.token],
            refreshToken = this[McpOAuthTokensTable.refreshToken],
            clientId = this[McpOAuthTokensTable.clientId],
            expiresAt = this[McpOAuthTokensTable.expiresAt],
            issuedAt = this[McpOAuthTokensTable.issuedAt],
        )
}
