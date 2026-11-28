package com.myappvpn.service

import com.myappvpn.domain.validation.AppPathResult
import com.myappvpn.service.AppPathPolicy.ConnectDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPathPolicyTest {

    private fun decide(
        r: AppPathResult, auto: Boolean = false, retried: Boolean = false,
        alts: Int = 0, hasAlt: Boolean = false,
    ) = AppPathPolicy.onConnectCheck(r, auto, retried, alts, hasAlt)

    @Test
    fun okConnectsVerified() {
        assertEquals(ConnectDecision.CONNECTED_OK, decide(AppPathResult.OK))
        assertEquals(ConnectDecision.CONNECTED_OK, decide(AppPathResult.OK, auto = true, retried = true, alts = 2))
    }

    @Test
    fun unsupportedFallsBackToOldBehaviour() {
        assertEquals(ConnectDecision.CONNECTED_UNVERIFIED, decide(AppPathResult.UNSUPPORTED))
        assertEquals(ConnectDecision.CONNECTED_UNVERIFIED, decide(AppPathResult.UNSUPPORTED, auto = true, hasAlt = true))
        assertEquals(AppPathHealth.UNKNOWN, AppPathPolicy.healthFor(ConnectDecision.CONNECTED_UNVERIFIED))
    }

    @Test
    fun firstFailureRetriesSameServer() {
        assertEquals(ConnectDecision.RETRY_SAME_SERVER, decide(AppPathResult.DNS_FAIL))
        assertEquals(ConnectDecision.RETRY_SAME_SERVER, decide(AppPathResult.TCP_FAIL, auto = true, hasAlt = true))
    }

    @Test
    fun manualNeverSwitches() {
        assertEquals(
            ConnectDecision.CONNECTED_NO_INTERNET,
            decide(AppPathResult.DNS_FAIL, auto = false, retried = true, hasAlt = true),
        )
        assertEquals(AppPathHealth.NO_INTERNET, AppPathPolicy.healthFor(ConnectDecision.CONNECTED_NO_INTERNET))
    }

    @Test
    fun autoTriesAlternativesThenGivesUp() {
        assertEquals(ConnectDecision.TRY_NEXT_SERVER, decide(AppPathResult.DNS_FAIL, auto = true, retried = true, alts = 0, hasAlt = true))
        assertEquals(ConnectDecision.TRY_NEXT_SERVER, decide(AppPathResult.TCP_FAIL, auto = true, retried = true, alts = 1, hasAlt = true))
        assertEquals(
            ConnectDecision.CONNECTED_NO_INTERNET,
            decide(AppPathResult.DNS_FAIL, auto = true, retried = true, alts = AppPathPolicy.MAX_CONNECT_ALTERNATIVES, hasAlt = true),
        )
        assertEquals(ConnectDecision.CONNECTED_NO_INTERNET, decide(AppPathResult.DNS_FAIL, auto = true, retried = true, hasAlt = false))
    }

    @Test
    fun isFailure() {
        assertTrue(AppPathPolicy.isFailure(AppPathResult.DNS_FAIL))
        assertTrue(AppPathPolicy.isFailure(AppPathResult.TCP_FAIL))
        assertFalse(AppPathPolicy.isFailure(AppPathResult.OK))
        assertFalse(AppPathPolicy.isFailure(AppPathResult.UNSUPPORTED))
        assertFalse(AppPathPolicy.isFailure(null))
    }

    // ── Tracker (watchdog) ──────────────────────────────────────────────────

    @Test
    fun tracker_singleBlipKeepsOk_twoFailuresMeanNoInternet() {
        val t = AppPathTracker()
        assertFalse(t.record(AppPathResult.OK))
        assertEquals(AppPathHealth.OK, t.health)
        assertTrue(t.record(AppPathResult.DNS_FAIL))         // counts as a failed tick
        assertEquals(AppPathHealth.OK, t.health)              // one blip: label unchanged
        assertTrue(t.record(AppPathResult.TCP_FAIL))
        assertEquals(AppPathHealth.NO_INTERNET, t.health)
        assertFalse(t.record(AppPathResult.OK))               // one pass clears it
        assertEquals(AppPathHealth.OK, t.health)
        assertEquals(0, t.failStreak)
    }

    @Test
    fun tracker_checkingAfterRestart() {
        val t = AppPathTracker()
        t.record(AppPathResult.DNS_FAIL); t.record(AppPathResult.DNS_FAIL)
        t.restart(AppPathHealth.CHECKING)
        assertEquals(AppPathHealth.CHECKING, t.health)
        assertEquals(0, t.failStreak)
        t.record(AppPathResult.DNS_FAIL)
        assertEquals(AppPathHealth.CHECKING, t.health)        // still deciding
        t.record(AppPathResult.DNS_FAIL)
        assertEquals(AppPathHealth.NO_INTERNET, t.health)
    }

    @Test
    fun tracker_unsupportedIsNeutralThenDisables() {
        val t = AppPathTracker()
        t.restart(AppPathHealth.CHECKING)
        assertFalse(t.record(AppPathResult.UNSUPPORTED))      // never a failed tick
        assertEquals(AppPathHealth.UNKNOWN, t.health)         // no stuck "checking…"
        assertTrue(t.enabled)
        t.record(AppPathResult.OK)
        assertEquals(AppPathHealth.OK, t.health)
        repeat(AppPathPolicy.UNSUPPORTED_LIMIT - 1) { t.record(AppPathResult.UNSUPPORTED) }
        assertTrue(t.enabled)
        assertEquals(AppPathHealth.OK, t.health)              // inconclusive keeps the verdict
        t.record(AppPathResult.UNSUPPORTED)
        assertFalse(t.enabled)
        assertEquals(AppPathHealth.UNKNOWN, t.health)
        t.restart(AppPathHealth.CHECKING)
        assertEquals(AppPathHealth.UNKNOWN, t.health)         // disabled → never "checking"
    }

    @Test
    fun tracker_conclusiveResultResetsUnsupportedStreak() {
        val t = AppPathTracker()
        repeat(AppPathPolicy.UNSUPPORTED_LIMIT - 1) { t.record(AppPathResult.UNSUPPORTED) }
        t.record(AppPathResult.DNS_FAIL)
        repeat(AppPathPolicy.UNSUPPORTED_LIMIT - 1) { t.record(AppPathResult.UNSUPPORTED) }
        assertTrue(t.enabled)
    }
}
