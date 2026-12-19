package com.revbackup.core.api

import android.content.Context
import android.content.pm.PackageManager
import com.revbackup.core.model.OperationProgress
import com.revbackup.core.model.ScheduleJob
import java.io.File

/**
 * Plain Kotlin snapshot of host-app phone-data and cloud-sync preferences passed into `:revcore`.
 */
data class PhoneDataEnginePrefs(
    val messagesIncludeMms: Boolean = true,
    val messagesIncludeRcs: Boolean = true,
    val messagesMaxCount: Int = 0,
    val messagesMaxBackups: Int = 0,
    val messagesPortableJson: Boolean = true,
    val messagesEncrypt: Boolean = true,
    val callLogsMaxCount: Int = 0,
    val callLogsMaxBackups: Int = 0,
    val callLogsIncludeBlocked: Boolean = true,
    val callLogsEncrypt: Boolean = true,
    val foldersIncludeHidden: Boolean = false,
    val foldersSkipCache: Boolean = true,
    val foldersPreserveTimestamps: Boolean = true,
    val foldersEncrypt: Boolean = true,
    val folderCompression: String = "zstd:1",
    val autoCloudUpload: Boolean = false,
    val autoCloudWifiOnly: Boolean = true,
    val appTags: Map<String, List<String>> = emptyMap(),
    val notificationSoundsEnabled: Boolean = true,
    val preferredAccessMode: String = "auto",
    val suppressIncompleteMessagesReminder: Boolean = false
)

/**
 * Optional host-app hooks for foreground service notifications.
 * `:revcore` itself never creates Android Notifications or Services.
 */
interface ForegroundOperationBridge {
    fun onOperationStarted(title: String) {}
    fun onOperationProgress(progress: OperationProgress) {}
    fun onOperationFinished(progress: OperationProgress, playSound: Boolean) {}
    fun onOperationsIdle() {}
    fun onScheduleNotice(title: String, detail: String) {}
    fun onIncompleteMessagesReminder(title: String, detail: String) {
        onScheduleNotice(title, detail)
    }
    fun getPreviousDefaultSmsPackage(): String? = null
    fun onHandBackDefaultSmsRole(previousSmsPackage: String?) {}
    fun onSchedulesChanged(schedules: List<ScheduleJob>) {}

    object NoOp : ForegroundOperationBridge
}

/**
 * All Android-specific dependencies and host-app capabilities required by [RevEngine].
 * Passed explicitly into [RevEngineFactory.create] — never accessed globally.
 */
data class EngineEnvironment(
    val appContext: Context,
    val packageManager: PackageManager = appContext.packageManager,
    val stateDir: File = File(appContext.filesDir, "revbackup"),
    val defaultBackupRoot: File? = null,
    val installResultReceiverClass: Class<*>? = null,
    val installResultActionPrefix: String = "${appContext.packageName}.ACTION_INSTALL_RESULT",
    val isDefaultSmsApp: () -> Boolean = { false },
    val foregroundBridge: ForegroundOperationBridge = ForegroundOperationBridge.NoOp,
    val readHostPrefs: suspend () -> PhoneDataEnginePrefs = { PhoneDataEnginePrefs() }
)
