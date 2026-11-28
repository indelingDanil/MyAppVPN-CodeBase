package com.myappvpn.data.repository

import com.myappvpn.data.model.ServerProfile
import kotlin.math.ceil
import kotlin.random.Random

/**
 * Pure Auto-pool selection (used by [ConfigRepository.getBalancerPool]; unit-tested).
 *
 * Order ([order]):
 *  1. servers that recently worked on THIS network (ledger), most recent first;
 *  2. then everything else by: never-failed-here before failed-here (cooldown over) →
 *     not a known TCP timeout (latencyMs = 0) before known timeouts → [ServerProfile.subRank]
 *     (subscription order, best-first) → measured latency (tie-breaker; unmeasured last) → id.
 *
 * Selection ([select]): skip [Inputs.tried] and [Inputs.coolingDown]; fill `limit - exploration`
 * main slots greedily in that order under diversity caps (≤ [PER_ADDRESS_CAP] per host/IP, ≤ 60 %
 * of the pool per transport key "protocol/transport/security" when more than one exists), keeping
 * up to [HY2_RESERVE] (≤ limit/5) slots for Hysteria2 (they are often ranked/measured worse but
 * survive where TCP is throttled); then [EXPLORATION_SLOTS] (≤ limit/5) random picks from the
 * remainder (seeded → stable per session), so deep servers get probed too. If that leaves fewer
 * than `limit`, relax step by step: exploration (fill in order) → diversity caps → cooldown →
 * finally `tried` (so a pool is never empty while servers exist; tried ones go last).
 */
object BalancerPoolPolicy {
    const val EXPLORATION_SLOTS = 5
    const val HY2_RESERVE = 10
    const val PER_ADDRESS_CAP = 2
    const val TRANSPORT_SHARE = 0.6

    class Inputs(
        val candidates: List<ServerProfile>,
        val recentSuccesses: List<String> = emptyList(),
        val coolingDown: Set<String> = emptySet(),
        val failedBefore: Set<String> = emptySet(),
        val tried: Set<String> = emptySet(),
        val seed: Long = 0L,
    )

    fun transportKey(s: ServerProfile): String = "${s.protocol}/${s.transport}/${s.security}"

    private fun addressKey(s: ServerProfile): String = s.address.trim().lowercase()

    fun order(
        candidates: List<ServerProfile>,
        recentSuccesses: List<String>,
        failedBefore: Set<String>,
    ): List<ServerProfile> {
        val recentIdx = HashMap<String, Int>(recentSuccesses.size * 2)
        recentSuccesses.forEachIndexed { i, id -> recentIdx.putIfAbsent(id, i) }
        return candidates.sortedWith(
            compareBy<ServerProfile> { recentIdx[it.id] ?: Int.MAX_VALUE }
                .thenBy { it.id in failedBefore }
                .thenBy { it.latencyMs == 0 }
                .thenBy { it.subRank }
                .thenBy { if (it.latencyMs > 0) it.latencyMs else Int.MAX_VALUE }
                .thenBy { it.id }
        )
    }

    fun select(inputs: Inputs, limit: Int): List<ServerProfile> {
        if (limit <= 0 || inputs.candidates.isEmpty()) return emptyList()
        val ordered = order(inputs.candidates.distinctBy { it.id }, inputs.recentSuccesses, inputs.failedBefore)
        val fresh = ordered.filter { it.id !in inputs.tried && it.id !in inputs.coolingDown }

        val result = ArrayList<ServerProfile>(limit)
        val taken = HashSet<String>()
        val perAddress = HashMap<String, Int>()
        val perTransport = HashMap<String, Int>()
        val multiTransport = fresh.asSequence().map(::transportKey).distinct().take(2).count() > 1
        val transportCap = if (multiTransport) ceil(limit * TRANSPORT_SHARE).toInt().coerceAtLeast(1) else Int.MAX_VALUE

        fun capsOk(s: ServerProfile) =
            (perAddress[addressKey(s)] ?: 0) < PER_ADDRESS_CAP &&
                (perTransport[transportKey(s)] ?: 0) < transportCap

        fun take(s: ServerProfile) {
            result += s
            taken += s.id
            perAddress.merge(addressKey(s), 1, Int::plus)
            perTransport.merge(transportKey(s), 1, Int::plus)
        }

        // ── main slots ──
        val exploration = if (fresh.size > limit) minOf(EXPLORATION_SLOTS, limit / 5) else 0
        val mainSlots = limit - exploration
        val hy2Reserve = minOf(HY2_RESERVE, limit / 5, fresh.count { it.isHysteria2 })
        var nonHy2 = 0
        for (s in fresh) {   // pass 1: leave room for Hysteria2
            if (result.size >= mainSlots) break
            if (!capsOk(s)) continue
            if (!s.isHysteria2) {
                if (nonHy2 >= mainSlots - hy2Reserve) continue
                nonHy2++
            }
            take(s)
        }
        for (s in fresh) {   // pass 2: unused reserve goes to whoever is next
            if (result.size >= mainSlots) break
            if (s.id !in taken && capsOk(s)) take(s)
        }
        val rank = HashMap<String, Int>(ordered.size * 2).also { m -> ordered.forEachIndexed { i, s -> m[s.id] = i } }
        result.sortBy { rank[it.id] }

        // ── exploration: random picks from the remainder (stable for a given seed) ──
        if (exploration > 0) {
            val rnd = Random(inputs.seed)
            for (s in fresh.filter { it.id !in taken }.shuffled(rnd)) {
                if (result.size >= limit) break
                if (capsOk(s)) take(s)
            }
        }

        // ── relaxation ──
        fun fill(source: List<ServerProfile>, checkCaps: Boolean) {
            for (s in source) {
                if (result.size >= limit) return
                if (s.id !in taken && (!checkCaps || capsOk(s))) take(s)
            }
        }
        fill(fresh, checkCaps = true)                                   // exploration relaxed
        fill(fresh, checkCaps = false)                                  // diversity relaxed
        fill(ordered.filter { it.id !in inputs.tried }, checkCaps = false)  // cooldown relaxed
        fill(ordered, checkCaps = false)                                // tried relaxed (last resort)
        return result
    }
}
