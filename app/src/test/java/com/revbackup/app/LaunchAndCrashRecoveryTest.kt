package com.revbackup.app

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.revbackup.app.data.preferences.AppPreferencesRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LaunchAndCrashRecoveryTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Before
    fun setup() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(ctx, Configuration.Builder().build())
        }
    }

    @Test
    fun crashRecoveryScreenBlocksLoopAndContinuesCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val crashFile = File(ctx.filesDir, RevBackupApplication.CRASH_FILE_NAME)
        crashFile.writeText("Sample crash trace for recovery verification")
        runBlocking { AppPreferencesRepository(ctx).completeOnboarding("local") }

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("crash_recovery_screen").assertIsDisplayed()
            composeRule.onNodeWithTag("crash_copy_button").performClick()
            composeRule.onNodeWithTag("crash_continue_button").performClick()
            composeRule.waitForIdle()
            assertFalse("Crash file should be removed after Continue", crashFile.exists())
            composeRule.onNodeWithTag("nav_settings").assertIsDisplayed()
        }
    }

    @Test
    fun fullAppLaunchSettingsSwitchesAndSubScreensWithoutCrash() {
        val uncaught = AtomicReference<Throwable?>(null)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            uncaught.compareAndSet(null, e)
            prev?.uncaughtException(t, e)
        }

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        File(ctx.filesDir, RevBackupApplication.CRASH_FILE_NAME).delete()
        val stateDir = File(ctx.filesDir, "revbackup").apply { mkdirs() }
        File(stateDir, "config.json").writeText(
            """{"extra_logging":true,"encryption_password_strategy":"standard","extend_datasync_timeout":true}"""
        )
        runBlocking { AppPreferencesRepository(ctx).completeOnboarding("local") }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()

            // Tapping Root Status on Home should not show any mode-guide popup
            composeRule.onNodeWithTag("home_screen_list").performScrollToNode(hasTestTag("home_mode_pill"))
            composeRule.onNodeWithTag("home_mode_pill").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Works without root").assertDoesNotExist()

            // Open Apps from Home
            composeRule.onNodeWithTag("home_screen_list").performScrollToNode(hasTestTag("cat_apps"))
            composeRule.onNodeWithTag("cat_apps").performClick()
            composeRule.waitForIdle()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            composeRule.waitForIdle()

            // Navigate to Settings via full-width bottom navbar and toggle remaining ConnectedGroupItem switch rows
            composeRule.onNodeWithTag("nav_settings").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_haptics_switch").assertDoesNotExist()
            composeRule.onNodeWithTag("settings_compact_storage_switch").assertDoesNotExist()

            for (sw in listOf(
                "settings_dynamic_colors_switch",
                "settings_amoled_switch",
                "settings_reduce_motion_switch",
                "settings_notif_sounds_switch"
            )) {
                composeRule.onNodeWithTag("settings_screen_list").performScrollToNode(hasTestTag(sw))
                composeRule.onNodeWithTag(sw).performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag(sw).performClick()
                composeRule.waitForIdle()
            }

            // Open RevLogger + SLog console shortcut
            composeRule.onNodeWithTag("settings_screen_list").performScrollToNode(hasTestTag("settings_revlogger"))
            composeRule.onNodeWithTag("settings_revlogger").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("revlogger_open_slog_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("subscreen_back_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("subscreen_back_button").performClick()
            composeRule.waitForIdle()

            // Open Color theme card sheet, select Swift, and verify Home Swift dashboard renders without crash
            composeRule.onNodeWithTag("settings_screen_list").performScrollToNode(hasTestTag("settings_color_theme"))
            composeRule.onNodeWithTag("settings_color_theme").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("color_theme_sheet").assertIsDisplayed()
            composeRule.onNodeWithTag("theme_style_swift").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_home").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("home_screen_list").performScrollToNode(hasTestTag("cat_apps"))
            composeRule.onNodeWithTag("cat_apps").assertIsDisplayed()

            Thread.sleep(500)
            composeRule.waitForIdle()
        }

        assertNull("Uncaught background exception: ${uncaught.get()}", uncaught.get())
    }
}
