package com.revbackup.core.model

import android.os.Build
import org.json.JSONObject
import java.util.Locale

/**
 * Unified representation of an app backup stored in any connected cloud destination
 * (WebDAV, SAF cloud folder, rclone/Google Drive/S3/SFTP/SMB, or Telegram Cloud).
 */
data class CloudAppBackupEntry(
    val destId: String,
    val destName: String,
    val destType: String,
    val rref: String,
    val deviceFolder: String = "",
    val packageName: String,
    val appLabel: String = "",
    val timestampVersion: String = "",
    val versionName: String = "",
    val versionCode: Long = 0L,
    val sizeBytes: Long = 0L,
    val encrypted: Boolean = false,
    val availableParts: List<String> = emptyList()
) {
    val uniqueKey: String get() = "$destId|$rref"
}

/**
 * Device-folder profile discovered inside one or more connected cloud destinations.
 * Enables switching between "This device" and backups uploaded from another phone/ROM.
 */
data class CloudDeviceFolder(
    val id: String,
    val displayName: String,
    val isCurrentDevice: Boolean = false,
    val backupCount: Int = 0,
    val appCount: Int = 0
) {
    companion object {
        const val ALL_DEVICES_ID = "__ALL__"
        const val LEGACY_ROOT_ID = ""
    }
}

/**
 * User-selected restore options captured upfront BEFORE downloading cloud backups.
 *
 * When [keepLocalCopy] is false (default), each app is downloaded into an isolated
 * staging directory, restored, and deleted immediately before downloading the next app
 * to avoid exhausting device storage during batch restores.
 */
data class CloudRestoreOptions(
    val items: Set<BackupItemType> = emptySet(),
    val passphrase: String = "",
    val keepLocalCopy: Boolean = false,
    val userId: Int = 0,
    val includeSsaid: Boolean = false,
    val includeNetpolicy: Boolean = false,
    val deepSpoof: Boolean = false,
    val allowDowngrade: Boolean = false,
    val inPlaceDowngrade: Boolean = false,
    val includeMagiskDenyList: Boolean = false
)

data class ParsedRemoteAppRef(
    val deviceFolder: String,
    val packageName: String,
    val timestampVersion: String
)

/**
 * Pure helper for parsing remote cloud backup paths across legacy flat (`pkg/inst`) and
 * device-scoped (`device/pkg/inst` or `devices/device/pkg/inst`) layouts, grouping
 * device folders, and resolving selective-part download file lists from `manifest.json`.
 */
object CloudPathParser {
    private val NON_APP_TOP_DIRS = setOf(
        "_special",
        "_folders",
        "_adb",
        "_paths",
        ".paths",
        ".config_exports",
        ".trash",
        "phone_data",
        "folders",
        "adb",
        "special",
        "config_exports"
    )

    private val ALWAYS_FETCH_METADATA_FILES = setOf(
        "manifest.json",
        "meta.json",
        "icon.png",
        "permissions.json",
        "appops.json",
        "ssaid.json",
        "netpolicy.xml",
        "installer.json"
    )

    fun currentDeviceSlug(): String {
        val raw = runCatching {
            val model = Build.MODEL.orEmpty().trim()
            val device = Build.DEVICE.orEmpty().trim()
            model.ifBlank { device }
        }.getOrDefault("")
        return sanitizeFolderSlug(raw).ifBlank { "This_Device" }
    }

    fun sanitizeFolderSlug(raw: String): String =
        raw.trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_', '.')
            .take(48)

    fun formatDeviceFolderLabel(folderId: String, currentSlug: String = currentDeviceSlug()): String = when {
        folderId == CloudDeviceFolder.ALL_DEVICES_ID -> "All devices"
        folderId.isBlank() -> "Default folder"
        folderId.equals(currentSlug, ignoreCase = true) -> "This device (${folderId.replace('_', ' ')})"
        else -> folderId.replace('_', ' ')
    }

