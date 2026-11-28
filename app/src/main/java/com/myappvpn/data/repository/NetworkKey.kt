package com.myappvpn.data.repository

import java.security.MessageDigest

/**
 * Coarse identity of the current underlying network: `"wifi:<hash>"`, `"eth:<hash>"`,
 * `"cell:<MCC-MNC>"`, or [UNKNOWN]. Never holds a raw SSID / address — only a short hash — so it
 * is safe to persist and to show in diagnostics. Built by [NetworkKeyProvider] (pure helpers
 * below for tests).
 */
@JvmInline
value class NetworkKey(val value: String) {
    override fun toString(): String = value

    companion object {
        val UNKNOWN = NetworkKey("unknown")

        /** Mobile data: operator MCC-MNC (e.g. "25099"); blank/invalid → null. */
        fun cell(mccMnc: String?): NetworkKey? =
            mccMnc?.trim()?.takeIf { it.length in 5..6 && it.all(Char::isDigit) }?.let { NetworkKey("cell:$it") }

        /**
         * Wi-Fi / Ethernet without location permission (no SSID/BSSID): a hash of what the
         * network's LinkProperties expose — default gateways, DNS servers, search domains, DHCP
         * server. Stable across reconnects to the same network (unlike the Network handle);
         * two networks with an identical router setup share a key, which is acceptable for a
         * health cache. Order-insensitive. Returns null when there is nothing to hash.
         */
        fun lan(kind: String, parts: Collection<String>): NetworkKey? {
            val clean = parts.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSortedSet()
            if (clean.isEmpty()) return null
            return NetworkKey("$kind:${shortHash(clean.joinToString("|"))}")
        }

        internal fun shortHash(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
                .take(6).joinToString("") { "%02x".format(it) }
    }
}
