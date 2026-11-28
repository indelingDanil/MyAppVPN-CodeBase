package com.myappvpn.service

/**
 * Pure (Android-free, unit-tested) decision state of the non-OpenFlux watchdog in
 * [MyVpnService]. One instance of each per watchdog coroutine; not thread-safe.
 */

/**
 * Manual (single-server) mode. Two independent failure tracks:
 *
 *  - HTTP probe (the tunnel itself): the only thing that can lead to the kill switch. Same rule as
 *    before 2.4: [threshold] consecutive failures → one same-config restart; [threshold] more
 *    consecutive failures after it → kill switch. A passing probe ends the episode.
 *  - App path (apps' DNS + TLS, see AppPathProbe): [threshold] consecutive failures → one restart
 *    (unless one was already done in this episode); still failing → "no internet through this
 *    server" warning, session kept. Never blocks traffic: when only the apps' path fails, the
 *    tunnel works and the user decides (another server / Auto).
 *
 * A lone HTTP blip while the app path is failing therefore never reaches the kill switch.
 */
class ManualHealthTracker(private val threshold: Int = 2) {

    enum class Action {
        /** Tunnel OK and the apps' path passed / isn't checked: success stats as before. */
        HEALTHY,
        /** A failure counted, below the threshold: re-check soon. */
        FAILING,
        /** App-path track has an open streak but this tick had no verdict: wait. */
        NO_VERDICT,
        /** HTTP probe failed [threshold] times: failure stats + one same-config restart. */
        RESTART_HTTP,
        /** Apps' path failed [threshold] times (tunnel OK): one same-config restart. */
        RESTART_APP_PATH,
        /** HTTP probe failed [threshold] times again after the restart: kill switch. */
        KILL_SWITCH,
        /** Apps' path still failing after the restart: show the warning once (session kept). */
        APP_PATH_WARN,
        /** Warning already shown; keep the session, nothing to do. */
        APP_PATH_WARNED,
    }

    var httpFailStreak = 0
        private set
    var appPathFailStreak = 0
        private set
    /** A restart was spent on the current HTTP failure episode (next episode → kill switch). */
    var httpRestartUsed = false
        private set
    private var appPathRestartUsed = false
    var appPathWarned = false
        private set

    /** Shorter watchdog tick while an unacknowledged failure is open. */
    val needsFastTick: Boolean get() = httpFailStreak > 0 || (appPathFailStreak > 0 && !appPathWarned)

    /**
     * One watchdog tick. [httpOk] = HTTP probe through the tunnel passed (false also for a high
     * Xray error rate). [appPathFailed]: true = conclusive app-path failure, false = passed,
     * null = no verdict this tick (not due, UNSUPPORTED, dropped around a handover).
     */
    fun onTick(httpOk: Boolean, appPathFailed: Boolean?): Action {
        when (appPathFailed) {
            true -> appPathFailStreak++
            false -> {
                appPathFailStreak = 0
                appPathRestartUsed = false
                appPathWarned = false
            }
            null -> Unit
        }
        if (!httpOk) {
            httpFailStreak++
            if (httpFailStreak < threshold) return Action.FAILING
            return if (httpRestartUsed) Action.KILL_SWITCH else Action.RESTART_HTTP
        }
        // A passing HTTP probe ends the HTTP episode (pre-2.4 behaviour).
        httpFailStreak = 0
        httpRestartUsed = false
        if (appPathFailStreak == 0) return Action.HEALTHY
        if (appPathFailed == null) return if (appPathWarned) Action.APP_PATH_WARNED else Action.NO_VERDICT
        if (appPathFailStreak < threshold) return Action.FAILING
        if (!appPathRestartUsed) return Action.RESTART_APP_PATH
        if (appPathWarned) return Action.APP_PATH_WARNED
        appPathWarned = true
        return Action.APP_PATH_WARN
    }

    /** Xray was restarted with the same config. [forHttp]: the restart was spent on the HTTP track. */
    fun onRestarted(forHttp: Boolean) {
        httpFailStreak = 0
        appPathFailStreak = 0
        if (forHttp) httpRestartUsed = true
        // Either way the apps' path got its fresh start in this episode.
        appPathRestartUsed = true
    }

    /** No underlying network (Doze / airplane): open streaks say nothing. */
    fun clearStreaks() {
        httpFailStreak = 0
        if (!appPathWarned) appPathFailStreak = 0
    }

    /** Default-network handover: a fresh episode. */
    fun reset() {
        httpFailStreak = 0
        appPathFailStreak = 0
        httpRestartUsed = false
        appPathRestartUsed = false
        appPathWarned = false
    }
}

