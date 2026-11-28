package com.myappvpn.service

import com.myappvpn.data.model.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstPinPolicyTest {

    private val now = System.currentTimeMillis()   // ServerProfile.score() reads the wall clock

    private fun s(
        id: String,
        latency: Int = 100,
        verifiedMinAgo: Long? = null,
        consecutiveFailures: Int = 0,
    ) = ServerProfile(
        id = id, name = id, flag = "", country = "Germany", address = "203.0.113.1", port = 443,
        vlessUri = "vless://$id", latencyMs = latency,
        validationState = if (verifiedMinAgo != null) "VERIFIED" else "REACHABLE",
        verifiedAt = verifiedMinAgo?.let { now - it * 60_000L } ?: 0L,
        consecutiveFailures = consecutiveFailures,
    )

    private fun byId(vararg servers: ServerProfile) = servers.associateBy { it.id }

    // ── knownGood ──

    @Test
    fun noVerifiedAndNoLastGood_knowsNothing() {
        val m = byId(s("a"), s("b"), s("c"))
        assertEquals(emptyList<Int>(), FirstPinPolicy.knownGood(listOf("a", "b", "c"), m, null, now))
    }

    @Test
    fun verifiedServerDeepInThePool_isPinnedFirst() {
        // The field case: top of the pool (by ping) dead, the working one sits at proxy-30.
        val pool = (0 until 50).map { "s$it" }
        val servers = pool.map { if (it == "s30") s(it, latency = 400, verifiedMinAgo = 20) else s(it, latency = 50) }
        val known = FirstPinPolicy.knownGood(pool, servers.associateBy { it.id }, null, now)
        assertEquals(listOf(30), known)
    }

    @Test
    fun lastGoodOnThisNetwork_beatsBetterScoredVerified() {
        val m = byId(s("a", verifiedMinAgo = 5, latency = 50), s("b"), s("c", verifiedMinAgo = 300, latency = 500))
        assertEquals(listOf(2, 0), FirstPinPolicy.knownGood(listOf("a", "b", "c"), m, "c", now))
    }

    @Test
    fun lastGoodThatIsAlsoVerified_isNotListedTwice() {
        val m = byId(s("a", verifiedMinAgo = 5), s("b", verifiedMinAgo = 10))
        assertEquals(listOf(1, 0), FirstPinPolicy.knownGood(listOf("a", "b"), m, "b", now))
    }

    @Test
    fun verifiedOrderedByScore() {
        val m = byId(
            s("slow", latency = 900, verifiedMinAgo = 5),
            s("fast", latency = 80, verifiedMinAgo = 30),
            s("old", latency = 80, verifiedMinAgo = 23 * 60),
        )
        assertEquals(listOf(1, 2, 0), FirstPinPolicy.knownGood(listOf("slow", "fast", "old"), m, null, now))
    }

    @Test
    fun stampsOlderThan24h_andFailingServers_areNotKnownGood() {
        val m = byId(
            s("stale", verifiedMinAgo = 25 * 60),
            s("failing", verifiedMinAgo = 5, consecutiveFailures = 3),
            s("ok", verifiedMinAgo = 60),
        )
        assertEquals(listOf(2), FirstPinPolicy.knownGood(listOf("stale", "failing", "ok"), m, "failing", now))
    }

    @Test
    fun lastGoodOutsideThePool_isIgnored_andMissingRowsKeepIndices() {
        // "gone" has no DB row: indices of the rest must still match proxy-N.
        val m = byId(s("a"), s("c", verifiedMinAgo = 10))
        assertEquals(listOf(2), FirstPinPolicy.knownGood(listOf("a", "gone", "c"), m, "zzz", now))
    }

    @Test
    fun knownGood_isCapped() {
        val pool = (0 until 10).map { "v$it" }
        val m = pool.associateWith { s(it, verifiedMinAgo = 10) }
        assertEquals(FirstPinPolicy.MAX_KNOWN_GOOD, FirstPinPolicy.knownGood(pool, m, null, now).size)
    }

    // ── quickTestCandidates ──

    @Test
    fun quickTest_takesTopKInPoolOrder_skippingExcludedAndFailing() {
        val pool = (0 until 20).map { "s$it" }
        val m = pool.associateWith { s(it, consecutiveFailures = if (it == "s1") 5 else 0) }
        val got = FirstPinPolicy.quickTestCandidates(pool, m, exclude = setOf(0), k = 4)
        assertEquals(listOf(2, 3, 4, 5), got)
    }

    @Test
    fun quickTest_allFailing_stillTestsSomething() {
        val m = byId(s("a", consecutiveFailures = 4), s("b", consecutiveFailures = 9))
        assertEquals(listOf(0, 1), FirstPinPolicy.quickTestCandidates(listOf("a", "b"), m))
    }

    @Test
    fun quickTest_defaultK_andBudgetFitsTheHttpTimeout() {
        val pool = (0 until 50).map { "s$it" }
        val m = pool.associateWith { s(it) }
        assertEquals(FirstPinPolicy.QUICK_TEST_K, FirstPinPolicy.quickTestCandidates(pool, m).size)
        assertTrue(FirstPinPolicy.QUICK_TEST_HTTP_TIMEOUT_MS < FirstPinPolicy.QUICK_TEST_BUDGET_MS)
    }

    // ── LastGoodPins ──

    @Test
    fun lastGoodPins_perNetwork_forgetOnlyMatching() {
        val p = LastGoodPins(capacity = 2)
        assertNull(p.get(null))
        p.put(1L, "a"); p.put(2L, "b")
        assertEquals("a", p.get(1L))
        p.forget(1L, "x")
        assertEquals("a", p.get(1L))
        p.forget(1L, "a")
        assertNull(p.get(1L))
        p.put(null, "c")   // no network → nothing remembered
        p.put(3L, "c"); p.put(4L, "d")   // capacity 2 → oldest (2) evicted
        assertNull(p.get(2L))
        assertEquals("d", p.get(4L))
    }
}
