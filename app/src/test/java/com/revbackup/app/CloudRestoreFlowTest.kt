package com.revbackup.app

import com.revbackup.app.ui.screens.computeGroupedCloudApps
import com.revbackup.app.ui.viewmodel.CloudRestoreFilter
import com.revbackup.app.ui.viewmodel.CloudUiState
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.CloudAppBackupEntry
import com.revbackup.core.model.CloudDeviceFolder
import com.revbackup.core.model.DestinationConfig
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudRestoreFlowTest {

    private val installedApps = listOf(
        AppEntry(
            packageName = "com.spotify.music",
            label = "Spotify",
            versionName = "8.9.0",
            versionCode = 100L,
            apkSizeBytes = 30_000_000L,
            isSystem = false,
            isSplitApk = false,
            isInstalled = true
        ),
        AppEntry(
            packageName = "org.mozilla.firefox",
            label = "Firefox",
            versionName = "130.0",
            versionCode = 200L,
            apkSizeBytes = 90_000_000L,
            isSystem = false,
            isSplitApk = false,
            isInstalled = true
        )
    )

    private val cloudEntries = listOf(
        // Missing (uninstalled) app on old device
        CloudAppBackupEntry(
            destId = "webdav1",
            destName = "Nextcloud",
            destType = "webdav",
            rref = "Galaxy_S24/com.discord/20260401_120000",
            deviceFolder = "Galaxy_S24",
            packageName = "com.discord",
            appLabel = "Discord",
            timestampVersion = "20260401_120000",
            versionName = "250.0",
            versionCode = 2500L,
            sizeBytes = 120_000_000L,
            encrypted = true,
            availableParts = listOf("apk", "data")
        ),
        // Newer version in cloud than installed (150 > 100)
        CloudAppBackupEntry(
            destId = "webdav1",
            destName = "Nextcloud",
            destType = "webdav",
            rref = "Pixel_9_Pro/com.spotify.music/20260402_100000",
            deviceFolder = "Pixel_9_Pro",
            packageName = "com.spotify.music",
            appLabel = "Spotify",
            timestampVersion = "20260402_100000",
            versionName = "8.9.50",
            versionCode = 150L,
            sizeBytes = 40_000_000L
        ),
        // Up to date in cloud (200 == 200)
        CloudAppBackupEntry(
            destId = "tg1",
            destName = "Telegram Cloud",
            destType = "telegram",
            rref = "msg_42",
            deviceFolder = "Pixel_9_Pro",
            packageName = "org.mozilla.firefox",
            appLabel = "Firefox",
            timestampVersion = "20260402_090000",
            versionName = "130.0",
            versionCode = 200L,
            sizeBytes = 95_000_000L
        )
    )

    @Test
    fun computeGroupedCloudApps_filtersMissingAndNewVersionsAndDeviceFolders() {
        val baseState = CloudUiState(
            destinations = listOf(
                DestinationConfig("local", "Device", "local", "/sdcard/RevBackup"),
                DestinationConfig("webdav1", "Nextcloud", "webdav", "https://cloud.example/dav"),
                DestinationConfig("tg1", "Telegram Cloud", "telegram", "-100123")
            ),
            cloudAppBackups = cloudEntries,
            selectedDeviceFolder = CloudDeviceFolder.ALL_DEVICES_ID
        )

        assertEquals(2, baseState.remoteDestinations.size)

        val all = computeGroupedCloudApps(baseState, installedApps, "", emptyMap())
        assertEquals(3, all.size)

        val missing = computeGroupedCloudApps(
            baseState.copy(cloudRestoreFilter = CloudRestoreFilter.MISSING),
            installedApps, "", emptyMap()
        )
        assertEquals(1, missing.size)
        assertEquals("com.discord", missing.first().packageName)
        assertTrue(missing.first().isMissing)

        val newer = computeGroupedCloudApps(
            baseState.copy(cloudRestoreFilter = CloudRestoreFilter.NEW_VERSIONS),
            installedApps, "", emptyMap()
        )
        assertEquals(1, newer.size)
        assertEquals("com.spotify.music", newer.first().packageName)
        assertTrue(newer.first().isNewerInCloud)

        // Device folder switcher isolates old phone backups
        val galaxyOnly = computeGroupedCloudApps(
            baseState.copy(selectedDeviceFolder = "Galaxy_S24"),
            installedApps, "", emptyMap()
        )
        assertEquals(1, galaxyOnly.size)
        assertEquals("com.discord", galaxyOnly.first().packageName)

        // Destination switcher isolates Telegram backups
        val tgOnly = computeGroupedCloudApps(
            baseState.copy(selectedCloudDestId = "tg1"),
            installedApps, "", emptyMap()
        )
        assertEquals(1, tgOnly.size)
        assertEquals("org.mozilla.firefox", tgOnly.first().packageName)
    }
}
