package com.myappvpn.service

import com.myappvpn.domain.validation.AppPathResult

/**
 * What the UI knows about the APPS' path through the tunnel (DNS via the TUN resolver + a TLS
 * connect to the answer — see [com.myappvpn.domain.validation.AppPathProbe]). Orthogonal to
 * [VpnState]: CONNECTED says the tunnel processes run, this says whether apps get internet.
 */
// TEMP STUB — replaced by CONNECT: enum → sealed interface so SEARCHING/EXHAUSTED carry data.
// Existing names stay (data objects); every call site compares with ==, so nothing else changes.
sealed interface AppPathHealth {
    /** Enum-compatible name for logs/reports ("UNKNOWN", "SEARCHING", …). */
    val name: String get() = toString().substringBefore('(') // data toString: R8-safe literal
    /** Not checked / check unavailable (UNSUPPORTED, OpenFlux, no session) → plain "connected". */
    data object UNKNOWN : AppPathHealth
    /** A check of a fresh route is running: "проверяем доступ…". */
    data object CHECKING : AppPathHealth
    /** The last conclusive check passed. */
    data object OK : AppPathHealth
    /** Repeated conclusive failures: the tunnel is up but apps have no internet through it. */
    data object NO_INTERNET : AppPathHealth
    /** TEMP STUB — Auto is walking servers: [tried] of [total] checked so far. */
    data class SEARCHING(val tried: Int, val total: Int) : AppPathHealth
    /** TEMP STUB — no working server on this network; next automatic retry at [nextRetryAtMs] (wall clock). */
    data class EXHAUSTED(val nextRetryAtMs: Long) : AppPathHealth
}

/** Pure decisions (unit-tested) around the app-path check. */
object AppPathPolicy {
    /** Auto mode: how many other servers the initial connect tries after failed checks. */
    const val MAX_CONNECT_ALTERNATIVES = 2

    /** Consecutive conclusive failures before the UI says "no internet". */
    const val NO_INTERNET_AFTER = 2

    /** UNSUPPORTED results in a row after which the session stops running the check. */
    const val UNSUPPORTED_LIMIT = 3

    fun isFailure(r: AppPathResult?): Boolean = r == AppPathResult.DNS_FAIL || r == AppPathResult.TCP_FAIL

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
     * untried candidate. Manual mode never switches the user's server.
     */
    fun onConnectCheck(
        result: AppPathResult,
        autoMode: Boolean,
        retriedSame: Boolean,
        alternativesTried: Int,
        hasAlternative: Boolean,
    ): ConnectDecision = when {
        result == AppPathResult.OK -> ConnectDecision.CONNECTED_OK
        result == AppPathResult.UNSUPPORTED -> ConnectDecision.CONNECTED_UNVERIFIED
        !retriedSame -> ConnectDecision.RETRY_SAME_SERVER
        autoMode && hasAlternative && alternativesTried < MAX_CONNECT_ALTERNATIVES -> ConnectDecision.TRY_NEXT_SERVER
        else -> ConnectDecision.CONNECTED_NO_INTERNET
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
