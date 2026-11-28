package com.myappvpn.service

import com.myappvpn.service.ManualHealthTracker.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogPolicyTest {

    // ── M1: manual mode, separate HTTP / app-path tracks ────────────────────

    @Test
    fun manual_httpTrack_sameAsBefore24_twoFailsRestart_twoMoreKill() {
        val m = ManualHealthTracker()
        assertEquals(Action.FAILING, m.onTick(httpOk = false, appPathFailed = null))
        assertEquals(Action.RESTART_HTTP, m.onTick(httpOk = false, appPathFailed = null))
        m.onRestarted(forHttp = true)
        assertEquals(Action.FAILING, m.onTick(httpOk = false, appPathFailed = null))
        assertEquals(Action.KILL_SWITCH, m.onTick(httpOk = false, appPathFailed = null))
    }

    @Test
    fun manual_httpPassBetweenFailures_endsTheEpisode() {
        val m = ManualHealthTracker()
        m.onTick(false, null)
        assertEquals(Action.RESTART_HTTP, m.onTick(false, null))
        m.onRestarted(forHttp = true)
        assertEquals(Action.HEALTHY, m.onTick(true, null))
        assertFalse(m.httpRestartUsed)
        m.onTick(false, null)
        assertEquals("new episode gets its own restart", Action.RESTART_HTTP, m.onTick(false, null))
    }

    @Test
    fun manual_appPathOnly_restartsOnceThenWarns_neverKills() {
        val m = ManualHealthTracker()
        assertEquals(Action.FAILING, m.onTick(true, true))
        assertEquals(Action.RESTART_APP_PATH, m.onTick(true, true))
        m.onRestarted(forHttp = false)
        assertEquals(Action.FAILING, m.onTick(true, true))
        assertEquals(Action.APP_PATH_WARN, m.onTick(true, true))
        repeat(20) { assertEquals(Action.APP_PATH_WARNED, m.onTick(true, true)) }
        assertEquals(Action.APP_PATH_WARNED, m.onTick(true, null))
        assertFalse("acknowledged → normal tick", m.needsFastTick)
        assertEquals(Action.HEALTHY, m.onTick(true, false))
        assertFalse(m.appPathWarned)
    }

    @Test
    fun manual_reviewScenario_loneHttpBlipWhileAppPathFails_isNotAKillSwitch() {
        val m = ManualHealthTracker()
        m.onTick(true, true)
        assertEquals(Action.RESTART_APP_PATH, m.onTick(true, true))
        m.onRestarted(forHttp = false)
        m.onTick(true, true)
        assertEquals(Action.APP_PATH_WARN, m.onTick(true, true))
        // A single HTTP probe timeout on a flaky network.
        assertEquals(Action.FAILING, m.onTick(false, true))
        assertEquals(Action.APP_PATH_WARNED, m.onTick(true, true))
        // Even right after the app-path restart: tick A app path fails, tick B one HTTP blip.
        val n = ManualHealthTracker()
        n.onTick(true, true); n.onTick(true, true); n.onRestarted(forHttp = false)
        assertEquals(Action.FAILING, n.onTick(true, true))
        assertEquals(Action.FAILING, n.onTick(false, true))
    }

    @Test
    fun manual_appPathRestartDoesNotSpendTheHttpRestart() {
        val m = ManualHealthTracker()
        m.onTick(true, true)
        assertEquals(Action.RESTART_APP_PATH, m.onTick(true, true))
        m.onRestarted(forHttp = false)
        m.onTick(false, null)
        assertEquals(Action.RESTART_HTTP, m.onTick(false, null))
    }

    @Test
    fun manual_httpRestartAlsoCountsAsTheAppPathRestart() {
        val m = ManualHealthTracker()
        m.onTick(false, true)
        assertEquals(Action.RESTART_HTTP, m.onTick(false, true))
        m.onRestarted(forHttp = true)
        m.onTick(true, true)
        assertEquals(Action.APP_PATH_WARN, m.onTick(true, true))
    }

    @Test
    fun manual_noVerdictKeepsStreak_handoverResets() {
        val m = ManualHealthTracker()
        m.onTick(true, true)
        assertEquals(Action.NO_VERDICT, m.onTick(true, null))
        assertEquals(Action.RESTART_APP_PATH, m.onTick(true, true))
        m.reset()
        assertEquals(Action.HEALTHY, m.onTick(true, null))
        assertEquals(0, m.appPathFailStreak)
    }

    // ── M4: app-path cadence ────────────────────────────────────────────────

    private val min = 60_000L

    @Test
    fun cadence_firstCheckDue_thenEvery5MinOnceOk() {
        val c = AppPathCadence()
        assertTrue(c.isDue(0, AppPathHealth.OK, 0))
        c.onChecked(0, failed = false)
        assertFalse(c.isDue(40_000, AppPathHealth.OK, 0))
        assertFalse(c.isDue(5 * min - 1, AppPathHealth.OK, 0))
        assertTrue(c.isDue(5 * min, AppPathHealth.OK, 0))
        assertFalse(c.isDue(4 * min, AppPathHealth.UNKNOWN, 0))
    }

    @Test
    fun cadence_everyTickWhileCheckingOrFailing() {
        val c = AppPathCadence()
        c.onChecked(0, failed = false)
        assertTrue(c.isDue(10_000, AppPathHealth.CHECKING, 0))
        assertTrue(c.isDue(10_000, AppPathHealth.NO_INTERNET, 2))
        assertTrue("one failure → confirm soon", c.isDue(10_000, AppPathHealth.OK, 1))
    }

    @Test
    fun cadence_backoffDoublesUpToCap_andPassClearsIt() {
        val c = AppPathCadence()
        c.onChecked(0, failed = true)
        c.enterBackoff()
        assertEquals(min, c.backoffMs)
        assertFalse(c.isDue(59_000, AppPathHealth.NO_INTERNET, 5))
        assertTrue(c.isDue(min, AppPathHealth.NO_INTERNET, 5))
        var t = min
        val seen = mutableListOf<Long>()
        repeat(6) {
            c.onChecked(t, failed = true)
            seen += c.backoffMs
            t += c.backoffMs
        }
        assertEquals(listOf(2 * min, 4 * min, 8 * min, 10 * min, 10 * min, 10 * min), seen)
        c.onChecked(t, failed = false)
        assertFalse(c.backingOff)
        assertTrue(c.isDue(t + 10_000, AppPathHealth.CHECKING, 0))
    }

    @Test
    fun cadence_dailyTrafficEstimate() {
        // Tick every ~37.5 s on average while OK. Before: a check every tick; now every 5 min.
        val day = 24 * 60 * min
        val c = AppPathCadence()
        var t = 0L
        var checks = 0
        while (t < day) {
            if (c.isDue(t, AppPathHealth.OK, 0)) { c.onChecked(t, false); checks++ }
            t += 37_500
        }
        assertTrue("checks=$checks", checks in 280..300)   // was ~2300
    }

    // ── M2: Auto app-path episode (strong discriminator only) ───────────────

    @Test
    fun auto_withoutEvidence_alwaysRepins_neverHolds() {
        val e = AutoAppPathEpisode()
        repeat(10) { i ->
            assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-$i", notServerEvidence = false))
        }
        assertFalse("no permanent hold without a discriminator", e.holding)
    }

    @Test
    fun auto_dnsOnlyOnTwoServers_holds() {
        val e = AutoAppPathEpisode()
        assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-0", notServerEvidence = true))
        assertEquals(AutoAppPathEpisode.Action.HOLD, e.onAppPathOnlyFailure("proxy-1", notServerEvidence = true))
        assertTrue(e.holding)
        assertEquals(AutoAppPathEpisode.Action.HOLD, e.onAppPathOnlyFailure("proxy-1", notServerEvidence = true))
    }

    @Test
    fun auto_sameServerDnsOnlyTwiceCountsOnce() {
        val e = AutoAppPathEpisode()
        e.onAppPathOnlyFailure("proxy-0", notServerEvidence = true)
        assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-0", notServerEvidence = true))
        assertFalse(e.holding)
    }

    @Test
    fun auto_holdEndsWhenEvidenceDisappears() {
        val e = AutoAppPathEpisode()
        e.onAppPathOnlyFailure("proxy-0", true)
        e.onAppPathOnlyFailure("proxy-1", true)
        assertTrue(e.holding)
        // Neutral endpoint now fails too (or TCP failure): it's the server after all → walk on.
        assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-1", false))
        assertFalse(e.holding)
    }

    @Test
    fun auto_deferredBlameOnlyForDnsOnlyFailures() {
        val e = AutoAppPathEpisode(notServerFaultAfter = 3)
        e.onAppPathOnlyFailure("proxy-0", true)    // deferred
        e.onAppPathOnlyFailure("proxy-1", false)   // blamed by the caller at once
        e.onAppPathOnlyFailure("proxy-2", true)    // deferred
        assertEquals(listOf("proxy-0", "proxy-2"), e.onRouteOk("proxy-3"))
        assertTrue(e.failedTags.isEmpty())
    }

    @Test
    fun auto_notServersFault_passOnHeldPinBlamesNobody() {
        val e = AutoAppPathEpisode()
        e.onAppPathOnlyFailure("proxy-0", true)
        e.onAppPathOnlyFailure("proxy-1", true)
        assertTrue(e.onRouteOk("proxy-1").isEmpty())
        assertFalse(e.holding)
    }

    @Test
    fun auto_seedFromConnectNeverHolds_resetEndsEpisode() {
        val e = AutoAppPathEpisode()
        e.seed(listOf("proxy-3", "proxy-4", "proxy-5"))
        assertFalse(e.holding)
        assertEquals(setOf("proxy-3", "proxy-4", "proxy-5"), e.failedTags)
        e.reset()
        assertTrue(e.failedTags.isEmpty())
    }

    // ── Auto escalation: slices → EXHAUSTED back-off → retry ─────────────────

    @Test
    fun escalation_threeSlicesThenExhaustedWithGrowingBackoff() {
        val x = AutoEscalation()
        x.onNetwork("cell:250-99")
        assertEquals(AutoEscalation.Decision.Escalate(1), x.onSliceExhausted(0))
        assertEquals(AutoEscalation.Decision.Escalate(2), x.onSliceExhausted(0))
        assertEquals(AutoEscalation.Decision.Escalate(3), x.onSliceExhausted(0))
        assertEquals(AutoEscalation.Decision.Exhausted(10 * min), x.onSliceExhausted(0))
        assertTrue(x.exhausted)
        assertFalse(x.isRetryDue(10 * min - 1))
        assertTrue(x.isRetryDue(10 * min))

        x.beginRetry()
        assertFalse(x.exhausted)
        // A retry gets the full escalation budget again, the back-off keeps growing: 20, 30, 30.
        repeat(3) { x.onSliceExhausted(0) }
        assertEquals(AutoEscalation.Decision.Exhausted(20 * min), x.onSliceExhausted(0))
        x.beginRetry(); repeat(3) { x.onSliceExhausted(0) }
        assertEquals(AutoEscalation.Decision.Exhausted(30 * min), x.onSliceExhausted(0))
        x.beginRetry(); repeat(3) { x.onSliceExhausted(0) }
        assertEquals(AutoEscalation.Decision.Exhausted(30 * min), x.onSliceExhausted(0))
    }

    @Test
    fun escalation_triedKeptAcrossEscalations_clearedOnRetry() {
        val x = AutoEscalation()
        x.onNetwork("wifi:1")
        x.markTried(listOf("a", "b"))
        x.onSliceExhausted(0)
        x.markTried("c")
        assertEquals(setOf("a", "b", "c"), x.tried)
        x.beginRetry()
        assertTrue(x.tried.isEmpty())
    }

    @Test
    fun escalation_newNetworkResetsEverything_sameNetworkDoesNot() {
        val x = AutoEscalation()
        assertFalse("first network is not a change", x.onNetwork("wifi:1"))
        x.markTried("a")
        repeat(4) { x.onSliceExhausted(0) }
        assertTrue(x.exhausted)
        assertFalse(x.onNetwork("wifi:1"))
        assertTrue(x.exhausted)
        assertTrue(x.onNetwork("cell:250-01"))
        assertFalse(x.exhausted)
        assertTrue(x.tried.isEmpty())
        assertEquals(0, x.escalations)
        // Back-off starts from 10 min again on the new network.
        repeat(3) { x.onSliceExhausted(0) }
        assertEquals(AutoEscalation.Decision.Exhausted(10 * min), x.onSliceExhausted(0))
    }

    @Test
    fun escalation_successResetsEscalationsAndBackoff_keepsTried() {
        val x = AutoEscalation()
        x.onNetwork("wifi:1")
        x.markTried("a")
        repeat(4) { x.onSliceExhausted(0) }
        x.onSuccess()
        assertFalse(x.exhausted)
        assertEquals(0, x.escalations)
        assertEquals(setOf("a"), x.tried)
        assertEquals(AutoEscalation.Decision.Escalate(1), x.onSliceExhausted(0))
    }

    @Test
    fun escalation_markTriedNullIsIgnored() {
        val x = AutoEscalation()
        x.markTried(null as String?)
        assertTrue(x.tried.isEmpty())
    }

    @Test
    fun rebuildGate_rateLimits() {
        val g = MinIntervalGate(10 * min)
        assertTrue(g.tryAcquire(1_000))
        assertFalse(g.tryAcquire(1_000 + 9 * min))
        assertTrue(g.tryAcquire(1_000 + 10 * min))
    }
}
