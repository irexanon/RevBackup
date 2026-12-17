package com.revbackup.core.engine

import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.OperationProgress
import com.revbackup.core.model.PersistedTaskError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks active/completed operations, job cancellation, messages, process-death error
 * persistence (`TaskErrors.txt`), and forwards lifecycle hooks to [EngineEnvironment.foregroundBridge].
 */
internal class RevOperationTracker(
    private val env: EngineEnvironment,
    private val isExtraLoggingEnabled: () -> Boolean = { false },
    private val onDiagnosticLog: (suspend (level: String, category: String, tag: String, message: String, detail: String) -> Unit)? = null
) {
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
                android.util.Log.e("RevOps", "Unhandled operation error", t)
            }
    )

    private val errorPersistence = TaskErrorPersistence(env.stateDir)

    private val _activeOps = MutableStateFlow<List<OperationProgress>>(emptyList())
    val activeOps: StateFlow<List<OperationProgress>> = _activeOps.asStateFlow()

    private val _persistedErrors = MutableStateFlow<List<PersistedTaskError>>(errorPersistence.readAll())
    val persistedErrors: StateFlow<List<PersistedTaskError>> = _persistedErrors.asStateFlow()

    private val _lastMessage = MutableStateFlow<String?>(null)
    val lastMessage: StateFlow<String?> = _lastMessage.asStateFlow()

    val lastFailedBatchApps = MutableStateFlow<List<AppEntry>>(emptyList())
    var lastBatchTemplate: BackupRequest? = null
    var lastBatchAutoCloud: Pair<Boolean, Boolean> = false to true

    val runningJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    var notificationSoundsEnabled: Boolean = true

    private val lastUiEmitMs = ConcurrentHashMap<String, Long>()
    private val lastUiPhase = ConcurrentHashMap<String, String>()
    private val lastNotifEmitMs = ConcurrentHashMap<String, Long>()

    fun emitMessage(message: String) {
        _lastMessage.value = message
    }

    fun clearMessage() {
        _lastMessage.value = null
    }

    fun dismissPersistedError(id: String) {
        _persistedErrors.value = errorPersistence.removeById(id)
    }

    fun clearPersistedErrors() {
        errorPersistence.clearAll()
        _persistedErrors.value = emptyList()
    }

    fun recordPersistedError(
        opTitle: String,
        opType: String,
        item: String,
        errorMessage: String,
        summaryDetail: String = ""
    ) {
        val entry = PersistedTaskError(
            id = "err-${System.currentTimeMillis()}-${opType.hashCode()}",
            timestampMs = System.currentTimeMillis(),
            opTitle = opTitle,
            opType = opType,
            item = item,
            errorMessage = errorMessage,
            summaryDetail = summaryDetail
        )
        _persistedErrors.value = errorPersistence.append(entry)
    }

    fun upsertOp(progress: OperationProgress) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prevMs = lastUiEmitMs[progress.opid] ?: 0L
        val prevPhase = lastUiPhase[progress.opid]
        val isTerminalOrInitial = progress.done || prevPhase == null || prevPhase != progress.phase
        if (!isTerminalOrInitial && (now - prevMs) < 200L) {
            return
        }
        lastUiEmitMs[progress.opid] = now
        lastUiPhase[progress.opid] = progress.phase

        _activeOps.update { list ->
            val isNewStart = !progress.done && list.none { it.opid == progress.opid }
            val base = if (isNewStart) list.filterNot { it.done } else list
            val filtered = base.filterNot { it.opid == progress.opid }
            (listOf(progress) + filtered).take(20)
        }

        val verboseLog = !isTerminalOrInitial && isExtraLoggingEnabled()
        if ((isTerminalOrInitial || verboseLog) && onDiagnosticLog != null) {
            val level = when {
                progress.done && !progress.ok -> "ERROR"
                progress.done && progress.errorMessage.isNotBlank() -> "WARN"
                verboseLog -> "DEBUG"
                else -> "INFO"
            }
            val msg = buildString {
                append(progress.title)
                append(" [").append(progress.phase).append("]")
                if (progress.item.isNotBlank()) append(" — ").append(progress.item)
            }
            val detail = progress.errorMessage.ifBlank { progress.summaryDetail }
            scope.launch {
                onDiagnosticLog.invoke(level, progress.type.ifBlank { "op" }, progress.opid, msg, detail)
            }
        }

        if (progress.done) {
            lastUiEmitMs.remove(progress.opid)
            lastUiPhase.remove(progress.opid)
            lastNotifEmitMs.remove(progress.opid)
            if (!progress.ok && progress.phase != "cancelled") {
                recordPersistedError(
                    opTitle = progress.title,
                    opType = progress.type,
                    item = progress.item,
                    errorMessage = progress.errorMessage.ifBlank { "Operation failed (${progress.phase})" },
                    summaryDetail = progress.summaryDetail
                )
            } else if (progress.errorMessage.isNotBlank() && progress.phase != "cancelled") {
                recordPersistedError(
                    opTitle = progress.title,
                    opType = progress.type,
                    item = progress.item,
                    errorMessage = progress.errorMessage,
                    summaryDetail = progress.summaryDetail
                )
            }
            env.foregroundBridge.onOperationFinished(progress, notificationSoundsEnabled)
        } else {
            val prevNotif = lastNotifEmitMs[progress.opid] ?: 0L
            if ((now - prevNotif) >= 1000L || prevPhase != progress.phase) {
                lastNotifEmitMs[progress.opid] = now
                env.foregroundBridge.onOperationProgress(progress)
            }
        }
    }

    fun notifyForegroundStart(title: String) {
        env.foregroundBridge.onOperationStarted(title)
    }

    fun notifyForegroundStopIfIdle() {
        if (_activeOps.value.none { !it.done }) {
            env.foregroundBridge.onOperationsIdle()
        }
    }

    fun cancelAllOperations() {
        val ids = _activeOps.value.filter { !it.done }.map { it.opid }
        ids.forEach { cancelOperation(it) }
    }

    fun cancelOperation(opid: String) {
        runningJobs.remove(opid)?.cancel()
        val existing = _activeOps.value.firstOrNull { it.opid == opid } ?: return
        upsertOp(
            existing.copy(
                done = true,
                ok = false,
                phase = "cancelled",
                runStatus = com.revbackup.core.model.OperationRunStatus.CANCELLED,
                errorCode = "ERR_CANCELLED",
                errorMessage = "Cancelled by user"
            )
        )
        notifyForegroundStopIfIdle()
    }

    fun dismissCompletedOp(opid: String) {
        _activeOps.update { list -> list.filterNot { it.opid == opid } }
    }

    suspend fun awaitRunningOperations(timeoutMs: Long = 180_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (runningJobs.values.any { it.isActive } && System.currentTimeMillis() < deadline) {
            delay(400L)
        }
    }
}

