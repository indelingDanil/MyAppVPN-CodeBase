package com.myappvpn.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.myappvpn.data.geo.GeoDataUpdater
import com.myappvpn.data.geo.GeoUpdateOutcome
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * Weekly geoip.dat / geosite.dat update ([GeoDataUpdater]). WorkManager constraints can only be
 * AND-ed, so "unmetered OR charging" is two periodic works — whichever gets its conditions first
 * does the update, the other sees a fresh successful check and skips ([GeoDataUpdater.runIfDue]).
 * The manual "Обновить базы" button enqueues a one-time run that ignores the interval.
 */
@HiltWorker
class GeoUpdateWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val updater: GeoDataUpdater,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val report = if (manual) updater.update() else updater.runIfDue() ?: return Result.success()
        return when {
            report.ok || manual -> Result.success()
            // Network trouble: a couple of backoff retries, then wait for the next period.
            report.outcome in RETRYABLE && runAttemptCount < MAX_ATTEMPTS -> Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val WORK_UNMETERED = "geo_update_weekly_unmetered"
        const val WORK_CHARGING = "geo_update_weekly_charging"
        const val WORK_MANUAL = "geo_update_manual"
        private const val MAX_ATTEMPTS = 2
        private val RETRYABLE = setOf(GeoUpdateOutcome.UNREACHABLE, GeoUpdateOutcome.DOWNLOAD_FAILED)

        fun schedulePeriodic(context: Context) {
            val wm = WorkManager.getInstance(context)
            val unmetered = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build()
            val charging = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresCharging(true)
                .setRequiresStorageNotLow(true)
                .build()
            for ((name, constraints) in listOf(WORK_UNMETERED to unmetered, WORK_CHARGING to charging)) {
                val request = PeriodicWorkRequestBuilder<GeoUpdateWorker>(7, TimeUnit.DAYS)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS)
                    .build()
                wm.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, request)
            }
        }

        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<GeoUpdateWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(KEY_MANUAL to true))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_MANUAL, ExistingWorkPolicy.KEEP, request)
        }
    }
}
