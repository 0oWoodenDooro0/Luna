package luna.gmail

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert

/**
 * Persistence boundary for the Gmail Store: per-owner encrypted account bindings and
 * short-lived single-use OAuth state records.
 */
class GmailRepository(
    private val sqlite: SqliteRuntime,
) {
    /** Inserts or overwrites the binding for [binding.ownerId] (one account per owner, re-bind overwrites). */
    suspend fun upsertBinding(binding: GmailAccountBinding): GmailAccountBinding =
        sqlite.write {
            GmailAccountsTable.upsert {
                it[ownerId] = binding.ownerId
                it[email] = binding.email
                it[encryptedRefreshToken] = binding.encryptedRefreshToken
                it[encryptedAccessToken] = binding.encryptedAccessToken
                it[accessTokenExpiresAtMs] = binding.accessTokenExpiresAtMs
                it[scope] = binding.scope
                it[createdAtMs] = binding.createdAtMs
                it[updatedAtMs] = binding.updatedAtMs
            }
            binding
        }

    suspend fun findBinding(ownerId: String): GmailAccountBinding? =
        sqlite.read {
            GmailAccountsTable
                .selectAll()
                .where { GmailAccountsTable.ownerId eq ownerId }
                .singleOrNull()
                ?.toBinding()
        }

    /** Deletes the owner's binding; returns true when a row was removed. */
    suspend fun deleteBinding(ownerId: String): Boolean =
        sqlite.write {
            GmailAccountsTable.deleteWhere { GmailAccountsTable.ownerId eq ownerId } > 0
        }

    /**
     * Refreshes the cached access token for [ownerId]. Null [encryptedRefreshToken] or [scope]
     * keeps the stored value; returns true when a row was updated.
     */
    suspend fun updateTokens(
        ownerId: String,
        encryptedAccessToken: String?,
        accessTokenExpiresAtMs: Long?,
        encryptedRefreshToken: String?,
        scope: String?,
        updatedAtMs: Long,
    ): Boolean =
        sqlite.write {
            GmailAccountsTable.update({ GmailAccountsTable.ownerId eq ownerId }) {
                it[GmailAccountsTable.encryptedAccessToken] = encryptedAccessToken
                it[GmailAccountsTable.accessTokenExpiresAtMs] = accessTokenExpiresAtMs
                encryptedRefreshToken?.let { token -> it[GmailAccountsTable.encryptedRefreshToken] = token }
                scope?.let { value -> it[GmailAccountsTable.scope] = value }
                it[GmailAccountsTable.updatedAtMs] = updatedAtMs
            } > 0
        }

    suspend fun insertState(state: GmailOAuthStateRecord): GmailOAuthStateRecord =
        sqlite.write {
            GmailOauthStatesTable.insert {
                it[startTokenHash] = state.startTokenHash
                it[oauthState] = state.oauthState
                it[ownerId] = state.ownerId
                it[codeVerifier] = state.codeVerifier
                it[expiresAtMs] = state.expiresAtMs
                it[consumedAtMs] = state.consumedAtMs
                it[createdAtMs] = state.createdAtMs
            }
            state
        }

    suspend fun findStateByStartTokenHash(startTokenHash: String): GmailOAuthStateRecord? =
        sqlite.read {
            GmailOauthStatesTable
                .selectAll()
                .where { GmailOauthStatesTable.startTokenHash eq startTokenHash }
                .singleOrNull()
                ?.toStateRecord()
        }

    /**
     * Atomically consumes the state identified by [oauthState] when it is still unexpired and
     * unconsumed. Returns the consumed record, or null when the state is unknown, expired, or
     * already consumed (replay rejection).
     */
    suspend fun consumeState(
        oauthState: String,
        nowMs: Long,
    ): GmailOAuthStateRecord? =
        sqlite.write {
            val updated =
                GmailOauthStatesTable.update(
                    {
                        (GmailOauthStatesTable.oauthState eq oauthState) and
                            GmailOauthStatesTable.consumedAtMs.isNull() and
                            (GmailOauthStatesTable.expiresAtMs greater nowMs)
                    },
                ) {
                    it[consumedAtMs] = nowMs
                }
            if (updated == 0) return@write null
            GmailOauthStatesTable
                .selectAll()
                .where { GmailOauthStatesTable.oauthState eq oauthState }
                .singleOrNull()
                ?.toStateRecord()
        }

    /** Removes expired state records; returns the number of rows deleted. */
    suspend fun deleteExpiredStates(nowMs: Long): Int =
        sqlite.write {
            GmailOauthStatesTable.deleteWhere { GmailOauthStatesTable.expiresAtMs lessEq nowMs }
        }

    private fun ResultRow.toBinding(): GmailAccountBinding =
        GmailAccountBinding(
            ownerId = this[GmailAccountsTable.ownerId],
            email = this[GmailAccountsTable.email],
            encryptedRefreshToken = this[GmailAccountsTable.encryptedRefreshToken],
            encryptedAccessToken = this[GmailAccountsTable.encryptedAccessToken],
            accessTokenExpiresAtMs = this[GmailAccountsTable.accessTokenExpiresAtMs],
            scope = this[GmailAccountsTable.scope],
            createdAtMs = this[GmailAccountsTable.createdAtMs],
            updatedAtMs = this[GmailAccountsTable.updatedAtMs],
        )

    private fun ResultRow.toStateRecord(): GmailOAuthStateRecord =
        GmailOAuthStateRecord(
            startTokenHash = this[GmailOauthStatesTable.startTokenHash],
            oauthState = this[GmailOauthStatesTable.oauthState],
            ownerId = this[GmailOauthStatesTable.ownerId],
            codeVerifier = this[GmailOauthStatesTable.codeVerifier],
            expiresAtMs = this[GmailOauthStatesTable.expiresAtMs],
            consumedAtMs = this[GmailOauthStatesTable.consumedAtMs],
            createdAtMs = this[GmailOauthStatesTable.createdAtMs],
        )
}
