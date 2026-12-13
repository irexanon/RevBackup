package com.revbackup.core.engine

import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.OperationProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks active/completed operations, job cancellation, messages, and forwards lifecycle
 * hooks to [EngineEnvironment.foregroundBridge] without depending on Android UI/Notifications.
 */
internal class RevOperationTracker(private val env: EngineEnvironment) {
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
                // Never let a background-operation failure kill the whole app.
                android.util.Log.e("RevOps", "Unhandled operation error", t)
            }
    )

    private val _activeOps = MutableStateFlow<List<OperationProgress>>(emptyList())
    val activeOps: StateFlow<List<OperationProgress>> = _activeOps.asStateFlow()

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

    fun upsertOp(progress: OperationProgress) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prevMs = lastUiEmitMs[progress.opid] ?: 0L
        val prevPhase = lastUiPhase[progress.opid]
        val isTerminalOrInitial = progress.done || prevPhase == null || prevPhase != progress.phase
        if (!isTerminalOrInitial && (now - prevMs) < 200L) {
            // Coalesce high-frequency intermediate UI progress updates to ~5 Hz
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
        if (progress.done) {
            lastUiEmitMs.remove(progress.opid)
            lastUiPhase.remove(progress.opid)
            lastNotifEmitMs.remove(progress.opid)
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
