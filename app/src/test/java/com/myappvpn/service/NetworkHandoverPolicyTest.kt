package com.myappvpn.service

import com.myappvpn.service.NetworkHandoverPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkHandoverPolicyTest {

    private val wifi = 100L
    private val mobile = 200L
    private val wifi2 = 300L

    /** Session where Xray started on Wi-Fi at t=0 and the callback reported Wi-Fi right after. */
    private fun session(): NetworkHandoverPolicy = NetworkHandoverPolicy(
        debounceMs = 1_500, minRestartIntervalMs = 5_000, settleWindowMs = 5_000,
    ).apply {
        onXrayStarted(wifi, 0)
        assertFalse(onNetworkAvailable(wifi, 100))
    }

    @Test
    fun firstReportOfTheSameNetwork_isNotAHandover() {
        val p = session()
        assertEquals(Decision.None, p.decide(10_000))
        assertFalse(p.unsettledSince(10_000, 12_000))
    }

    @Test
    fun repeatedReportOfTheSameNetwork_isNotAHandover() {
        val p = session()
        assertFalse(p.onNetworkAvailable(wifi, 20_000))
        assertEquals(Decision.None, p.decide(25_000))
    }

    @Test
    fun firstReportOfAnotherNetworkThanXrayUses_isAHandover() {
        // Network switched between the Xray start and the callback registration.
        val p = NetworkHandoverPolicy()
        p.onXrayStarted(wifi, 0)
        assertTrue(p.onNetworkAvailable(mobile, 10_000))
        assertEquals(Decision.Wait(1_500), p.decide(10_000))
        assertEquals(Decision.Restart, p.decide(11_500))
    }

    @Test
    fun xrayStartedWithoutKnownNetwork_adoptsTheFirstOne() {
        val p = NetworkHandoverPolicy()
        p.onXrayStarted(null, 0)
        assertFalse(p.onNetworkAvailable(wifi, 100))
        assertEquals(Decision.None, p.decide(10_000))
        assertTrue(p.onNetworkAvailable(mobile, 20_000))
        assertEquals(Decision.Restart, p.decide(21_500))
    }

    @Test
    fun handover_debouncedThenRestart_thenNone() {
        val p = session()
        assertTrue(p.onNetworkAvailable(mobile, 30_000))
        assertEquals(Decision.Wait(1_500), p.decide(30_000))
        assertEquals(Decision.Wait(500), p.decide(31_000))
        assertEquals(Decision.Restart, p.decide(31_500))
        p.onXrayStarted(mobile, 31_600)
        assertEquals(Decision.None, p.decide(40_000))
    }

    @Test
    fun burstOfChanges_coalescedIntoOneRestartAfterTheLastOne() {
        val p = session()
        p.onNetworkAvailable(mobile, 30_000)
        p.onNetworkAvailable(wifi2, 31_000)   // within the debounce → timer restarts
        assertEquals(Decision.Wait(1_000), p.decide(31_500))
        assertEquals(Decision.Restart, p.decide(32_500))
    }

    @Test
    fun flapBackToXraysNetwork_needsNoRestart() {
        val p = session()
        p.onNetworkAvailable(mobile, 30_000)
        p.onNetworkAvailable(wifi, 30_800)
        assertEquals(Decision.None, p.decide(35_000))
    }

    @Test
    fun rateLimit_atMostOneRestartPerInterval() {
        val p = session()
        p.onNetworkAvailable(mobile, 30_000)
        assertEquals(Decision.Restart, p.decide(31_500))
        p.onXrayStarted(mobile, 31_500)
        // Back to Wi-Fi right after the restart: debounce passes at 34 000, rate limit at 36 500.
        p.onNetworkAvailable(wifi, 32_500)
        assertEquals(Decision.Wait(1_500), p.decide(32_500))
        assertEquals(Decision.Wait(2_500), p.decide(34_000))
        assertEquals(Decision.Restart, p.decide(36_500))
    }

    @Test
    fun anyXrayStart_countsForTheRateLimit_andForTheNetwork() {
        val p = session()
        p.onNetworkAvailable(mobile, 30_000)
        // A user switch restarted Xray on the new network before the debounce ran out.
        p.onXrayStarted(mobile, 30_500)
        assertEquals(Decision.None, p.decide(32_000))
    }

    @Test
    fun noNetwork_nothingToRestartOnto_untilANewOneArrives() {
        val p = session()
        assertTrue(p.onNetworkLost(wifi, 30_000))
        assertEquals(Decision.None, p.decide(40_000))
        assertTrue(p.unsettledSince(40_000, 41_000))   // checks without a network don't count
        assertTrue(p.onNetworkAvailable(mobile, 50_000))
        assertEquals(Decision.Restart, p.decide(51_500))
    }

    @Test
    fun lostAndBackOnTheSameNetwork_countsAsChangeButNeedsNoRestart() {
        val p = session()
        p.onNetworkLost(wifi, 30_000)
        assertTrue(p.onNetworkAvailable(wifi, 31_000))
        assertEquals(Decision.None, p.decide(40_000))
        assertTrue(p.unsettledSince(33_000, 34_000))
    }

    @Test
    fun lossOfAnotherNetwork_isIgnored() {
        val p = session()
        assertFalse(p.onNetworkLost(mobile, 30_000))
        assertEquals(Decision.None, p.decide(40_000))
        assertFalse(p.unsettledSince(30_000, 31_000))
    }

    @Test
    fun unsettled_checkOverlappingOrJustAfterAChange() {
        val p = session()
        p.onNetworkAvailable(mobile, 30_000)
        p.onXrayStarted(mobile, 31_500)
        // During the check.
        assertTrue(p.unsettledSince(29_000, 31_000))
        // Started less than the settle window after the change.
        assertTrue(p.unsettledSince(34_000, 36_000))
        // Started after the window → trustworthy.
        assertFalse(p.unsettledSince(35_001, 37_000))
        // Ended before the change → trustworthy.
        assertFalse(p.unsettledSince(20_000, 29_000))
    }

    @Test
    fun unsettled_whileXrayStillRunsOnTheOldNetwork() {
        val p = session()
        p.onNetworkAvailable(mobile, 30_000)
        // Long after the change but the restart hasn't happened (e.g. blocked behind a connect).
        assertTrue(p.unsettledSince(60_000, 61_000))
    }

    @Test
    fun settleRemaining() {
        val p = session()
        assertEquals(0L, p.settleRemainingMs(1_000))
        p.onNetworkAvailable(mobile, 30_000)
        assertEquals(5_000L, p.settleRemainingMs(30_000))
        assertEquals(2_000L, p.settleRemainingMs(33_000))
        assertEquals(0L, p.settleRemainingMs(40_000))
    }

    @Test
    fun reset_forgetsThePreviousSession() {
        val p = session()
        p.onNetworkAvailable(mobile, 30_000)
        p.reset()
        assertEquals(Decision.None, p.decide(40_000))
        assertFalse(p.unsettledSince(40_000, 41_000))
        p.onXrayStarted(mobile, 50_000)
        assertFalse(p.onNetworkAvailable(mobile, 50_100))
    }
}
