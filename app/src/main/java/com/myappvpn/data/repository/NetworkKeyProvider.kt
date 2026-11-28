// TEMP STUB — replaced by POOL
package com.myappvpn.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Minimal stand-in: transport + network handle (POOL's real one uses SSID hash / MCC-MNC). */
@Singleton
class NetworkKeyProvider @Inject constructor(@ApplicationContext private val context: Context) {
    fun current(): NetworkKey = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val net = cm?.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        when {
            net == null || caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkKey("unknown")
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKey("wifi:${net.networkHandle.hashCode()}")
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKey("cell:${net.networkHandle.hashCode()}")
            else -> NetworkKey("unknown")
        }
    } catch (_: Exception) {
        NetworkKey("unknown")
    }
}
