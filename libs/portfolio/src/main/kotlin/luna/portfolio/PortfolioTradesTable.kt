package luna.portfolio

import org.jetbrains.exposed.v1.core.Table

internal object PortfolioTradesTable : Table("portfolio_trades") {
    val id = varchar("id", 64)
    val ownerId = varchar("owner_id", 64).index()
    val market = varchar("market", 8)
    val symbol = varchar("symbol", 24)
    val name = varchar("name", 128).nullable()
    val side = varchar("side", 8)
    val quantity = varchar("quantity", 48)
    val price = varchar("price", 48)
    val currency = varchar("currency", 8)
    val fee = varchar("fee", 48)
    val tax = varchar("tax", 48)
    val note = text("note").nullable()
    val tradedAt = long("traded_at")
    val createdAt = long("created_at")
    val updatedAt = long("updated_at")
    val deletedAt = long("deleted_at").nullable()
    val seq = long("seq").default(0L)

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, ownerId, deletedAt, market, symbol, tradedAt)
        index(isUnique = false, ownerId, deletedAt, tradedAt)
    }
}
