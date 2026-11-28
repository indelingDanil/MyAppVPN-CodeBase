package com.myappvpn.util

import android.content.Context
import com.myappvpn.data.geo.GeoDataStore
import java.io.File

/**
 * Provides paths to xray and tun2socks executables.
 *
 * Binaries are packaged as .so files in jniLibs/ with generic names (libcore.so, libnetstack.so)
 * to avoid detection by other apps scanning /proc for known VPN process names.
 * Android extracts them to nativeLibraryDir which allows execution (unlike filesDir on API 29+).
 * geoip.dat / geosite.dat live in filesDir and are managed by [GeoDataStore]: the bundled assets
 * are extracted there, the weekly update swaps in newer verified copies.
 */
object BinaryInstaller {

    // Generic binary names — not identifiable as VPN tools by other apps
    private const val XRAY_BINARY = "libcore.so"
    private const val TUN2SOCKS_BINARY = "libnetstack.so"
    // OpenFlux (Beta) local SOCKS5 bridge to the user's PHP exit (Go executable, arm64 only).
    private const val OPENFLUX_BRIDGE_BINARY = "libofbridge.so"

    /**
     * Returns path to xray executable (from nativeLibraryDir).
     * Also ensures usable geoip.dat and geosite.dat are in filesDir (xray.location.asset).
     */
    fun getXrayBinaryPath(context: Context): String {
        GeoDataStore.forContext(context).ensureActive()
        return getXrayExecutablePath(context)
    }

    /** Path of the xray executable only — no geo-file side effects (used by the geo validator). */
    fun getXrayExecutablePath(context: Context): String =
        File(context.applicationInfo.nativeLibraryDir, XRAY_BINARY).absolutePath

    /**
     * Returns path to tun2socks executable (from nativeLibraryDir).
     */
    fun getTun2SocksBinaryPath(context: Context): String {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val tun2socksBin = File(nativeDir, TUN2SOCKS_BINARY)
        return tun2socksBin.absolutePath
    }

    /**
     * Returns path to the OpenFlux bridge executable (from nativeLibraryDir).
     */
    fun getOpenFluxBridgePath(context: Context): String {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        return File(nativeDir, OPENFLUX_BRIDGE_BINARY).absolutePath
    }
}
