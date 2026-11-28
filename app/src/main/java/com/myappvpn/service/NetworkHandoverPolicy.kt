package com.myappvpn.service

/**
 * Pure decisions (unit-tested) around a change of the phone's default network while a session
 * runs (Wi-Fi ↔ mobile, Wi-Fi A → Wi-Fi B, network lost and back).
 *
 * Why it matters: Xray's open connections (the long-lived DoH connection of its DNS module,
 * proxy outbound sockets, the OpenFlux bridge's upstream) stay on the OLD network and hang until
 * their own timeouts (~60 s in the field), so every DNS query / app-path check fails meanwhile and
 * perfectly good servers look dead. Restarting Xray drops them; new sockets use the new network.
 *
 * Networks are identified by an opaque key ([android.net.Network.getNetworkHandle]); the caller
 * filters out the VPN network itself. Only onAvailable / onLost of the default-network callback
 * feed this — capabilities / LinkProperties churn of the same network never does.
 *
 * Rules:
 *  - "Needs restart" = the current default network differs from the one the running Xray was
 *    started on ([onXrayStarted]). A flap A → B → A before the restart happens needs nothing.
 *  - Debounce: the restart waits until the network has been stable for [debounceMs].
 *  - Rate limit: at most one Xray (re)start per [minRestartIntervalMs]; changes inside that
 *    window are coalesced into one restart at its end.
 *  - No network at all (lost, nothing new yet) → nothing to restart onto; wait for the next one.
 *  - Health checks that ran within [settleWindowMs] of a network change (or overlapped it) say
 *    nothing about the server: see [unsettledSince].
 *
 * Thread-safe (the network callback thread and coroutines both call in).
 */
class NetworkHandoverPolicy(
    val debounceMs: Long = DEBOUNCE_MS,
    val minRestartIntervalMs: Long = MIN_RESTART_INTERVAL_MS,
    val settleWindowMs: Long = SETTLE_WINDOW_MS,
) {
    companion object {
        const val DEBOUNCE_MS = 1_500L
        const val MIN_RESTART_INTERVAL_MS = 5_000L
        const val SETTLE_WINDOW_MS = 5_000L
    }

    sealed class Decision {
        /** Xray already runs on the current network (or there is none yet) — nothing to do. */
        object None : Decision()
        /** A restart is needed but not yet: ask again in [ms]. */
        data class Wait(val ms: Long) : Decision()
        /** Restart Xray now. */
        object Restart : Decision()

        override fun toString(): String = when (this) {
            None -> "None"
            Restart -> "Restart"
            is Wait -> "Wait(${ms}ms)"
        }
    }

    private var current: Long? = null        // current default network (null = none / unknown)
    private var xrayOn: Long? = null         // network the running Xray was started on
    private var xrayKnown = false            // false until the first onXrayStarted of the session
    private var lastChangeAt: Long? = null   // last onAvailable(new) / onLost(current)
    private var lastStartAt: Long? = null    // last Xray (re)start

    /** New session: forget everything. */
    @Synchronized
    fun reset() {
        current = null
        xrayOn = null
        xrayKnown = false
        lastChangeAt = null
        lastStartAt = null
    }

    /**
     * The default network is now [key]. Returns true for a real handover (a different network
     * than the previous one / than Xray runs on), false for the first report after registering
     * or a repeated report of the same network.
     */
    @Synchronized
    fun onNetworkAvailable(key: Long, now: Long): Boolean {
        val prev = current
        current = key
        // Xray started before we knew the network (no default network at that moment): the first
        // network we learn about is the one it uses.
        if (xrayKnown && xrayOn == null) xrayOn = key
        val changed = (prev != null && prev != key) || (prev == null && lastChangeAt != null) ||
            (xrayOn != null && xrayOn != key)
        if (changed) lastChangeAt = now
        return changed
    }

    /** The default network [key] is gone. Returns true if it was the current one. */
    @Synchronized
    fun onNetworkLost(key: Long, now: Long): Boolean {
        if (current != key) return false
        current = null
        lastChangeAt = now
        return true
    }

    /** Xray was (re)started while the default network was [networkKey] (null = unknown / none). */
    @Synchronized
    fun onXrayStarted(networkKey: Long?, now: Long) {
        xrayOn = networkKey ?: current
        xrayKnown = true
        lastStartAt = now
    }

    /** What to do about the running Xray right now. */
    @Synchronized
    fun decide(now: Long): Decision {
        val cur = current ?: return Decision.None
        val on = xrayOn
        if (!xrayKnown || on == null || on == cur) return Decision.None
        val sinceChange = lastChangeAt?.let { now - it } ?: Long.MAX_VALUE
        if (sinceChange < debounceMs) return Decision.Wait(debounceMs - sinceChange)
        val sinceStart = lastStartAt?.let { now - it } ?: Long.MAX_VALUE
        if (sinceStart < minRestartIntervalMs) return Decision.Wait(minRestartIntervalMs - sinceStart)
        return Decision.Restart
    }

    /** How long until the last network change is [settleWindowMs] old (0 = settled / none). */
    @Synchronized
    fun settleRemainingMs(now: Long): Long {
        val change = lastChangeAt ?: return 0L
        return (change + settleWindowMs - now).coerceAtLeast(0L)
    }

    /**
     * True if a health check that started at [checkStartedAt] and ended at [now] can't be
     * trusted: a network change happened during it or less than [settleWindowMs] before it
     * started, or Xray still runs on an old network (restart pending).
     */
    @Synchronized
    fun unsettledSince(checkStartedAt: Long, now: Long): Boolean {
        val change = lastChangeAt
        if (change != null && change >= checkStartedAt - settleWindowMs && change <= now) return true
        val cur = current
        if (cur == null && change != null) return true   // no network at all right now
        return xrayKnown && xrayOn != null && cur != null && xrayOn != cur
    }
}