/**
 * When the watchdog runs the app-path check (each costs 2 DNS queries — the uncached one through
 * every DoH server — plus a TLS handshake through the exit, ~5-8 KB):
 *
 *  - right after a route change / connect (no check yet) and while the health is CHECKING or
 *    NO_INTERNET or a failure streak is open: every tick;
 *  - once OK (or UNKNOWN): every [okIntervalMs] (5 min — the Telegram probe's cadence);
 *  - a failure the watchdog decided to live with ([enterBackoff]: manual warning shown, Auto
 *    "not the servers' fault"): exponential back-off [backoffBaseMs] … [backoffMaxMs], doubling
 *    after every failed check, cleared by a passing one.
 */
class AppPathCadence(
    private val okIntervalMs: Long = 5 * 60_000L,
    private val backoffBaseMs: Long = 60_000L,
    private val backoffMaxMs: Long = 10 * 60_000L,
) {
    private var lastCheckAt: Long? = null
    /** 0 = not backing off. */
    var backoffMs = 0L
        private set

    val backingOff: Boolean get() = backoffMs > 0

    fun isDue(now: Long, health: AppPathHealth, failStreak: Int): Boolean {
        val last = lastCheckAt ?: return true
        val since = now - last
        if (since < 0) return true   // clock seam safety
        if (backoffMs > 0) return since >= backoffMs
        if (health == AppPathHealth.CHECKING || health == AppPathHealth.NO_INTERNET || failStreak > 0) return true
        return since >= okIntervalMs
    }

    /** A check produced a verdict ([failed] = conclusive failure) at [now]. */
    fun onChecked(now: Long, failed: Boolean) {
        lastCheckAt = now
        if (!failed) backoffMs = 0
        else if (backoffMs > 0) backoffMs = minOf(backoffMs * 2, backoffMaxMs)
    }

    /** The failure is acknowledged: stop re-checking every tick. */
    fun enterBackoff() {
        if (backoffMs == 0L) backoffMs = backoffBaseMs
    }
}

/**
 * Auto (balancer) mode: an "apps' path fails but the tunnel works" episode.
 *
 * The app-path check runs through the exit, but it fails for reasons that are not the server's
 * (a user DNS list whose resolvers fail from every exit, a throttled link blowing the DoH budget,
 * a device TLS/CA problem). So:
 *  - blame is deferred: a failed server is only marked failed once ANOTHER server passes the
 *    check (proof the first one was at fault) — [onRouteOk] returns those tags;
 *  - after [notServerFaultAfter] distinct servers failed while Telegram passed, the episode is
 *    "not the servers' fault" ([holding]): no more re-pins, nobody marked failed, warning kept,
 *    checks back off (see [AppPathCadence]);
 *  - a rebuild of the balancer is never decided here (only real tunnel failures do that).
 */
class AutoAppPathEpisode(private val notServerFaultAfter: Int = 3) {

    enum class Action { REPIN, HOLD }

    private val failed = LinkedHashSet<String>()

    /** Pins that failed the apps' path in this episode (re-pin skips them). */
    val failedTags: Set<String> get() = failed

    var holding = false
        private set

    /** Failures carried over from the connect-time check (its servers already failed). */
    fun seed(tags: Collection<String>) {
        failed += tags
        if (failed.size >= notServerFaultAfter) holding = true
    }

    /** The current pin [tag] failed the apps' path while the Telegram probe passed. */
    fun onAppPathOnlyFailure(tag: String?): Action {
        if (holding) return Action.HOLD
        tag?.let { failed += it }
        if (failed.size >= notServerFaultAfter) holding = true
        return if (holding) Action.HOLD else Action.REPIN
    }

    /** No untried server left to re-pin to: stay where we are. */
    fun hold() {
        holding = true
    }

    /**
     * The apps' path passed on [currentTag]. Returns the earlier pins of this episode to mark
     * failed (another server works, so they were at fault) — none if the episode was "not the
     * servers' fault" (a pass on the held pin means the cause went away). Ends the episode.
     */
    fun onRouteOk(currentTag: String?): List<String> {
        val blame = if (holding) emptyList() else failed.filter { it != currentTag }
        reset()
        return blame
    }

    /** The tunnel itself failed (Telegram unreachable): the regular re-pin / rebuild path takes over. */
    fun reset() {
        failed.clear()
        holding = false
    }
}

/** At most one event per [minIntervalMs] (first one always allowed). */
class MinIntervalGate(private val minIntervalMs: Long) {
    private var lastAt: Long? = null

    fun tryAcquire(now: Long): Boolean {
        val last = lastAt
        if (last != null && now - last in 0 until minIntervalMs) return false
        lastAt = now
        return true
    }
}
