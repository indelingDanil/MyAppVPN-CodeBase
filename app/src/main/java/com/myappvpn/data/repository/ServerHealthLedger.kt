package com.myappvpn.data.repository

import com.myappvpn.data.db.ServerHealthDao
import com.myappvpn.data.db.ServerHealthRow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-network server health: what worked / failed on THIS network (a server blocked on one mobile
 * operator often works on home Wi-Fi). This is what Auto-pool selection uses
 * ([ConfigRepository.getBalancerPool]); the global ServerProfile counters (markFailed,
 * consecutiveFailures) are kept only for the UI. Persisted in Room (`server_health`).
 */
interface ServerHealthLedger {
    suspend fun recordSuccess(net: NetworkKey, serverId: String, atMs: Long = System.currentTimeMillis())
    suspend fun recordFailure(net: NetworkKey, serverId: String, atMs: Long = System.currentTimeMillis())

    /** true if failed on this network recently (cooldown grows with consecutive failures, see [Cooldown]). */
    suspend fun isCoolingDown(net: NetworkKey, serverId: String, nowMs: Long = System.currentTimeMillis()): Boolean

    /** ids that succeeded on this network within [withinMs] (and have not failed since), most recent first. */
    suspend fun recentSuccesses(net: NetworkKey, withinMs: Long): List<String>

    /** One-query snapshot for pool building: ids cooling down on [net] now, and ids that ever failed there. */
    suspend fun snapshot(net: NetworkKey, nowMs: Long = System.currentTimeMillis()): Snapshot

    class Snapshot(val coolingDown: Set<String>, val failedBefore: Set<String>)

    /** Cooldown math (pure). */
    object Cooldown {
        const val BASE_MS = 10 * 60_000L
        const val CAP_MS = 2 * 60 * 60_000L

        /** 1 failure → 10 min, then ×2 per consecutive failure (20, 40, 80 min), capped at 2 h. 0 → 0. */
        fun durationMs(consecutiveFailures: Int): Long {
            if (consecutiveFailures <= 0) return 0L
            val shift = (consecutiveFailures - 1).coerceAtMost(10)
            return (BASE_MS shl shift).coerceAtMost(CAP_MS)
        }

        fun isCoolingDown(row: ServerHealthRow?, nowMs: Long): Boolean {
            if (row == null || row.consecutiveFailures <= 0) return false
            if (row.lastSuccessAt > row.lastFailAt) return false
            val age = nowMs - row.lastFailAt
            return age in 0 until durationMs(row.consecutiveFailures)
        }
    }
}

@Singleton
class RoomServerHealthLedger @Inject constructor(
    private val dao: ServerHealthDao,
) : ServerHealthLedger {

    private companion object {
        /** Rows with no event for this long are dropped (the network was probably left for good). */
        const val RETENTION_MS = 30L * 24 * 60 * 60_000L
        const val PRUNE_EVERY_MS = 6 * 60 * 60_000L
    }

    private val lastPrune = AtomicLong(0L)

    override suspend fun recordSuccess(net: NetworkKey, serverId: String, atMs: Long) {
        dao.recordSuccess(net.value, serverId, atMs)
        maybePrune(atMs)
    }

    override suspend fun recordFailure(net: NetworkKey, serverId: String, atMs: Long) {
        dao.recordFailure(net.value, serverId, atMs)
        maybePrune(atMs)
    }

    override suspend fun isCoolingDown(net: NetworkKey, serverId: String, nowMs: Long): Boolean =
        ServerHealthLedger.Cooldown.isCoolingDown(dao.get(net.value, serverId), nowMs)

    override suspend fun recentSuccesses(net: NetworkKey, withinMs: Long): List<String> =
        dao.recentSuccesses(net.value, System.currentTimeMillis() - withinMs)

    override suspend fun snapshot(net: NetworkKey, nowMs: Long): ServerHealthLedger.Snapshot {
        val rows = dao.forNetwork(net.value)
        return ServerHealthLedger.Snapshot(
            coolingDown = rows.filter { ServerHealthLedger.Cooldown.isCoolingDown(it, nowMs) }.mapTo(HashSet()) { it.serverId },
            failedBefore = rows.filter { it.consecutiveFailures > 0 }.mapTo(HashSet()) { it.serverId },
        )
    }

    private suspend fun maybePrune(nowMs: Long) {
        val last = lastPrune.get()
        if (nowMs - last < PRUNE_EVERY_MS || !lastPrune.compareAndSet(last, nowMs)) return
        runCatching { dao.pruneOlderThan(nowMs - RETENTION_MS) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }
}
