package com.myappvpn.util

import com.myappvpn.data.datastore.AppPreferences

/**
 * Combines the user's own split-tunnel settings with the "Российские приложения без VPN" toggle
 * into what the TUN builder actually applies. Pure function — the stored user settings are never
 * modified, so switching the toggle off gives back exactly the user's own configuration.
 */
object SplitTunnelPolicy {

    data class Effective(
        /** Whether per-app routing applies at all (false = full VPN). */
        val enabled: Boolean,
        /** [AppPreferences.SPLIT_MODE_EXCLUDE] or [AppPreferences.SPLIT_MODE_INCLUDE]. */
        val mode: String,
        /** EXCLUDE: apps that bypass the VPN. INCLUDE: the only apps routed via the VPN. */
        val apps: Set<String>,
        /**
         * INCLUDE only: apps to bypass if none of [apps] is installed and the builder falls back
         * to a full VPN (the RU-bypassed apps must not end up in the tunnel then).
         */
        val fallbackExcluded: Set<String> = emptySet(),
    )

    /**
     * [installedRuApps] = every detected Russian app; [ruUserExcluded] / [ruUserIncluded] = the
     * user's per-app choice (see [RussianApps.isBypassed]: browsers stay in the VPN unless ticked).
     *
     * INCLUDE mode ("only selected via VPN"): the bypassed Russian apps are removed from the
     * user's list. If the list holds ONLY such apps, it is kept unchanged — silently turning
     * "only these apps via VPN" into "everything via VPN except Russian apps" would tunnel apps
     * the user never chose, and "nothing via VPN" can't be expressed (an empty allow-list means
     * all apps). The settings hint says so. An empty include list already means full VPN, so
     * there the Russian apps are simply bypassed.
     */
    fun resolve(
        splitEnabled: Boolean,
        mode: String,
        userApps: Set<String>,
        ruBypassEnabled: Boolean,
        installedRuApps: Set<String>,
        ruUserExcluded: Set<String> = emptySet(),
        ruUserIncluded: Set<String> = emptySet(),
    ): Effective {
        val own = Effective(splitEnabled, mode, userApps)
        if (!ruBypassEnabled) return own
        val ruApps = installedRuApps.filterTo(LinkedHashSet()) { RussianApps.isBypassed(it, ruUserExcluded, ruUserIncluded) }
        if (ruApps.isEmpty()) return own

        if (splitEnabled && mode == AppPreferences.SPLIT_MODE_INCLUDE) {
            // Empty include list = full VPN for everything (the builder's fallback); keep that,
            // minus the Russian apps.
            if (userApps.isEmpty()) return Effective(true, AppPreferences.SPLIT_MODE_EXCLUDE, ruApps)
            val remaining = userApps - ruApps
            // Only Russian apps selected → the user's explicit choice stays as it is.
            if (remaining.isEmpty()) return own
            return Effective(true, AppPreferences.SPLIT_MODE_INCLUDE, remaining, fallbackExcluded = ruApps)
        }

        // EXCLUDE mode, or split tunneling switched off (= full VPN): bypass the Russian apps
        // in addition to whatever the user excluded (only if their own split is on).
        val userExcluded = if (splitEnabled) userApps else emptySet()
        return Effective(true, AppPreferences.SPLIT_MODE_EXCLUDE, userExcluded + ruApps)
    }
}
