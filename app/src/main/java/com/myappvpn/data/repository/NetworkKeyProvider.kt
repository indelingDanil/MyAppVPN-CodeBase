package com.myappvpn.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Current underlying (non-VPN) network → [NetworkKey]. Needs only ACCESS_NETWORK_STATE: no SSID
 * (that needs location permission) — Wi-Fi is keyed by a hash of its LinkProperties instead, mobile
 * by the operator's MCC-MNC (`TelephonyManager.networkOperator`, no permission). Never throws.
 */
@Singleton
class NetworkKeyProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun current(): NetworkKey = runCatching { compute() }.getOrNull() ?: NetworkKey.UNKNOWN

    private fun compute(): NetworkKey? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val net = underlyingNetwork(cm) ?: return null
        val caps = cm.getNetworkCapabilities(net) ?: return null
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> cellKey()
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> lanKey("wifi", cm.getLinkProperties(net))
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> lanKey("eth", cm.getLinkProperties(net))
            else -> null
        }
    }

    /**
     * The app is excluded from its own TUN, so activeNetwork is normally already the underlying
     * one; if it is a VPN anyway, take the best non-VPN network with internet (validated first,
     * then Wi-Fi/Ethernet over cellular, like Android's default-network choice).
     */
    @Suppress("DEPRECATION")
    private fun underlyingNetwork(cm: ConnectivityManager): Network? {
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return active
        return cm.allNetworks
            .mapNotNull { n -> cm.getNetworkCapabilities(n)?.let { n to it } }
            .filter { (_, c) ->
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            .sortedWith(
                compareByDescending<Pair<Network, NetworkCapabilities>> {
                    it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }.thenBy { if (it.second.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) 1 else 0 }
            )
            .firstOrNull()?.first
    }

    private fun cellKey(): NetworkKey? {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return null
        return NetworkKey.cell(tm.networkOperator) ?: NetworkKey.cell(tm.simOperator) ?: NetworkKey("cell:unknown")
    }

    private fun lanKey(kind: String, lp: LinkProperties?): NetworkKey {
        if (lp == null) return NetworkKey("$kind:unknown")
        val parts = ArrayList<String>()
        lp.routes.filter { it.isDefaultRoute }.mapNotNullTo(parts) { it.gateway?.hostAddress?.let { g -> "gw=$g" } }
        lp.dnsServers.mapNotNullTo(parts) { it.hostAddress?.let { d -> "dns=$d" } }
        lp.domains?.let { parts += "dom=$it" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.dhcpServerAddress?.hostAddress?.let { parts += "dhcp=$it" }
        }
        return NetworkKey.lan(kind, parts) ?: NetworkKey("$kind:unknown")
    }
}