    fun isPackageLike(segment: String): Boolean {
        if (segment.isBlank() || segment.startsWith(".") || segment.startsWith("_")) return false
        if (segment.lowercase(Locale.US) in NON_APP_TOP_DIRS) return false
        return segment.contains('.') &&
            !segment.endsWith(".zip", ignoreCase = true) &&
            !segment.endsWith(".tar", ignoreCase = true) &&
            !segment.endsWith(".rvb2", ignoreCase = true) &&
            !segment.endsWith(".json", ignoreCase = true) &&
            segment.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
    }

    /**
     * Parses remote paths supporting:
     * - `com.example.app/20260101_120000` (legacy root)
     * - `Pixel_9_Pro/com.example.app/20260101_120000` (device-scoped)
     * - `devices/Pixel_9_Pro/com.example.app/20260101_120000` (nested devices dir)
     * - `apps/com.example.app/20260101_120000` (unified root subdir)
     * - `Pixel_9_Pro/apps/com.example.app/20260101_120000`
     */
    fun parseRemoteRef(rawRef: String): ParsedRemoteAppRef? {
        val segs = rawRef.trim('/').split('/').filter { it.isNotBlank() }
        if (segs.size < 2) return null
        val firstLower = segs[0].lowercase(Locale.US)
        if (firstLower in NON_APP_TOP_DIRS) return null

        return when {
            // devices/<device>/[apps/]<pkg>/<inst>
            firstLower == "devices" && segs.size >= 4 -> {
                val dev = segs[1]
                val pkgIdx = if (segs[2].equals("apps", ignoreCase = true) && segs.size >= 5) 3 else 2
                val pkg = segs[pkgIdx]
                val inst = segs.getOrNull(pkgIdx + 1) ?: return null
                if (!isPackageLike(pkg)) null else ParsedRemoteAppRef(dev, pkg, inst)
            }
            // apps/<pkg>/<inst>
            firstLower == "apps" && segs.size >= 3 -> {
                val pkg = segs[1]
                val inst = segs[2]
                if (!isPackageLike(pkg)) null else ParsedRemoteAppRef("", pkg, inst)
            }
            // <pkg>/<inst>
            segs.size == 2 -> {
                val pkg = segs[0]
                val inst = segs[1]
                if (!isPackageLike(pkg)) null else ParsedRemoteAppRef("", pkg, inst)
            }
            // <device>/<pkg>/<inst>
            segs.size == 3 -> {
                val dev = segs[0]
                val pkg = segs[1]
                val inst = segs[2]
                if (!isPackageLike(pkg)) null else ParsedRemoteAppRef(dev, pkg, inst)
            }
            // <device>/apps/<pkg>/<inst>
            segs.size >= 4 && segs[1].equals("apps", ignoreCase = true) -> {
                val dev = segs[0]
                val pkg = segs[2]
                val inst = segs[3]
                if (!isPackageLike(pkg)) null else ParsedRemoteAppRef(dev, pkg, inst)
            }
            else -> null
        }
    }

    /**
     * Groups entries into selectable device-folder profiles.
     */
    fun buildDeviceFolders(
        entries: List<CloudAppBackupEntry>,
        currentSlug: String = currentDeviceSlug()
    ): List<CloudDeviceFolder> {
        if (entries.isEmpty()) return emptyList()
        val grouped = entries.groupBy { it.deviceFolder }
        val profiles = grouped.map { (folderId, list) ->
            val isCurrent = folderId.isNotBlank() && folderId.equals(currentSlug, ignoreCase = true)
            CloudDeviceFolder(
                id = folderId,
                displayName = formatDeviceFolderLabel(folderId, currentSlug),
                isCurrentDevice = isCurrent,
                backupCount = list.size,
                appCount = list.map { it.packageName }.distinct().size
            )
        }.sortedWith(
            compareByDescending<CloudDeviceFolder> { it.isCurrentDevice }
                .thenBy { it.id.isBlank() }
                .thenBy { it.displayName.lowercase(Locale.US) }
        )
        return if (profiles.size > 1) {
            listOf(
                CloudDeviceFolder(
                    id = CloudDeviceFolder.ALL_DEVICES_ID,
                    displayName = "All devices",
                    isCurrentDevice = false,
                    backupCount = entries.size,
                    appCount = entries.map { it.packageName }.distinct().size
                )
            ) + profiles
        } else {
            profiles
        }
    }

