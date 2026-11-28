package com.myappvpn.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.myappvpn.data.geo.GeoDataUpdater
import com.myappvpn.data.geo.GeoInfo
import com.myappvpn.data.geo.GeoUpdateState
import com.myappvpn.worker.GeoUpdateWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Settings → "Базы маршрутизации": current geoip/geosite version + manual update. */
@HiltViewModel
class GeoDataViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val updater: GeoDataUpdater,
) : ViewModel() {

    val info: StateFlow<GeoInfo?> = updater.info

    /** Manual run queued but not started yet (no network) → "waiting for network". */
    private val manualQueued = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWorkFlow(GeoUpdateWorker.WORK_MANUAL)
        .map { infos -> infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } }

    val waiting: StateFlow<Boolean> = manualQueued
        .combine(updater.state) { queued, state -> queued && state !is GeoUpdateState.Running }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val state: StateFlow<GeoUpdateState> = updater.state

    init {
        viewModelScope.launch { runCatching { updater.refreshInfo() } }
    }

    fun updateNow() {
        if (updater.state.value is GeoUpdateState.Running) return
        GeoUpdateWorker.runNow(context)
    }
}
