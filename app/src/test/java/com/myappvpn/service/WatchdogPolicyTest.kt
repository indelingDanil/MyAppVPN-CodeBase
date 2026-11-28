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

    // ── M2: Auto app-path episode ───────────────────────────────────────────

    @Test
    fun auto_repinsUntilThreeServersFailed_thenHolds() {
        val e = AutoAppPathEpisode()
        assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-0"))
        assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-1"))
        assertEquals(AutoAppPathEpisode.Action.HOLD, e.onAppPathOnlyFailure("proxy-2"))
        assertTrue(e.holding)
        assertEquals(AutoAppPathEpisode.Action.HOLD, e.onAppPathOnlyFailure("proxy-2"))
        assertEquals(setOf("proxy-0", "proxy-1", "proxy-2"), e.failedTags)
    }

    @Test
    fun auto_sameServerFailingTwiceCountsOnce() {
        val e = AutoAppPathEpisode()
        e.onAppPathOnlyFailure("proxy-0")
        assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-0"))
        assertFalse(e.holding)
    }

    @Test
    fun auto_blameIsDeferredUntilAnotherServerPasses() {
        val e = AutoAppPathEpisode()
        e.onAppPathOnlyFailure("proxy-0")
        e.onAppPathOnlyFailure("proxy-1")
        assertEquals(listOf("proxy-0", "proxy-1"), e.onRouteOk("proxy-2"))
        assertTrue(e.failedTags.isEmpty())
    }

    @Test
    fun auto_notServersFault_passOnHeldPinBlamesNobody() {
        val e = AutoAppPathEpisode()
        listOf("proxy-0", "proxy-1", "proxy-2").forEach { e.onAppPathOnlyFailure(it) }
        assertTrue(e.onRouteOk("proxy-2").isEmpty())
        assertFalse(e.holding)
    }

    @Test
    fun auto_noAlternativeLeft_holds() {
        val e = AutoAppPathEpisode()
        e.onAppPathOnlyFailure("proxy-0")
        e.hold()
        assertEquals(AutoAppPathEpisode.Action.HOLD, e.onAppPathOnlyFailure("proxy-0"))
        assertTrue(e.onRouteOk("proxy-0").isEmpty())
    }

    @Test
    fun auto_seededFromConnect_andTunnelFailureEndsEpisode() {
        val e = AutoAppPathEpisode()
        e.seed(listOf("proxy-3", "proxy-4", "proxy-5"))
        assertTrue(e.holding)
        e.reset()
        assertFalse(e.holding)
        assertEquals(AutoAppPathEpisode.Action.REPIN, e.onAppPathOnlyFailure("proxy-5"))
    }

    @Test
    fun rebuildGate_rateLimits() {
        val g = MinIntervalGate(10 * min)
        assertTrue(g.tryAcquire(1_000))
        assertFalse(g.tryAcquire(1_000 + 9 * min))
        assertTrue(g.tryAcquire(1_000 + 10 * min))
    }
}
