package com.myappvpn.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * DB v7: per-network server health (see [com.myappvpn.data.repository.ServerHealthLedger]).
 * One row per (network key, server id). Not linked to `servers` by a foreign key on purpose: a
 * server that drops out of a subscription and comes back keeps its history; old rows are pruned
 * by age instead.
 */
@Entity(tableName = "server_health", primaryKeys = ["netKey", "serverId"])
data class ServerHealthRow(
    val netKey: String,
    val serverId: String,
    val consecutiveFailures: Int = 0,
    val lastFailAt: Long = 0L,
    val lastSuccessAt: Long = 0L,
)

@Dao
abstract class ServerHealthDao {

    @Query("SELECT * FROM server_health WHERE netKey = :netKey AND serverId = :serverId LIMIT 1")
    abstract suspend fun get(netKey: String, serverId: String): ServerHealthRow?

    @Query("SELECT * FROM server_health WHERE netKey = :netKey")
    abstract suspend fun forNetwork(netKey: String): List<ServerHealthRow>

    @Query(
        "SELECT serverId FROM server_health WHERE netKey = :netKey AND lastSuccessAt > :since " +
            "AND lastSuccessAt >= lastFailAt ORDER BY lastSuccessAt DESC"
    )
    abstract suspend fun recentSuccesses(netKey: String, since: Long): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsert(row: ServerHealthRow)

    /** Drops rows with no event since [before] (both timestamps older). */
    @Query("DELETE FROM server_health WHERE lastFailAt < :before AND lastSuccessAt < :before")
    abstract suspend fun pruneOlderThan(before: Long)

    @Transaction
    open suspend fun recordSuccess(netKey: String, serverId: String, atMs: Long) {
        val old = get(netKey, serverId)
        upsert(
            (old ?: ServerHealthRow(netKey, serverId))
                .copy(consecutiveFailures = 0, lastSuccessAt = maxOf(atMs, old?.lastSuccessAt ?: 0L))
        )
    }

    @Transaction
    open suspend fun recordFailure(netKey: String, serverId: String, atMs: Long) {
        val old = get(netKey, serverId) ?: ServerHealthRow(netKey, serverId)
        upsert(
            old.copy(
                consecutiveFailures = (old.consecutiveFailures + 1).coerceAtMost(1_000),
                lastFailAt = maxOf(atMs, old.lastFailAt),
            )
        )
    }
}
