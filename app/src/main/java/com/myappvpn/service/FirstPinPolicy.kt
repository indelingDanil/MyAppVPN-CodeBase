package com.myappvpn.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Auto: which server to pin, and how to find one (pure, unit-tested). sing-box urltest /
 * mihomo style: a real request through each candidate, bounded concurrency, waves over the
 * whole pool in its (subscription, best-first) order, first success wins.
 *
 *  1. Known-good: servers that passed the apps' path on THIS network recently (per-network
 *     ledger, [knownGood]) are pinned at once without a test — the app-path check that follows
 *     is the verdict; when it fails the walk goes on with the next known-good one, then with
 *     searches (it never just gives up).
 *  2. Search ([searchOrder] + [firstSuccessRolling]): rolling waves of side tests, at most
 *     [SEARCH_CONCURRENCY] at a time, each up to [PROBE_TIMEOUT_MS], the whole search cut at
 *     [SEARCH_BUDGET_MS] and [SEARCH_MAX_CANDIDATES] tests. A test = a throwaway Xray process +
 *     generate_204 + a ≥64 KB download (see XrayMicroTest.quickProbe), so "TSPU freeze" servers
 *     (connections to datacenter IPs stall after ~16-20 KB) fail it.
 *  3. Nothing → the observatory's own pick, unless it is a blackhole member.
 */
object FirstPinPolicy {
    /**
     * Side tests running at once. Each is an Xray process (~25-35 MB RSS, a REALITY/TLS
     * handshake): 6 keeps a mid-range phone responsive on weak 4G (the field failure was 50
     * simultaneous handshakes) while still covering ~15 servers in [SEARCH_BUDGET_MS].
     */
    const val SEARCH_CONCURRENCY = 6
    /** One side test, start to finish (process start + port + generate_204 + download). */
    const val PROBE_TIMEOUT_MS = 7_000L
    /** SOCKS port of the test Xray must accept within this (else an explicit "not started" failure). */
    const val PORT_WAIT_MS = 2_500L
    /** Wall-clock budget of one search. */
    const val SEARCH_BUDGET_MS = 20_000L
    /** Tests launched per search at most (bounds processes / data per search). */
    const val SEARCH_MAX_CANDIDATES = 24
    /** Known-good tags kept for connect-time alternatives after the first one. */
    const val MAX_KNOWN_GOOD = 3
    /** "Recently worked on this network" window for the ledger. */
    const val KNOWN_GOOD_WITHIN_MS = 3 * 24 * 60 * 60_000L

    /**
     * Pool indices (index == proxy-N) worth pinning without a test, best first: the members of
     * [recentSuccessIds] (ledger: passed the apps' path on this network, most recent first),
     * minus [blackholeTags] and [excludeIds]. At most [MAX_KNOWN_GOOD].
     */
    fun knownGood(
        poolIds: List<String>,
        recentSuccessIds: List<String>,
        blackholeTags: Set<String> = emptySet(),
        excludeIds: Set<String> = emptySet(),
    ): List<Int> = recentSuccessIds.asSequence()
        .filter { it !in excludeIds }
        .map { poolIds.indexOf(it) }
        .filter { it >= 0 && "proxy-$it" !in blackholeTags }
        .distinct()
        .take(MAX_KNOWN_GOOD)
        .toList()

    /**
     * Pool indices to side-test, in pool order (the pool already comes best-first for this
     * network): skips [excludeIds] (tried this session), [blackholeTags], [excludeIdx] and ids
     * not in [present] (unknown to the DB). At most [max].
     */
    fun searchOrder(
        poolIds: List<String>,
        present: Set<String>,
        excludeIds: Set<String> = emptySet(),
        blackholeTags: Set<String> = emptySet(),
        excludeIdx: Set<Int> = emptySet(),
        max: Int = SEARCH_MAX_CANDIDATES,
    ): List<Int> = poolIds.indices.asSequence()
        .filter { it !in excludeIdx && "proxy-$it" !in blackholeTags }
        .filter { poolIds[it] in present && poolIds[it] !in excludeIds }
        .take(max)
        .toList()

    /** Untried, non-blackhole members left in the pool (0 = slice exhausted → escalate). */
    fun untriedLeft(poolIds: List<String>, triedIds: Set<String>, blackholeTags: Set<String>): Int =
        poolIds.indices.count { "proxy-$it" !in blackholeTags && poolIds[it] !in triedIds }

    /**
     * Next re-pin target without a side test: the next untried known-good tag, then the
     * observatory's pick ([selects]), then the first untried member of the WHOLE pool (not just
     * the first dozen). Blackhole members (quarantined / guarded outbounds) are never returned.
     */
    fun nextAlternative(
        tried: Set<String>,
        knownGoodTags: List<String>,
        selects: String?,
        poolSize: Int,
        blackholeTags: Set<String> = emptySet(),
    ): String? {
        fun ok(t: String) = t !in tried && t !in blackholeTags
        knownGoodTags.firstOrNull { ok(it) }?.let { return it }
        if (selects != null && ok(selects)) return selects
        return (0 until poolSize).asSequence().map { "proxy-$it" }.firstOrNull { ok(it) }
    }

    /** Is [tag] usable as a pin? (Not null, not a blackhole member.) */
    fun pinnable(tag: String?, blackholeTags: Set<String>): Boolean = tag != null && tag !in blackholeTags

    /**
     * Rolling waves: runs [test] over [items] in order, at most [concurrency] at a time (a new
     * one starts as soon as a slot frees up), and returns the FIRST non-null result. The rest
     * are cancelled at once ([test] must be cancellable). Null if none succeeded within
     * [budgetMs]. [onFinished] is called with the item after each test that completed without
     * success (not for cancelled ones) — callers count / record them.
     */
    suspend fun <T, R : Any> firstSuccessRolling(
        items: List<T>,
        concurrency: Int,
        budgetMs: Long,
        onFinished: (item: T, done: Int) -> Unit = { _, _ -> },
        test: suspend (T) -> R?,
    ): R? {
        if (items.isEmpty()) return null
        return withTimeoutOrNull(budgetMs) {
            coroutineScope {
                val winner = CompletableDeferred<R?>()
                val sem = Semaphore(concurrency.coerceAtLeast(1))
                val remaining = AtomicInteger(items.size)
                val done = AtomicInteger(0)
                val jobs = items.map { item ->
                    launch {
                        try {
                            sem.withPermit {
                                if (winner.isCompleted) return@withPermit
                                val r = try {
                                    test(item)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                                if (r != null) winner.complete(r)
                                else onFinished(item, done.incrementAndGet())
                            }
                        } finally {
                            if (remaining.decrementAndGet() == 0) winner.complete(null)
                        }
                    }
                }
                val r = winner.await()
                jobs.forEach { it.cancel() }
                r
            }
        }
    }
}
