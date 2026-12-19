package com.revbackup.app.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.revbackup.core.api.SchedulePlannerMath
import com.revbackup.core.model.ScheduleJob

/**
 * Schedules exact wake alarms alongside WorkManager when the user has granted
 * SCHEDULE_EXACT_ALARM (Android 12+) or on earlier Android versions.
 * Uses [SchedulePlannerMath.nextTriggerTimeMillis] so retries, weekly cadence,
 * and day-of-week masks stay strictly aligned with `:revcore`.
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

    fun syncAll(context: Context, schedules: List<ScheduleJob>) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = buildPendingIntent(context)
        val enabled = schedules.filter {
            it.enabled && (it.action.equals("backup", ignoreCase = true) || it.action.equals("restore", ignoreCase = true))
        }
        if (enabled.isEmpty() || !canScheduleExact(context)) {
            am.cancel(pending)
            return
        }
        val nowMs = System.currentTimeMillis()
        val nextTriggerMs = enabled
            .mapNotNull { job -> SchedulePlannerMath.nextTriggerTimeMillis(job, nowMs) }
            .minOrNull()
            ?: run {
                am.cancel(pending)
                return
            }
        runCatching {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTriggerMs, pending)
        }
    }

    suspend fun syncNextExactAlarm(context: Context) {
        val engine = AppEngineEnvironmentFactory.getSharedEngine(context)
        val schedules = engine.schedules.loadSchedules().getOrNull().orEmpty()
        syncAll(context, schedules)
        BootReceiverController.syncWithSchedules(context, schedules)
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
