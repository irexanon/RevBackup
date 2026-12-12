package com.revbackup.core

import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevMirrorEngine
import com.revbackup.core.archive.RevSnapshotEngine
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.engine.BackupPlanner
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.AppFilterCriteria
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.RootBackend
import com.revbackup.core.model.ShizukuStatus
import com.revbackup.core.privilege.Capability
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.privilege.PrivilegeResolver
import com.revbackup.core.privilege.RootPrivilegeProvider
import com.revbackup.core.privilege.ShizukuPrivilegeProvider
import com.revbackup.core.privilege.StandardPrivilegeProvider
import com.revbackup.core.usecase.PlanBackupUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Phase 2 & Phase 3 verification suite covering:
 * - Shizuku-as-root promotion (uid == 0 -> ROOT) and honest Android 11+ Standard mode limits
 * - PlanBackupUseCase skip rules & incremental change detection
 * - AppFilterCriteria (user/system, labels, favorites)
 * - Snapshot mode (deduplication, encryption, dry-run, retention & GC chunk prune)
 * - Mirror mode (incremental delta sync, extraneous file pruning, dry-run)
 * - Per-app include/exclude glob filtering in RevArchiveEngine
 * - 600,000-iteration PBKDF2 default KDF metadata
 */
class Phase2And3EngineTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun privilegeModesAreHonestAndShizukuAsRootPromotesToRoot() {
        // Android 11+ (API 30+): Standard mode must NOT promise external/private data backup
        val std30 = StandardPrivilegeProvider(sdkInt = 30)
        assertEquals(PrivilegeMode.STANDARD, std30.mode)
        assertTrue(std30.has(Capability.BACKUP_APK))
        assertFalse(std30.has(Capability.READ_EXT_DATA))
        assertFalse(std30.has(Capability.WRITE_EXT_DATA))
        assertFalse(std30.has(Capability.READ_APP_DATA))

        // Shizuku running as root (uid == 0) is treated as ROOT mode
        val shizukuRoot = PrivilegeResolver.resolveFromProbe(
            rootBackend = RootBackend.NONE,
            shizukuStatus = ShizukuStatus(
                installed = true,
                running = true,
                permissionGranted = true,
                uid = 0,
                privilegeMode = "Root"
            )
        )
        assertEquals(PrivilegeMode.ROOT, shizukuRoot.provider.mode)
        assertTrue(shizukuRoot.provider.has(Capability.READ_APP_DATA))
        assertTrue(shizukuRoot.provider.has(Capability.READ_SSAID))

