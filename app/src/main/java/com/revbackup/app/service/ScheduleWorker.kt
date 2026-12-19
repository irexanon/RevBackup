package com.revbackup.app.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.revbackup.app.R
import java.util.concurrent.TimeUnit

/**
 * Thin WorkManager trigger — reads Android device power/network state and delegates
 * all schedule evaluation, package-install detection, and backup execution to `:revcore`.
 */
class ScheduleWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        BackupForegroundService.ensureChannel(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, BackupForegroundService.CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Scheduled Backup")
            .setContentText("Checking scheduled tasks…")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return ForegroundInfo(BackupForegroundService.NOTIFICATION_ID, notif)
    }

    override suspend fun doWork(): Result {
        runDeviceScheduleTick(applicationContext, trigger = "worker")
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "revbackup_scheduler_heartbeat"
        private const val IMMEDIATE_WORK_NAME = "revbackup_scheduler_exact_tick"

        suspend fun runDeviceScheduleTick(appCtx: Context, trigger: String) {
            val batteryIntent = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val batteryPct = (level * 100) / scale.coerceAtLeast(1)
            val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300

            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

            val engine = AppEngineEnvironmentFactory.getSharedEngine(appCtx)
            engine.probeEnvironment(reattachOps = false)
            engine.schedules.runScheduledTick(
                isCharging = isCharging,
                isOnWifi = onWifi,
                batteryPercent = batteryPct,
                trigger = trigger,
                tempTenthsC = tempTenths
            )
            engine.awaitRunningOperations(timeoutMs = 86_400_000L)
            runCatching { ExactScheduleAlarmScheduler.syncNextExactAlarm(appCtx) }
        }

        fun enqueuePeriodicHeartbeat(context: Context) {
            val req = PeriodicWorkRequestBuilder<ScheduleWorker>(30, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun enqueueImmediateTick(context: Context) {
            val req = OneTimeWorkRequestBuilder<ScheduleWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
