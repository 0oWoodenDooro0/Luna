package luna.factory.storage

import luna.factory.domain.BaseGridState
import luna.factory.domain.BaseStorage
import luna.factory.domain.CargoSlot
import luna.factory.domain.FactoryConstants
import luna.factory.domain.HomesteadId
import luna.factory.domain.HomesteadState
import luna.factory.domain.OreType
import luna.factory.domain.OreVein
import luna.factory.domain.RoverState
import luna.factory.domain.RoverStatus
import luna.factory.domain.SolarPanelState
import luna.factory.domain.StationState
import luna.factory.domain.StorageSlot
import luna.factory.domain.TimedActionState
import luna.factory.domain.TimedActionType
import luna.factory.domain.Vec2
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert

/** SQLite snapshot repository for Factory Game homesteads. */
class FactoryGameRepository(
    private val db: Database,
) {
    init {
        transaction(db) {
            SchemaUtils.create(
                FactoryHomesteadsTable,
                FactorySolarPanelsTable,
                FactoryVeinsTable,
                FactoryStorageSlotsTable,
            )
            ensureStationColumnsInTx()
        }
    }

    fun save(state: HomesteadState) {
        transaction(db) {
            upsertHomesteadInTx(state)
        }
    }

    fun saveAll(states: Collection<HomesteadState>) {
        if (states.isEmpty()) return
        transaction(db) {
            for (state in states) {
                upsertHomesteadInTx(state)
            }
        }
    }

    fun load(id: HomesteadId): HomesteadState? =
        transaction(db) {
            val row =
                FactoryHomesteadsTable
                    .selectAll()
                    .where {
                        (FactoryHomesteadsTable.guildId eq id.guildId) and
                            (FactoryHomesteadsTable.userId eq id.userId)
                    }.singleOrNull() ?: return@transaction null

            val panels = loadPanelsInTx(id)
            val veins = loadVeinsInTx(id)
            val storage = loadStorageInTx(id)
            mapHomesteadRow(row, panels, veins, storage)
        }

    fun loadAll(): List<HomesteadState> =
        transaction(db) {
            val rows = FactoryHomesteadsTable.selectAll().toList()
            rows.map { row ->
                val id = HomesteadId(row[FactoryHomesteadsTable.guildId], row[FactoryHomesteadsTable.userId])
                mapHomesteadRow(
                    row = row,
                    panels = loadPanelsInTx(id),
                    veins = loadVeinsInTx(id),
                    storage = loadStorageInTx(id),
                )
            }
        }

    private fun upsertHomesteadInTx(state: HomesteadState) {
        val id = state.id
        FactoryHomesteadsTable.upsert { row ->
            row[guildId] = id.guildId
            row[userId] = id.userId
            row[gameMinutes] = state.gameMinutes
            row[lastRescanGameMinutes] = state.lastRescanGameMinutes
            row[credits] = state.credits
            row[batteryCount] = state.grid.batteryCount
            row[baseBatteryWh] = state.grid.batteryWh
            row[nextVeinSeq] = state.nextVeinSeq
            row[roverX] = state.rover.position.x
            row[roverY] = state.rover.position.y
            row[roverTargetX] = state.rover.target?.x
            row[roverTargetY] = state.rover.target?.y
            row[roverThrottle] = state.rover.throttle
            row[roverBatteryWh] = state.rover.batteryWh
            row[roverStatus] = state.rover.status.id
            row[roverCargoItem] =
                state.rover.cargo.item
                    ?.id
            row[roverCargoCount] = state.rover.cargo.count
            row[roverActionType] =
                state.rover.activeAction
                    ?.type
                    ?.id
            row[roverActionTicks] = state.rover.activeAction?.remainingTicks
            row[roverActionVeinId] = state.rover.activeAction?.targetVeinId
            row[roverFirmware] = state.rover.firmware
            row[stationActionType] =
                state.station.activeAction
                    ?.type
                    ?.id
            row[stationActionTicks] = state.station.activeAction?.remainingTicks
            row[stationFirmware] = state.station.firmware
        }

        FactorySolarPanelsTable.deleteWhere {
            (FactorySolarPanelsTable.guildId eq id.guildId) and (FactorySolarPanelsTable.userId eq id.userId)
        }
        state.solarPanels.forEachIndexed { idx, panel ->
            FactorySolarPanelsTable.insert { row ->
                row[guildId] = id.guildId
                row[userId] = id.userId
                row[panelId] = panel.id
                row[panelOrder] = idx
                row[angleDegrees] = panel.angleDegrees
                row[firmware] = panel.firmware
            }
        }

        FactoryVeinsTable.deleteWhere {
            (FactoryVeinsTable.guildId eq id.guildId) and (FactoryVeinsTable.userId eq id.userId)
        }
        state.veins.forEachIndexed { idx, vein ->
            FactoryVeinsTable.insert { row ->
                row[guildId] = id.guildId
                row[userId] = id.userId
                row[veinId] = vein.id
                row[veinOrder] = idx
                row[x] = vein.position.x
                row[y] = vein.position.y
                row[oreType] = vein.oreType.id
                row[remaining] = vein.remaining
                row[maxReserves] = vein.maxReserves
                row[scanned] = vein.scanned
            }
        }

        FactoryStorageSlotsTable.deleteWhere {
            (FactoryStorageSlotsTable.guildId eq id.guildId) and (FactoryStorageSlotsTable.userId eq id.userId)
        }
        state.storage.slots.forEachIndexed { idx, slot ->
            if (!slot.isEmpty) {
                FactoryStorageSlotsTable.insert { row ->
                    row[guildId] = id.guildId
                    row[userId] = id.userId
                    row[slotIndex] = idx
                    row[oreType] = slot.item?.id
                    row[count] = slot.count
                }
            }
        }
    }

    private fun loadPanelsInTx(id: HomesteadId): List<SolarPanelState> =
        FactorySolarPanelsTable
            .selectAll()
            .where {
                (FactorySolarPanelsTable.guildId eq id.guildId) and
                    (FactorySolarPanelsTable.userId eq id.userId)
            }.orderBy(FactorySolarPanelsTable.panelOrder to SortOrder.ASC)
            .map { row ->
                SolarPanelState(
                    id = row[FactorySolarPanelsTable.panelId],
                    angleDegrees = row[FactorySolarPanelsTable.angleDegrees],
                    firmware = row[FactorySolarPanelsTable.firmware],
                )
            }

    private fun loadVeinsInTx(id: HomesteadId): List<OreVein> =
        FactoryVeinsTable
            .selectAll()
            .where {
                (FactoryVeinsTable.guildId eq id.guildId) and
                    (FactoryVeinsTable.userId eq id.userId)
            }.orderBy(FactoryVeinsTable.veinOrder to SortOrder.ASC)
            .map { row ->
                OreVein(
                    id = row[FactoryVeinsTable.veinId],
                    position = Vec2(row[FactoryVeinsTable.x], row[FactoryVeinsTable.y]),
                    oreType = OreType.fromId(row[FactoryVeinsTable.oreType]) ?: OreType.IRON,
                    remaining = row[FactoryVeinsTable.remaining],
                    maxReserves = row[FactoryVeinsTable.maxReserves],
                    scanned = row[FactoryVeinsTable.scanned],
                )
            }

    private fun loadStorageInTx(id: HomesteadId): BaseStorage {
        val slots = MutableList(FactoryConstants.STORAGE_SLOT_COUNT) { StorageSlot() }
        FactoryStorageSlotsTable
            .selectAll()
            .where {
                (FactoryStorageSlotsTable.guildId eq id.guildId) and
                    (FactoryStorageSlotsTable.userId eq id.userId)
            }.forEach { row ->
                val idx = row[FactoryStorageSlotsTable.slotIndex]
                if (idx in slots.indices) {
                    val ore = row[FactoryStorageSlotsTable.oreType]?.let { OreType.fromId(it) }
                    slots[idx] = StorageSlot(item = ore, count = row[FactoryStorageSlotsTable.count])
                }
            }
        return BaseStorage(slots)
    }

    private fun mapHomesteadRow(
        row: ResultRow,
        panels: List<SolarPanelState>,
        veins: List<OreVein>,
        storage: BaseStorage,
    ): HomesteadState {
        val targetX = row[FactoryHomesteadsTable.roverTargetX]
        val targetY = row[FactoryHomesteadsTable.roverTargetY]
        val target = if (targetX != null && targetY != null) Vec2(targetX, targetY) else null

        val actionType = row[FactoryHomesteadsTable.roverActionType]?.let { TimedActionType.fromId(it) }
        val actionTicks = row[FactoryHomesteadsTable.roverActionTicks]
        val activeAction =
            if (actionType != null && actionTicks != null) {
                TimedActionState(
                    type = actionType,
                    remainingTicks = actionTicks,
                    targetVeinId = row[FactoryHomesteadsTable.roverActionVeinId],
                )
            } else {
                null
            }

        val rover =
            RoverState(
                position = Vec2(row[FactoryHomesteadsTable.roverX], row[FactoryHomesteadsTable.roverY]),
                target = target,
                throttle = row[FactoryHomesteadsTable.roverThrottle],
                batteryWh = row[FactoryHomesteadsTable.roverBatteryWh],
                status = RoverStatus.fromId(row[FactoryHomesteadsTable.roverStatus]) ?: RoverStatus.RUNNING,
                cargo =
                    CargoSlot(
                        item = row[FactoryHomesteadsTable.roverCargoItem]?.let { OreType.fromId(it) },
                        count = row[FactoryHomesteadsTable.roverCargoCount],
                    ),
                activeAction = activeAction,
                firmware = row[FactoryHomesteadsTable.roverFirmware],
            )

        val stationActionType = row[FactoryHomesteadsTable.stationActionType]?.let { TimedActionType.fromId(it) }
        val stationActionTicks = row[FactoryHomesteadsTable.stationActionTicks]
        val stationActiveAction =
            if (stationActionType != null && stationActionTicks != null) {
                TimedActionState(
                    type = stationActionType,
                    remainingTicks = stationActionTicks,
                )
            } else {
                null
            }
        val station =
            StationState(
                activeAction = stationActiveAction,
                firmware = row[FactoryHomesteadsTable.stationFirmware],
            )

        return HomesteadState(
            id = HomesteadId(row[FactoryHomesteadsTable.guildId], row[FactoryHomesteadsTable.userId]),
            gameMinutes = row[FactoryHomesteadsTable.gameMinutes],
            lastRescanGameMinutes = row[FactoryHomesteadsTable.lastRescanGameMinutes],
            credits = row[FactoryHomesteadsTable.credits],
            rover = rover,
            station = station,
            solarPanels = panels,
            grid =
                BaseGridState(
                    batteryCount = row[FactoryHomesteadsTable.batteryCount],
                    batteryWh = row[FactoryHomesteadsTable.baseBatteryWh],
                ),
            storage = storage,
            veins = veins,
            nextVeinSeq = row[FactoryHomesteadsTable.nextVeinSeq],
        )
    }

    private fun ensureStationColumnsInTx() {
        val existingColumns = mutableSetOf<String>()
        org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager.current().exec("PRAGMA table_info(factory_homesteads)") { rs ->
            while (rs.next()) {
                existingColumns.add(rs.getString("name").lowercase())
            }
        }
        val missingAlterStatements =
            listOf(
                "station_action_type" to "ALTER TABLE factory_homesteads ADD COLUMN station_action_type VARCHAR(16) NULL",
                "station_action_ticks" to "ALTER TABLE factory_homesteads ADD COLUMN station_action_ticks INTEGER NULL",
                "station_firmware" to "ALTER TABLE factory_homesteads ADD COLUMN station_firmware TEXT NOT NULL DEFAULT ''",
            )
        for ((columnName, sql) in missingAlterStatements) {
            if (columnName !in existingColumns) {
                org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
                    .current()
                    .exec(sql)
            }
        }
    }
}
