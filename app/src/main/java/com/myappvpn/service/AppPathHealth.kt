package com.myappvpn.service

import com.myappvpn.domain.validation.AppPathProbe
import com.myappvpn.domain.validation.AppPathReport
import com.myappvpn.domain.validation.AppPathResult

/**
 * What the UI knows about the APPS' path through the tunnel (DNS via the TUN resolver + a TLS
 * connect to the answer — see [com.myappvpn.domain.validation.AppPathProbe]). Orthogonal to
 * [VpnState]: CONNECTED says the tunnel processes run, this says whether apps get internet.
 *
 * Was an enum until 2.4.0: the four old states keep their names (objects, so `==` / `when`
 * branches written against the enum still compile); Auto's two search states carry data.
 */
sealed class AppPathHealth {
    /** Enum-compatible name ("UNKNOWN", "SEARCHING", …) for logs / the developer report. */
    val name: String
        get() = when (this) {   // explicit: R8 renames classes in release builds
            UNKNOWN -> "UNKNOWN"
            CHECKING -> "CHECKING"
            OK -> "OK"
            NO_INTERNET -> "NO_INTERNET"
            is SEARCHING -> "SEARCHING"
            is EXHAUSTED -> "EXHAUSTED"
        }

    /** Not checked / check unavailable (UNSUPPORTED, OpenFlux, no session) → plain "connected". */
    data object UNKNOWN : AppPathHealth()
    /** A check of a fresh route is running: "проверяем доступ…". */
    data object CHECKING : AppPathHealth()
    /** The last conclusive check passed. */
    data object OK : AppPathHealth()
    /** Repeated conclusive failures: the tunnel is up but apps have no internet through it. */
    data object NO_INTERNET : AppPathHealth()
    /**
     * Auto: the app is actively walking servers (side tests / re-pins). [tried] = distinct
     * servers tested in this search session on this network, [total] = candidates in the
     * current pool slice (≥ tried is not guaranteed across escalations — show "tried N").
     */
    data class SEARCHING(val tried: Int, val total: Int) : AppPathHealth()
    /**
     * Auto: no working server found on this network after every escalation; the session stays
     * up on the last route and retries automatically at [nextRetryAtMs] (wall clock,
     * System.currentTimeMillis). A network change or ConnectionController.retryAuto() retries
     * at once.
     */
    data class EXHAUSTED(val nextRetryAtMs: Long) : AppPathHealth()
}

/** Pure decisions (unit-tested) around the app-path check. */
object AppPathPolicy {
    /**
     * Auto mode: how many other servers the initial connect re-pins to after failed checks
     * (known-good ones first, then winners of side-test searches). Counted — the wall-clock
     * budget alone used to stop the connect before any alternative was tried.
     */
    const val MAX_CONNECT_ALTERNATIVES = 4

    /** Alternatives the connect always gets to try, whatever the wall clock says. */
    const val MIN_CONNECT_ALTERNATIVES = 2

    /** Soft wall-clock budget of the connect-time checks (after [MIN_CONNECT_ALTERNATIVES]). */
    const val CONNECT_CHECK_BUDGET_MS = 30_000L

    /** Hard cap: no new connect-time step after this long (the watchdog continues). */
    const val CONNECT_CHECK_HARD_CAP_MS = 60_000L

    /** Consecutive conclusive failures before the UI says "no internet". */
    const val NO_INTERNET_AFTER = 2

    /** UNSUPPORTED results in a row after which the session stops running the check. */
    const val UNSUPPORTED_LIMIT = 3

    fun isFailure(r: AppPathResult?): Boolean = r == AppPathResult.DNS_FAIL || r == AppPathResult.TCP_FAIL

    /**
     * A failed check that ran into its time budget (as opposed to a fast, definite refusal).
     * On a server that is silently dropped (TSPU) the same-server retry only burns another
     * ~7 s, so Auto skips it when it has somewhere else to go.
     */
    fun isTimeout(r: AppPathReport): Boolean = isFailure(r.result) && (
        r.detail.contains("timeout", ignoreCase = true) || r.detail.contains("timed out", ignoreCase = true) ||
            r.dnsMs >= AppPathProbe.DEFAULT_DNS_BUDGET_MS - 250 || r.tcpMs >= AppPathProbe.DEFAULT_TCP_BUDGET_MS - 250
        )

