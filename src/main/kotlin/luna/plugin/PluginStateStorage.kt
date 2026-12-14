package luna.plugin

import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Clock

/**
 * Durable SQLite table backing [PluginStateStorage] (`plugin_states` in `luna.db`).
 */
object PluginStatesTable : Table("plugin_states") {
    val pluginName = varchar("plugin_name", 128)
    val enabled = bool("enabled").default(false)
    val updatedAt = long("updated_at")
    val updatedBy = varchar("updated_by", 64).nullable()

    override val primaryKey = PrimaryKey(pluginName)
}

/**
 * Persisted toggle record for a single [LunaPlugin].
 */
data class PluginStateRecord(
    val pluginName: String,
    val enabled: Boolean,
    val updatedAtEpochMs: Long,
    val updatedBy: String?,
)

/**
 * SQLite-backed Plugin State Store serving as the single source of truth for which
 * [LunaPlugin] modules are enabled across restarts. Unrecorded plugins default to disabled.
 */
class PluginStateStorage(
    private val sqlite: SqliteRuntime,
    private val clock: Clock = Clock.systemUTC(),
) {
    init {
        sqlite.writeBlocking {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(PluginStatesTable)
        }
    }

    suspend fun isEnabled(pluginName: String): Boolean {
        val normalized = normalizeName(pluginName)
        return sqlite.read {
            PluginStatesTable
                .selectAll()
                .where(PluginStatesTable.pluginName eq normalized)
                .singleOrNull()
                ?.get(PluginStatesTable.enabled)
                ?: false
        }
    }

    suspend fun getState(pluginName: String): PluginStateRecord? {
        val normalized = normalizeName(pluginName)
        return sqlite.read {
            PluginStatesTable
                .selectAll()
                .where(PluginStatesTable.pluginName eq normalized)
                .singleOrNull()
                ?.toRecord()
        }
    }

    suspend fun getAllStates(): Map<String, PluginStateRecord> =
        sqlite.read {
            PluginStatesTable
                .selectAll()
                .associate { row ->
                    val record = row.toRecord()
                    record.pluginName to record
                }
        }

    suspend fun setEnabled(
        pluginName: String,
        enabled: Boolean,
        updatedBy: String? = null,
    ): PluginStateRecord {
        val normalized = normalizeName(pluginName)
        val nowMs = clock.millis()
        val cleanUpdatedBy = updatedBy?.trim()?.takeIf { it.isNotEmpty() }

        return sqlite.write {
            val existing =
                PluginStatesTable
                    .selectAll()
                    .where(PluginStatesTable.pluginName eq normalized)
                    .singleOrNull()

            if (existing != null) {
                PluginStatesTable.update({ PluginStatesTable.pluginName eq normalized }) {
                    it[PluginStatesTable.enabled] = enabled
                    it[PluginStatesTable.updatedAt] = nowMs
                    it[PluginStatesTable.updatedBy] = cleanUpdatedBy
                }
            } else {
                PluginStatesTable.insert {
                    it[PluginStatesTable.pluginName] = normalized
                    it[PluginStatesTable.enabled] = enabled
                    it[PluginStatesTable.updatedAt] = nowMs
                    it[PluginStatesTable.updatedBy] = cleanUpdatedBy
                }
            }

            PluginStateRecord(
                pluginName = normalized,
                enabled = enabled,
                updatedAtEpochMs = nowMs,
                updatedBy = cleanUpdatedBy,
            )
        }
    }

    private fun normalizeName(pluginName: String): String {
        val normalized = pluginName.trim().lowercase()
        require(normalized.isNotEmpty()) { "Plugin name must not be blank" }
        return normalized
    }

    private fun ResultRow.toRecord(): PluginStateRecord =
        PluginStateRecord(
            pluginName = this[PluginStatesTable.pluginName],
            enabled = this[PluginStatesTable.enabled],
            updatedAtEpochMs = this[PluginStatesTable.updatedAt],
            updatedBy = this[PluginStatesTable.updatedBy],
        )
}
