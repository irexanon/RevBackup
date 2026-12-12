package com.revbackup.core

import com.revbackup.core.api.*
import com.revbackup.core.engine.FriendlyErrorTranslator
import com.revbackup.core.engine.RevScheduleRunner
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.ScheduleJob
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Calendar

/**
 * Pure JVM tests for the `:revcore` public API types, error translation, formatters,
 * and scheduler selection/gating logic — runs completely without `:app` or UI.
 */
class RevEngineApiTest {

    @Test
    fun revResultCatchingConvertsExceptionsIntoTypedRevErrors() = runTest {
        val okRes = RevResult.catching { 21 * 2 }
        assertTrue(okRes is RevResult.Ok)
        assertEquals(42, okRes.getOrDefault(0))
        assertEquals(84, okRes.map { it * 2 }.getOrDefault(0))

        val ioErr = RevResult.catching<String> { throw IOException("disk full") }
        assertTrue(ioErr is RevResult.Err)
        assertTrue((ioErr as RevResult.Err).error is RevError.IoError)

        val permErr = RevResult.catching<String> { throw SecurityException("permission denied") }
        assertTrue((permErr as RevResult.Err).error is RevError.PrivilegeRequired)

        val badInputErr = RevResult.catching<String> { throw IllegalArgumentException("bad pkg") }
        assertTrue((badInputErr as RevResult.Err).error is RevError.InvalidInput)

        val cryptoErr = RevResult.catching<String> { error("ERR_PASSPHRASE_REQUIRED: wrong key") }
        assertTrue((cryptoErr as RevResult.Err).error is RevError.CryptoError)
    }

    @Test
    fun revFormattersFormatsByteSizesCleanly() {
        assertEquals("0 B", RevFormatters.formatBytes(0))
        assertEquals("512 B", RevFormatters.formatBytes(512))
        assertEquals("2.0 KB", RevFormatters.formatBytes(2048))
        assertEquals("1.5 MB", RevFormatters.formatBytes(1_572_864))
        assertEquals("1.00 GB", RevFormatters.formatBytes(1_073_741_824))
    }

    @Test
    fun friendlyErrorTranslatorMapsKnownCodes() {
        val noSpace = FriendlyErrorTranslator.humanize("ERR_ENOSPC", "")
        assertTrue(noSpace.contains("storage", ignoreCase = true) || noSpace.contains("space", ignoreCase = true))

        val badPass = FriendlyErrorTranslator.humanize("ERR_PASSPHRASE_REQUIRED", "")
        assertTrue(badPass.contains("passphrase", ignoreCase = true) || badPass.contains("password", ignoreCase = true))
    }

    @Test
    fun scheduleRunnerSelectsTargetsByModeAndTag() {
        val apps = listOf(
            AppEntry("com.one.user", "One", "1.0", 1, isSystem = false, isSplitApk = false, isInstalled = true),
            AppEntry("com.two.excl", "Two", "1.0", 1, isSystem = false, isSplitApk = false, excluded = true, isInstalled = true),
            AppEntry("com.android.sys", "Sys", "1.0", 1, isSystem = true, isSplitApk = false, isInstalled = true),
            AppEntry("com.three.uninst", "Three", "1.0", 1, isSystem = false, isSplitApk = false, isInstalled = false)
        )
        val tags = mapOf("com.one.user" to listOf("work", "daily"))

        val allJob = ScheduleJob(id = "j1", name = "User", targetMode = "all")
        assertEquals(listOf("com.one.user"), RevScheduleRunner.selectTargetApps(apps, allJob, tags).map { it.packageName })

        val tagJob = ScheduleJob(id = "j2", name = "Tag", targetMode = "tag", tagFilter = "work")
        assertEquals(listOf("com.one.user"), RevScheduleRunner.selectTargetApps(apps, tagJob, tags).map { it.packageName })

        val setJob = ScheduleJob(id = "j3", name = "Set", targetMode = "set", packages = listOf("com.android.sys"))
        assertEquals(listOf("com.android.sys"), RevScheduleRunner.selectTargetApps(apps, setJob, tags).map { it.packageName })
    }

    @Test
    fun scheduleRunnerResolvesItemsAndDefaultsByRootPrivilege() {
        val stdDefault = RevScheduleRunner.resolveItems(emptyList(), isRooted = false)
        assertEquals(setOf(BackupItemType.APK, BackupItemType.MEDIA), stdDefault)

        val rootDefault = RevScheduleRunner.resolveItems(emptyList(), isRooted = true)
        assertEquals(
            setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PERMISSIONS),
            rootDefault
        )

        val explicit = RevScheduleRunner.resolveItems(listOf("apk", "data", "permissions", "media"), isRooted = true)
        assertEquals(setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS, BackupItemType.MEDIA), explicit)
    }

    @Test
    fun scheduleRunnerEvaluatesDayAndTimeWindow() {
        val cal = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_WEEK, Calendar.MONDAY) // 0=Sun, 1=Mon
            set(Calendar.HOUR_OF_DAY, 3)
            set(Calendar.MINUTE, 10)
        }
        val dueJob = ScheduleJob(id = "s1", name = "Nightly", atTime = "03:00", days = listOf(1))
        assertTrue(RevScheduleRunner.isScheduleDue(dueJob, cal))

        val wrongDayJob = ScheduleJob(id = "s2", name = "Friday", atTime = "03:00", days = listOf(5))
        assertFalse(RevScheduleRunner.isScheduleDue(wrongDayJob, cal))

        val wrongTimeJob = ScheduleJob(id = "s3", name = "Evening", atTime = "22:00", days = listOf(1))
        assertFalse(RevScheduleRunner.isScheduleDue(wrongTimeJob, cal))
    }
}
