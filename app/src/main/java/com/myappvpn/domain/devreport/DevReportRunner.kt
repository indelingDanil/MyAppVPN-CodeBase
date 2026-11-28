package com.myappvpn.domain.devreport

import android.content.Context
import com.myappvpn.data.datastore.AppPreferences
import com.myappvpn.data.repository.ConfigRepository
import com.myappvpn.data.repository.DnsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-wide holder of the developer report run: survives switching tabs (Settings ↔ Home), so a
 * running self-test isn't restarted and its result is shown wherever the user is.
 */
@Singleton
class DevReportRunner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: AppPreferences,
    private val dnsRepository: DnsRepository,
    private val configRepository: ConfigRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Last report (shown in a dialog); null = none / dismissed. */
    private val _report = MutableStateFlow<String?>(null)
    val report: StateFlow<String?> = _report.asStateFlow()

    fun run() {
        if (_running.value) return
        _running.value = true
        scope.launch {
            try {
                _report.value = DevReportCollector.run(context, preferences, dnsRepository, configRepository)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Class name only: exception messages may carry hosts/links.
                _report.value = "Developer report failed: ${e.javaClass.simpleName}"
            } finally {
                _running.value = false
            }
        }
    }

    fun dismiss() {
        _report.value = null
    }
}
