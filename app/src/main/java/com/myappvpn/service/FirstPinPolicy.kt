package com.myappvpn.service

import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.repository.ConfigRepository

/**
 * Connect-time first pin for Auto (pure, unit-tested). The old warm-up micro-tested the top 12
 * pool members by DB ping order, 4 at a time with an 8 s timeout each: on a network where those
 * are blocked (RF mobile: TCP ping fine, TLS killed) it burned 3 waves × ~9.7 s ≈ 29 s before
 * falling back to the observatory's pick. Now:
 *  1. a server we already KNOW works is pinned at once (no test) and the app-path check (T7)
 *     judges it — the last server that passed the app-path check on this network, then the
 *     servers with a fresh VERIFIED stamp (same 24 h rule as [ConfigRepository.balancerHints]),
 *     best [ServerProfile.score] first;
 *  2. nothing known → a short, fully parallel real test of the top [QUICK_TEST_K] pool members,
 *     first success wins;
 *  3. still nothing → the balancer's own pick (observatory "Selects").
 */
object FirstPinPolicy {
    /** Pool members tested in parallel when no known-good server exists. */
    const val QUICK_TEST_K = 8
    /** Wall-clock budget of that quick parallel test (process start + one HEAD). */
    const val QUICK_TEST_BUDGET_MS = 4_000L
    /** Per-request HTTP timeout inside the quick test (must fit the budget after startup). */
    const val QUICK_TEST_HTTP_TIMEOUT_MS = 3_000
    /** Known-good tags kept for connect-time alternatives after the first one. */
    const val MAX_KNOWN_GOOD = 4
    /** A server failing this many times in a row is not "known good" whatever its stamp says. */
    const val MAX_CONSECUTIVE_FAILURES = 3

    /**
     * Pool indices (index == proxy-N) worth pinning without a test, best first: [lastGoodId]
     * (the last app-path-verified pin on the current network) if it is in the pool, then the
     * freshly VERIFIED members by score. Members with [MAX_CONSECUTIVE_FAILURES]+ failures in a
     * row are skipped. At most [MAX_KNOWN_GOOD] entries.
     */
    fun knownGood(
        poolIds: List<String>,
        byId: Map<String, ServerProfile>,
        lastGoodId: String?,
        now: Long = System.currentTimeMillis(),
    ): List<Int> {
        val pool = poolIds.map { byId[it] }
        fun healthy(i: Int) = pool[i]?.let { it.consecutiveFailures < MAX_CONSECUTIVE_FAILURES } == true
        val out = LinkedHashSet<Int>()
        lastGoodId?.let { id -> poolIds.indexOf(id).takeIf { it >= 0 && healthy(it) }?.let { out.add(it) } }
        val present = pool.indices.filter { pool[it] != null }
        val hints = ConfigRepository.balancerHints(present.map { pool[it]!! }, now)
        hints.verifiedIndices.orEmpty()
            .map { present[it] }
            .filter { healthy(it) }
            .sortedBy { pool[it]!!.score() }
            .forEach { out.add(it) }
        return out.take(MAX_KNOWN_GOOD)
    }

    /**
     * Pool indices for the quick parallel test: the first [k] members in pool (latency) order
     * that exist in [byId], skipping [exclude] and ones failing [MAX_CONSECUTIVE_FAILURES]+ times
     * in a row (unless that would leave nothing).
     */
    fun quickTestCandidates(
        poolIds: List<String>,
        byId: Map<String, ServerProfile>,
        exclude: Set<Int> = emptySet(),
        k: Int = QUICK_TEST_K,
    ): List<Int> {
        val present = poolIds.indices.filter { it !in exclude && byId[poolIds[it]] != null }
        val healthy = present.filter { byId[poolIds[it]]!!.consecutiveFailures < MAX_CONSECUTIVE_FAILURES }
        return healthy.ifEmpty { present }.take(k)
    }

    /**
     * Next connect-time alternative after a failed app-path check: the next untried known-good
     * tag first, then the balancer's own pick ([selects]), then the first untried pool member
     * among the top [poolScan].
     */
    fun nextAlternative(
        tried: Set<String>,
        knownGoodTags: List<String>,
        selects: String?,
        poolSize: Int,
        poolScan: Int = 12,
    ): String? {
        knownGoodTags.firstOrNull { it !in tried }?.let { return it }
        if (selects != null && selects !in tried) return selects
        return (0 until minOf(poolSize, poolScan)).asSequence().map { "proxy-$it" }.firstOrNull { it !in tried }
    }
}

/**
 * Last server (id) that passed the connect app-path check, per physical network handle — "last
 * working pin on this network". Process-wide and in memory: a network handle means nothing after
 * a reboot, and the DB's VERIFIED stamps cover the cold case.
 */
class LastGoodPins(private val capacity: Int = 8) {
    private val map = object : LinkedHashMap<Long, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?) = size > capacity
    }

    @Synchronized fun get(network: Long?): String? = network?.let { map[it] }

    @Synchronized fun put(network: Long?, serverId: String) {
        if (network != null) map[network] = serverId
    }

    @Synchronized fun forget(network: Long?, serverId: String) {
        if (network != null && map[network] == serverId) map.remove(network)
    }
}
