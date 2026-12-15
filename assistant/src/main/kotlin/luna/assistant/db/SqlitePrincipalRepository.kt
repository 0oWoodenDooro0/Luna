package luna.assistant.db

import luna.assistant.domain.AssistantPrincipal
import luna.assistant.domain.ChannelIdentity
import luna.assistant.domain.PrincipalRepository
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID

/**
 * SQLite-backed [PrincipalRepository] mapping `(channel, externalUserId)` pairs to internal UUID principals.
 */
class SqlitePrincipalRepository(
    private val sqlite: SqliteRuntime,
) : PrincipalRepository {
    override suspend fun resolveOrCreate(
        channel: String,
        externalUserId: String,
        displayName: String?,
    ): AssistantPrincipal {
        val normalizedChannel = channel.trim()
        val normalizedExternalId = externalUserId.trim()
        require(normalizedChannel.isNotEmpty()) { "channel must not be blank" }
        require(normalizedExternalId.isNotEmpty()) { "externalUserId must not be blank" }
        val normalizedDisplayName = displayName?.trim()?.takeIf { it.isNotEmpty() }

        return sqlite.write {
            val now = System.currentTimeMillis()
            val existingIdentity =
                ChannelIdentitiesTable
                    .selectAll()
                    .where {
                        (ChannelIdentitiesTable.channel eq normalizedChannel) and
                            (ChannelIdentitiesTable.externalUserId eq normalizedExternalId)
                    }.singleOrNull()

            if (existingIdentity != null) {
                val principalId = existingIdentity[ChannelIdentitiesTable.assistantUserId]
                val existingDisplayName = existingIdentity[ChannelIdentitiesTable.displayName]
                if (normalizedDisplayName != null && normalizedDisplayName != existingDisplayName) {
                    ChannelIdentitiesTable.update(
                        where = {
                            (ChannelIdentitiesTable.channel eq normalizedChannel) and
                                (ChannelIdentitiesTable.externalUserId eq normalizedExternalId)
                        },
                    ) {
                        it[ChannelIdentitiesTable.displayName] = normalizedDisplayName
                    }
                    AssistantPrincipalsTable.update(
                        where = { AssistantPrincipalsTable.id eq principalId },
                    ) {
                        it[AssistantPrincipalsTable.updatedAt] = now
                    }
                }
                val principalRow =
                    AssistantPrincipalsTable
                        .selectAll()
                        .where { AssistantPrincipalsTable.id eq principalId }
                        .single()
                AssistantPrincipal(
                    id = principalRow[AssistantPrincipalsTable.id],
                    createdAt = principalRow[AssistantPrincipalsTable.createdAt],
                    updatedAt = principalRow[AssistantPrincipalsTable.updatedAt],
                    builtinMcpProvisioned = principalRow[AssistantPrincipalsTable.builtinMcpProvisioned],
                )
            } else {
                val principalId = UUID.randomUUID().toString()
                AssistantPrincipalsTable.insert {
                    it[id] = principalId
                    it[builtinMcpProvisioned] = false
                    it[createdAt] = now
                    it[updatedAt] = now
                }
                ChannelIdentitiesTable.insert {
                    it[ChannelIdentitiesTable.channel] = normalizedChannel
                    it[ChannelIdentitiesTable.externalUserId] = normalizedExternalId
                    it[assistantUserId] = principalId
                    it[ChannelIdentitiesTable.displayName] = normalizedDisplayName
                    it[createdAt] = now
                }
                AssistantPrincipal(
                    id = principalId,
                    createdAt = now,
                    updatedAt = now,
                    builtinMcpProvisioned = false,
                )
            }
        }
    }

    override suspend fun findPrincipal(assistantUserId: String): AssistantPrincipal? {
        val normalizedId = assistantUserId.trim()
        if (normalizedId.isEmpty()) return null
        return sqlite.read {
            AssistantPrincipalsTable
                .selectAll()
                .where { AssistantPrincipalsTable.id eq normalizedId }
                .singleOrNull()
                ?.let { row ->
                    AssistantPrincipal(
                        id = row[AssistantPrincipalsTable.id],
                        createdAt = row[AssistantPrincipalsTable.createdAt],
                        updatedAt = row[AssistantPrincipalsTable.updatedAt],
                        builtinMcpProvisioned = row[AssistantPrincipalsTable.builtinMcpProvisioned],
                    )
                }
        }
    }

    override suspend fun listIdentities(assistantUserId: String): List<ChannelIdentity> {
        val normalizedId = assistantUserId.trim()
        if (normalizedId.isEmpty()) return emptyList()
        return sqlite.read {
            ChannelIdentitiesTable
                .selectAll()
                .where { ChannelIdentitiesTable.assistantUserId eq normalizedId }
                .map { row ->
                    ChannelIdentity(
                        channel = row[ChannelIdentitiesTable.channel],
                        externalUserId = row[ChannelIdentitiesTable.externalUserId],
                        assistantUserId = row[ChannelIdentitiesTable.assistantUserId],
                        displayName = row[ChannelIdentitiesTable.displayName],
                        createdAt = row[ChannelIdentitiesTable.createdAt],
                    )
                }
        }
    }

    override suspend fun markBuiltinMcpProvisioned(assistantUserId: String) {
        val normalizedId = assistantUserId.trim()
        if (normalizedId.isEmpty()) return
        sqlite.write {
            val now = System.currentTimeMillis()
            AssistantPrincipalsTable.update(
                where = { AssistantPrincipalsTable.id eq normalizedId },
            ) {
                it[builtinMcpProvisioned] = true
                it[updatedAt] = now
            }
        }
    }
}
