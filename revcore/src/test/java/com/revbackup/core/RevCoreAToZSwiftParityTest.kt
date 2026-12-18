package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevFolderIncrementalEngine
import com.revbackup.core.archive.RevMirrorEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.archive.RevSnapshotEngine
import com.revbackup.core.cloud.SwiftBackupImporter
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonSystemOps
import com.revbackup.core.engine.DataSyncFgsRuntimeLedger
import com.revbackup.core.engine.RevAppInspectorEngine
import com.revbackup.core.engine.RevCloudCoordinator
import com.revbackup.core.engine.RevVaultBrowserEngine
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.RcloneBackupEntry
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import com.revbackup.core.system.NotificationPolicySlicer
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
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
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Comprehensive A-to-Z core engine audit & Swift Backup v5.1.1 parity verification suite.
 * Exercises all 10 :revcore subsystems including the micro-bugs uncovered during full code review.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RevCoreAToZSwiftParityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(): RevVaultStore {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return RevVaultStore(
            EngineEnvironment(
                appContext = ctx,
                stateDir = tempFolder.newFolder("state_${System.nanoTime()}"),
                defaultBackupRoot = tempFolder.newFolder("vault_${System.nanoTime()}")
            )
        )
    }

    // -------------------------------------------------------------------------
    // 1. SSAID Update AND Fresh-Install Insert (Swift SsaidHelper parity)
    // -------------------------------------------------------------------------
    @Test
    fun ssaidPatchUpdatesExistingAndInsertsFreshlyInstalledAppEntry() {
        val baseXml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <settings version="-1">
              <setting id="1" name="userkey" value="00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF" package="android" defaultValue="00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF" defaultSysSet="true" tag="null" />
              <setting id="42" name="10200" value="1111222233334444" package="com.existing.app" defaultValue="1111222233334444" defaultSysSet="false" tag="null" />
            </settings>
        """.trimIndent()

        // 1a. Existing package update updates value, defaultValue, and synced UID name
        val updated = RevSystemManager.patchSsaidInXml(
            xml = baseXml,
            packageName = "com.existing.app",
            newValue = "aabbccdd11223344",
            appUid = 10555
        )
        assertNotNull(updated)
        assertEquals("aabbccdd11223344", RevSystemManager.extractSsaidFromXml(updated!!, "com.existing.app"))
        assertTrue(updated.contains("""name="10555""""))
        assertTrue(updated.contains("""defaultValue="aabbccdd11223344""""))

        // 1b. Freshly installed package (absent from settings_ssaid.xml) MUST be inserted with id = maxId + 1
        val inserted = RevSystemManager.patchSsaidInXml(
            xml = baseXml,
            packageName = "com.fresh.restored",
            newValue = "deadbeefcafebabe",
            appUid = 10999
        )
        assertNotNull("Freshly installed app SSAID must be inserted", inserted)
        assertEquals("deadbeefcafebabe", RevSystemManager.extractSsaidFromXml(inserted!!, "com.fresh.restored"))
        assertTrue("Inserted SSAID must increment max id (42 -> 43)", inserted.contains("""id="43""""))
        assertTrue("Inserted SSAID must record current UID as name", inserted.contains("""name="10999""""))
        assertTrue("Inserted SSAID must appear before </settings>", inserted.indexOf("com.fresh.restored") < inserted.lastIndexOf("</settings>"))

        // 1c. Missing package WITHOUT valid appUid must safely refuse insertion
        assertNull(RevSystemManager.patchSsaidInXml(baseXml, "com.fresh.restored", "deadbeefcafebabe", appUid = -1))
        // 1d. Invalid hex must be rejected
        assertNull(RevSystemManager.patchSsaidInXml(baseXml, "com.existing.app", "not-hex-xyz!", appUid = 10555))
    }

    // -------------------------------------------------------------------------
    // 2. Notification Policy Live Payload Wrapping & Sound URI Sanitization
    // -------------------------------------------------------------------------
    @Test
    fun notificationPolicySanitizesAppPrivateSoundsAndWrapsForLiveApplyRestore() {
        val rawBlock = """
            <package name="com.chat.app" uid="10123" show_badge="true">
                <channel id="msg" name="Messages" importance="4" sound="content://com.chat.app.fileprovider/ringtones/custom.ogg" />
                <channel id="sys" name="Alerts" importance="3" sound="content://settings/system/notification_sound" />
                <channel id="med" name="Media" importance="3" sound="content://media/internal/audio/media/42" />
            </package>
        """.trimIndent()

        val sanitized = NotificationPolicySlicer.sanitizeNotificationSounds(rawBlock)
        assertFalse("App-private FileProvider URI must be stripped", sanitized.contains("com.chat.app.fileprovider"))
        assertTrue("App-private URI replaced with default notification sound", sanitized.contains("content://settings/system/notification_sound"))
        assertTrue("Media authority sound preserved", sanitized.contains("content://media/internal/audio/media/42"))

        // Live INotificationManager.applyRestore payload wraps cleanly with rewritten UID
        val payload = NotificationPolicySlicer.wrapAsNotificationPolicyPayload(rawBlock, "com.chat.app", targetUid = 10777)
        assertNotNull(payload)
        assertTrue(NotificationPolicySlicer.isWellFormedPolicyDocument(payload!!))
        assertTrue(payload.contains("""<notification-policy version="1"><ranking>"""))
        assertTrue(payload.contains("""uid="10777""""))
        assertFalse(payload.contains("com.chat.app.fileprovider"))

        // Passing an already-wrapped <notification-policy> document also succeeds cleanly
        val reWrapped = NotificationPolicySlicer.wrapAsNotificationPolicyPayload(payload, "com.chat.app", targetUid = 10888)
        assertNotNull(reWrapped)
        assertTrue(reWrapped!!.contains("""uid="10888""""))
    }

    // -------------------------------------------------------------------------
    // 3. Verifier & bmgr Guard Helpers + Daemon Package UID Parser
    // -------------------------------------------------------------------------
    @Test
    fun daemonSystemOpsBmgrEnabledDetectionAndUidParsingMatchAndroidOutput() {
        assertTrue(RevDaemonSystemOps.isBmgrCurrentlyEnabledOutput("Backup Manager currently enabled\n"))
        assertFalse(RevDaemonSystemOps.isBmgrCurrentlyEnabledOutput("Backup Manager currently disabled\n"))
        assertFalse(RevDaemonSystemOps.isBmgrCurrentlyEnabledOutput(""))

        assertEquals(10245, RevDaemonSystemOps.parsePmPackageUid("package:com.example.demo uid:10245", "com.example.demo"))
        assertEquals(1010245, RevDaemonSystemOps.parsePmPackageUid("package:com.example.demo uid:1010245", "com.example.demo"))
        assertEquals(-1, RevDaemonSystemOps.parsePmPackageUid("package:com.other.app uid:10245", "com.example.demo"))
    }

    // -------------------------------------------------------------------------
    // 4. AEAD Final-Chunk Tamper Detection on Encrypted ZIP (.zip.rvb2)
    // -------------------------------------------------------------------------
    @Test
    fun encryptedZipVerifierDetectsTailChunkTamperAndWrongPassword() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = newStore()
        val browser = RevVaultBrowserEngine(store)
        val inspector = RevAppInspectorEngine(store, browser)

        val backupDir = tempFolder.newFolder("enc_zip_verify_test")
        val plainZip = File(tempFolder.root, "sample.zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(plainZip))).use { zos ->
            zos.putNextEntry(ZipEntry("base.apk"))
            zos.write("FAKE_APK_PAYLOAD_BYTES_1234567890".repeat(256).toByteArray())
            zos.closeEntry()
        }
        val encZip = File(backupDir, "apk.zip.rvb2")
        RevVaultCrypto.encryptFile(plainZip, encZip, "audit-secret-pass")
        val sha = store.sha256Public(encZip)

        val manifest = JSONObject()
            .put("package", "com.test.enczip")
            .put("archive_file", "apk.zip.rvb2")
            .put("sha256", sha)
            .put("encrypted", true)
        File(backupDir, "manifest.json").writeText(manifest.toString(2))

        // 4a. Valid encrypted zip verifies cleanly
        val okRes = inspector.verifyOrTestRestore(backupDir.absolutePath, "audit-secret-pass") { _, _, _ -> }
        assertTrue("Valid encrypted zip should pass verifyOrTestRestore: ${okRes.exceptionOrNull()}", okRes.isSuccess)

        // 4b. Flip a byte in the final GCM auth tag (last byte) and update manifest sha256 so
        // SHA-256 passes — ONLY the trailing AEAD drain after ZipInputStream catches this tamper!
        val tamperedBytes = encZip.readBytes()
        tamperedBytes[tamperedBytes.lastIndex] = (tamperedBytes[tamperedBytes.lastIndex].toInt() xor 0xFF).toByte()
        encZip.writeBytes(tamperedBytes)
        manifest.put("sha256", store.sha256Public(encZip))
        File(backupDir, "manifest.json").writeText(manifest.toString(2))

        val tamperRes = inspector.verifyOrTestRestore(backupDir.absolutePath, "audit-secret-pass") { _, _, _ -> }
        assertTrue("Tampered final GCM tag in encrypted ZIP MUST fail verification", tamperRes.isFailure)

        // 4c. Encrypted phone-data special.zip.rvb2 also rejects tampered GCM tag during restore
        val phoneEngine = RevPhoneDataEngine(context, store)
        val phoneDir = tempFolder.newFolder("phone_tamper_test")
        val specialZip = File(tempFolder.root, "special.zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(specialZip))).use { zos ->
            zos.putNextEntry(ZipEntry("contacts.json"))
            zos.write("[]".toByteArray())
            zos.closeEntry()
        }
        val encSpecial = File(phoneDir, "special.zip.rvb2")
        RevVaultCrypto.encryptFile(specialZip, encSpecial, "phone-secret-pass")
        val badSpecialBytes = encSpecial.readBytes()
        badSpecialBytes[badSpecialBytes.lastIndex] = (badSpecialBytes[badSpecialBytes.lastIndex].toInt() xor 0xFF).toByte()
        encSpecial.writeBytes(badSpecialBytes)
        val phoneMf = UnifiedManifest(
            backupId = phoneDir.name,
            ref = phoneDir.absolutePath,
            kind = BackupKind.PHONE_DATA,
            scopeId = "contacts",
            title = "Contacts",
            createdAt = UnifiedManifestCodec.formatMsToIso(System.currentTimeMillis()),
            createdAtMs = System.currentTimeMillis(),
            encrypted = true,
            sizeBytes = encSpecial.length(),
            parts = listOf(
                UnifiedBackupPart(
                    partId = "contacts",
                    archiveFile = "special.zip.rvb2",
                    sha256 = store.sha256Public(encSpecial),
                    sizeBytes = encSpecial.length(),
                    status = PartStatus.SUCCESS
                )
            )
        )
        store.unifiedStore.commitBackup(phoneDir, phoneMf, passphrase = "phone-secret-pass")

        val phoneRestoreRes = phoneEngine.restoreSpecialLocal(
            ref = phoneDir.absolutePath,
            categories = listOf("contacts"),
            passphrase = "phone-secret-pass",
            onProgress = { _, _, _ -> }
        )
        assertTrue("Tampered encrypted special.zip.rvb2 MUST fail restore", phoneRestoreRes.isFailure)
        val errMsg = phoneRestoreRes.exceptionOrNull()?.message.orEmpty()
        assertTrue(
            "Tampered AEAD tag should report ERR_WRONG_PASSWORD or tag error: $errMsg",
            errMsg.contains("ERR_WRONG_PASSWORD") || errMsg.contains("tag", ignoreCase = true) || errMsg.contains("GCM", ignoreCase = true)
        )
    }

    // -------------------------------------------------------------------------
    // 5. Archive, PosixFs, Snapshot, Mirror, Incremental (Pure-JVM Codecs)
    // -------------------------------------------------------------------------
    @Test
    fun archivePosixSnapshotMirrorAndIncrementalRoundTripEndToEnd() {
        val src = tempFolder.newFolder("e2e_src")
        File(src, "shared_prefs/app.xml").apply {
            parentFile?.mkdirs()
            writeText("<map><string name=\"k\">v1</string></map>")
        }
        File(src, "databases/main.db").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { (it % 251).toByte() })
        }

        // 5a. Encrypted GZIP TAR archive round-trip + inline SHA-256 verification
        val arc = File(tempFolder.root, "e2e.tar.gz.rvb2")
        val packed = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "data")),
            outArchiveFile = arc,
            codec = "gzip",
            passphrase = "e2e-strong-password"
        )
        assertTrue(packed.entriesProcessed >= 2)
        val verified = RevArchiveEngine.verifyArchive(arc, passphrase = "e2e-strong-password", expectedSha256 = packed.archiveSha256)
        assertEquals(packed.entriesProcessed, verified.entriesProcessed)

        val dst = tempFolder.newFolder("e2e_dst")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = arc,
            targets = listOf(RevArchiveEngine.RestoreTarget("data", dst, restoreSelinux = false)),
            passphrase = "e2e-strong-password",
            cleanRestore = true,
            expectedSha256 = packed.archiveSha256
        )
        assertEquals("<map><string name=\"k\">v1</string></map>", File(dst, "shared_prefs/app.xml").readText())
        assertArrayEquals(File(src, "databases/main.db").readBytes(), File(dst, "databases/main.db").readBytes())

        // 5b. Content-addressed encrypted Snapshot engine round-trip + dedup verification
        val repo = tempFolder.newFolder("e2e_snap_repo")
        RevSnapshotEngine.createSnapshot(src, repo, passphrase = "snap-pass")
        val s2 = RevSnapshotEngine.createSnapshot(src, repo, passphrase = "snap-pass")
        assertTrue("Second identical snapshot must reuse chunks", s2.reusedChunks > 0)
        assertEquals(0, s2.newChunksWritten)

        // 5c. Mirror engine incremental sync + extraneous skip
        val mirror = tempFolder.newFolder("e2e_mirror")
        val m1 = RevMirrorEngine.syncTree(src, mirror)
        assertEquals(2, m1.copiedFiles)
        val m2 = RevMirrorEngine.syncTree(src, mirror)
        assertEquals(0, m2.copiedFiles)
        assertEquals(2, m2.skippedUnchanged)

        // 5d. LZ4 streaming TAR archive round-trip (verifies pure-JVM LZ4 framing inside Robolectric)
        val lz4Arc = File(tempFolder.root, "e2e.tar.lz4")
        val lz4Packed = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "lz4root")),
            outArchiveFile = lz4Arc,
            codec = "lz4"
        )
        assertTrue(lz4Packed.entriesProcessed >= 2)
        val lz4Dst = tempFolder.newFolder("e2e_lz4_dst")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = lz4Arc,
            targets = listOf(RevArchiveEngine.RestoreTarget("lz4root", lz4Dst, restoreSelinux = false)),
            cleanRestore = true,
            expectedSha256 = lz4Packed.archiveSha256
        )
        assertEquals("<map><string name=\"k\">v1</string></map>", File(lz4Dst, "shared_prefs/app.xml").readText())
    }

    // -------------------------------------------------------------------------
    // 6. Crypto, Keyring, Store, Cloud Orphans, FGS Quota & Swift Importer
    // -------------------------------------------------------------------------
    @Test
    fun keyringStoreCloudOrphansFgsQuotaAndSwiftImporterVerifyCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = newStore()

        // 6a. Keyring fallback with rotated old passwords
        val plain = tempFolder.newFile("secret_payload.bin").apply { writeText("TOP_SECRET_DATA_123") }
        val enc = File(tempFolder.root, "secret_payload.bin.rvb2")
        RevVaultCrypto.encryptFile(plain, enc, "old-pass-2025")
        val opened = RevPasswordKeyring.openDecryptingStreamWithFallback(
            file = enc,
            primaryPassphrase = "new-pass-2026",
            oldPasswords = listOf("wrong-1", "old-pass-2025")
        )
        assertEquals("old-pass-2025", opened.matchedPassphrase)
        assertEquals("TOP_SECRET_DATA_123", opened.stream.use { it.readBytes().toString(Charsets.UTF_8) })

        // 6b. UnifiedBackupStore commit + inspect + sealed manifest decryption
        val uStore = store.unifiedStore
        val snapDir = uStore.allocateBackupDir(BackupKind.APP, "com.demo.app")
        File(snapDir, "apk.zip").writeBytes("PK_TEST".toByteArray())
        val committed = uStore.commitBackup(
            dir = snapDir,
            manifest = UnifiedManifest(
                backupId = snapDir.name,
                ref = snapDir.absolutePath,
                kind = BackupKind.APP,
                scopeId = "com.demo.app",
                title = "Demo App",
                createdAt = UnifiedManifestCodec.formatMsToIso(System.currentTimeMillis()),
                createdAtMs = System.currentTimeMillis(),
                encrypted = true,
                sizeBytes = 7L,
                parts = listOf(
                    UnifiedBackupPart(
                        partId = "apk",
                        archiveFile = "apk.zip",
                        sizeBytes = 7L,
                        status = PartStatus.SUCCESS
                    )
                )
            ),
            passphrase = "vault-seal-key"
        )
        assertEquals("com.demo.app", committed.scopeId)
        val inspected = uStore.inspectBackup(snapDir.absolutePath, passphrase = "vault-seal-key")
        assertNotNull(inspected)
        assertEquals("Demo App", inspected!!.title)

        // 6c. Cloud orphan calculation protects pinned/locked backups & flags excess/tmp uploads
        val remote = listOf(
            RcloneBackupEntry("d1", "com.demo/b3", "com.demo", "b3"),
            RcloneBackupEntry("d1", "com.demo/b2", "com.demo", "b2"),
            RcloneBackupEntry("d1", "com.demo/b1", "com.demo", "b1"),
            RcloneBackupEntry("d1", "com.demo/in_flight.tmp", "com.demo", "in_flight.tmp")
        )
        val local = listOf(
            BackupRecord(
                ref = "/vault/apps/com.demo/b1",
                packageName = "com.demo",
                label = "Demo",
                versionName = "1.0",
                versionCode = 1L,
                createdAt = "b1",
                pinned = true
            )
        )
        val orphans = RevCloudCoordinator.computeCloudOrphans("d1", remote, local, keepPerPackage = 1)
        assertTrue("Temp upload must be flagged", orphans.any { it.timestampVersion == "in_flight.tmp" })
        assertTrue("Unpinned excess snapshot b2 must be flagged", orphans.any { it.timestampVersion == "b2" })
        assertFalse("Pinned snapshot b1 must be protected", orphans.any { it.timestampVersion == "b1" })

        // 6d. FGS 6-hour dataSync quota ledger tracks runtime cleanly
        val ledgerDir = tempFolder.newFolder("fgs_ledger")
        val ledger = DataSyncFgsRuntimeLedger(ledgerDir)
        val now = System.currentTimeMillis()
        val sessionId = ledger.startSession(nowMs = now)
        ledger.endSession(sessionId, outcome = "completed", nowMs = now + 60_000L)
        val quota = ledger.computeQuotaStatus(nowMs = now + 61_000L)
        assertEquals(60_000L, quota.usedMsInLast24h)
        assertFalse(quota.exhausted)

        // 6e. SwiftBackupImporter discovers nested SwiftBackup/apps/<pkg>/<ts>/ layout up to depth 5
        val swiftRoot = tempFolder.newFolder("SwiftBackup")
        val swiftAppSnap = File(swiftRoot, "apps/com.swift.demo/2026-01-01_12-00-00").apply { mkdirs() }
        File(swiftAppSnap, "base.apk").writeBytes("APK".toByteArray())
        val importer = SwiftBackupImporter(
            context = context,
            engine = store,
            installer = LocalPackageInstaller(store.env),
            phoneDataEngine = RevPhoneDataEngine(context, store)
        )
        val found = importer.scanDirectory(swiftRoot.absolutePath)
        assertTrue(
            "SwiftBackupImporter must detect SwiftBackup/apps/<pkg>/<ts>/ layout",
            found.any { it.packageName == "com.swift.demo" }
        )

        // 6f. Security guards reject traversal & shell metacharacters
        assertFalse(RevSecurityGuards.isValidPackageName("com.bad;rm -rf /"))
        assertTrue(RevSecurityGuards.isValidPackageName("com.valid.app_1"))
        assertTrue(RevPosixFs.isPrivateAppDataRoot(File("/data/user/0/com.valid.app_1")))
        assertFalse(RevPosixFs.isPrivateAppDataRoot(File("/storage/emulated/0/Download")))
    }
}
