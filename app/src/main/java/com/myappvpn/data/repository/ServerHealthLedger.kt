// TEMP STUB — replaced by POOL
package com.myappvpn.data.repository

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

interface ServerHealthLedger {
    suspend fun recordSuccess(net: NetworkKey, serverId: String, atMs: Long = System.currentTimeMillis())
    suspend fun recordFailure(net: NetworkKey, serverId: String, atMs: Long = System.currentTimeMillis())
    suspend fun isCoolingDown(net: NetworkKey, serverId: String, nowMs: Long = System.currentTimeMillis()): Boolean
    suspend fun recentSuccesses(net: NetworkKey, withinMs: Long): List<String>
}

/** In-memory stand-in so the CONNECT branch compiles and runs on its own. */
@Singleton
class InMemoryServerHealthLedgerStub @Inject constructor() : ServerHealthLedger {
    private val ok = HashMap<Pair<String, String>, Long>()
    private val fail = HashMap<Pair<String, String>, Pair<Long, Int>>()

    override suspend fun recordSuccess(net: NetworkKey, serverId: String, atMs: Long) { synchronized(this) {
        ok[net.value to serverId] = atMs
        fail.remove(net.value to serverId) } 
    }

    override suspend fun recordFailure(net: NetworkKey, serverId: String, atMs: Long) { synchronized(this) {
        val n = (fail[net.value to serverId]?.second ?: 0) + 1
        fail[net.value to serverId] = atMs to n
        ok.remove(net.value to serverId) } 
    }

    override suspend fun isCoolingDown(net: NetworkKey, serverId: String, nowMs: Long): Boolean = synchronized(this) {
        val (at, n) = fail[net.value to serverId] ?: return@synchronized false
        val cooldown = minOf(10 * 60_000L shl (n - 1).coerceIn(0, 4), 2 * 60 * 60_000L)
        nowMs - at < cooldown
    }

    override suspend fun recentSuccesses(net: NetworkKey, withinMs: Long): List<String> = synchronized(this) {
        val cutoff = System.currentTimeMillis() - withinMs
        ok.filter { it.key.first == net.value && it.value >= cutoff }
            .entries.sortedByDescending { it.value }.map { it.key.second }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ServerHealthLedgerStubModule {
    @Binds abstract fun bindLedger(impl: InMemoryServerHealthLedgerStub): ServerHealthLedger
}
