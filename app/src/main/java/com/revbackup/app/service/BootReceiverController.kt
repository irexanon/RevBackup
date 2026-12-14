package com.revbackup.app.service

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.revbackup.core.model.ScheduleJob

/**
 * Dynamically enables [BootSweepReceiver] only when at least one schedule is enabled,
 * avoiding unnecessary boot wakeups when the user has no active schedules.
 */
object BootReceiverController {

    fun syncWithSchedules(context: Context, schedules: List<ScheduleJob>) {
        setEnabled(context, schedules.any { it.enabled })
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        runCatching {
            val appCtx = context.applicationContext
            val component = ComponentName(appCtx, BootSweepReceiver::class.java)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (appCtx.packageManager.getComponentEnabledSetting(component) != newState) {
                appCtx.packageManager.setComponentEnabledSetting(
                    component,
                    newState,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
    }
}
