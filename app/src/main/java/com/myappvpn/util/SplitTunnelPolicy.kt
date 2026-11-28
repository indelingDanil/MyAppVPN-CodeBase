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
    )

    fun resolve(
        splitEnabled: Boolean,
        mode: String,
        userApps: Set<String>,
        ruBypassEnabled: Boolean,
        installedRuApps: Set<String>,
    ): Effective {
        val own = Effective(splitEnabled, mode, userApps)
        if (!ruBypassEnabled || installedRuApps.isEmpty()) return own

        if (splitEnabled && mode == AppPreferences.SPLIT_MODE_INCLUDE) {
            val remaining = userApps - installedRuApps
            // Non-empty include list → simply drop the Russian apps from it.
            if (remaining.isNotEmpty()) return Effective(true, AppPreferences.SPLIT_MODE_INCLUDE, remaining)
            // Empty include list means "full VPN" for everything (the builder's fallback);
            // keep that, minus the Russian apps.
            return Effective(true, AppPreferences.SPLIT_MODE_EXCLUDE, installedRuApps)
        }

        // EXCLUDE mode, or split tunneling switched off (= full VPN): bypass the Russian apps
        // in addition to whatever the user excluded (only if their own split is on).
        val userExcluded = if (splitEnabled) userApps else emptySet()
        return Effective(true, AppPreferences.SPLIT_MODE_EXCLUDE, userExcluded + installedRuApps)
    }
}
