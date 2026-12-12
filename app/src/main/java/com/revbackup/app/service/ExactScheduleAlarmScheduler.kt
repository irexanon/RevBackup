package com.revbackup.app.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.revbackup.core.api.RevEngineFactory
import java.util.Calendar

/**
 * Schedules exact wake alarms alongside WorkManager when the user has granted
 * SCHEDULE_EXACT_ALARM (Android 12+) or on earlier Android versions.
 * Falls back gracefully to WorkManager periodic heartbeats if exact alarms are not permitted.
 */
object ExactScheduleAlarmScheduler {
    private const val REQUEST_CODE = 42019

    fun canScheduleExact(context: Context): Boolean {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }
    }

    suspend fun syncNextExactAlarm(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = buildPendingIntent(context)
        val engine = RevEngineFactory.create(AppEngineEnvironmentFactory.create(context))
        val enabled = engine.schedules.loadSchedules().getOrNull().orEmpty().filter { it.enabled && it.action == "backup" }
        if (enabled.isEmpty() || !canScheduleExact(context)) {
            am.cancel(pending)
            return
        }
        val nextTriggerMs = enabled.mapNotNull { job -> computeNextTriggerMillis(job.atTime, job.cron) }.minOrNull()
            ?: return
        runCatching {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTriggerMs, pending)
        }
    }

    private fun computeNextTriggerMillis(atTime: String, cron: String): Long? {
        val now = Calendar.getInstance()
        if (cron.equals("hourly", ignoreCase = true)) {
            return now.timeInMillis + 60L * 60L * 1000L
        }
        val parts = atTime.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
        val min = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 30
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, min)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis + 30_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return next.timeInMillis
    }

    private fun buildPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
            action = ScheduleAlarmReceiver.ACTION_SCHEDULE_ALARM
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
