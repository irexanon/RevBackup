package com.revbackup.app.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.data.preferences.UiPreferences
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.api.ForegroundOperationBridge
import com.revbackup.core.api.PhoneDataEnginePrefs
import com.revbackup.core.api.RevEngine
import com.revbackup.core.api.RevEngineFactory
import com.revbackup.core.model.OperationProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

/**
 * Builds the [EngineEnvironment] bridge connecting the Android `:app` host
 * (Context, foreground notifications, DataStore prefs, BroadcastReceivers) to `:revcore`,
 * and provides a process-wide shared [RevEngine] instance so UI, shortcuts, alarms, and
 * background workers coordinate on the same operation tracker and vault state.
 */
object AppEngineEnvironmentFactory {

    @Volatile
    private var sharedEngine: RevEngine? = null
    private val engineLock = Any()

    fun getSharedEngine(
        context: Context,
        prefsRepo: AppPreferencesRepository = AppPreferencesRepository(context.applicationContext)
    ): RevEngine {
        sharedEngine?.let { return it }
        return synchronized(engineLock) {
            sharedEngine ?: RevEngineFactory.create(create(context.applicationContext, prefsRepo)).also { engine ->
                sharedEngine = engine
                val appCtx = context.applicationContext
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    if (engine.observeProgress().value.none { !it.done }) {
                        runCatching { FgsTimeoutOverrideManager.revertIfActive(appCtx) }
                    }
                    val schedules = engine.schedules.loadSchedules().getOrNull().orEmpty()
                    ExactScheduleAlarmScheduler.syncAll(appCtx, schedules)
                    BootReceiverController.syncWithSchedules(appCtx, schedules)
                }
            }
        }
    }

    fun peekSharedEngine(): RevEngine? = sharedEngine

    fun create(
        context: Context,
        prefsRepo: AppPreferencesRepository = AppPreferencesRepository(context.applicationContext)
    ): EngineEnvironment {
        val appCtx = context.applicationContext
        val bridge = object : ForegroundOperationBridge {
            override fun onOperationStarted(title: String) {
                runCatching {
                    val intent = Intent(appCtx, BackupForegroundService::class.java).apply {
                        action = BackupForegroundService.ACTION_START
                        putExtra(BackupForegroundService.EXTRA_TITLE, title)
                    }
                    ContextCompat.startForegroundService(appCtx, intent)
                }
            }

            override fun onOperationProgress(progress: OperationProgress) {
                BackupForegroundService.updateNotification(appCtx, progress, playSound = false)
            }

            override fun onOperationFinished(progress: OperationProgress, playSound: Boolean) {
                BackupForegroundService.updateNotification(appCtx, progress, playSound = playSound)
            }

            override fun onOperationsIdle() {
                runCatching {
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        FgsTimeoutOverrideManager.revertIfActive(appCtx)
                    }
                    BackupForegroundService.cancelOngoingNotification(appCtx)
                    appCtx.stopService(Intent(appCtx, BackupForegroundService::class.java))
                }
            }

            override fun onScheduleNotice(title: String, detail: String) {
                BackupForegroundService.postNoticeNotification(appCtx, title, detail)
            }

            override fun onIncompleteMessagesReminder(title: String, detail: String) {
                BackupForegroundService.postIncompleteMessagesReminderNotification(appCtx, title, detail)
            }

            override fun getPreviousDefaultSmsPackage(): String? =
                DefaultSmsRoleHelper.recordPreviousDefaultSmsPackage(appCtx)

            override fun onHandBackDefaultSmsRole(previousSmsPackage: String?) {
                BackupForegroundService.postSmsRoleHandBackNotification(appCtx, previousSmsPackage)
            }

            override fun onSchedulesChanged(schedules: List<com.revbackup.core.model.ScheduleJob>) {
                ExactScheduleAlarmScheduler.syncAll(appCtx, schedules)
                BootReceiverController.syncWithSchedules(appCtx, schedules)
            }
        }

        return EngineEnvironment(
            appContext = appCtx,
            packageManager = appCtx.packageManager,
            stateDir = File(appCtx.filesDir, "revbackup"),
            installResultReceiverClass = InstallResultReceiver::class.java,
            installResultActionPrefix = "${appCtx.packageName}.ACTION_INSTALL_RESULT",
            isDefaultSmsApp = { DefaultSmsRoleHelper.isDefaultSmsApp(appCtx) },
            foregroundBridge = bridge,
            readHostPrefs = {
                val ui = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
                PhoneDataEnginePrefs(
                    messagesIncludeMms = ui.messagesIncludeMms,
                    messagesIncludeRcs = ui.messagesIncludeRcs,
                    messagesMaxCount = ui.messagesMaxCount,
                    messagesMaxBackups = ui.messagesMaxBackups,
                    messagesPortableJson = ui.messagesPortableJson,
                    messagesEncrypt = ui.messagesEncrypt,
                    callLogsMaxCount = ui.callLogsMaxCount,
                    callLogsMaxBackups = ui.callLogsMaxBackups,
                    callLogsIncludeBlocked = ui.callLogsIncludeBlocked,
                    callLogsEncrypt = ui.callLogsEncrypt,
                    foldersIncludeHidden = ui.foldersIncludeHidden,
                    foldersSkipCache = ui.foldersSkipCache,
                    foldersPreserveTimestamps = ui.foldersPreserveTimestamps,
                    foldersEncrypt = ui.foldersEncrypt,
                    autoCloudUpload = ui.autoCloudUpload,
                    autoCloudWifiOnly = ui.autoCloudWifiOnly,
                    appTags = ui.appTags,
                    notificationSoundsEnabled = ui.notificationSounds,
                    preferredAccessMode = ui.preferredAccessMode,
                    suppressIncompleteMessagesReminder = ui.suppressIncompleteMessagesReminder
                )
            }
        )
    }
}

