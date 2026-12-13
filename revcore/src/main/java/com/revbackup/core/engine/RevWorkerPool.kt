package com.revbackup.core.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay

/**
 * Bounded worker-pool & thermal/battery throttling policy for batch and background operations.
 * Keeps concurrency at `min(4, max(1, cores / 2))` and backs off under severe thermal or low-battery stress.
 */
object RevWorkerPool {
    fun baseWorkerCount(cores: Int = Runtime.getRuntime().availableProcessors()): Int =
        minOf(4, maxOf(1, cores / 2))

    @OptIn(ExperimentalCoroutinesApi::class)
    fun boundedDispatcher(cores: Int = Runtime.getRuntime().availableProcessors()): CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(baseWorkerCount(cores))

    data class ThrottleDecision(
        val maxConcurrentWorkers: Int,
        val yieldDelayMs: Long = 0L,
        val reason: String = ""
    )

    fun evaluateThermalAndBattery(context: Context): ThrottleDecision {
        val base = baseWorkerCount()
        var workers = base
        var delayMs = 0L
        var reason = ""

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val thermal = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
                when {
                    thermal >= PowerManager.THERMAL_STATUS_CRITICAL -> {
                        workers = 1
                        delayMs = 500L
                        reason = "thermal_critical"
                    }
                    thermal >= PowerManager.THERMAL_STATUS_SEVERE -> {
                        workers = 1
                        delayMs = 150L
                        reason = "thermal_severe"
                    }
                    thermal >= PowerManager.THERMAL_STATUS_MODERATE -> {
                        workers = minOf(workers, 2)
                        reason = "thermal_moderate"
                    }
                }
            }
        }

        runCatching {
            val batt = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (batt != null) {
                val level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                val pct = (level * 100) / scale
                if (!charging && pct in 1..12) {
                    workers = 1
                    delayMs = maxOf(delayMs, 100L)
                    if (reason.isBlank()) reason = "low_battery_${pct}pct"
                }
            }
        }

        return ThrottleDecision(maxConcurrentWorkers = workers, yieldDelayMs = delayMs, reason = reason)
    }

    suspend fun applyThrottleIfNeeded(context: Context): ThrottleDecision {
        val d = evaluateThermalAndBattery(context)
        if (d.yieldDelayMs > 0L) delay(d.yieldDelayMs)
        return d
    }
}
