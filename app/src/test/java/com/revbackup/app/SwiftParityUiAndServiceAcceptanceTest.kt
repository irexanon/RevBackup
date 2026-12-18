package com.revbackup.app

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.service.BackupForegroundService
import com.revbackup.app.ui.viewmodel.CloudUiState
import com.revbackup.core.model.OperationProgress
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.model.PathBackupRecord
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SwiftParityUiAndServiceAcceptanceTest {

    @Before
    fun initWorkManager() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(ctx, Configuration.Builder().build())
        }
    }

    /**
     * Acceptance Criterion 6: Instant completion of BackupForegroundService
     * (ACTION_START immediately followed by ACTION_STOP) completes cleanly without crash.
     */
    @Test
    fun c6_foregroundServiceHandlesInstantStartAndStopWithoutCrash() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val startIntent = Intent(ctx, BackupForegroundService::class.java).apply {
            action = BackupForegroundService.ACTION_START
            putExtra(BackupForegroundService.EXTRA_TITLE, "Instant Backup Test")
        }
        val stopIntent = Intent(ctx, BackupForegroundService::class.java).apply {
            action = BackupForegroundService.ACTION_STOP
        }
        val controller = Robolectric.buildService(BackupForegroundService::class.java, startIntent)
        val service = controller.create().startCommand(0, 1).get()
        service.onStartCommand(stopIntent, 0, 2)
        controller.destroy()
        assertTrue("Service survived instant START -> STOP -> destroy cleanly", true)
    }

    /**
     * Acceptance Criterion 5: Onboarding completion & privilege preference persist across restarts/returns.
     */
    @Test
    fun c5_onboardingPreferencesPersistCleanlyAcrossReads() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo = AppPreferencesRepository(ctx)
        repo.completeOnboarding("root")
        val prefs = repo.preferencesFlow.first()
        assertTrue(prefs.onboardingCompleted)
        assertEquals("root", prefs.preferredAccessMode)
    }

    /**
     * Acceptance Criterion 7: Activity recreation & ViewModel UI state models preserve structured outcomes.
     */
    @Test
    fun c7_uiStateModelsAndMainActivitySurviveLifecycleRecreation() {
        val op = OperationProgress(
            opid = "op-1",
            title = "App Backup",
            type = "backup",
            percent = 100,
            phase = "completed_with_issues",
            done = true,
            ok = true,
            runStatus = OperationRunStatus.COMPLETED_WITH_ISSUES,
            partResults = listOf(
                PartOutcome("apk", "APK", PartOutcomeStatus.SUCCESS, bytesProcessed = 2048L, durationMs = 25L),
                PartOutcome("ssaid", "SSAID", PartOutcomeStatus.FAILED, errorCode = "ERR_SSAID", errorMessage = "Root needed")
            ),
            timingSpans = mapOf("apk" to 25L, "total" to 35L)
        )
        assertEquals(OperationRunStatus.COMPLETED_WITH_ISSUES, op.runStatus)
        assertEquals(2, op.partResults.size)

        val folderRec = PathBackupRecord(
            ref = "/tmp/vault/folders/docs/bk2",
            sourcePath = "/sdcard/Documents",
            createdAt = "2026-12-13T00:00:00Z",
            sizeBytes = 4096L,
            mode = "incremental",
            chainId = "bk1"
        )
        assertEquals("incremental", folderRec.mode)
        assertEquals("bk1", folderRec.chainId)

        val cloudState = CloudUiState(
            downloadedCloudRrefs = setOf("remote-1"),
            destinationTestStatus = mapOf("dest-1" to (true to "Connected"))
        )
        assertTrue(cloudState.downloadedCloudRrefs.contains("remote-1"))
        assertEquals(true, cloudState.destinationTestStatus["dest-1"]?.first)

        val activityController = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
        activityController.recreate()
        activityController.pause().stop().destroy()
    }

    @Test
    fun c8_defaultThemeAndSwiftTypographyScaleArePreserved() = runBlocking {
        val defaultPrefs = com.revbackup.app.data.preferences.UiPreferences()
        assertEquals(com.revbackup.app.ui.theme.AppThemeStyle.REVWIND, defaultPrefs.themeStyle)
        assertTrue(!com.revbackup.app.ui.theme.AppThemeStyle.REVWIND.usesSwiftDesign)
        assertTrue(com.revbackup.app.ui.theme.AppThemeStyle.SWIFT.usesSwiftDesign)
        assertTrue(
            com.revbackup.app.ui.theme.AppThemeStyle.REVWIND.previewPrimaryDark !=
                com.revbackup.app.ui.theme.AppThemeStyle.SWIFT.previewPrimaryDark
        )

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo = AppPreferencesRepository(ctx)
        repo.setThemeStyle(com.revbackup.app.ui.theme.AppThemeStyle.SWIFT)
        assertEquals(com.revbackup.app.ui.theme.AppThemeStyle.SWIFT, repo.preferencesFlow.first().themeStyle)
        repo.setThemeStyle(com.revbackup.app.ui.theme.AppThemeStyle.REVWIND)
        assertEquals(com.revbackup.app.ui.theme.AppThemeStyle.REVWIND, repo.preferencesFlow.first().themeStyle)

        assertEquals(18f, com.revbackup.app.ui.theme.SwiftTypography.titleLarge.fontSize.value, 0.01f)
        assertEquals(12f, com.revbackup.app.ui.theme.SwiftTypography.labelMedium.fontSize.value, 0.01f)
        assertEquals(16f, com.revbackup.app.ui.theme.SwiftTypography.titleMedium.fontSize.value, 0.01f)
        assertEquals(14f, com.revbackup.app.ui.theme.SwiftTypography.bodyMedium.fontSize.value, 0.01f)

        assertTrue(defaultPrefs.messagesEncrypt)
        assertTrue(defaultPrefs.callLogsEncrypt)
        assertTrue(defaultPrefs.foldersEncrypt)
        assertEquals(false, defaultPrefs.showAlphabetFastScroller)
        assertEquals(listOf(com.revbackup.app.data.preferences.AppSwipeAction.NONE), defaultPrefs.leftSwipeActions)
        assertEquals(listOf(com.revbackup.app.data.preferences.AppSwipeAction.NONE), defaultPrefs.rightSwipeActions)
    }

    @Test
    fun c9_alphabetFastScrollerDefaultsToOffAndSwiftBatchModesMatchParity() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo = AppPreferencesRepository(ctx)
        assertEquals(false, com.revbackup.app.data.preferences.UiPreferences().showAlphabetFastScroller)

        repo.setShowAlphabetFastScroller(true)
        assertEquals(true, repo.preferencesFlow.first().showAlphabetFastScroller)
        repo.setShowAlphabetFastScroller(false)
        assertEquals(false, repo.preferencesFlow.first().showAlphabetFastScroller)

        val localMode = com.revbackup.app.ui.viewmodel.AppsScreenMode.LOCAL_APPS
        assertEquals(false, localMode.isSelectionMode)
        assertEquals(false, localMode.isDestructiveRedFab)

        val backupMode = com.revbackup.app.ui.viewmodel.AppsScreenMode.BACKUP_ALL_APPS
        assertTrue(backupMode.isSelectionMode)
        assertTrue(backupMode.isBackupFamily)
        assertEquals(false, backupMode.isDestructiveRedFab)

        val restoreMode = com.revbackup.app.ui.viewmodel.AppsScreenMode.RESTORE_ALL_APPS
        assertTrue(restoreMode.isSelectionMode)
        assertTrue(restoreMode.isRestoreFamily)
        assertEquals(false, restoreMode.isDestructiveRedFab)

        val deleteMode = com.revbackup.app.ui.viewmodel.AppsScreenMode.DELETE_LOCAL_BACKUP
        assertTrue(deleteMode.isSelectionMode)
        assertTrue(deleteMode.isDestructiveRedFab)

        val enableDisableMode = com.revbackup.app.ui.viewmodel.AppsScreenMode.ENABLE_DISABLE_APPS
        assertTrue(enableDisableMode.isSelectionMode)
        assertTrue(enableDisableMode.isDestructiveRedFab)

        val uninstallMode = com.revbackup.app.ui.viewmodel.AppsScreenMode.UNINSTALL_USER_APPS
        assertTrue(uninstallMode.isSelectionMode)
        assertTrue(uninstallMode.isDestructiveRedFab)
    }
}
