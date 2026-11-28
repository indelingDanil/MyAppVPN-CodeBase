package com.myappvpn.data.geo

import android.content.Context
import android.util.Log
import com.myappvpn.data.remote.SubscriptionFetcher
import com.myappvpn.service.MyVpnService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Properties
import javax.inject.Inject
import javax.inject.Singleton

/** What the settings screen shows about the routing databases. */
data class GeoInfo(
    val meta: GeoMeta?,
    val lastCheckAt: Long,
    val lastOutcome: GeoUpdateOutcome?,
)

sealed interface GeoUpdateState {
    data object Idle : GeoUpdateState
    data class Running(val stage: GeoUpdateStage) : GeoUpdateState
    data class Finished(val report: GeoUpdateReport) : GeoUpdateState
}

/**
 * Weekly (background worker) / manual ("Обновить базы") update of geoip.dat + geosite.dat.
 * Downloads go through the tunnel's SOCKS inbound while the VPN is up (GitHub & co. are often
 * unreachable directly on RU mobile networks), else directly. New files are picked up on the next
 * Xray start — a running session is never restarted.
 */
@Singleton
class GeoDataUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fetcher: SubscriptionFetcher,
    private val downloader: GeoDownloader,
    private val validator: XrayGeoValidator,
) {
    companion object {
        private const val TAG = "GeoDataUpdater"
        /** Background runs are skipped if a check succeeded this recently (two triggers exist). */
        const val MIN_INTERVAL_MS = 6L * 24 * 60 * 60 * 1000
    }

    private val mutex = Mutex()
    private val checkFile get() = File(context.filesDir, "geo/check.properties")

    private val _state = MutableStateFlow<GeoUpdateState>(GeoUpdateState.Idle)
    val state: StateFlow<GeoUpdateState> = _state.asStateFlow()

    private val _info = MutableStateFlow<GeoInfo?>(null)
    val info: StateFlow<GeoInfo?> = _info.asStateFlow()

    suspend fun refreshInfo(): GeoInfo = withContext(Dispatchers.IO) {
        val store = GeoDataStore.forContext(context)
        val meta = store.meta() ?: store.ensureActive()
        val check = readCheck()
        GeoInfo(meta, check.first, check.third).also { _info.value = it }
    }

    /** Background trigger: runs only if no successful check happened in [MIN_INTERVAL_MS]. */
    suspend fun runIfDue(): GeoUpdateReport? = mutex.withLock {
        // Checked under the update lock: two triggers starting together can't both pass it.
        val (_, lastOkAt, _) = withContext(Dispatchers.IO) { readCheck() }
        if (System.currentTimeMillis() - lastOkAt in 0 until MIN_INTERVAL_MS) return@withLock null
        updateLocked()
    }

    suspend fun update(): GeoUpdateReport = mutex.withLock { updateLocked() }

    /** Caller holds [mutex]. Unchanged checksums → UP_TO_DATE without downloading (engine). */
    private suspend fun updateLocked(): GeoUpdateReport =
        withContext(Dispatchers.IO) {
            val socksPort = MyVpnService.activeSocksPort
            val engine = GeoUpdateEngine(
                store = GeoDataStore.forContext(context),
                fetchText = { url -> fetcher.fetch(url, socksPort) },
                download = { url, dest -> downloader.download(url, dest, socksPort) },
                validator = validator,
            )
            val report = try {
                engine.run { _state.value = GeoUpdateState.Running(it) }
            } catch (e: CancellationException) {
                _state.value = GeoUpdateState.Idle
                throw e
            } catch (e: Exception) {
                GeoUpdateReport(GeoUpdateOutcome.DOWNLOAD_FAILED, e.message)
            }
            if (report.outcome == GeoUpdateOutcome.INVALID) Log.w(TAG, "Rejected update: ${report.detail}")
            else Log.i(TAG, "Geo update: ${report.outcome}")
            writeCheck(report)
            _state.value = GeoUpdateState.Finished(report)
            refreshInfo()
            report
        }

    /** (lastCheckAt, lastOkAt, lastOutcome) */
    private fun readCheck(): Triple<Long, Long, GeoUpdateOutcome?> = try {
        val p = Properties()
        if (checkFile.isFile) checkFile.inputStream().use { p.load(it) }
        Triple(
            p.getProperty("lastCheckAt")?.toLongOrNull() ?: 0L,
            p.getProperty("lastOkAt")?.toLongOrNull() ?: 0L,
            p.getProperty("lastOutcome")?.let { runCatching { GeoUpdateOutcome.valueOf(it) }.getOrNull() },
        )
    } catch (e: Exception) {
        Triple(0L, 0L, null)
    }

    private fun writeCheck(report: GeoUpdateReport) {
        try {
            val now = System.currentTimeMillis()
            val (_, lastOkAt, _) = readCheck()
            val p = Properties().apply {
                setProperty("lastCheckAt", now.toString())
                setProperty("lastOkAt", (if (report.ok) now else lastOkAt).toString())
                setProperty("lastOutcome", report.outcome.name)
            }
            checkFile.parentFile?.mkdirs()
            checkFile.outputStream().use { p.store(it, null) }
        } catch (e: Exception) {
            Log.w(TAG, "Could not record geo check: ${e.message}")
        }
    }
}
