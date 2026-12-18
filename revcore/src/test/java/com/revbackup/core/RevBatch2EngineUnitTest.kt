package com.revbackup.core

import com.revbackup.core.api.SchedulePlannerMath
import com.revbackup.core.archive.RevFolderIncrementalEngine
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.engine.BackupPlanner
import com.revbackup.core.engine.RevCloudCoordinator
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.RcloneBackupEntry
import com.revbackup.core.model.ScheduleJob
import com.revbackup.core.privilege.RootPrivilegeProvider
import com.revbackup.core.system.RevSystemManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class RevBatch2EngineUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun notificationPolicyBlockExtractAndMergePreservesOtherPackages() {
        val fullXml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <notification-policy version="4">
                <ranking>
                    <package name="com.other.app" uid="10100" importance="3">
                        <channel id="general" name="General" importance="3" />
                    </package>
                    <package name="com.target.app" uid="10101" importance="2">
                        <channel id="old" name="Old" importance="2" />
                    </package>
                </ranking>
            </notification-policy>
        """.trimIndent()

        val extracted = RevSystemManager.extractNotificationPolicyPackageBlock(fullXml, "com.target.app")
        assertNotNull(extracted)
        assertTrue(extracted!!.contains("com.target.app"))
        assertTrue(extracted.contains("id=\"old\""))

        val updatedBlock = """
            <package name="com.target.app" uid="10101" importance="4">
                <channel id="alerts" name="Alerts" importance="4" />
            </package>
        """.trimIndent()

        val merged = RevSystemManager.mergeNotificationPolicyPackageBlock(fullXml, "com.target.app", updatedBlock)
        assertNotNull(merged)
        assertTrue(merged!!.contains("com.other.app"))
        assertTrue(merged.contains("id=\"alerts\""))
        assertFalse(merged.contains("id=\"old\""))

        val newBlock = """<package name="com.new.app" uid="10200" importance="3" />"""
        val mergedNew = RevSystemManager.mergeNotificationPolicyPackageBlock(fullXml, "com.new.app", newBlock)
        assertNotNull(mergedNew)
        assertTrue(mergedNew!!.contains("com.new.app"))
        assertTrue(mergedNew.contains("com.other.app"))
    }

    @Test
    fun componentSettingsFilterAndMergeIsPackageScoped() {
        val current = "com.alpha/.A11yService:com.beta/.OtherService:com.alpha/.SecondService"
        val filtered = RevSystemManager.filterComponentEntriesForPackage(current, "com.alpha")
        assertEquals(listOf("com.alpha/.A11yService", "com.alpha/.SecondService"), filtered)

        val merged = RevSystemManager.mergeComponentEntries(
            existingSettingValue = "com.beta/.OtherService",
            entriesToAdd = filtered
        )
        assertEquals("com.beta/.OtherService:com.alpha/.A11yService:com.alpha/.SecondService", merged)

        val mergedAgain = RevSystemManager.mergeComponentEntries(
            existingSettingValue = merged,
            entriesToAdd = filtered
        )
        assertEquals(merged, mergedAgain)
    }

    @Test
    fun schedulePlannerMathComputesNextTriggerAndRetryBackoff() {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.MAY, 10, 14, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val dailyJob = ScheduleJob(
            id = "sched-daily",
            name = "Nightly",
            cron = "daily",
            atTime = "03:30",
            enabled = true
        )
        val nextDaily = SchedulePlannerMath.nextTriggerTimeMillis(dailyJob, now)
        assertNotNull(nextDaily)
        val nextCal = Calendar.getInstance().apply { timeInMillis = nextDaily!! }
        assertEquals(11, nextCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(3, nextCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, nextCal.get(Calendar.MINUTE))

        assertFalse(SchedulePlannerMath.isRetryDue(dailyJob.copy(consecutiveFailures = 0), now))
        assertFalse(
            SchedulePlannerMath.isRetryDue(
                dailyJob.copy(
                    lastRunStatus = "retry_pending",
                    consecutiveFailures = 1,
                    lastRun = iso.format(Date(now - 5 * 60_000L))
                ),
                now
            )
        )
        assertTrue(
            SchedulePlannerMath.isRetryDue(
                dailyJob.copy(
                    lastRunStatus = "retry_pending",
                    consecutiveFailures = 1,
                    lastRun = iso.format(Date(now - 20 * 60_000L))
                ),
                now
            )
        )
        assertFalse(
            SchedulePlannerMath.isRetryDue(
                dailyJob.copy(
                    lastRunStatus = "retry_pending",
                    consecutiveFailures = 2,
                    lastRun = iso.format(Date(now - 20 * 60_000L))
                ),
                now
            )
        )
    }

    @Test
    fun folderIncrementalEngineTracksDeltasDeletionsAndRestoresChain() {
        val src = tempFolder.newFolder("inc_src")
        val repoRoot = tempFolder.newFolder("inc_repo")
        val restoreDir = tempFolder.newFolder("inc_restore")

        File(src, "keep.txt").writeText("unchanged-content")
        File(src, "modify.txt").writeText("version-1")
        File(src, "delete_me.txt").writeText("goodbye")

        val base = RevFolderIncrementalEngine.createIncrementalBackup(
            sourceDir = src,
            pathBackupsRoot = repoRoot,
            slug = "docs",
            passphrase = "inc-secret-password"
        )
        assertFalse(base.isDelta)
        assertEquals(3, base.changedFiles)
        assertTrue(base.deletedPaths.isEmpty())

        File(src, "modify.txt").writeText("version-2-updated")
        File(src, "delete_me.txt").delete()
        File(src, "sub").mkdirs()
        File(src, "sub/added.txt").writeText("brand-new")

        val delta = RevFolderIncrementalEngine.createIncrementalBackup(
            sourceDir = src,
            pathBackupsRoot = repoRoot,
            slug = "docs",
            passphrase = "inc-secret-password"
        )
        assertTrue(delta.isDelta)
        assertEquals(base.outDir.absolutePath, delta.baseRef)
        assertEquals(2, delta.changedFiles)
        assertEquals(1, delta.unchangedSkipped)
        assertEquals(listOf("delete_me.txt"), delta.deletedPaths)

        val entries = RevFolderIncrementalEngine.restoreIncrementalChain(
            ref = delta.outDir.absolutePath,
            targetDir = restoreDir,
            passphrase = "inc-secret-password"
        )
        assertTrue(entries >= 4)
        assertEquals("unchanged-content", File(restoreDir, "keep.txt").readText())
        assertEquals("version-2-updated", File(restoreDir, "modify.txt").readText())
        assertEquals("brand-new", File(restoreDir, "sub/added.txt").readText())
        assertFalse(File(restoreDir, "delete_me.txt").exists())
    }

    @Test
    fun backupPlannerEnforcesMaxSizeLimit() {
        val app = AppEntry(
            packageName = "com.big.game",
            label = "Big Game",
            versionName = "2.0",
            versionCode = 20L,
            isSystem = false,
            isSplitApk = false,
            apkSizeBytes = 60L * 1024L * 1024L,
            isInstalled = true
        )
        val provider = RootPrivilegeProvider()
        val blocked = BackupPlanner.planAppBackup(
            app = app,
            requestedItems = setOf(BackupItemType.APK),
            provider = provider,
            maxSizeMb = 50
        )
        assertFalse(blocked.allowed)
        assertTrue(blocked.blockReason.contains("50 MiB"))

        val allowed = BackupPlanner.planAppBackup(
            app = app,
            requestedItems = setOf(BackupItemType.APK),
            provider = provider,
            maxSizeMb = 100
        )
        assertTrue(allowed.allowed)
    }

    @Test
    fun cloudOrphanDetectorIdentifiesRetentionOrphanAndTmpEntries() {
        val remote = listOf(
            RcloneBackupEntry(destId = "webdav1", rref = "com.keep.app/20260503", packageName = "com.keep.app", timestampVersion = "20260503"),
            RcloneBackupEntry(destId = "webdav1", rref = "com.keep.app/20260502", packageName = "com.keep.app", timestampVersion = "20260502"),
            RcloneBackupEntry(destId = "webdav1", rref = "com.keep.app/20260501", packageName = "com.keep.app", timestampVersion = "20260501"),
            RcloneBackupEntry(destId = "webdav1", rref = "com.keep.app/20260504.tmp", packageName = "com.keep.app", timestampVersion = "20260504.tmp"),
            RcloneBackupEntry(destId = "webdav1", rref = "com.gone.app/20260501", packageName = "com.gone.app", timestampVersion = "20260501"),
            RcloneBackupEntry(destId = "webdav1", rref = "_phone/20260501", packageName = "_phone", timestampVersion = "20260501")
        )
        val local = listOf(
            BackupRecord(
                ref = "/sdcard/RevBackup/com.keep.app/20260503",
                packageName = "com.keep.app",
                label = "Keep",
                versionName = "1",
                versionCode = 1L,
                createdAt = "2026-05-03T00:00:00Z",
                sizeBytes = 100L,
                encrypted = false,
                items = listOf("apk")
            )
        )
        val orphans = RevCloudCoordinator.computeCloudOrphans(
            destId = "webdav1",
            remoteEntries = remote,
            localBackups = local,
            keepPerPackage = 2
        )
        val refs = orphans.map { it.remoteRef }.toSet()
        assertTrue("com.keep.app/20260504.tmp" in refs)
        assertTrue("com.keep.app/20260501" in refs)
        assertFalse("Offsite-only cloud backups must not be flagged as orphans", "com.gone.app/20260501" in refs)
        assertFalse("com.keep.app/20260503" in refs)
        assertFalse("_phone/20260501" in refs)
    }

    @Test
    fun cryptoSupportsArgon2idAndPbkdf2FallbackRoundTrip() {
        val payload = "RevBackup v2.2.0 cryptographic integrity test".toByteArray()
        val encV3 = RevVaultCrypto.encryptBytes(payload, "strong-passphrase")
        assertEquals("RVB2", String(encV3.copyOfRange(0, 4)))
        assertEquals(3, encV3[4].toInt())
        assertArrayEquals(payload, RevVaultCrypto.decryptBytes(encV3, "strong-passphrase"))

        val prevDeriver = RevVaultCrypto.argon2idDeriver
        try {
            RevVaultCrypto.argon2idDeriver = null
            val encV2 = RevVaultCrypto.encryptBytes(payload, "strong-passphrase")
            assertEquals("RVB2", String(encV2.copyOfRange(0, 4)))
            assertEquals(2, encV2[4].toInt())
            assertArrayEquals(payload, RevVaultCrypto.decryptBytes(encV2, "strong-passphrase"))
        } finally {
            RevVaultCrypto.argon2idDeriver = prevDeriver
        }
    }
}
