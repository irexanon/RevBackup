package com.revbackup.core.engine

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Lightweight per-stage timing record for backup, restore, and install diagnostics.
 * Duration is measured monotonically via [System.nanoTime] and reported in milliseconds
 * along with optional byte counts and calculated MB/s throughput.
 */
data class StageTiming(
    val name: String,
    val durationMs: Long,
    val bytes: Long = 0L
) {
    /** Throughput in MiB/s (1 MiB = 1,048,576 bytes), or null when bytes/duration are non-positive. */
    fun throughputMbPerSec(): Double? {
        if (bytes <= 0L || durationMs <= 0L) return null
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        val sec = durationMs.toDouble() / 1000.0
        return mb / sec
    }

    fun formatCompact(): String {
        val mbps = throughputMbPerSec()
        return if (mbps != null && bytes >= 1024L) {
            String.format(Locale.US, "%s=%dms (%.1f MB/s)", name, durationMs, mbps)
        } else {
            "${name}=${durationMs}ms"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("ms", durationMs)
        if (bytes > 0L) {
            put("bytes", bytes)
            throughputMbPerSec()?.let { put("mbps", Math.round(it * 10.0) / 10.0) }
        }
    }
}

/**
 * Thread-safe collector for ordered per-stage timing spans within a single operation.
 */
class StageTimer {
    private val entries = mutableListOf<StageTiming>()
    private val startNano = System.nanoTime()

    fun record(name: String, durationMs: Long, bytes: Long = 0L) {
        val safeMs = durationMs.coerceAtLeast(0L)
        val safeBytes = bytes.coerceAtLeast(0L)
        synchronized(entries) {
            entries.add(StageTiming(name = name, durationMs = safeMs, bytes = safeBytes))
        }
    }

    fun recordAll(timings: Iterable<StageTiming>) {
        synchronized(entries) {
            timings.forEach { t ->
                entries.add(t.copy(durationMs = t.durationMs.coerceAtLeast(0L), bytes = t.bytes.coerceAtLeast(0L)))
            }
        }
    }

    fun mergeFromJson(namePrefix: String, timingsJson: JSONObject?) {
        if (timingsJson == null) return
        val bytes = timingsJson.optLong("bytes", 0L)
        val keys = timingsJson.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "bytes" || k == "mb_s" || k == "mbps") continue
            val v = timingsJson.optLong(k, -1L)
            if (v >= 0L) {
                val stageBytes = if (k == "session_write" || k == "pack_total" || k == "unpack_total") bytes else 0L
                val label = if (namePrefix.isNotBlank()) "${namePrefix}_$k" else k
                record(label, v, stageBytes)
            }
        }
    }

    inline fun <T> measure(name: String, bytes: Long = 0L, block: () -> T): T {
        val t0 = System.nanoTime()
        return try {
            block()
        } finally {
            val dtMs = (System.nanoTime() - t0) / 1_000_000L
            record(name, dtMs, bytes)
        }
    }

    inline fun <T> measureWithBytes(name: String, bytesOf: (T) -> Long, block: () -> T): T {
        val t0 = System.nanoTime()
        var recorded = false
        return try {
            val result = block()
            val dtMs = (System.nanoTime() - t0) / 1_000_000L
            record(name, dtMs, bytesOf(result))
            recorded = true
            result
        } finally {
            if (!recorded) {
                val dtMs = (System.nanoTime() - t0) / 1_000_000L
                record(name, dtMs, 0L)
            }
        }
    }

    fun elapsedMs(): Long = ((System.nanoTime() - startNano) / 1_000_000L).coerceAtLeast(0L)

    fun snapshot(): List<StageTiming> = synchronized(entries) { entries.toList() }

    fun toDurationMap(): Map<String, Long> = synchronized(entries) {
        val out = linkedMapOf<String, Long>()
        for (e in entries) {
            out[e.name] = e.durationMs
        }
        out
    }

    fun toJsonArray(): JSONArray = synchronized(entries) {
        JSONArray().apply {
            entries.forEach { put(it.toJson()) }
        }
    }

    fun formatSummary(): String = synchronized(entries) {
        if (entries.isEmpty()) "" else entries.joinToString(", ") { it.formatCompact() }
    }

    companion object {
        fun formatThroughput(durationMs: Long, bytes: Long): String {
            if (bytes <= 0L || durationMs <= 0L) return ""
            val mbps = (bytes.toDouble() / (1024.0 * 1024.0)) / (durationMs.toDouble() / 1000.0)
            return String.format(Locale.US, "%.1f MB/s", mbps)
        }

        fun formatMapSummary(spans: Map<String, Long>): String =
            if (spans.isEmpty()) "" else spans.entries.joinToString(", ") { "${it.key}=${it.value}ms" }
    }
}
