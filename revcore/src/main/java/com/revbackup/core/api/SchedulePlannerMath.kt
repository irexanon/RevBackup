package com.revbackup.core.api

import com.revbackup.core.model.ScheduleJob
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Pure schedule timing, retry-backoff, and exact next-alarm calculation shared
 * by `:revcore` [RevScheduleRunner] and `:app` [ExactAlarmScheduler].
 */
object SchedulePlannerMath {

    const val BLOCK_NO_WIFI = "BlockedNoWifi"
    const val BLOCK_WIFI_PRIVILEGED = "BlockedWifiPrivileged"
    const val BLOCK_WIFI_READ_FAIL = "BlockedWifiReadFail"
    const val BLOCK_NOT_CHARGING = "BlockedNotCharging"
    const val BLOCK_LOW_BATTERY = "BlockedLowBattery"
    const val BLOCK_HOT_DEVICE = "BlockedHotDevice"
    const val BLOCK_MISSING_PERMISSIONS = "BlockedMissingPermissions"
    const val RETRY_DELAY_MS = 15L * 60L * 1000L
    const val MAX_RETRY_ATTEMPTS = 2

    fun humanizeBlockReason(code: String): String = when (code) {
        BLOCK_NO_WIFI -> "Waiting for Wi-Fi"
        BLOCK_WIFI_PRIVILEGED -> "Wi-Fi backup needs Root/Shizuku"
        BLOCK_WIFI_READ_FAIL -> "Unable to read Wi-Fi config"
        BLOCK_NOT_CHARGING -> "Waiting for charger"
        BLOCK_LOW_BATTERY -> "Battery below minimum"
        BLOCK_HOT_DEVICE -> "Paused — device too warm"
        BLOCK_MISSING_PERMISSIONS -> "Missing required permission"
        "" -> ""
        else -> code
    }

    fun parseIsoMillis(iso: String): Long {
        if (iso.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(iso)?.time ?: 0L
        }.getOrDefault(0L)
    }

    fun isRetryDue(job: ScheduleJob, nowMs: Long): Boolean {
        if (job.lastRunStatus != "retry_pending" || job.consecutiveFailures !in 1 until MAX_RETRY_ATTEMPTS) {
            return false
        }
        val lastMs = parseIsoMillis(job.lastRun)
        return lastMs == 0L || (nowMs - lastMs) >= RETRY_DELAY_MS
    }

    fun nextTriggerTimeMillis(job: ScheduleJob, nowMs: Long = System.currentTimeMillis()): Long? {
        if (!job.enabled) return null
        if (job.lastRunStatus == "retry_pending" && job.consecutiveFailures in 1 until MAX_RETRY_ATTEMPTS) {
            val lastMs = parseIsoMillis(job.lastRun)
            val candidate = if (lastMs > 0L) lastMs + RETRY_DELAY_MS else nowMs + RETRY_DELAY_MS
            return maxOf(candidate, nowMs + 60_000L)
        }

        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        if (job.cron.equals("hourly", ignoreCase = true)) {
            val lastMs = parseIsoMillis(job.lastRun)
            val nextFromLast = if (lastMs > 0L) lastMs + TimeUnit.HOURS.toMillis(1) else nowMs + TimeUnit.HOURS.toMillis(1)
            return maxOf(nextFromLast, nowMs + 60_000L)
        }

        val parts = job.atTime.split(":")
        val targetHour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
        val targetMin = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 30
        val stepDays = if (job.cron.equals("weekly", ignoreCase = true)) 7 else 1

        for (offset in 0..14) {
            val probe = (cal.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, offset)
                set(Calendar.HOUR_OF_DAY, targetHour)
                set(Calendar.MINUTE, targetMin)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (probe.timeInMillis <= nowMs + 30_000L) continue
            val dow = probe.get(Calendar.DAY_OF_WEEK) - 1
            if (job.days.isEmpty() || dow in job.days) {
                return if (stepDays == 7 && job.lastRun.isNotBlank()) {
                    val lastMs = parseIsoMillis(job.lastRun)
                    if (lastMs > 0L && probe.timeInMillis - lastMs < TimeUnit.DAYS.toMillis(6)) {
                        continue
                    } else probe.timeInMillis
                } else {
                    probe.timeInMillis
                }
            }
        }
        return nowMs + TimeUnit.DAYS.toMillis(1)
    }
}