    /**
     * Given a backup's parsed `manifest.json` and the user's [selectedItems], returns the set of
     * file names inside the remote backup directory that need to be downloaded.
     *
     * Always includes `manifest.json` and lightweight metadata files. If [selectedItems] is empty,
     * includes all archives referenced by the manifest (plus all files in [availableRemoteFiles]).
     */
    fun selectFilesForParts(
        manifestJson: JSONObject,
        selectedItems: Set<BackupItemType>,
        availableRemoteFiles: List<String> = emptyList()
    ): Set<String> {
        val wantedKeys = if (selectedItems.isEmpty()) {
            emptySet()
        } else {
            selectedItems.flatMap { canonicalAliasesForItem(it) }.toSet()
        }
        val required = linkedSetOf<String>()
        required.add("manifest.json")

        // Collect all archive references recorded in UnifiedManifest (`parts`) or legacy (`items` / `archive_file`)
        val manifestParts = mutableListOf<Pair<String, String>>()
        val partsArr = manifestJson.optJSONArray("parts")
        if (partsArr != null) {
            for (i in 0 until partsArr.length()) {
                val p = partsArr.optJSONObject(i) ?: continue
                val pid = p.optString("part_id", p.optString("partId", "")).lowercase(Locale.US)
                val arc = p.optString("archive_file", p.optString("archive", "")).trim()
                if (arc.isNotBlank()) manifestParts.add(pid to arc)
            }
        }
        val itemsArr = manifestJson.optJSONArray("items")
        if (itemsArr != null) {
            for (i in 0 until itemsArr.length()) {
                val itemObj = itemsArr.optJSONObject(i) ?: continue
                val pid = itemObj.optString("type", itemObj.optString("id", "")).lowercase(Locale.US)
                val arc = itemObj.optString("archive_file", itemObj.optString("archive", "")).trim()
                if (arc.isNotBlank()) manifestParts.add(pid to arc)
            }
        }
        val legacyApk = manifestJson.optString("archive_file", "").trim()
        if (legacyApk.isNotBlank()) {
            manifestParts.add("apk" to legacyApk)
        }
        val legacyData = manifestJson.optString("data_archive", "").trim()
        if (legacyData.isNotBlank()) {
            manifestParts.add("data" to legacyData)
        }

        for ((partId, fileName) in manifestParts) {
            if (wantedKeys.isEmpty() || partId.isBlank() || partId in wantedKeys) {
                required.add(fileName)
            }
        }

        // Also match against actual remote directory listing (if known) to pick up metadata & fallback part files
        for (rawFile in availableRemoteFiles) {
            val clean = rawFile.substringAfterLast('/').trim()
            if (clean.isBlank()) continue
            val lower = clean.lowercase(Locale.US)
            if (lower in ALWAYS_FETCH_METADATA_FILES) {
                required.add(clean)
                continue
            }
            if (wantedKeys.isEmpty()) {
                required.add(clean)
                continue
            }
            val inferredKey = inferPartKeyFromFileName(lower)
            if (inferredKey != null && inferredKey in wantedKeys) {
                required.add(clean)
            }
        }

        // Safety fallback: if nothing beyond manifest.json was resolved and APK was wanted (or all), include default apk.zip
        if (required.size == 1 && (wantedKeys.isEmpty() || "apk" in wantedKeys)) {
            val fallbackApk = legacyApk.ifBlank {
                if (manifestJson.optBoolean("encrypted", false)) "apk.zip.rvb2" else "apk.zip"
            }
            required.add(fallbackApk)
        }

        return required
    }

