package com.myapps.networkmonitor

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.myapps.networkmonitor.core.analytics.DatabasePruneWorker
import com.myapps.networkmonitor.core.updater.UpdateCheckWorker
import dagger.hilt.android.HiltAndroidApp
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class NetworkMonitorApplication : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().apply {
            if (::workerFactory.isInitialized) {
                setWorkerFactory(workerFactory)
            }
        }.build()

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Application.onCreate start (version=${BuildConfig.VERSION_NAME})")
        createNotificationChannels()
        scheduleBackgroundWorkers()
        Log.i(TAG, "Application.onCreate complete")
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val liveChannel = NotificationChannel(
                CHANNEL_LIVE_TICKER,
                getString(R.string.service_channel_live),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
            }
            val quotaChannel = NotificationChannel(
                CHANNEL_QUOTA_ALERTS,
                getString(R.string.service_channel_quota),
                NotificationManager.IMPORTANCE_HIGH,
            )
            val guardChannel = NotificationChannel(
                CHANNEL_VODAFONE_GUARD,
                getString(R.string.service_channel_guard),
                NotificationManager.IMPORTANCE_HIGH,
            )
            nm.createNotificationChannels(listOf(liveChannel, quotaChannel, guardChannel))
        }.onFailure { err ->
            Log.w(TAG, "Notification channel setup failed: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    private fun scheduleBackgroundWorkers() {
        runCatching {
            val wm = WorkManager.getInstance(this)
            val pruneReq = PeriodicWorkRequestBuilder<DatabasePruneWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(15, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniquePeriodicWork(
                DatabasePruneWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                pruneReq,
            )
            if (BuildConfig.SELF_UPDATE_ENABLED) {
                val updateReq = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
                    .setInitialDelay(5, TimeUnit.MINUTES)
                    .build()
                wm.enqueueUniquePeriodicWork(
                    UpdateCheckWorker.WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    updateReq,
                )
            }
        }.onFailure { err ->
            Log.w(TAG, "Background worker scheduling skipped: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "NetworkMonitorApp"
        const val CHANNEL_LIVE_TICKER = "nm_live_ticker"
        const val CHANNEL_QUOTA_ALERTS = "nm_quota_alerts"
        const val CHANNEL_VODAFONE_GUARD = "nm_vodafone_guard"
    }
}
