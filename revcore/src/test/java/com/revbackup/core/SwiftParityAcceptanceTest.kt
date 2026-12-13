package com.revbackup.core

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedAppMeta
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedPhoneDataMeta
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SwiftParityAcceptanceTest {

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

    /**
     * Acceptance Criterion 1: Phone data backup -> unified store listing -> clear -> restore roundtrip.
     */
    @Test
    fun c1_phoneDataBackupAndRestoreRoundtripThroughUnifiedStore() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = newStore()
        val phoneEngine = RevPhoneDataEngine(ctx, store)

        val wallFile = File(tempFolder.root, "wall_src.png")
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        FileOutputStream(wallFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }

        val bkRes = phoneEngine.backupSpecialLocal(
            categories = listOf("wallpaper"),
            passphrase = "",
            wallpaperPickUri = Uri.fromFile(wallFile),
            isRooted = false
        ) { _, _, _ -> }

        assertTrue("Wallpaper phone-data backup should succeed: ${bkRes.exceptionOrNull()}", bkRes.isSuccess)
        val rec = bkRes.getOrThrow()
        assertEquals(OperationRunStatus.SUCCESS, rec.runStatus)
        assertTrue(rec.categories.contains("wallpaper"))

        // Verify writer and reader use the EXACT same UnifiedBackupStore
        val listed = store.unifiedStore.listPhoneDataBackups()
        assertEquals(1, listed.size)
        assertEquals(rec.ref, listed.first().ref)

        assertTrue(wallFile.delete())

        val restoreRes = phoneEngine.restoreSpecialWithOutcomes(
            ref = rec.ref,
            categories = listOf("wallpaper"),
            passphrase = "",
            onProgress = { _, _, _ -> },
            isRooted = false
        )
        assertTrue("Wallpaper restore should succeed: ${restoreRes.exceptionOrNull()}", restoreRes.isSuccess)
        val outcome = restoreRes.getOrThrow()
        assertEquals(OperationRunStatus.SUCCESS, outcome.runStatus)
        assertTrue(outcome.partResults.any { it.partId == "wallpaper" && it.status == PartOutcomeStatus.SUCCESS })
    }

    /**
     * Acceptance Criterion 2 (Unified Store + Manifest + Restore roundtrip under Android runtime):
     * App backup (APK + DATA + PERMISSIONS) -> UnifiedBackupStore commit -> list -> inspect -> unpack & metadata verify.
     */
    @Test
    fun c2_appBackupApkDataPermissionsAndRestoreThroughUnifiedStore() = runBlocking {
        val store = newStore()
        val pkg = "com.example.swiftparity"

        val apkSrc = tempFolder.newFolder("apk_src")
        File(apkSrc, "base.apk").writeBytes(ByteArray(16 * 1024) { (it and 0xFF).toByte() })

        val dataSrc = tempFolder.newFolder("data_src")
        val prefsDir = File(dataSrc, "shared_prefs").apply { mkdirs() }
        File(prefsDir, "user_state.xml").writeText("<map><string name=\"token\">ok-123</string></map>")
        val dbDir = File(dataSrc, "databases").apply { mkdirs() }
        File(dbDir, "app.db").writeBytes("SQLite format 3\u0000payload".repeat(200).toByteArray())

        val outDir = store.unifiedStore.allocateBackupDir(BackupKind.APP, pkg)
        val apkArc = File(outDir, "apk.tar.lz4")
        val dataArc = File(outDir, "data.tar.lz4")

        val apkStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(apkSrc, "apk")),
            outArchiveFile = apkArc,
            codec = "lz4"
        )
        val dataStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(dataSrc, "ce")),
            outArchiveFile = dataArc,
            codec = "lz4"
        )

        val permsFile = File(outDir, "permissions.json")
        permsFile.writeText(
            JSONObject()
                .put("package", pkg)
                .put("uid", 10245)
                .put("gid", 10245)
                .put("granted_permissions", JSONArray(listOf("android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS")))
                .toString(2)
        )

        val manifest = UnifiedManifest(
            backupId = outDir.name,
            ref = outDir.absolutePath,
            kind = BackupKind.APP,
            scopeId = pkg,
            title = "Swift Parity App",
            createdAt = store.nowIso(),
            createdAtMs = System.currentTimeMillis(),
            mode = "full",
            compression = "lz4",
            encrypted = false,
            sizeBytes = apkArc.length() + dataArc.length() + permsFile.length(),
            parts = listOf(
                UnifiedBackupPart("apk", apkArc.name, apkStats.archiveSha256, apkArc.length(), PartStatus.SUCCESS),
                UnifiedBackupPart("data", dataArc.name, dataStats.archiveSha256, dataArc.length(), PartStatus.SUCCESS),
                UnifiedBackupPart("permissions", permsFile.name, store.sha256Public(permsFile), permsFile.length(), PartStatus.SUCCESS)
            ),
            appMeta = UnifiedAppMeta(
                packageName = pkg,
                versionName = "2.5.0",
                versionCode = 250L,
                grantedPermissions = listOf("android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS"),
                requestedPermissionsCount = 2
            ),
            timingSpans = mapOf("apk" to 25L, "data" to 40L, "permissions" to 5L)
        )
        store.unifiedStore.commitBackup(outDir, manifest)

        val listed = store.unifiedStore.listAppBackups(pkg)
        assertEquals(1, listed.size)
        assertEquals(OperationRunStatus.SUCCESS, listed.first().runStatus)
        assertEquals(3, listed.first().partResults.size)

        assertTrue(RevArchiveEngine.verifyArchive(apkArc).entriesProcessed >= 1)
        assertTrue(RevArchiveEngine.verifyArchive(dataArc).entriesProcessed >= 2)

        val restoreApkDir = tempFolder.newFolder("restore_apk")
        val restoreDataDir = tempFolder.newFolder("restore_data")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = apkArc,
            targets = listOf(RevArchiveEngine.RestoreTarget("apk", restoreApkDir, targetUid = -1, targetGid = -1, restoreSelinux = false))
        )
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = dataArc,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", restoreDataDir, targetUid = -1, targetGid = -1, restoreSelinux = false))
        )

        assertTrue(File(restoreApkDir, "base.apk").exists())
        assertEquals(
            "<map><string name=\"token\">ok-123</string></map>",
            File(restoreDataDir, "shared_prefs/user_state.xml").readText()
        )
        assertTrue(File(restoreDataDir, "databases/app.db").length() > 1000L)

        val inspected = store.unifiedStore.inspectBackup(outDir.absolutePath)
        assertNotNull(inspected)
        assertEquals(2, inspected!!.appMeta?.grantedPermissions?.size)
        assertTrue(inspected.appMeta!!.grantedPermissions.contains("android.permission.CAMERA"))
    }

    /**
     * Acceptance Criterion 4: Root does NOT bypass runtime permissions for contacts/SMS/call logs/calendar
     * and SMS restore still requires Default SMS role.
     */
    @Test
    fun c4_rootDoesNotBypassRuntimePermissionsAndDefaultSmsRole() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = newStore()
        val phoneEngine = RevPhoneDataEngine(ctx, store)

        val wallFile = File(tempFolder.root, "wall_root_perm.png")
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        FileOutputStream(wallFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }

        val partialRes = phoneEngine.backupSpecialLocal(
            categories = listOf("contacts", "messages", "call_logs", "calendar", "wallpaper"),
            passphrase = "",
            wallpaperPickUri = Uri.fromFile(wallFile),
            isRooted = true
        ) { _, _, _ -> }

        assertTrue("Wallpaper part should allow partial commit: ${partialRes.exceptionOrNull()}", partialRes.isSuccess)
        val rec = partialRes.getOrThrow()
        assertEquals(OperationRunStatus.COMPLETED_WITH_ISSUES, rec.runStatus)
        val byId = rec.partResults.associateBy { it.partId }
        assertEquals(PartOutcomeStatus.FAILED, byId["contacts"]?.status)
        assertEquals("ERR_PERMISSION_CONTACTS", byId["contacts"]?.errorCode)
        assertEquals(PartOutcomeStatus.FAILED, byId["messages"]?.status)
        assertEquals("ERR_PERMISSION_SMS", byId["messages"]?.errorCode)
        assertEquals(PartOutcomeStatus.FAILED, byId["call_logs"]?.status)
        assertEquals("ERR_PERMISSION_CALL_LOG", byId["call_logs"]?.errorCode)
        assertEquals(PartOutcomeStatus.FAILED, byId["calendar"]?.status)
        assertEquals("ERR_PERMISSION_CALENDAR", byId["calendar"]?.errorCode)
        assertEquals(PartOutcomeStatus.SUCCESS, byId["wallpaper"]?.status)

        val smsDir = store.unifiedStore.allocateBackupDir(BackupKind.PHONE_DATA, "special")
        val zipFile = File(smsDir, "special.zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
            zos.putNextEntry(ZipEntry("messages_sms.json"))
            zos.write("[{\"address\":\"+15551234\",\"body\":\"hi\",\"date\":1700000000000,\"type\":1}]".toByteArray())
            zos.closeEntry()
        }
        store.unifiedStore.commitBackup(
            smsDir,
            UnifiedManifest(
                backupId = smsDir.name,
                ref = smsDir.absolutePath,
                kind = BackupKind.PHONE_DATA,
                scopeId = "special",
                title = "SMS Backup",
                createdAt = store.nowIso(),
                createdAtMs = System.currentTimeMillis(),
                mode = "full",
                compression = "zip",
                encrypted = false,
                sizeBytes = zipFile.length(),
                parts = listOf(UnifiedBackupPart("messages", zipFile.name, store.sha256Public(zipFile), zipFile.length(), PartStatus.SUCCESS)),
                phoneDataMeta = UnifiedPhoneDataMeta(categories = listOf("messages"), portableJson = true)
            )
        )

        val restoreSms = phoneEngine.restoreSpecialWithOutcomes(
            ref = smsDir.absolutePath,
            categories = listOf("messages"),
            passphrase = "",
            onProgress = { _, _, _ -> },
            isRooted = true
        )
        assertTrue("Restore without default SMS role should fail", restoreSms.isFailure)
        val errMsg = restoreSms.exceptionOrNull()?.message.orEmpty()
        assertTrue("Expected ERR_DEFAULT_SMS_ROLE, got: $errMsg", errMsg.contains("ERR_DEFAULT_SMS_ROLE"))
    }
}