    private fun canonicalAliasesForItem(item: BackupItemType): Set<String> = when (item) {
        BackupItemType.APK -> setOf("apk", "base_apk", "split_apk")
        BackupItemType.DATA -> setOf("data", "data_ce", "app_data")
        BackupItemType.DATA_DE -> setOf("data_de", "de_data", "protected_data")
        BackupItemType.EXTERNAL -> setOf("external", "extdata", "ext_data", "android_data")
        BackupItemType.OBB -> setOf("obb", "expansion")
        BackupItemType.MEDIA -> setOf("media", "android_media")
        BackupItemType.PERMISSIONS -> setOf("permissions", "perms", "appops")
        BackupItemType.PROFILES -> setOf("profiles", "art_profiles")
        BackupItemType.SSAID -> setOf("ssaid", "android_id")
    }

    fun inferPartKeyFromFileName(lowerFileName: String): String? = when {
        lowerFileName.startsWith("apk.") || lowerFileName.endsWith(".apk") -> "apk"
        lowerFileName.startsWith("data_de.") || lowerFileName.startsWith("de_data.") -> "data_de"
        lowerFileName.startsWith("data.") || lowerFileName.startsWith("data_ce.") -> "data"
        lowerFileName.startsWith("external.") || lowerFileName.startsWith("extdata.") || lowerFileName.startsWith("ext_data.") -> "external"
        lowerFileName.startsWith("obb.") || lowerFileName.startsWith("expansion.") -> "obb"
        lowerFileName.startsWith("media.") -> "media"
        lowerFileName.startsWith("perm") || lowerFileName.startsWith("appops") -> "permissions"
        lowerFileName.startsWith("profile") -> "profiles"
        lowerFileName.startsWith("ssaid") -> "ssaid"
        else -> null
    }

    /**
     * Extracts lightweight display metadata from a backup's `manifest.json` if available.
     */
    fun enrichEntryFromManifest(entry: CloudAppBackupEntry, manifestText: String): CloudAppBackupEntry {
        val json = runCatching { JSONObject(manifestText) }.getOrNull() ?: return entry
        val appObj = json.optJSONObject("app")
        val label = json.optString("label", "")
            .ifBlank { json.optString("app_label", "") }
            .ifBlank { entry.appLabel }
        val verName = appObj?.optString("version_name", "")?.ifBlank { "" }
            ?: json.optString("version_name", json.optString("versionName", "")).ifBlank { entry.versionName }
        val verCode = appObj?.optLong("version_code", 0L)?.takeIf { it > 0L }
            ?: json.optLong("version_code", json.optLong("versionCode", entry.versionCode))
        val encrypted = json.optBoolean("encrypted", entry.encrypted)
        var totalSize = json.optLong("total_bytes", json.optLong("size_bytes", 0L))
        val parts = linkedSetOf<String>()
        val partsArr = json.optJSONArray("parts")
        if (partsArr != null) {
            var sumParts = 0L
            for (i in 0 until partsArr.length()) {
                val p = partsArr.optJSONObject(i) ?: continue
                val status = p.optString("status", "SUCCESS")
                if (status.equals("SUCCESS", ignoreCase = true)) {
                    val pid = p.optString("part_id", p.optString("partId", "")).trim()
                    if (pid.isNotBlank()) parts.add(pid)
                    sumParts += p.optLong("size_bytes", p.optLong("sizeBytes", 0L))
                }
            }
            if (totalSize <= 0L && sumParts > 0L) totalSize = sumParts
        }
        val itemsArr = json.optJSONArray("items")
        if (itemsArr != null) {
            for (i in 0 until itemsArr.length()) {
                val itemObj = itemsArr.optJSONObject(i)
                if (itemObj != null) {
                    val pid = itemObj.optString("type", itemObj.optString("id", "")).trim()
                    if (pid.isNotBlank()) parts.add(pid)
                } else {
                    val s = itemsArr.optString(i, "").trim()
                    if (s.isNotBlank()) parts.add(s)
                }
            }
        }
        if (parts.isEmpty() && json.optString("archive_file", "").isNotBlank()) {
            parts.add("apk")
        }
        return entry.copy(
            appLabel = label,
            versionName = verName,
            versionCode = verCode,
            sizeBytes = if (totalSize > 0L) totalSize else entry.sizeBytes,
            encrypted = encrypted,
            availableParts = if (parts.isNotEmpty()) parts.toList() else entry.availableParts
        )
    }
}
