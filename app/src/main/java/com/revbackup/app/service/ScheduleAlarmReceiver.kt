package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Non-exported receiver triggered by [ExactScheduleAlarmScheduler] to launch an immediate
 * WorkManager schedule tick without running long work on the broadcast main thread.
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SCHEDULE_ALARM) return
        ScheduleWorker.enqueueImmediateTick(context)
    }

    companion object {
        const val ACTION_SCHEDULE_ALARM = "com.revbackup.app.action.SCHEDULE_ALARM"
    }
}
