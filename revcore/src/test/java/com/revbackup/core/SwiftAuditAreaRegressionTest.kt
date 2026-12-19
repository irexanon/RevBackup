package com.revbackup.core

import com.revbackup.core.api.SchedulePlannerMath
import com.revbackup.core.archive.RevMirrorEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.Argon2id
import com.revbackup.core.engine.DataSyncFgsRuntimeLedger
import com.revbackup.core.engine.RevQuickActionsEngine
import com.revbackup.core.engine.TaskErrorPersistence
import com.revbackup.core.model.AppEngineConfig
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.CompressionCodec
import com.revbackup.core.model.PerPartSizeLimits
import com.revbackup.core.model.PersistedTaskError
import com.revbackup.core.model.ScheduleJob
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.sba.SbaContainerReader
import com.revbackup.core.sba.SbaContainerWriter
import com.revbackup.core.sba.SbaLiveEngine
import com.revbackup.core.sba.SbaStreamingEntryInput
import com.revbackup.core.sba.SbaTarStream
import com.revbackup.core.sba.SbaTestCryptoBackend
import com.revbackup.core.security.RevSecurityGuards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Regression test suite verifying Swift Backup v5.1.1 audit fixes across Areas A, B, D, E, F, G, and H.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SwiftAuditAreaRegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // --- Area A: Argon2id defaults & SBA fast passphrase verification ---

    @Test
    fun areaA_argon2idDefaultsMatchSwiftSpec() {
        assertEquals(16 * 1024, Argon2id.DEFAULT_MEMORY_KIB)
        assertEquals(3, Argon2id.DEFAULT_ITERATIONS)
        assertEquals(1, Argon2id.DEFAULT_PARALLELISM)
    }

    @Test
    fun areaA_sbaVerifyPassphraseFastMatchesAndRejectsWrongPassword() {
        SbaTestCryptoBackend.install()
        try {
            val outFile = File(tmp.newFolder("sba_pw"), "com.example.demo.dat")
            val payload = "hello swift sba streaming check".toByteArray(Charsets.UTF_8)
            val entries = listOf(
                SbaStreamingEntryInput(
                    name = "data",
                    isTar = false,
                    writePlainTo = { out ->
                        out.write(payload)
                        SbaTarStream.TarWriteCounts(
                            totalCount = 1L,
                            dirCount = 0L,
                            fileCount = 1L,
                            rawContentBytes = payload.size.toLong()
                        )
                    }
                )
            )
            val meta = """{"appId":"com.example.demo","kind":"swiftbackup.app-data"}"""
            SbaContainerWriter.writeStreaming(
                outputFile = outFile,
                entries = entries,
                zstdLevel = 0,
                passphrase = "correct-horse-battery",
                archiveMetadata = meta,
                argon2Iterations = 1,
                argon2MemoryKiB = 16 * 1024,
                argon2Parallelism = 1,
                creationTimeMs = 1_700_000_000_000L
            )
            assertTrue(SbaContainerReader.verifyPassphraseFast(outFile, "correct-horse-battery"))
            assertFalse(SbaContainerReader.verifyPassphraseFast(outFile, "wrong-password"))
            assertFalse(SbaContainerReader.verifyPassphraseFast(outFile, ""))
        } finally {
            SbaTestCryptoBackend.clear()
        }
    }

    // --- Area B: Privilege guards & package/path validation ---

    @Test
    fun areaB_securityGuardsSkipSelfRootManagersAndActiveShizuku() {
        assertNotNull(RevSecurityGuards.skipReasonForPackage(RevSecurityGuards.SELF_PACKAGE, PrivilegeMode.ROOT))
        assertNotNull(RevSecurityGuards.skipReasonForPackage("com.topjohnwu.magisk", PrivilegeMode.ROOT))
        assertNotNull(RevSecurityGuards.skipReasonForPackage("me.weishu.kernelsu", PrivilegeMode.ROOT))
        assertNotNull(RevSecurityGuards.skipReasonForPackage("me.bmax.apatch", PrivilegeMode.ROOT))

        // Root-backed Shizuku (uid 0) must still protect Shizuku manager when shizukuBackendActive == true
        assertNotNull(
            RevSecurityGuards.skipReasonForPackage(
                RevSecurityGuards.SHIZUKU_PACKAGE,
                activeMode = PrivilegeMode.ROOT,
                shizukuBackendActive = true
            )
        )
        assertNull(
            RevSecurityGuards.skipReasonForPackage(
                RevSecurityGuards.SHIZUKU_PACKAGE,
                activeMode = PrivilegeMode.ROOT,
                shizukuBackendActive = false
            )
        )
        assertNull(RevSecurityGuards.skipReasonForPackage("com.example.normalapp", PrivilegeMode.SHIZUKU))
    }

    @Test
    fun areaB_packageNameValidatorRejectsInjectionAndTraversal() {
        assertTrue(RevSecurityGuards.isValidPackageName("com.example.app_1"))
        assertFalse(RevSecurityGuards.isValidPackageName("com.example.app;rm -rf /"))
        assertFalse(RevSecurityGuards.isValidPackageName("../com.example.app"))
        assertFalse(RevSecurityGuards.isValidPackageName("com.example.app$(id)"))
        assertFalse(RevSecurityGuards.isValidPackageName("a"))
    }

    // --- Area D: Mirror sync missing-only and clean-sync behavior ---

    @Test
    fun areaD_mirrorSyncSupportsMissingOnlyAndExtraneousPruning() {
        val src = tmp.newFolder("mir_src")
        val dst = tmp.newFolder("mir_dst")
        val srcKeep = File(src, "keep.txt").apply {
            writeText("new-updated-content")
            setLastModified(System.currentTimeMillis() + 5_000L)
        }
        File(src, "added.txt").writeText("added-content")
        File(dst, "keep.txt").writeText("old-content")
        File(dst, "extra.txt").writeText("extraneous")

        // MISSING_ONLY: keep existing file untouched, copy missing file, leave extraneous file alone
        RevMirrorEngine.syncTree(
            sourceDir = src,
            mirrorDir = dst,
            deleteExtraneous = false,
            skipExisting = true
        )
        assertEquals("old-content", File(dst, "keep.txt").readText())
        assertEquals("added-content", File(dst, "added.txt").readText())
        assertTrue(File(dst, "extra.txt").exists())

        // CLEAN_SYNC: overwrite changed file and prune extraneous file
        RevMirrorEngine.syncTree(
            sourceDir = src,
            mirrorDir = dst,
            deleteExtraneous = true,
            skipExisting = false
        )
        assertEquals(srcKeep.readText(), File(dst, "keep.txt").readText())
        assertEquals("added-content", File(dst, "added.txt").readText())
        assertFalse(File(dst, "extra.txt").exists())
    }

    // --- Area E: Schedule battery modes, multi-day weekly trigger, and Quick Actions 101-302 ---

    @Test
    fun areaE_batteryConditionModesMatchSwift() {
        val noneJob = ScheduleJob(id = "1", name = "n", batteryCondition = "none", requireCharging = true, minBattery = 80)
        assertNull(SchedulePlannerMath.evaluateBatteryBlock(noneJob, isCharging = false, batteryPercent = 5))

        val chargeJob = ScheduleJob(id = "2", name = "c", batteryCondition = "charging", minBattery = 90)
        assertNotNull(SchedulePlannerMath.evaluateBatteryBlock(chargeJob, isCharging = false, batteryPercent = 99))
        assertNull(SchedulePlannerMath.evaluateBatteryBlock(chargeJob, isCharging = true, batteryPercent = 12))

        val pctJob = ScheduleJob(id = "3", name = "p", batteryCondition = "minimum_percent", minBattery = 40)
        assertNotNull(SchedulePlannerMath.evaluateBatteryBlock(pctJob, isCharging = true, batteryPercent = 39))
        assertNull(SchedulePlannerMath.evaluateBatteryBlock(pctJob, isCharging = false, batteryPercent = 40))

        // Default threshold 50 when minimum_percent is set with minBattery <= 0
        val defaultPctJob = ScheduleJob(id = "4", name = "d", batteryCondition = "minimum_percent", minBattery = 0)
        assertNotNull(SchedulePlannerMath.evaluateBatteryBlock(defaultPctJob, isCharging = false, batteryPercent = 49))
        assertNull(SchedulePlannerMath.evaluateBatteryBlock(defaultPctJob, isCharging = false, batteryPercent = 50))
    }

    @Test
    fun areaE_nextTriggerAllowsMultiDayWeeklyWithoutSixDaySkip() {
        val now = Calendar.getInstance(TimeZone.getDefault()).apply {
            set(2026, Calendar.MAY, 11, 10, 0, 0) // Monday
            set(Calendar.MILLISECOND, 0)
        }
        val yesterdayIso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(now.timeInMillis - 24L * 3_600_000L))

        val multiDayJob = ScheduleJob(
            id = "w1",
            name = "MWF",
            cron = "weekly",
            atTime = "12:00",
            days = listOf(1, 3, 5), // Mon, Wed, Fri
            enabled = true,
            lastRun = yesterdayIso
        )
        val nextMs = SchedulePlannerMath.nextTriggerTimeMillis(multiDayJob, now.timeInMillis)
        assertNotNull(nextMs)
        val diffHours = (nextMs!! - now.timeInMillis) / 3_600_000L
        assertEquals(2L, diffHours)

        assertNull(SchedulePlannerMath.nextTriggerTimeMillis(multiDayJob.copy(enabled = false), now.timeInMillis))
    }

    @Test
    fun areaE_quickActionsFilterDedupeSortAndRespectLocks() {
        val apps = listOf(
            AppEntry("com.z.user", "zeta", "1.0", 1, isSystem = false, isSplitApk = false, isInstalled = true, backupCount = 0),
            AppEntry("com.a.user", "Alpha", "2.0", 2, isSystem = false, isSplitApk = false, isInstalled = true, backupCount = 1),
            AppEntry("com.a.user", "Alpha Dup", "2.0", 2, isSystem = false, isSplitApk = false, isInstalled = true, backupCount = 1),
            AppEntry("com.s.sys", "SysFav", "1.0", 1, isSystem = true, isSplitApk = false, isInstalled = true, backupCount = 0),
            AppEntry("com.s.other", "SysOther", "1.0", 1, isSystem = true, isSplitApk = false, isInstalled = true, backupCount = 0),
            AppEntry("com.ex.user", "Excluded", "1.0", 1, isSystem = false, isSplitApk = false, isInstalled = true, excluded = true),
            AppEntry("com.off.user", "Uninstalled", "1.0", 1, isSystem = false, isSplitApk = false, isInstalled = false)
        )
        val backups = listOf(
            BackupRecord("r1", "com.a.user", "Alpha", "1.0", 1, "2026-01-01T00:00:00Z"),
            BackupRecord("r2", "com.off.user", "Uninstalled", "1.0", 1, "2026-01-01T00:00:00Z", locked = false, pinned = false),
            BackupRecord("r3", "com.off.user", "Uninstalled", "0.9", 0, "2025-12-01T00:00:00Z", locked = true, pinned = false),
            BackupRecord("r4", "com.off.user", "Uninstalled", "0.8", 0, "2025-11-01T00:00:00Z", locked = false, pinned = true)
        )
        val favs = setOf("com.s.sys")

        // USER | FAVORITE union includes com.a.user, com.z.user, and system favorite com.s.sys (excludes com.s.other, excluded, uninstalled)
        val all = RevQuickActionsEngine.selectAppsForQuickAction(
            actionId = RevQuickActionsEngine.ID_BACKUP_ALL_APPS,
            apps = apps,
            backups = backups,
            allowedTypes = setOf("user", "favorite"),
            favoritePackages = favs
        )
        assertEquals(listOf("com.a.user", "com.s.sys", "com.z.user"), all.map { it.packageName })

        // Updated apps (104): only com.a.user has versionCode 2 > backup 1
        val updated = RevQuickActionsEngine.selectAppsForQuickAction(
            actionId = RevQuickActionsEngine.ID_BACKUP_UPDATED_APPS,
            apps = apps,
            backups = backups,
            allowedTypes = setOf("user", "favorite"),
            favoritePackages = favs
        )
        assertEquals(listOf("com.a.user"), updated.map { it.packageName })

        // Action 301 deletes only unlocked & unpinned backups of uninstalled apps
        val deletable = RevQuickActionsEngine.selectUninstalledBackupsForDelete(
            apps = apps,
            backups = backups,
            allowedTypes = setOf("user"),
            favoritePackages = favs
        )
        assertEquals(listOf("r2"), deletable.map { it.ref })
    }

    // --- Area F: Hidden-package diagnostic message ---

    @Test
    fun areaF_hiddenPackageMessageIdentifiesElevatedVisibility() {
        val msg = SbaLiveEngine.hiddenPackageErrorMessage("com.example.hidden")
        assertTrue(msg.contains("ERR_PACKAGE_HIDDEN"))
        assertTrue(msg.contains("com.example.hidden"))
    }

    // --- Area G: Lls1 compression levels, per-part limits, installer & batch overrides ---

    @Test
    fun areaG_compressionLevelsMatchSwiftLls1() {
        assertEquals(0, CompressionCodec.NONE.zstdLevel)
        assertEquals(1, CompressionCodec.ZSTD_FAST.zstdLevel)
        assertEquals(3, CompressionCodec.ZSTD.zstdLevel)
        assertEquals(5, CompressionCodec.ZSTD_NORMAL.zstdLevel)
        assertEquals(7, CompressionCodec.ZSTD_MAX.zstdLevel)
        assertEquals(9, CompressionCodec.ZSTD_ULTRA.zstdLevel)
        assertEquals(listOf(0, 1, 3, 5, 7, 9), CompressionCodec.selectableLevels.map { it.zstdLevel })
        assertEquals("zstd:15", CompressionCodec.normalizeKey("zstd:15"))
        assertEquals("none", CompressionCodec.normalizeKey("raw"))
    }

    @Test
    fun areaG_perPartLimitsInstallerAndBlacklistDataOverrides() {
        val limits = PerPartSizeLimits(dataMb = 50, externalMb = 100, mediaMb = 25, obbMb = 200)
        assertEquals(50, limits.limitMbForPart("data"))
        assertEquals(50, limits.limitMbForPart("data_de"))
        assertEquals(100, limits.limitMbForPart("external"))
        assertEquals(25, limits.limitMbForPart("media"))
        assertEquals(200, limits.limitMbForPart("obb"))
        assertEquals(0, limits.limitMbForPart("apk"))

        val cfg = AppEngineConfig(
            forcePlayStoreInstaller = false,
            spoofInstallerDefault = true,
            spoofInstallerPkg = "com.custom.store",
            dataExcludedPackages = setOf("com.apk.only"),
            appItems = mapOf("com.custom.items" to listOf("apk", "obb")),
            appIncludeGlobs = mapOf("com.custom.items" to listOf("files/*")),
            appExcludeGlobs = mapOf("com.custom.items" to listOf("cache/*")),
            appMaxSizeMb = mapOf("com.custom.items" to 42)
        )
        assertEquals("com.custom.store", cfg.resolveTargetInstaller(false, "com.orig"))
        assertEquals(
            "com.android.vending",
            cfg.copy(forcePlayStoreInstaller = true).resolveTargetInstaller(false, "com.orig")
        )

        val template = BackupRequest(
            packageName = "",
            items = setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.EXTERNAL)
        )
        val apkOnly = cfg.applyPerAppBatchOverrides("com.apk.only", template)
        assertEquals(setOf(BackupItemType.APK), apkOnly.items)

        val custom = cfg.applyPerAppBatchOverrides("com.custom.items", template)
        assertEquals(setOf(BackupItemType.APK, BackupItemType.OBB), custom.items)
        assertEquals(listOf("files/*"), custom.includeGlobs)
        assertEquals(listOf("cache/*"), custom.excludeGlobs)
        assertEquals(42, custom.maxSizeMb)
    }

    // --- Area H: Atomic file persistence without leftover .tmp files ---

    @Test
    fun areaH_atomicWritesLeaveNoTmpFilesAndSurviveOverwrite() {
        val dir = tmp.newFolder("atomic_state")
        val target = File(dir, "config.json")
        RevPosixFs.writeTextAtomic(target, "{\"v\":1}")
        RevPosixFs.writeTextAtomic(target, "{\"v\":2}")
        assertEquals("{\"v\":2}", target.readText())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        val errors = TaskErrorPersistence(dir)
        errors.append(
            PersistedTaskError(
                id = "e1",
                timestampMs = 100L,
                opTitle = "Backup",
                opType = "backup",
                item = "com.example",
                errorMessage = "ERR_LOW_SPACE"
            )
        )
        assertEquals(1, errors.readAll().size)
        assertEquals("ERR_LOW_SPACE", errors.readAll().first().errorMessage)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        val ledger = DataSyncFgsRuntimeLedger(dir)
        val s1 = ledger.startSession(nowMs = 1_000_000L)
        ledger.endSession(s1, outcome = "completed", nowMs = 1_060_000L)
        val status = ledger.computeQuotaStatus(nowMs = 1_060_000L)
        assertEquals(60_000L, status.usedMsInLast24h)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }
}
