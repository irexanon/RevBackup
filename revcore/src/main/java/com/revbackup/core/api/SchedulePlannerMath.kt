package com.revbackup.core.api

import com.revbackup.core.model.ScheduleJob
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Pure schedule timing, battery-condition gating, retry-backoff, and exact next-alarm calculation
 * shared by `:revcore` [com.revbackup.core.engine.RevScheduleRunner] and `:app` exact alarm scheduler.
 */
object SchedulePlannerMath {

    const val BLOCK_NO_WIFI = "BlockedNoWifi"
    const val BLOCK_WIFI_PRIVILEGED = "BlockedWifiPrivileged"
    const val BLOCK_WIFI_READ_FAIL = "BlockedWifiReadFail"
    const val BLOCK_NOT_CHARGING = "BlockedNotCharging"
    const val BLOCK_LOW_BATTERY = "BlockedLowBattery"
    const val BLOCK_HOT_DEVICE = "BlockedHotDevice"
    const val BLOCK_MISSING_PERMISSIONS = "BlockedMissingPermissions"
    const val BLOCK_FGS_QUOTA = "BlockedFgsQuota"
    const val RETRY_DELAY_MS = 15L * 60L * 1000L
    const val MAX_RETRY_ATTEMPTS = 2

    const val BATTERY_CONDITION_NONE = "none"
    const val BATTERY_CONDITION_CHARGING = "charging"
    const val BATTERY_CONDITION_MIN_PERCENT = "minimum_percent"

    fun humanizeBlockReason(code: String): String = when (code) {
        BLOCK_NO_WIFI -> "Waiting for Wi-Fi"
        BLOCK_WIFI_PRIVILEGED -> "Wi-Fi backup needs Root/Shizuku"
        BLOCK_WIFI_READ_FAIL -> "Unable to read Wi-Fi config"
        BLOCK_NOT_CHARGING -> "Waiting for charger"
        BLOCK_LOW_BATTERY -> "Battery below minimum"
        BLOCK_HOT_DEVICE -> "Paused — device too warm"
        BLOCK_MISSING_PERMISSIONS -> "Missing required permission"
        BLOCK_FGS_QUOTA -> "Blocked by dataSync FGS 6h/24h quota"
        "" -> ""
        else -> code
    }

    /**
     * Evaluates Swift Backup v5.1.1 battery requirement modes:
     * - `NONE`: neither charging nor minimum battery percentage is required.
     * - `CHARGING`: requires external power (`isCharging == true`), ignores `minBattery`.
     * - `MINIMUM_PERCENT`: requires `batteryPercent >= minBattery` (clamped 10..100, default 50).
     * When `job.batteryCondition` is blank (legacy schedules), falls back cleanly:
     * `requireCharging == true` -> `CHARGING`, `minBattery <= 0` -> `NONE`, else `MINIMUM_PERCENT(minBattery)`.
     */
    fun evaluateBatteryBlock(
        job: ScheduleJob,
        isCharging: Boolean,
        batteryPercent: Int
    ): Pair<String, String>? {
        val rawMode = job.batteryCondition.trim().lowercase(Locale.US)
        val effectiveMode = when (rawMode) {
            BATTERY_CONDITION_NONE -> BATTERY_CONDITION_NONE
            BATTERY_CONDITION_CHARGING -> BATTERY_CONDITION_CHARGING
            BATTERY_CONDITION_MIN_PERCENT, "min_percent", "percent" -> BATTERY_CONDITION_MIN_PERCENT
            else -> when {
                job.requireCharging -> BATTERY_CONDITION_CHARGING
                job.minBattery <= 0 -> BATTERY_CONDITION_NONE
                else -> BATTERY_CONDITION_MIN_PERCENT
            }
        }
        return when (effectiveMode) {
            BATTERY_CONDITION_NONE -> null
            BATTERY_CONDITION_CHARGING -> {
                if (!isCharging) BLOCK_NOT_CHARGING to "Waiting for charger" else null
            }
            else -> {
                val threshold = if (rawMode.isNotEmpty() && job.minBattery <= 0) {
                    50
                } else {
                    job.minBattery.coerceIn(10, 100)
                }
                if (batteryPercent < threshold) {
                    BLOCK_LOW_BATTERY to "Battery $batteryPercent% below $threshold% minimum"
                } else {
                    null
                }
            }
        }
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
        val isSingleDayWeekly = job.cron.equals("weekly", ignoreCase = true) && job.days.distinct().size <= 1
        val lastMs = parseIsoMillis(job.lastRun)

        for (offset in 0..14) {
            val probe = (cal.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, offset)
                set(Calendar.HOUR_OF_DAY, targetHour)
                set(Calendar.MINUTE, targetMin)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (probe.timeInMillis <= nowMs) continue
            val dow = probe.get(Calendar.DAY_OF_WEEK) - 1
            if (job.days.isEmpty() || dow in job.days) {
                if (lastMs > 0L) {
                    val minGap = if (isSingleDayWeekly) TimeUnit.DAYS.toMillis(6) else TimeUnit.HOURS.toMillis(20)
                    if (probe.timeInMillis - lastMs < minGap) continue
                }
                return probe.timeInMillis
            }
        }
        return nowMs + TimeUnit.DAYS.toMillis(1)
    }
}
