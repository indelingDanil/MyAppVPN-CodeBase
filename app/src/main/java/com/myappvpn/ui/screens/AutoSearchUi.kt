package com.myappvpn.ui.screens

import com.myappvpn.service.AppPathHealth
import com.myappvpn.service.VpnState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure helpers (unit-tested) for the Home "searching / nothing found" states of Auto. */
object AutoSearchUi {

    /** What the mode card shows under the info row about the apps' path. */
    enum class Banner { NONE, SEARCHING, EXHAUSTED, NO_INTERNET }

    private val sessionStates = setOf(VpnState.CONNECTING, VpnState.CONNECTED, VpnState.BLOCKED)

    fun banner(vpnState: VpnState, health: AppPathHealth, switching: Boolean): Banner = when {
        switching || vpnState !in sessionStates -> Banner.NONE
        health is AppPathHealth.SEARCHING -> Banner.SEARCHING
        health is AppPathHealth.EXHAUSTED -> Banner.EXHAUSTED
        vpnState == VpnState.CONNECTED && health == AppPathHealth.NO_INTERNET -> Banner.NO_INTERNET
        else -> Banner.NONE
    }

    /** "checked N of M" with sane numbers: total ≥ 0, 0 ≤ tried ≤ total. */
    fun progress(s: AppPathHealth.SEARCHING): Pair<Int, Int> {
        val total = s.total.coerceAtLeast(0)
        return s.tried.coerceIn(0, total) to total
    }

    /**
     * Wall-clock time of the next automatic retry ("14:05" / "2:05 PM"), or null when it is
     * already due (the UI then says "retrying…" instead of a time in the past).
     */
    fun retryClock(
        atMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        is24h: Boolean = true,
        locale: Locale = Locale.getDefault(),
    ): String? {
        if (atMs <= nowMs) return null
        val pattern = if (is24h) "HH:mm" else "h:mm a"
        return DateTimeFormatter.ofPattern(pattern, locale).format(Instant.ofEpochMilli(atMs).atZone(zone))
    }
}