    /**
     * May the connect start another step? Always for the first [MIN_CONNECT_ALTERNATIVES]
     * alternatives (below the hard cap), then only within [CONNECT_CHECK_BUDGET_MS].
     */
    fun connectBudgetLeft(alternativesTried: Int, elapsedMs: Long): Boolean = when {
        elapsedMs >= CONNECT_CHECK_HARD_CAP_MS -> false
        alternativesTried < MIN_CONNECT_ALTERNATIVES -> true
        else -> elapsedMs < CONNECT_CHECK_BUDGET_MS
    }

    enum class ConnectDecision {
        /** Check passed → CONNECTED, health OK. */
        CONNECTED_OK,
        /** Check couldn't run → CONNECTED as before (no verification), health UNKNOWN. */
        CONNECTED_UNVERIFIED,
        /** First failure on this server → check the same server once more. */
        RETRY_SAME_SERVER,
        /** Auto: pin another server and check again. */
        TRY_NEXT_SERVER,
        /** Out of options → CONNECTED with a "no internet" warning (the watchdog keeps going). */
        CONNECTED_NO_INTERNET,
    }

    /**
     * Initial connect: what to do after a check on the current server returned [result].
     * [retriedSame] = this server was already re-checked once (the first DoH query of a fresh
     * Xray includes the resolver's TLS handshake through the exit and may miss the budget).
     * [alternativesTried] = servers already re-pinned to; [hasAlternative] = Auto still has an
     * untried candidate. [timedOut] (see [isTimeout]): Auto with an alternative skips the
     * same-server retry. Manual mode never switches the user's server.
     */
    fun onConnectCheck(
        result: AppPathResult,
        autoMode: Boolean,
        retriedSame: Boolean,
        alternativesTried: Int,
        hasAlternative: Boolean,
        timedOut: Boolean = false,
    ): ConnectDecision {
        val canSwitch = autoMode && hasAlternative && alternativesTried < MAX_CONNECT_ALTERNATIVES
        return when {
            result == AppPathResult.OK -> ConnectDecision.CONNECTED_OK
            result == AppPathResult.UNSUPPORTED -> ConnectDecision.CONNECTED_UNVERIFIED
            !retriedSame && !(timedOut && canSwitch) -> ConnectDecision.RETRY_SAME_SERVER
            canSwitch -> ConnectDecision.TRY_NEXT_SERVER
            else -> ConnectDecision.CONNECTED_NO_INTERNET
        }
    }

    fun healthFor(d: ConnectDecision): AppPathHealth = when (d) {
        ConnectDecision.CONNECTED_OK -> AppPathHealth.OK
        ConnectDecision.CONNECTED_UNVERIFIED -> AppPathHealth.UNKNOWN
        ConnectDecision.RETRY_SAME_SERVER, ConnectDecision.TRY_NEXT_SERVER -> AppPathHealth.CHECKING
        ConnectDecision.CONNECTED_NO_INTERNET -> AppPathHealth.NO_INTERNET
    }
}

/**
 * Per-session bookkeeping of periodic app-path checks (watchdog). Not thread-safe: one watchdog
 * coroutine at a time uses it (a new watchdog calls [restart]).
 */
class AppPathTracker(
    private val noInternetAfter: Int = AppPathPolicy.NO_INTERNET_AFTER,
    private val unsupportedLimit: Int = AppPathPolicy.UNSUPPORTED_LIMIT,
) {
    var health: AppPathHealth = AppPathHealth.UNKNOWN
        private set
    var failStreak: Int = 0
        private set
    private var unsupportedStreak = 0

    /** false once the check proved unavailable for this session ([unsupportedLimit] in a row). */
    val enabled: Boolean get() = unsupportedStreak < unsupportedLimit

    /** New route (connect / switch / re-pin / recovery): forget the streak, set [initial]. */
    fun restart(initial: AppPathHealth) {
        failStreak = 0
        health = if (enabled) initial else AppPathHealth.UNKNOWN
    }

    /**
     * Records one check. Returns true when this check counts as a FAILED health tick for the
     * watchdog (a conclusive failure); UNSUPPORTED never does.
     */
    fun record(r: AppPathResult): Boolean = when (r) {
        AppPathResult.OK -> {
            failStreak = 0
            unsupportedStreak = 0
            health = AppPathHealth.OK
            false
        }
        AppPathResult.UNSUPPORTED -> {
            unsupportedStreak++
            // Can't tell — don't keep a "checking…" label (or a stale verdict once disabled).
            if (health == AppPathHealth.CHECKING || !enabled) health = AppPathHealth.UNKNOWN
            false
        }
        AppPathResult.DNS_FAIL, AppPathResult.TCP_FAIL -> {
            unsupportedStreak = 0
            failStreak++
            if (failStreak >= noInternetAfter) health = AppPathHealth.NO_INTERNET
            true
        }
    }
}
