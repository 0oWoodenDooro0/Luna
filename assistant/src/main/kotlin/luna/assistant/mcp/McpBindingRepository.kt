package luna.assistant.mcp

import luna.assistant.db.AssistantJson
import luna.assistant.db.MagicLinkTokensTable
import luna.assistant.db.McpBindingsTable
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * Per-principal repository for encrypted [McpBindingRecord]s and single-use `Magic Link Binding` tokens.
 *
 * Every binding query and mutation is strictly scoped by `assistantUserId`.
 */
class McpBindingRepository(
    private val sqlite: SqliteRuntime,
    private val cipher: BindingSecretCipher,
    val maxBindings: Int = DEFAULT_MAX_BINDINGS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    /** Validates and persists (inserts or updates by `(assistantUserId, alias)`) an encrypted MCP binding. */
    suspend fun saveBinding(
        assistantUserId: String,
        alias: String,
        endpointUrl: String,
        credentials: McpCredentials,
        enabled: Boolean = true,
    ): McpBindingSummary {
        val principalId = requirePrincipalId(assistantUserId)
        val validatedAlias = validateAlias(alias)
        val normalizedUrl = endpointUrl.trim()
        require(normalizedUrl.isNotEmpty()) { "endpointUrl must not be blank" }
        credentials.validate()

        val encryptedPayload = cipher.encrypt(AssistantJson.codec.encodeToString(credentials))

        return sqlite.write {
            val now = clockMs()
            val existing =
                McpBindingsTable
                    .selectAll()
                    .where {
                        (McpBindingsTable.assistantUserId eq principalId) and
                            (McpBindingsTable.alias eq validatedAlias)
                    }.singleOrNull()

            if (existing != null) {
                val existingId = existing[McpBindingsTable.id]
                val createdAt = existing[McpBindingsTable.createdAt]
                McpBindingsTable.update(
                    where = {
                        (McpBindingsTable.id eq existingId) and
                            (McpBindingsTable.assistantUserId eq principalId)
                    },
                ) {
                    it[McpBindingsTable.endpointUrl] = normalizedUrl
                    it[McpBindingsTable.authType] = credentials.authType.wireName
                    it[McpBindingsTable.encryptedCredentials] = encryptedPayload
                    it[McpBindingsTable.enabled] = enabled
                    it[McpBindingsTable.updatedAt] = now
                }
                McpBindingSummary(
                    id = existingId,
                    assistantUserId = principalId,
                    alias = validatedAlias,
                    endpointUrl = normalizedUrl,
                    authType = credentials.authType,
                    enabled = enabled,
                    createdAt = createdAt,
                    updatedAt = now,
                )
            } else {
                val currentCount =
                    McpBindingsTable
                        .selectAll()
                        .where { McpBindingsTable.assistantUserId eq principalId }
                        .count()
                if (currentCount >= maxBindings) {
                    throw MaxMcpBindingsExceededException(
                        "Maximum of $maxBindings MCP server bindings reached for principal",
                    )
                }

                val bindingId = UUID.randomUUID().toString()
                McpBindingsTable.insert {
                    it[id] = bindingId
                    it[McpBindingsTable.assistantUserId] = principalId
                    it[McpBindingsTable.alias] = validatedAlias
                    it[McpBindingsTable.endpointUrl] = normalizedUrl
                    it[authType] = credentials.authType.wireName
                    it[encryptedCredentials] = encryptedPayload
                    it[McpBindingsTable.enabled] = enabled
                    it[createdAt] = now
                    it[updatedAt] = now
                }
                McpBindingSummary(
                    id = bindingId,
                    assistantUserId = principalId,
                    alias = validatedAlias,
                    endpointUrl = normalizedUrl,
                    authType = credentials.authType,
                    enabled = enabled,
                    createdAt = now,
                    updatedAt = now,
                )
            }
        }
    }

    /** Lists all MCP bindings (secret-free summaries) owned by [assistantUserId]. */
    suspend fun listBindings(assistantUserId: String): List<McpBindingSummary> {
        val principalId = assistantUserId.trim()
        if (principalId.isEmpty()) return emptyList()
        return sqlite.read {
            McpBindingsTable
                .selectAll()
                .where { McpBindingsTable.assistantUserId eq principalId }
                .orderBy(McpBindingsTable.createdAt to SortOrder.ASC)
                .map(::rowToSummary)
        }
    }

    /** Lists all enabled MCP bindings with decrypted credentials for [assistantUserId]. */
    suspend fun listActiveBindingsWithCredentials(assistantUserId: String): List<McpBindingRecord> {
        val principalId = assistantUserId.trim()
        if (principalId.isEmpty()) return emptyList()
        return sqlite.read {
            McpBindingsTable
                .selectAll()
                .where {
                    (McpBindingsTable.assistantUserId eq principalId) and
                        (McpBindingsTable.enabled eq true)
                }.orderBy(McpBindingsTable.createdAt to SortOrder.ASC)
                .map(::rowToRecord)
        }
    }

    /** Fetches a single MCP binding with decrypted credentials for [assistantUserId] and [alias]. */
    suspend fun getBinding(
        assistantUserId: String,
        alias: String,
    ): McpBindingRecord? {
        val principalId = assistantUserId.trim()
        val normalizedAlias = alias.trim()
        if (principalId.isEmpty() || normalizedAlias.isEmpty()) return null
        return sqlite.read {
            McpBindingsTable
                .selectAll()
                .where {
                    (McpBindingsTable.assistantUserId eq principalId) and
                        (McpBindingsTable.alias eq normalizedAlias)
                }.singleOrNull()
                ?.let(::rowToRecord)
        }
    }

    /** Enables or disables an existing binding owned by [assistantUserId]; returns `false` if not found. */
    suspend fun toggleBinding(
        assistantUserId: String,
        alias: String,
        enabled: Boolean,
    ): Boolean {
        val principalId = assistantUserId.trim()
        val normalizedAlias = alias.trim()
        if (principalId.isEmpty() || normalizedAlias.isEmpty()) return false
        return sqlite.write {
            val updated =
                McpBindingsTable.update(
                    where = {
                        (McpBindingsTable.assistantUserId eq principalId) and
                            (McpBindingsTable.alias eq normalizedAlias)
                    },
                ) {
                    it[McpBindingsTable.enabled] = enabled
                    it[McpBindingsTable.updatedAt] = clockMs()
                }
            updated > 0
        }
    }

    /** Deletes an existing binding owned by [assistantUserId]; returns `false` if not found. */
    suspend fun deleteBinding(
        assistantUserId: String,
        alias: String,
    ): Boolean {
        val principalId = assistantUserId.trim()
        val normalizedAlias = alias.trim()
        if (principalId.isEmpty() || normalizedAlias.isEmpty()) return false
        return sqlite.write {
            val deleted =
                McpBindingsTable.deleteWhere {
                    (McpBindingsTable.assistantUserId eq principalId) and
                        (McpBindingsTable.alias eq normalizedAlias)
                }
            deleted > 0
        }
    }

    /** Issues a single-use magic link token for [assistantUserId] and persists only its SHA-256 hash. */
    suspend fun issueMagicLinkToken(
        assistantUserId: String,
        ttlMs: Long = DEFAULT_MAGIC_LINK_TTL_MS,
    ): String {
        val principalId = requirePrincipalId(assistantUserId)
        require(ttlMs > 0L) { "ttlMs must be positive" }

        val tokenBytes = ByteArray(MAGIC_TOKEN_BYTES)
        secureRandom.nextBytes(tokenBytes)
        val rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val tokenHash = sha256Hex(rawToken)

        sqlite.write {
            val now = clockMs()
            MagicLinkTokensTable.insert {
                it[MagicLinkTokensTable.tokenHash] = tokenHash
                it[MagicLinkTokensTable.assistantUserId] = principalId
                it[expiresAt] = now + ttlMs
                it[consumedAt] = null
                it[createdAt] = now
            }
        }
        return rawToken
    }

    /** Returns the owning `assistantUserId` if [rawToken] is unexpired and unconsumed, without consuming it. */
    suspend fun validateActiveToken(rawToken: String): String? {
        val trimmed = rawToken.trim()
        if (trimmed.isEmpty()) return null
        val tokenHash = sha256Hex(trimmed)
        return sqlite.read {
            val now = clockMs()
            MagicLinkTokensTable
                .selectAll()
                .where {
                    (MagicLinkTokensTable.tokenHash eq tokenHash) and
                        MagicLinkTokensTable.consumedAt.isNull() and
                        (MagicLinkTokensTable.expiresAt greater now)
                }.singleOrNull()
                ?.get(MagicLinkTokensTable.assistantUserId)
        }
    }

    /** Atomically marks [rawToken] as consumed if unexpired and unconsumed, returning its `assistantUserId`. */
    suspend fun consumeToken(rawToken: String): String? {
        val trimmed = rawToken.trim()
        if (trimmed.isEmpty()) return null
        val tokenHash = sha256Hex(trimmed)
        return sqlite.write {
            val now = clockMs()
            val updated =
                MagicLinkTokensTable.update(
                    where = {
                        (MagicLinkTokensTable.tokenHash eq tokenHash) and
                            MagicLinkTokensTable.consumedAt.isNull() and
                            (MagicLinkTokensTable.expiresAt greater now)
                    },
                ) {
                    it[consumedAt] = now
                }
            if (updated == 1) {
                MagicLinkTokensTable
                    .selectAll()
                    .where { MagicLinkTokensTable.tokenHash eq tokenHash }
                    .singleOrNull()
                    ?.get(MagicLinkTokensTable.assistantUserId)
            } else {
                null
            }
        }
    }

    private fun rowToSummary(row: ResultRow): McpBindingSummary {
        val rawAuthType = row[McpBindingsTable.authType]
        val authType =
            McpAuthType.fromWireName(rawAuthType)
                ?: throw IllegalStateException("Unsupported stored auth_type '$rawAuthType'")
        return McpBindingSummary(
            id = row[McpBindingsTable.id],
            assistantUserId = row[McpBindingsTable.assistantUserId],
            alias = row[McpBindingsTable.alias],
            endpointUrl = row[McpBindingsTable.endpointUrl],
            authType = authType,
            enabled = row[McpBindingsTable.enabled],
            createdAt = row[McpBindingsTable.createdAt],
            updatedAt = row[McpBindingsTable.updatedAt],
        )
    }

    private fun rowToRecord(row: ResultRow): McpBindingRecord {
        val summary = rowToSummary(row)
        val decryptedJson = cipher.decrypt(row[McpBindingsTable.encryptedCredentials])
        val credentials = AssistantJson.codec.decodeFromString<McpCredentials>(decryptedJson)
        return McpBindingRecord(summary = summary, credentials = credentials)
    }

    companion object {
        const val DEFAULT_MAX_BINDINGS = 5
        const val DEFAULT_MAGIC_LINK_TTL_MS = 5 * 60_000L
        private const val MAGIC_TOKEN_BYTES = 32
        private val ALIAS_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

        /** Validates an MCP server alias against `^[a-z0-9][a-z0-9_-]{0,31}$`. */
        fun validateAlias(rawAlias: String): String {
            val trimmed = rawAlias.trim()
            require(ALIAS_REGEX.matches(trimmed)) {
                "Alias must be 1-32 lowercase alphanumeric, '_' or '-' characters starting with [a-z0-9]"
            }
            return trimmed
        }

        private fun requirePrincipalId(assistantUserId: String): String {
            val trimmed = assistantUserId.trim()
            require(trimmed.isNotEmpty()) { "assistantUserId must not be blank" }
            return trimmed
        }

        private fun sha256Hex(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
