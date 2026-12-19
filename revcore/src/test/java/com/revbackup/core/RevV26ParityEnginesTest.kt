package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.archive.RevTarWire
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.engine.DataSyncFgsRuntimeLedger
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.engine.TaskErrorPersistence
import com.revbackup.core.model.AppEngineConfig
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.CompressionCodec
import com.revbackup.core.model.MultipleBackupStrategy
import com.revbackup.core.model.PersistedTaskError
import com.revbackup.core.store.RevMultipleBackupEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RevV26ParityEnginesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleApp(versionCode: Long = 100L, versionName: String = "1.0.0") = AppEntry(
        packageName = "com.example.demo",
        label = "Demo App",
        versionName = versionName,
        versionCode = versionCode,
        isSystem = false,
        isSplitApk = false
    )

    private fun sampleBackup(
        ref: String = "/vault/demo/2026-01-01",
        createdAt: String = "2026-01-01T10:00:00Z",
        versionCode: Long = 100L,
        versionName: String = "1.0.0",
        locked: Boolean = false,
        pinned: Boolean = false
    ) = BackupRecord(
        ref = ref,
        packageName = "com.example.demo",
        label = "Demo App",
        versionName = versionName,
        versionCode = versionCode,
        createdAt = createdAt,
        sizeBytes = 1024L,
        locked = locked,
        pinned = pinned
    )

    @Test
    fun multipleBackupEngine_decidePlacement_coversAllFiveStrategiesAndLockedProtection() {
        val app = sampleApp(versionCode = 100L, versionName = "1.0.0")
        val existing = listOf(sampleBackup(versionCode = 100L, versionName = "1.0.0"))

        // First backup always creates new snapshot
        val first = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.SINGLE,
            app,
            emptyList(),
            dataChangedSinceLatest = false
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.CREATE_NEW_SNAPSHOT, first.action)

        // SINGLE updates mutable latest in place
        val singleMutable = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.SINGLE,
            app,
            existing,
            dataChangedSinceLatest = true
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE, singleMutable.action)
        assertEquals(existing.first().ref, singleMutable.replaceRef)

        // SINGLE never overwrites locked snapshot
        val lockedExisting = listOf(sampleBackup(locked = true))
        val singleLocked = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.SINGLE,
            app,
            lockedExisting,
            dataChangedSinceLatest = false
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.CREATE_NEW_SNAPSHOT, singleLocked.action)

        // DATED always creates a new snapshot
        val dated = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.DATED,
            app,
            existing,
            dataChangedSinceLatest = false
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.CREATE_NEW_SNAPSHOT, dated.action)

        // CONDITIONAL_APK: unchanged updates in place; version bump creates new
        val apkSame = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.CONDITIONAL_APK,
            app,
            existing,
            dataChangedSinceLatest = true
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE, apkSame.action)

        val apkBumped = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.CONDITIONAL_APK,
            sampleApp(versionCode = 101L, versionName = "1.0.1"),
            existing,
            dataChangedSinceLatest = false
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.CREATE_NEW_SNAPSHOT, apkBumped.action)

        // CONDITIONAL_DATA: unchanged updates in place; changed creates new
        val dataSame = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.CONDITIONAL_DATA,
            sampleApp(versionCode = 200L, versionName = "2.0.0"),
            existing,
            dataChangedSinceLatest = false
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE, dataSame.action)

        val dataChanged = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.CONDITIONAL_DATA,
            app,
            existing,
            dataChangedSinceLatest = true
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.CREATE_NEW_SNAPSHOT, dataChanged.action)

        // CONDITIONAL_APK_OR_DATA: neither -> update; either -> new
        val neitherChanged = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA,
            app,
            existing,
            dataChangedSinceLatest = false
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE, neitherChanged.action)

        val eitherChanged = RevMultipleBackupEngine.decidePlacement(
            MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA,
            app,
            existing,
            dataChangedSinceLatest = true
        )
        assertEquals(RevMultipleBackupEngine.BackupPlacementAction.CREATE_NEW_SNAPSHOT, eitherChanged.action)
    }

    @Test
    fun passwordKeyring_dedupsCandidatesAndDecryptsWithHistoricalFallback() {
        val candidates = RevPasswordKeyring.buildCandidates(
            explicitPassphrase = "current-key",
            activePassphrase = "current-key",
            oldPasswords = listOf(" ", "old-key-2", "old-key-1", "old-key-2")
        )
        assertEquals(listOf("current-key", "old-key-2", "old-key-1"), candidates)

        val plainFile = tempFolder.newFile("secret_payload.bin")
        val encFile = tempFolder.newFile("secret_payload.bin.revenc")
        val outFile = tempFolder.newFile("secret_payload_restored.bin")
        val expectedBytes = "RevBackup v2.6 encrypted archive payload".repeat(120).toByteArray()
        plainFile.writeBytes(expectedBytes)

        // Encrypt with an older rotated password
        RevVaultCrypto.encryptFile(plainFile, encFile, "old-key-1")

        // Decrypt passing new active password + keyring history
        val (matched, usedFallback) = RevPasswordKeyring.decryptFileWithFallback(
            inputFile = encFile,
            outputFile = outFile,
            primaryPassphrase = "current-key",
            oldPasswords = listOf("old-key-2", "old-key-1")
        )
        assertEquals("old-key-1", matched)
        assertTrue("Expected fallback flag to be true", usedFallback)
        assertArrayEquals(expectedBytes, outFile.readBytes())

        // Streaming fallback should also match transparently
        val streamResult = RevPasswordKeyring.openDecryptingStreamWithFallback(
            file = encFile,
            primaryPassphrase = "current-key",
            oldPasswords = listOf("old-key-2", "old-key-1")
        )
        assertEquals("old-key-1", streamResult.matchedPassphrase)
        assertTrue(streamResult.usedFallbackPassword)
        val streamed = streamResult.stream.use { it.readBytes() }
        assertArrayEquals(expectedBytes, streamed)
    }

    @Test
    fun tarWire_gnuSparsePax01AndPax10_roundtripExtents() {
        val mapStr = RevTarWire.encodeSparseMap(listOf(0L..4095L, 65536L..69631L))
        assertEquals("0,4096,65536,4096", mapStr)

        val pax01 = mapOf(
            RevTarWire.PAX_GNU_SPARSE_MAJOR to "0".toByteArray(),
            RevTarWire.PAX_GNU_SPARSE_MINOR to "1".toByteArray(),
            RevTarWire.PAX_GNU_SPARSE_REALSIZE to "131072".toByteArray(),
            RevTarWire.PAX_GNU_SPARSE_NAME to "databases/big.db".toByteArray(),
            RevTarWire.PAX_GNU_SPARSE_MAP to mapStr.toByteArray()
        )
        val parsed01 = RevTarWire.parseSparsePax(pax01)
        assertNotNull(parsed01)
        assertEquals(131072L, parsed01!!.realSize)
        assertEquals("databases/big.db", parsed01.realName)
        assertEquals(2, parsed01.extents.size)
        assertEquals(RevTarWire.SparseExtent(0L, 4096L), parsed01.extents[0])
        assertEquals(RevTarWire.SparseExtent(65536L, 4096L), parsed01.extents[1])

        // GNU PAX 1.0 inline 512-byte padded header
        val pax10HeaderText = "2\n0\n4096\n65536\n8192\n"
        val paddedBlock = ByteArray(RevTarWire.TAR_BLOCK).also { block ->
            val raw = pax10HeaderText.toByteArray(Charsets.UTF_8)
            System.arraycopy(raw, 0, block, 0, raw.size)
        }
        val (extents10, consumed) = RevTarWire.readPax10SparseHeader(ByteArrayInputStream(paddedBlock))
        assertEquals(RevTarWire.TAR_BLOCK.toLong(), consumed)
        assertEquals(2, extents10.size)
        assertEquals(RevTarWire.SparseExtent(0L, 4096L), extents10[0])
        assertEquals(RevTarWire.SparseExtent(65536L, 8192L), extents10[1])
    }

    @Test
    fun dataSyncFgsLedger_tracksRolling24hWindowNearLimitAndExhaustion() {
        val stateDir = tempFolder.newFolder("fgs_state")
        val ledger = DataSyncFgsRuntimeLedger(stateDir)
        val t0 = 1_700_000_000_000L
        val hour = 60L * 60L * 1000L

        // Old session > 24h ago should be pruned from quota
        val oldId = ledger.startSession(nowMs = t0 - 30L * hour)
        ledger.endSession(oldId, outcome = "completed", nowMs = t0 - 28L * hour)

        // Recent 5.5h session within 24h window -> nearLimit = true, exhausted = false
        val s1 = ledger.startSession(nowMs = t0 - 6L * hour)
        ledger.endSession(s1, outcome = "timeout", nowMs = t0 - 30L * 60L * 1000L)

        val statusNear = ledger.computeQuotaStatus(nowMs = t0)
        assertEquals(5L * hour + 30L * 60L * 1000L, statusNear.usedMsInLast24h)
        assertTrue("Expected nearLimit when <= 45m remaining", statusNear.nearLimit)
        assertFalse("Should not be exhausted at 5.5h", statusNear.exhausted)
        assertEquals(1, statusNear.timeoutCount24h)

        // Add another 40 minutes -> exhausted
        val s2 = ledger.startSession(nowMs = t0)
        ledger.endSession(s2, outcome = "completed", nowMs = t0 + 40L * 60L * 1000L)
        val statusExhausted = ledger.computeQuotaStatus(nowMs = t0 + 40L * 60L * 1000L)
        assertTrue("Expected exhausted past 6h", statusExhausted.exhausted)
        assertEquals(0L, statusExhausted.remainingMs)
    }

    @Test
    fun taskErrorPersistence_roundtripAppendDismissAndClear() {
        val stateDir = tempFolder.newFolder("errors_state")
        val store = TaskErrorPersistence(stateDir)
        assertTrue(store.readAll().isEmpty())

        val e1 = PersistedTaskError(
            id = "err-1",
            timestampMs = 1000L,
            opTitle = "Batch Backup",
            opType = "backup",
            item = "com.example.one",
            errorMessage = "ENOSPC: Disk full",
            summaryDetail = "1 failed"
        )
        val e2 = PersistedTaskError(
            id = "err-2",
            timestampMs = 2000L,
            opTitle = "Restore",
            opType = "restore",
            item = "com.example.two",
            errorMessage = "ERR_APK_DOWNGRADE"
        )
        store.append(e1)
        store.append(e2)

        val all = store.readAll()
        assertEquals(2, all.size)
        assertEquals("err-2", all[0].id)
        assertEquals("err-1", all[1].id)
        assertEquals("ENOSPC: Disk full", all[1].errorMessage)

        store.removeById("err-2")
        val remaining = store.readAll()
        assertEquals(1, remaining.size)
        assertEquals("err-1", remaining[0].id)

        store.clearAll()
        assertTrue(store.readAll().isEmpty())
        assertFalse(File(stateDir, TaskErrorPersistence.FILE_NAME).exists())
    }

    @Test
    fun swiftCentralizedDefaults_andSeparateAppVsFolderCompressionPersistCleanly() = runBlocking {
        val defaults = AppEngineConfig()
        assertEquals(MultipleBackupStrategy.SINGLE, defaults.multipleBackupStrategy)
        assertFalse(defaults.forcePlayStoreInstaller)
        assertFalse(defaults.spoofInstallerDefault)
        assertTrue(defaults.encryptDataDefault)
        assertEquals("standard", defaults.encryptionPasswordStrategy)
        assertEquals("zstd:1", defaults.compression)
        assertEquals("zstd:1", defaults.folderCompression)
        assertEquals(
            listOf(
                CompressionCodec.NONE,
                CompressionCodec.ZSTD_FAST,
                CompressionCodec.ZSTD,
                CompressionCodec.ZSTD_NORMAL,
                CompressionCodec.ZSTD_MAX,
                CompressionCodec.ZSTD_ULTRA
            ),
            CompressionCodec.selectableLevels
        )

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = RevVaultStore(
            EngineEnvironment(
                appContext = ctx,
                stateDir = tempFolder.newFolder("central_cfg_state"),
                defaultBackupRoot = tempFolder.newFolder("central_cfg_vault")
            )
        )
        store.writeConfig(
            defaults.copy(
                compression = "none",
                folderCompression = "zstd:1",
                messagesMaxBackups = 5,
                callLogsMaxCount = 500,
                foldersIncludeHidden = true
            )
        )
        val reloaded = store.readConfig()
        assertEquals("none", reloaded.compression)
        assertEquals("zstd:1", reloaded.folderCompression)
        assertEquals("No compression", CompressionCodec.summaryLabel(reloaded.compression))
        assertEquals("Fastest", CompressionCodec.summaryLabel(reloaded.folderCompression))
        assertEquals(5, reloaded.messagesMaxBackups)
        assertEquals(500, reloaded.callLogsMaxCount)
        assertTrue(reloaded.foldersIncludeHidden)
    }

    @Test
    fun standardPortableEncryption_restoresOnFreshNewPhone_andAdvancedRotatesToOldPasswords() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sharedBackupFolder = tempFolder.newFolder("copied_backup_folder")

        // Phone A creates an encrypted backup using default Standard encryption
        val storePhoneA = RevVaultStore(
            EngineEnvironment(
                appContext = ctx,
                stateDir = tempFolder.newFolder("phone_a_state"),
                defaultBackupRoot = sharedBackupFolder
            )
        )
        val standardPass = storePhoneA.resolvePassphrase("com.example.demo")
        assertEquals(RevVaultStore.STANDARD_PORTABLE_VAULT_KEY, standardPass)

        val plainPayload = tempFolder.newFile("app_data.tar.zst")
        val expectedBytes = "Swift-grade portable encrypted app data payload".repeat(64).toByteArray()
        plainPayload.writeBytes(expectedBytes)
        val encryptedOnPhoneA = File(sharedBackupFolder, "data.tar.zst.revenc")
        RevVaultCrypto.encryptFile(plainPayload, encryptedOnPhoneA, standardPass)

        // Phone reset / Brand-new Phone B with completely empty stateDir (different pass.device!)
        val storePhoneB = RevVaultStore(
            EngineEnvironment(
                appContext = ctx,
                stateDir = tempFolder.newFolder("phone_b_fresh_state"),
                defaultBackupRoot = sharedBackupFolder
            )
        )
        val candidatesOnPhoneB = storePhoneB.resolveCandidatePasswords(packageName = "com.example.demo")
        assertTrue(candidatesOnPhoneB.contains(RevVaultStore.STANDARD_PORTABLE_VAULT_KEY))

        val restoredOnPhoneB = tempFolder.newFile("restored_on_new_phone.tar.zst")
        val (matchedKey, _) = RevPasswordKeyring.decryptFileWithFallback(
            inputFile = encryptedOnPhoneA,
            outputFile = restoredOnPhoneB,
            primaryPassphrase = candidatesOnPhoneB.first(),
            oldPasswords = candidatesOnPhoneB.drop(1)
        )
        assertEquals(RevVaultStore.STANDARD_PORTABLE_VAULT_KEY, matchedKey)
        assertArrayEquals(expectedBytes, restoredOnPhoneB.readBytes())

        // Switch Phone B to Advanced user password strategy and rotate password -> archived in Old passwords
        storePhoneB.writeConfig(storePhoneB.readConfig().copy(encryptionPasswordStrategy = "advanced"))
        storePhoneB.setLocalGlobalPassphrase("custom-pass-v1")
        assertEquals("custom-pass-v1", storePhoneB.resolvePassphrase("com.example.demo"))

        storePhoneB.setLocalGlobalPassphrase("custom-pass-v2")
        assertEquals("custom-pass-v2", storePhoneB.resolvePassphrase("com.example.demo"))
        assertTrue(storePhoneB.readOldPasswords().contains("custom-pass-v1"))
        val advCandidates = storePhoneB.resolveCandidatePasswords(packageName = "com.example.demo")
        assertTrue(advCandidates.contains("custom-pass-v2"))
        assertTrue(advCandidates.contains("custom-pass-v1"))
    }

    @Test
    fun swiftCrossCheck_downgradeSkipContinuesDataSystemAppGuardAndAccountsLocalScan() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val shadowPm = org.robolectric.Shadows.shadowOf(ctx.packageManager)
        val env = EngineEnvironment(
            appContext = ctx,
            stateDir = tempFolder.newFolder("swift_cc_state"),
            defaultBackupRoot = tempFolder.newFolder("swift_cc_vault")
        )
        val store = RevVaultStore(env)
        val browser = com.revbackup.core.engine.RevVaultBrowserEngine(store)
        val appEngine = com.revbackup.core.engine.RevAppBackupEngine(store, browser)
        val installer = com.revbackup.core.installer.LocalPackageInstaller(env)

        // 1. User app installed at v200 while backup is v100:
        //    - APK-only restore with allowDowngrade=false -> fails with ERR_APK_DOWNGRADE
        //    - APK + MEDIA restore with allowDowngrade=false -> skips APK downgrade and restores MEDIA cleanly!
        val userPkg = "com.example.newerapp"
        shadowPm.installPackage(
            android.content.pm.PackageInfo().apply {
                packageName = userPkg
                longVersionCode = 200L
                versionName = "2.0.0"
                applicationInfo = android.content.pm.ApplicationInfo().apply {
                    packageName = userPkg
                    flags = 0
                }
            }
        )

        val backupDir = tempFolder.newFolder("backup_newerapp_100")
        val mediaSrcDir = tempFolder.newFolder("media_src").apply {
            File(this, "voice_note.ogg").writeText("ogg-audio-payload")
        }
        val mediaArc = File(backupDir, "media.tar.gz")
        val packedMedia = com.revbackup.core.archive.RevArchiveEngine.packTreesToArchive(
            sources = listOf(com.revbackup.core.archive.RevArchiveEngine.TreeSource(mediaSrcDir, "ce", excludeCache = false)),
            outArchiveFile = mediaArc,
            codec = "gzip"
        )
        File(backupDir, "apk.zip").writeText("not-even-extracted-when-skipped")
        val mediaTargetDir = tempFolder.newFolder("media_restored_target")
        File(backupDir, "manifest.json").writeText(
            org.json.JSONObject().apply {
                put("schema_version", 2)
                put("kind", "app")
                put("backup_id", "20261218_100000_100")
                put("scope_id", userPkg)
                put("package", userPkg)
                put("label", "Newer App")
                put("version_name", "1.0.0")
                put("version_code", 100L)
                put("encrypted", false)
                put(
                    "parts",
                    org.json.JSONArray()
                        .put(
                            org.json.JSONObject()
                                .put("part_id", "apk")
                                .put("archive_file", "apk.zip")
                                .put("status", "SUCCESS")
                                .put("size_bytes", 32L)
                        )
                        .put(
                            org.json.JSONObject()
                                .put("part_id", "media")
                                .put("archive_file", "media.tar.gz")
                                .put("sha256", packedMedia.archiveSha256)
                                .put("source_path", mediaTargetDir.absolutePath)
                                .put("status", "SUCCESS")
                                .put("size_bytes", mediaArc.length())
                        )
                )
            }.toString(2)
        )

        val apkOnlyOutcome = appEngine.restoreAppLocalWithOutcomes(
            ref = backupDir.absolutePath,
            passphrase = "",
            selectedItems = setOf(com.revbackup.core.model.BackupItemType.APK),
            installer = installer,
            allowDowngrade = false,
            onProgress = { _, _, _ -> }
        ).getOrThrow()
        assertEquals(com.revbackup.core.model.OperationRunStatus.FAILED, apkOnlyOutcome.runStatus)
        assertEquals("ERR_APK_DOWNGRADE", apkOnlyOutcome.partResults.single().errorCode)

        val apkAndMediaOutcome = appEngine.restoreAppLocalWithOutcomes(
            ref = backupDir.absolutePath,
            passphrase = "",
            selectedItems = setOf(com.revbackup.core.model.BackupItemType.APK, com.revbackup.core.model.BackupItemType.MEDIA),
            installer = installer,
            allowDowngrade = false,
            onProgress = { _, _, _ -> }
        ).getOrThrow()
        assertEquals(com.revbackup.core.model.OperationRunStatus.SUCCESS, apkAndMediaOutcome.runStatus)
        val apkPart = apkAndMediaOutcome.partResults.first { it.partId == "apk" }
        val mediaPart = apkAndMediaOutcome.partResults.first { it.partId == "media" }
        assertEquals(com.revbackup.core.model.PartOutcomeStatus.SKIPPED, apkPart.status)
        assertEquals("ERR_APK_DOWNGRADE_SKIPPED", apkPart.errorCode)
        assertEquals(com.revbackup.core.model.PartOutcomeStatus.SUCCESS, mediaPart.status)
        assertEquals("ogg-audio-payload", File(mediaTargetDir, "voice_note.ogg").readText())

        // 2. System app installed at v500 vs backup v100: even with allowDowngrade=true, system app must NEVER be downgraded!
        val sysPkg = "com.android.fake.sysapp"
        shadowPm.installPackage(
            android.content.pm.PackageInfo().apply {
                packageName = sysPkg
                longVersionCode = 500L
                versionName = "5.0"
                applicationInfo = android.content.pm.ApplicationInfo().apply {
                    packageName = sysPkg
                    flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM
                }
            }
        )
        val sysBackupDir = tempFolder.newFolder("backup_sysapp_100").apply {
            File(this, "apk.zip").writeText("unused")
            File(this, "manifest.json").writeText(
                org.json.JSONObject()
                    .put("schema_version", 2)
                    .put("kind", "app")
                    .put("scope_id", sysPkg)
                    .put("package", sysPkg)
                    .put("version_code", 100L)
                    .put("encrypted", false)
                    .put(
                        "parts",
                        org.json.JSONArray().put(
                            org.json.JSONObject()
                                .put("part_id", "apk")
                                .put("archive_file", "apk.zip")
                                .put("status", "SUCCESS")
                        )
                    )
                    .toString()
            )
        }
        val sysOutcome = appEngine.restoreAppLocalWithOutcomes(
            ref = sysBackupDir.absolutePath,
            passphrase = "",
            selectedItems = setOf(com.revbackup.core.model.BackupItemType.APK),
            installer = installer,
            allowDowngrade = true,
            onProgress = { _, _, _ -> }
        ).getOrThrow()
        assertEquals(com.revbackup.core.model.PartOutcomeStatus.SKIPPED, sysOutcome.partResults.single().status)
        assertEquals("ERR_SYSTEM_APP_DOWNGRADE", sysOutcome.partResults.single().errorCode)

        // 3. Swift Backup v5 folder layout: SwiftBackup/accounts/<id>/backups/apps/local/<pkg>/...
        val swiftRoot = tempFolder.newFolder("SwiftBackup")
        val swiftLeaf = File(swiftRoot, "accounts/1092837465/backups/apps/local/org.telegram.messenger/20261218").apply {
            mkdirs()
            File(this, "base.apk").writeBytes(ByteArray(128) { 0x50 })
            File(this, "org.telegram.messenger_data.tar.zst").writeBytes(ByteArray(64) { 0x28 })
        }
        val phoneDataEngine = com.revbackup.core.phonedata.RevPhoneDataEngine(ctx, store)
        val importer = com.revbackup.core.cloud.SwiftBackupImporter(ctx, store, installer, phoneDataEngine)
        val discovered = importer.scanDirectory(swiftRoot.absolutePath)
        assertTrue(
            "Must discover Swift v5 accounts/<id>/backups/apps/local backups: got ${discovered.map { it.ref }}",
            discovered.any { it.packageName == "org.telegram.messenger" && it.ref == swiftLeaf.absolutePath }
        )
    }
}
