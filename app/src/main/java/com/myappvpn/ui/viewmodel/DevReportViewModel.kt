package com.myappvpn.ui.viewmodel

import androidx.lifecycle.ViewModel
import com.myappvpn.domain.devreport.DevReportRunner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** "Отчёт для разработчика" button state (Settings and Home share [DevReportRunner]). */
@HiltViewModel
class DevReportViewModel @Inject constructor(
    private val runner: DevReportRunner,
) : ViewModel() {
    val running: StateFlow<Boolean> = runner.running
    val report: StateFlow<String?> = runner.report

    fun run() = runner.run()
    fun dismiss() = runner.dismiss()
}
