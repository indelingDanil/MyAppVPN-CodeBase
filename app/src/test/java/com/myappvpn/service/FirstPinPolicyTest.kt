package com.myappvpn.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class FirstPinPolicyTest {

    private val pool = (0 until 10).map { "s$it" }

    // ── knownGood (per-network ledger) ──

    @Test
    fun noRecentSuccesses_knowsNothing() {
        assertEquals(emptyList<Int>(), FirstPinPolicy.knownGood(pool, emptyList()))
    }

    @Test
    fun recentSuccessDeepInThePool_isPinnedFirst_inLedgerOrder() {
        // The field case: the working one sits deep in the pool; most recent success first.
        assertEquals(listOf(7, 2), FirstPinPolicy.knownGood(pool, listOf("s7", "s2")))
    }

    @Test
    fun knownGood_skipsBlackholesTriedAndUnknown_capped() {
        val recent = listOf("gone", "s1", "s2", "s3", "s4", "s5", "s6")
        val known = FirstPinPolicy.knownGood(
            pool, recent, blackholeTags = setOf("proxy-2"), excludeIds = setOf("s3"),
        )
        assertEquals(listOf(1, 4, 5), known)
        assertEquals(FirstPinPolicy.MAX_KNOWN_GOOD, known.size)
    }

    // ── searchOrder ──

    @Test
    fun searchOrder_poolOrder_skipsTriedBlackholesAndMissing_capped() {
        val present = pool.toSet() - "s4"
        val order = FirstPinPolicy.searchOrder(
            pool, present, excludeIds = setOf("s0", "s1"), blackholeTags = setOf("proxy-3"), max = 4,
        )
        assertEquals(listOf(2, 5, 6, 7), order)
    }

    @Test
    fun searchOrder_walksTheWholePool_notJustTheFirstDozen() {
        val big = (0 until 50).map { "s$it" }
        val tried = (0 until 40).map { "s$it" }.toSet()
        assertEquals((40 until 50).toList(), FirstPinPolicy.searchOrder(big, big.toSet(), tried))
    }

    @Test
    fun untriedLeft_countsNonBlackholeUntried() {
        assertEquals(10, FirstPinPolicy.untriedLeft(pool, emptySet(), emptySet()))
        assertEquals(7, FirstPinPolicy.untriedLeft(pool, setOf("s0", "s1"), setOf("proxy-9")))
        assertEquals(0, FirstPinPolicy.untriedLeft(pool, pool.toSet() - "s9", setOf("proxy-9")))
    }

    // ── nextAlternative ──

    @Test
    fun nextAlternative_knownGoodThenSelectsThenWholePool() {
        assertEquals("proxy-5", FirstPinPolicy.nextAlternative(setOf("proxy-0"), listOf("proxy-5"), "proxy-2", 10))
        assertEquals("proxy-2", FirstPinPolicy.nextAlternative(setOf("proxy-0", "proxy-5"), listOf("proxy-5"), "proxy-2", 10))
        val tried = (0 until 30).map { "proxy-$it" }.toSet()
        assertEquals("proxy-30", FirstPinPolicy.nextAlternative(tried, emptyList(), null, 50))
        assertNull(FirstPinPolicy.nextAlternative(tried, emptyList(), null, 30))
    }

    @Test
    fun nextAlternative_neverABlackhole() {
        val holes = setOf("proxy-0", "proxy-1", "proxy-7")
        assertEquals("proxy-2", FirstPinPolicy.nextAlternative(emptySet(), listOf("proxy-7"), "proxy-1", 10, holes))
        assertNull(FirstPinPolicy.nextAlternative(emptySet(), emptyList(), "proxy-0", 0, holes))
        assertTrue(!FirstPinPolicy.pinnable("proxy-1", holes))
        assertTrue(FirstPinPolicy.pinnable("proxy-2", holes))
        assertTrue(!FirstPinPolicy.pinnable(null, holes))
    }

    // ── firstSuccessRolling (virtual time) ──

    @Test
    fun rolling_firstSuccessWins_andCancelsTheRest() = runTest {
        val cancelled = AtomicInteger(0)
        val r = FirstPinPolicy.firstSuccessRolling(listOf(1, 2, 3), concurrency = 3, budgetMs = 20_000) { i ->
            try {
                delay(if (i == 2) 1_000 else 5_000)
                if (i == 2) "ok-$i" else null
            } catch (e: CancellationException) {
                cancelled.incrementAndGet()
                throw e
            }
        }
        assertEquals("ok-2", r)
        assertEquals(1_000, currentTime)
        assertEquals(2, cancelled.get())
    }

    @Test
    fun rolling_neverMoreThanConcurrency_andRefillsAsSlotsFree() = runTest {
        val running = AtomicInteger(0)
        var peak = 0
        val started = mutableListOf<Int>()
        val r = FirstPinPolicy.firstSuccessRolling((0 until 20).toList(), concurrency = 6, budgetMs = 60_000) { i ->
            started += i
            peak = maxOf(peak, running.incrementAndGet())
            try {
                delay(if (i % 2 == 0) 1_000 else 3_000)
                if (i == 13) "win" else null
            } finally {
                running.decrementAndGet()
            }
        }
        assertEquals("win", r)
        assertEquals(6, peak)
        assertEquals((0..13).toList(), started.take(14))   // started in pool order
    }

    @Test
    fun rolling_budgetCutsTheSearch() = runTest {
        val finished = AtomicInteger(0)
        val r = FirstPinPolicy.firstSuccessRolling(
            (0 until 24).toList(), concurrency = 6, budgetMs = 20_000,
            onFinished = { _, done -> finished.set(done) },
        ) { delay(7_000); null as String? }
        assertNull(r)
        assertEquals(20_000, currentTime)
        assertEquals(12, finished.get())   // two full waves of 6 finished, the third was cut
    }

    @Test
    fun rolling_allFail_returnsNullEarly_exceptionsCountAsFailures() = runTest {
        val finished = AtomicInteger(0)
        val r = FirstPinPolicy.firstSuccessRolling(
            listOf(1, 2, 3), concurrency = 2, budgetMs = 20_000,
            onFinished = { _, done -> finished.set(done) },
        ) { i ->
            delay(1_000)
            if (i == 2) throw IllegalStateException("boom")
            null as String?
        }
        assertNull(r)
        assertEquals(2_000, currentTime)
        assertEquals(3, finished.get())
    }

    @Test
    fun rolling_emptyIsNull() = runTest {
        assertNull(FirstPinPolicy.firstSuccessRolling(emptyList<Int>(), 6, 1_000) { "x" })
    }
}
