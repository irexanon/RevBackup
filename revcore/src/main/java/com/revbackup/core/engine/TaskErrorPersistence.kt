package com.revbackup.core.engine

import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.model.PersistedTaskError
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persists task errors to `<stateDir>/TaskErrors.txt` so failed backup/restore
 * summaries survive process death and can be inspected or copied on next app launch.
 */
class TaskErrorPersistence(private val stateDir: File) {

    private val errorsFile: File
        get() = File(stateDir, FILE_NAME).also { it.parentFile?.mkdirs() }

    @Synchronized
    fun readAll(): List<PersistedTaskError> {
        val file = errorsFile
        if (!file.exists() || !file.isFile) return emptyList()
        val raw = runCatching { file.readText().trim() }.getOrDefault("")
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                PersistedTaskError(
                    id = o.optString("id").ifBlank { "err_$i" },
                    timestampMs = o.optLong("timestamp_ms", 0L),
                    opTitle = o.optString("op_title", "Operation"),
                    opType = o.optString("op_type", "backup"),
                    item = o.optString("item", ""),
                    errorMessage = o.optString("error_message", ""),
                    summaryDetail = o.optString("summary_detail", "")
                )
            }
        }.getOrElse {
            // Plain-text fallback if edited externally or corrupted
            listOf(
                PersistedTaskError(
                    id = "legacy",
                    timestampMs = file.lastModified(),
                    opTitle = "Recovered Task Error",
                    opType = "task",
                    errorMessage = raw.take(400)
                )
            )
        }
    }

    @Synchronized
    fun append(error: PersistedTaskError): List<PersistedTaskError> {
        val updated = (listOf(error) + readAll().filterNot { it.id == error.id }).take(MAX_ENTRIES)
        writeAll(updated)
        return updated
    }

    @Synchronized
    fun removeById(id: String): List<PersistedTaskError> {
        val updated = readAll().filterNot { it.id == id }
        writeAll(updated)
        return updated
    }

    @Synchronized
    fun clearAll() {
        runCatching { errorsFile.delete() }
    }

    private fun writeAll(list: List<PersistedTaskError>) {
        if (list.isEmpty()) {
            runCatching { errorsFile.delete() }
            return
        }
        val arr = JSONArray()
        list.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("timestamp_ms", e.timestampMs)
                    .put("op_title", e.opTitle)
                    .put("op_type", e.opType)
                    .put("item", e.item)
                    .put("error_message", e.errorMessage)
                    .put("summary_detail", e.summaryDetail)
            )
        }
        runCatching { RevPosixFs.writeTextAtomic(errorsFile, arr.toString(2)) }
    }

    companion object {
        const val FILE_NAME = "TaskErrors.txt"
        const val MAX_ENTRIES = 30
    }
}
