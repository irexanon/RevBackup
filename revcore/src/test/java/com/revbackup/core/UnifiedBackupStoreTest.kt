package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.store.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UnifiedBackupStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(): Pair<RevVaultStore, UnifiedBackupStore> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val stateDir = tempFolder.newFolder("state")
        val rootDir = tempFolder.newFolder("vault_root")
        val vault = RevVaultStore(
            EngineEnvironment(
                appContext = ctx,
                stateDir = stateDir,
                defaultBackupRoot = rootDir
            )
        )
        return vault to vault.unifiedStore
    }

    @Test
    fun unifiedStoreWritesCanonicalLayoutReadsLegacyAndEnforcesRetention() = runBlocking {
        val (vault, unified) = newStore()

        // 1. Write two APP backups into canonical store
        val d1 = unified.allocateBackupDir(BackupKind.APP, "com.example.demo", "10")
        File(d1, "apk.zip").writeBytes(ByteArray(128) { 1 })
        val m1 = unified.commitBackup(
            dir = d1,
            manifest = UnifiedManifest(
                backupId = d1.name,
                ref = d1.absolutePath,
                kind = BackupKind.APP,
                scopeId = "com.example.demo",
                title = "Demo",
                createdAt = UnifiedManifestCodec.formatMsToIso(1_700_000_000_000L),
                createdAtMs = 1_700_000_000_000L,
                parts = listOf(UnifiedBackupPart("apk", "apk.zip", "abc", 128L, PartStatus.SUCCESS)),
                appMeta = UnifiedAppMeta("com.example.demo", "1.0", 10L)
            )
        )
        assertTrue(d1.absolutePath.contains("${File.separator}apps${File.separator}com.example.demo${File.separator}"))
        assertEquals(RunStatus.SUCCESS, m1.runStatus)

        // Lock d1 — locked backups must NEVER be pruned
        assertTrue(unified.setLocked(d1.absolutePath, true))
        assertTrue(File(d1, ".protectedBackup").exists())

        // 2. Write partial backup (APK ok, DATA failed) -> must keep with COMPLETED_WITH_ISSUES
        val d2 = unified.allocateBackupDir(BackupKind.APP, "com.example.demo", "11")
        File(d2, "apk.zip").writeBytes(ByteArray(256) { 2 })
        val m2 = unified.commitBackup(
            dir = d2,
            manifest = UnifiedManifest(
                backupId = d2.name,
                ref = d2.absolutePath,
                kind = BackupKind.APP,
                scopeId = "com.example.demo",
                title = "Demo",
                createdAt = UnifiedManifestCodec.formatMsToIso(1_700_000_100_000L),
                createdAtMs = 1_700_000_100_000L,
                parts = listOf(
                    UnifiedBackupPart("apk", "apk.zip", "def", 256L, PartStatus.SUCCESS),
                    UnifiedBackupPart("data", "", "", 0L, PartStatus.FAILED, "ERR_IO", "Permission denied")
                ),
                appMeta = UnifiedAppMeta("com.example.demo", "1.1", 11L)
            )
        )
        assertEquals(RunStatus.COMPLETED_WITH_ISSUES, m2.runStatus)

        // 3. Legacy Phone Data directory in .special_backups must still appear in listBackups()
        val legacyPd = File(vault.backupsRoot, ".special_backups/20260101_000000").apply { mkdirs() }
        File(legacyPd, "special.zip").writeBytes(ByteArray(64) { 3 })
        File(legacyPd, "manifest.json").writeText(
            JSONObject()
                .put("created_at", "2026-01-01T00:00:00Z")
                .put("categories", JSONArray(listOf("contacts", "call_logs")))
                .put("archive_file", "special.zip")
                .put("size_bytes", 64L)
                .toString()
        )
        val pdList = unified.listPhoneDataBackups()
        assertEquals(1, pdList.size)
        assertEquals(listOf("contacts", "call_logs"), pdList[0].categories)

        // 4. Conditional(1) keeps newest unlocked (d2) AND locked (d1)
        val d3 = unified.allocateBackupDir(BackupKind.APP, "com.example.demo", "12")
        File(d3, "apk.zip").writeBytes(ByteArray(64) { 4 })
        unified.commitBackup(
            dir = d3,
            manifest = UnifiedManifest(
                backupId = d3.name,
                ref = d3.absolutePath,
                kind = BackupKind.APP,
                scopeId = "com.example.demo",
                title = "Demo",
                createdAt = UnifiedManifestCodec.formatMsToIso(1_700_000_200_000L),
                createdAtMs = 1_700_000_200_000L,
                parts = listOf(UnifiedBackupPart("apk", "apk.zip", "ghi", 64L, PartStatus.SUCCESS)),
                appMeta = UnifiedAppMeta("com.example.demo", "1.2", 12L)
            )
        )
        val removed = unified.applyRetention(BackupKind.APP, "com.example.demo", BackupRetentionStrategy.Conditional(1))
        assertEquals(1, removed)
        assertTrue("Locked backup must not be pruned", d1.exists())
        assertFalse("Older unlocked backup d2 should be pruned", d2.exists())
        assertTrue("Newest backup d3 should be kept", d3.exists())

        // 5. Commit with zero successful parts removes partial dir cleanly
        val dFail = unified.allocateBackupDir(BackupKind.APP, "com.example.demo", "13")
        val mFail = unified.commitBackup(
            dir = dFail,
            manifest = UnifiedManifest(
                backupId = dFail.name,
                ref = dFail.absolutePath,
                kind = BackupKind.APP,
                scopeId = "com.example.demo",
                title = "Demo",
                createdAt = UnifiedManifestCodec.formatMsToIso(1_700_000_300_000L),
                createdAtMs = 1_700_000_300_000L,
                parts = listOf(UnifiedBackupPart("apk", "", "", 0L, PartStatus.FAILED, "ERR_APK", "Failed")),
                appMeta = UnifiedAppMeta("com.example.demo", "1.3", 13L)
            )
        )
        assertEquals(RunStatus.FAILED, mFail.runStatus)
        assertFalse(dFail.exists())
    }

    @Test
    fun pendingBackupsIgnoredAndCleanedAndPartialRunsNeverEvictLastFullSuccess() = runBlocking {
        val (_, unified) = newStore()

        // 1. Old full SUCCESS backup (APK + DATA)
        val goodDir = unified.allocateBackupDir(BackupKind.APP, "com.example.safe", "20")
        File(goodDir, "apk.zip").writeBytes(ByteArray(64) { 1 })
        File(goodDir, "data.tar.zst").writeBytes(ByteArray(128) { 2 })
        val goodMf = unified.commitBackup(
            dir = goodDir,
            manifest = UnifiedManifest(
                backupId = goodDir.name,
                ref = goodDir.absolutePath,
                kind = BackupKind.APP,
                scopeId = "com.example.safe",
                title = "Safe",
                createdAt = UnifiedManifestCodec.formatMsToIso(1_700_100_000_000L),
                createdAtMs = 1_700_100_000_000L,
                parts = listOf(
                    UnifiedBackupPart("apk", "apk.zip", "sha1", 64L, PartStatus.SUCCESS),
                    UnifiedBackupPart("data", "data.tar.zst", "sha2", 128L, PartStatus.SUCCESS)
                ),
                appMeta = UnifiedAppMeta("com.example.safe", "2.0", 20L)
            )
        )
        assertEquals(RunStatus.SUCCESS, goodMf.runStatus)
        assertFalse(unified.isPendingBackupDir(goodDir))

        // 2. Newer partial backup where DATA was unavailable in current mode (ERR_UNAVAILABLE -> COMPLETED_WITH_ISSUES)
        val partialDir = unified.allocateBackupDir(BackupKind.APP, "com.example.safe", "21")
        File(partialDir, "apk.zip").writeBytes(ByteArray(64) { 3 })
        val partialMf = unified.commitBackup(
            dir = partialDir,
            manifest = UnifiedManifest(
                backupId = partialDir.name,
                ref = partialDir.absolutePath,
                kind = BackupKind.APP,
                scopeId = "com.example.safe",
                title = "Safe",
                createdAt = UnifiedManifestCodec.formatMsToIso(1_700_200_000_000L),
                createdAtMs = 1_700_200_000_000L,
                parts = listOf(
                    UnifiedBackupPart("apk", "apk.zip", "sha3", 64L, PartStatus.SUCCESS),
                    UnifiedBackupPart("data", "", "", 0L, PartStatus.SKIPPED, "ERR_UNAVAILABLE", "Root access required")
                ),
                appMeta = UnifiedAppMeta("com.example.safe", "2.1", 21L)
            )
        )
        assertEquals(RunStatus.COMPLETED_WITH_ISSUES, partialMf.runStatus)

        // 3. Half-finished pending backup directory (crashed mid-run before final commit)
        val pendingDir = unified.allocateBackupDir(BackupKind.APP, "com.example.safe", "22")
        File(pendingDir, "apk.zip").writeBytes(ByteArray(64) { 4 })
        assertTrue(unified.isPendingBackupDir(pendingDir))

        // Pending directory must not appear in listBackups()
        val visibleBeforeSweep = unified.listBackups(BackupKind.APP, "com.example.safe")
        assertEquals(2, visibleBeforeSweep.size)

        // Conditional(1) must NOT evict goodDir because partialDir is COMPLETED_WITH_ISSUES (not full SUCCESS)
        val pruned = unified.applyRetention(BackupKind.APP, "com.example.safe", BackupRetentionStrategy.Conditional(1))
        assertEquals(0, pruned)
        assertTrue("Last full SUCCESS backup must survive retention when newer run had issues", goodDir.exists())
        assertTrue(partialDir.exists())

        // Startup cleanup removes pendingDir while preserving committed backups
        val swept = unified.cleanupIncompleteBackups()
        assertEquals(1, swept)
        assertFalse(pendingDir.exists())
        assertTrue(goodDir.exists())
        assertTrue(partialDir.exists())
    }
}