        // Shizuku running as ADB shell (uid == 2000) stays SHIZUKU mode
        val shizukuShell = PrivilegeResolver.resolveFromProbe(
            rootBackend = RootBackend.NONE,
            shizukuStatus = ShizukuStatus(
                installed = true,
                running = true,
                permissionGranted = true,
                uid = 2000,
                privilegeMode = "ADB Shell"
            )
        )
        assertEquals(PrivilegeMode.SHIZUKU, shizukuShell.provider.mode)
        assertTrue(shizukuShell.provider.has(Capability.READ_EXT_DATA))
        assertFalse(shizukuShell.provider.has(Capability.READ_APP_DATA))
    }

    @Test
    fun planBackupUseCaseEnforcesSkipRulesAndIncrementalDetection() {
        val useCase = PlanBackupUseCase()
        val magisk = AppEntry("com.topjohnwu.magisk", "Magisk", "27.0", 27000L, false, false, 0, 1024L, 0)
        val blockedPlan = useCase(magisk, setOf(BackupItemType.APK, BackupItemType.DATA), RootPrivilegeProvider())
        assertFalse(blockedPlan.allowed)
        assertTrue(blockedPlan.blockReason.contains("root manager", ignoreCase = true))

        val userApp = AppEntry("com.example.notes", "Notes", "2.1", 210L, false, false, 0, 50_000L, 0)
        val latest = BackupRecord(
            ref = "/tmp/notes", packageName = "com.example.notes", label = "Notes",
            versionName = "2.1", versionCode = 210L, createdAt = "2026-01-01T00:00:00Z",
            mode = "full", encrypted = false, sizeBytes = 50_000L, items = listOf("apk")
        )
        assertTrue(BackupPlanner.isAppUnchanged(userApp, latest))
        val incPlan = useCase(
            app = userApp,
            requestedItems = setOf(BackupItemType.APK),
            privilege = ShizukuPrivilegeProvider(),
            latestBackup = latest,
            skipIfUnchanged = true
        )
        assertFalse(incPlan.allowed)
    }

    @Test
    fun appFilterSupportsUserSystemLabelsAndFavorites() {
        val apps = listOf(
            AppEntry("com.alpha.chat", "Alpha Chat", "1.0", 1L, isSystem = false, isSplitApk = false, splitCount = 0, apkSizeBytes = 100L, userId = 0),
            AppEntry("com.android.settings", "Settings", "15", 35L, isSystem = true, isSplitApk = false, splitCount = 0, apkSizeBytes = 100L, userId = 0),
            AppEntry("com.beta.bank", "Beta Bank", "3.0", 3L, isSystem = false, isSplitApk = false, splitCount = 0, apkSizeBytes = 100L, userId = 0)
        )
        val tags = mapOf("com.beta.bank" to listOf("Finance"))
        val favorites = setOf("com.alpha.chat")

        val favOnly = BackupPlanner.filterApps(apps, AppFilterCriteria(favoritesOnly = true), tags, favorites)
        assertEquals(listOf("com.alpha.chat"), favOnly.map { it.packageName })

        val labeled = BackupPlanner.filterApps(apps, AppFilterCriteria(labelFilter = "finance"), tags, favorites)
        assertEquals(listOf("com.beta.bank"), labeled.map { it.packageName })

        val sysOnly = BackupPlanner.filterApps(apps, AppFilterCriteria(includeUser = false, includeSystem = true))
        assertEquals(listOf("com.android.settings"), sysOnly.map { it.packageName })
    }

    @Test
    fun snapshotEngineDeduplicatesEncryptsAndPrunesUnreferencedChunks() {
        val src = tempFolder.newFolder("snap_src")
        val repo = tempFolder.newFolder("snap_repo")
        val sharedBytes = ByteArray(100 * 1024) { (it % 199).toByte() }
        File(src, "shared.bin").writeBytes(sharedBytes)
        File(src, "v1_only.txt").writeText("unique-v1-content")

        // Dry-run must write zero files
        val dry = RevSnapshotEngine.createSnapshot(src, repo, passphrase = "snap-pass", dryRun = true)
        assertTrue(dry.dryRun)
        assertEquals(0, repo.listFiles()?.size ?: 0)

        // Snapshot 1 writes 2 new chunks
        val snap1 = RevSnapshotEngine.createSnapshot(src, repo, passphrase = "snap-pass")
        assertEquals(2, snap1.newChunksWritten)
        assertEquals(0, snap1.reusedChunks)

        // Snapshot 2 keeps shared.bin identical, replaces v1_only with v2_only -> reuses shared.bin chunk!
        File(src, "v1_only.txt").delete()
        File(src, "v2_only.txt").writeText("unique-v2-content")
        Thread.sleep(15)
        val snap2 = RevSnapshotEngine.createSnapshot(src, repo, passphrase = "snap-pass")
        assertEquals(1, snap2.reusedChunks)
        assertEquals(1, snap2.newChunksWritten)

        // Prune keeping last 1 snapshot -> deletes snap1 and garbage-collects v1_only's chunk
        val prune = RevSnapshotEngine.pruneSnapshots(repo, RevSnapshotEngine.RetentionPolicy(keepLast = 1))
        assertEquals(1, prune.deletedSnapshots)
        assertEquals(1, prune.keptSnapshots)
        assertEquals(1, prune.deletedChunks)

        // Restore surviving snap2 and verify contents
        val restoredDir = tempFolder.newFolder("snap_restored")
        val count = RevSnapshotEngine.restoreSnapshot(repo, snap2.snapshotId, restoredDir, passphrase = "snap-pass")
        assertEquals(2, count)
        assertTrue(File(restoredDir, "shared.bin").readBytes().contentEquals(sharedBytes))
        assertEquals("unique-v2-content", File(restoredDir, "v2_only.txt").readText())
        assertFalse(File(restoredDir, "v1_only.txt").exists())
    }

    @Test
    fun mirrorEnginePerformsIncrementalDeltaSyncDeleteAndDryRun() {
        val src = tempFolder.newFolder("mirror_src")
        val dst = tempFolder.newFolder("mirror_dst")
        File(src, "keep.txt").writeText("alpha")
        File(src, "remove_later.txt").writeText("beta")

        // Dry run touches nothing
        val dry = RevMirrorEngine.syncTree(src, dst, dryRun = true)
        assertEquals(2, dry.copiedFiles)
        assertFalse(File(dst, "keep.txt").exists())

        // First real sync copies both
        val first = RevMirrorEngine.syncTree(src, dst)
        assertEquals(2, first.copiedFiles)
        assertEquals(0, first.skippedUnchanged)

        // Second sync with remove_later deleted skips keep.txt and deletes extraneous file
        File(src, "remove_later.txt").delete()
        val second = RevMirrorEngine.syncTree(src, dst, deleteExtraneous = true)
        assertEquals(0, second.copiedFiles)
        assertEquals(1, second.skippedUnchanged)
        assertEquals(1, second.deletedFiles)
        assertTrue(File(dst, "keep.txt").exists())
        assertFalse(File(dst, "remove_later.txt").exists())
    }

    @Test
    fun archiveEngineRespectsIncludeExcludeGlobsAndStrongKdfDefault() {
        assertEquals(600_000, RevVaultCrypto.DEFAULT_PBKDF2_ITERATIONS)
        assertEquals(RevVaultCrypto.KdfAlgorithm.ARGON2ID, RevVaultCrypto.activeKdfAlgorithm())
        // Official RFC 9106 Section 5.3 Argon2id test vector
        val vec = com.revbackup.core.crypto.Argon2id.deriveRaw(
            password = ByteArray(32) { 0x01 },
            salt = ByteArray(16) { 0x02 },
            memoryKiB = 32,
            iterations = 3,
            parallelism = 4,
            outputLength = 32,
            secret = ByteArray(8) { 0x03 },
            associatedData = ByteArray(12) { 0x04 }
        )
        assertEquals(
            "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659",
            vec.joinToString("") { "%02x".format(it) }
        )

        val src = tempFolder.newFolder("glob_src")
        File(src, "databases").mkdirs()
        File(src, "databases/main.db").writeText("db-bytes")
        File(src, "databases/temp.log").writeText("ignore-log")
        File(src, "media/video.mp4").apply { parentFile?.mkdirs(); writeText("big-video") }

        val archive = File(tempFolder.root, "globs.tar.zst")
        RevArchiveEngine.packTreesToArchive(
            sources = listOf(
                RevArchiveEngine.TreeSource(
                    rootDir = src,
                    archivePrefix = "ce",
                    includeGlobs = listOf("databases/**"),
                    excludeGlobs = listOf("**/*.log")
                )
            ),
            outArchiveFile = archive
        )

        val dst = tempFolder.newFolder("glob_dst")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", dst, restoreSelinux = false))
        )
        assertTrue(File(dst, "databases/main.db").exists())
        assertFalse(File(dst, "databases/temp.log").exists())
        assertFalse(File(dst, "media/video.mp4").exists())
    }
}
