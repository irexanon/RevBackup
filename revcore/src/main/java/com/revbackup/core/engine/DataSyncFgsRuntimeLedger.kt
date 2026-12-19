package com.revbackup.core.engine

import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.model.FgsQuotaStatus
import com.revbackup.core.model.FgsRuntimeEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Tracks Android 15+ `dataSync` foreground service runtime over a rolling 24-hour window
 * against the platform 6-hour cumulative quota.
 */
class DataSyncFgsRuntimeLedger(private val stateDir: File) {

    private val ledgerFile: File
        get() = File(stateDir, FILE_NAME).also { it.parentFile?.mkdirs() }

    @Synchronized
    fun startSession(nowMs: Long = System.currentTimeMillis()): String {
        val id = "fgs-${UUID.randomUUID().toString().take(8)}"
        val entries = pruneEntries(readEntries(), nowMs).toMutableList()
        // Close any stale unclosed session (e.g., process killed while running)
        for (i in entries.indices) {
            if (entries[i].endMs == 0L) {
                val estEnd = minOf(nowMs, entries[i].startMs + STALE_SESSION_CAP_MS)
                entries[i] = entries[i].copy(endMs = estEnd, outcome = "interrupted")
            }
        }
        entries.add(FgsRuntimeEntry(sessionId = id, startMs = nowMs, endMs = 0L, outcome = "running"))
        writeEntries(entries)
        return id
    }

    @Synchronized
    fun endSession(
        sessionId: String?,
        outcome: String = "completed",
        nowMs: Long = System.currentTimeMillis()
    ) {
        val entries = pruneEntries(readEntries(), nowMs).toMutableList()
        var matched = false
        for (i in entries.indices) {
            val e = entries[i]
            if ((sessionId != null && e.sessionId == sessionId) || (sessionId == null && e.endMs == 0L)) {
                entries[i] = e.copy(endMs = maxOf(nowMs, e.startMs), outcome = outcome)
                matched = true
            }
        }
        if (matched) writeEntries(entries)
    }

    @Synchronized
    fun computeQuotaStatus(nowMs: Long = System.currentTimeMillis()): FgsQuotaStatus {
        val windowStart = nowMs - WINDOW_24H_MS
        val entries = pruneEntries(readEntries(), nowMs)
        var usedMs = 0L
        var timeoutCount = 0
        for (e in entries) {
            val effectiveStart = maxOf(e.startMs, windowStart)
            val effectiveEnd = if (e.endMs > 0L) e.endMs else nowMs
            if (effectiveEnd > effectiveStart) {
                usedMs += (effectiveEnd - effectiveStart)
            }
            if (e.outcome == "timeout") timeoutCount++
        }
        val remaining = (MAX_6H_QUOTA_MS - usedMs).coerceAtLeast(0L)
        return FgsQuotaStatus(
            usedMsInLast24h = usedMs,
            maxQuotaMs = MAX_6H_QUOTA_MS,
            remainingMs = remaining,
            nearLimit = remaining <= NEAR_LIMIT_THRESHOLD_MS,
            exhausted = remaining <= 0L,
            timeoutCount24h = timeoutCount,
            recentSessions = entries.takeLast(12).reversed()
        )
    }

    private fun pruneEntries(entries: List<FgsRuntimeEntry>, nowMs: Long): List<FgsRuntimeEntry> {
        val cutoff = nowMs - WINDOW_24H_MS
        return entries.filter { e -> e.endMs == 0L || e.endMs >= cutoff }.takeLast(MAX_HISTORY)
    }

    private fun readEntries(): List<FgsRuntimeEntry> {
        val file = ledgerFile
        if (!file.exists() || !file.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val start = o.optLong("start_ms", 0L)
                if (start <= 0L) return@mapNotNull null
                FgsRuntimeEntry(
                    sessionId = o.optString("session_id", "fgs_$i"),
                    startMs = start,
                    endMs = o.optLong("end_ms", 0L),
                    outcome = o.optString("outcome", "completed")
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeEntries(entries: List<FgsRuntimeEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("session_id", e.sessionId)
                    .put("start_ms", e.startMs)
                    .put("end_ms", e.endMs)
                    .put("outcome", e.outcome)
            )
        }
        runCatching { RevPosixFs.writeTextAtomic(ledgerFile, arr.toString(2)) }
    }

    companion object {
        const val FILE_NAME = "fgs_runtime_ledger.json"
        const val WINDOW_24H_MS = 24L * 60L * 60L * 1000L
        const val MAX_6H_QUOTA_MS = 6L * 60L * 60L * 1000L
        const val NEAR_LIMIT_THRESHOLD_MS = 45L * 60L * 1000L
        const val STALE_SESSION_CAP_MS = 10L * 60L * 1000L
        const val MAX_HISTORY = 60
    }
}
