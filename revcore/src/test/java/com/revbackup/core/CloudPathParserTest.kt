package com.revbackup.core

import com.revbackup.core.engine.RevBackupRestoreCoordinator
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.CloudAppBackupEntry
import com.revbackup.core.model.CloudDeviceFolder
import com.revbackup.core.model.CloudPathParser
import com.revbackup.core.model.CloudRestoreOptions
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
class CloudPathParserTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun parseRemoteRef_supportsLegacyAndDeviceScopedLayouts() {
        val legacy = CloudPathParser.parseRemoteRef("com.whatsapp/20260401_101500")
        assertNotNull(legacy)
        assertEquals("", legacy!!.deviceFolder)
        assertEquals("com.whatsapp", legacy.packageName)
        assertEquals("20260401_101500", legacy.timestampVersion)

        val deviceScoped = CloudPathParser.parseRemoteRef("Pixel_9_Pro/com.whatsapp/20260402_110000")
        assertNotNull(deviceScoped)
        assertEquals("Pixel_9_Pro", deviceScoped!!.deviceFolder)
        assertEquals("com.whatsapp", deviceScoped.packageName)
        assertEquals("20260402_110000", deviceScoped.timestampVersion)

        val nestedDevices = CloudPathParser.parseRemoteRef("devices/Galaxy_S24/org.telegram.messenger/20260403_090000")
        assertNotNull(nestedDevices)
        assertEquals("Galaxy_S24", nestedDevices!!.deviceFolder)
        assertEquals("org.telegram.messenger", nestedDevices.packageName)
        assertEquals("20260403_090000", nestedDevices.timestampVersion)

        assertNull(CloudPathParser.parseRemoteRef("_special/20260401_000000"))
        assertNull(CloudPathParser.parseRemoteRef("folders/DCIM/20260401_000000"))
        assertNull(CloudPathParser.parseRemoteRef(".paths/backup1"))
    }

    @Test
    fun buildDeviceFolders_groupsAndPrioritizesCurrentDevice() {
        val entries = listOf(
            CloudAppBackupEntry("d1", "Nextcloud", "webdav", "Galaxy_S24/com.a/1", "Galaxy_S24", "com.a", timestampVersion = "1"),
            CloudAppBackupEntry("d1", "Nextcloud", "webdav", "Pixel_9_Pro/com.a/2", "Pixel_9_Pro", "com.a", timestampVersion = "2"),
            CloudAppBackupEntry("d1", "Nextcloud", "webdav", "Pixel_9_Pro/com.b/3", "Pixel_9_Pro", "com.b", timestampVersion = "3"),
            CloudAppBackupEntry("d1", "Nextcloud", "webdav", "com.c/4", "", "com.c", timestampVersion = "4")
        )
        val folders = CloudPathParser.buildDeviceFolders(entries, currentSlug = "Pixel_9_Pro")
        assertEquals(4, folders.size)
        assertEquals(CloudDeviceFolder.ALL_DEVICES_ID, folders[0].id)
        assertEquals(3, folders[0].appCount)
        assertEquals("Pixel_9_Pro", folders[1].id)
        assertTrue(folders[1].isCurrentDevice)
        assertEquals(2, folders[1].appCount)
        assertEquals("Galaxy_S24", folders[2].id)
        assertEquals("", folders[3].id)
    }

    @Test
    fun selectFilesForParts_skipsUnselectedLargeArchives() {
        val mf = JSONObject().apply {
            put("encrypted", true)
            put("archive_file", "apk.zip.rvb2")
            put(
                "parts",
                JSONArray().apply {
                    put(JSONObject().put("part_id", "apk").put("archive_file", "apk.zip.rvb2"))
                    put(JSONObject().put("part_id", "data").put("archive_file", "data.tar.zst.rvb2"))
                    put(JSONObject().put("part_id", "obb").put("archive_file", "obb.tar.zst.rvb2"))
                    put(JSONObject().put("part_id", "media").put("archive_file", "media.tar.zst.rvb2"))
                }
            )
        }
        val remoteFiles = listOf(
            "manifest.json",
            "permissions.json",
            "apk.zip.rvb2",
            "data.tar.zst.rvb2",
            "obb.tar.zst.rvb2",
            "media.tar.zst.rvb2"
        )
        val selected = CloudPathParser.selectFilesForParts(
            manifestJson = mf,
            selectedItems = setOf(BackupItemType.APK, BackupItemType.DATA),
            availableRemoteFiles = remoteFiles
        )
        assertTrue("manifest.json" in selected)
        assertTrue("permissions.json" in selected)
        assertTrue("apk.zip.rvb2" in selected)
        assertTrue("data.tar.zst.rvb2" in selected)
        assertFalse("obb.tar.zst.rvb2" in selected)
        assertFalse("media.tar.zst.rvb2" in selected)
    }

    @Test
    fun enrichEntryFromManifest_extractsVersionSizeEncryptionAndParts() {
        val raw = JSONObject().apply {
            put("label", "Signal")
            put("encrypted", true)
            put("app", JSONObject().put("version_name", "7.12.0").put("version_code", 71200L))
            put(
                "parts",
                JSONArray().apply {
                    put(JSONObject().put("part_id", "apk").put("status", "SUCCESS").put("size_bytes", 40_000_000L))
                    put(JSONObject().put("part_id", "data").put("status", "SUCCESS").put("size_bytes", 15_000_000L))
                }
            )
        }.toString()

        val base = CloudAppBackupEntry("d1", "WebDAV", "webdav", "org.thoughtcrime.securesms/2026", packageName = "org.thoughtcrime.securesms")
        val enriched = CloudPathParser.enrichEntryFromManifest(base, raw)
        assertEquals("Signal", enriched.appLabel)
        assertEquals("7.12.0", enriched.versionName)
        assertEquals(71200L, enriched.versionCode)
        assertTrue(enriched.encrypted)
        assertEquals(55_000_000L, enriched.sizeBytes)
        assertEquals(listOf("apk", "data"), enriched.availableParts)
    }

    @Test
    fun defaultCloudRestoreOptions_doNotKeepLocalCopy() {
        val opts = CloudRestoreOptions()
        assertFalse(opts.keepLocalCopy)
        assertTrue(opts.items.isEmpty())
    }

    @Test
    fun findDownloadedManifestDir_locatesNestedSnapshotManifest() {
        val root = tmp.newFolder("stage")
        val nested = File(root, "com.example/20260405_120000").apply { mkdirs() }
        File(nested, "manifest.json").writeText("{}")
        val found = RevBackupRestoreCoordinator.findDownloadedManifestDir(root)
        assertEquals(nested.canonicalPath, found?.canonicalPath)
    }
}
