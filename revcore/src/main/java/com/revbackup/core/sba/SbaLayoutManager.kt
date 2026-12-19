package com.revbackup.core.sba

import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.RunStatus
import com.revbackup.core.store.UnifiedAppMeta
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Exact Swift Backup v5.1.1 on-disk layout & LocalMetadata model:
 * - Directory: <backupRoot>/<pkg>/<yyyyMMdd-HHmmss-XX>/ where XX = 2 distinct random uppercase letters.
 * - Part filenames: <pkg>.<part> (app, splits, libs, dat, extdat, exp, med, extra).
 * - `<pkg>.app` is a RAW APK file (starts with `PK\x03\x04`).
 * - Metadata stored in our own `metadata.json` (never reads Swift's encrypted `<pkg>.xml`/`<pkg>.extra`).
 * - Metadata rejected if > 100 KiB.
 * - Valid backup iff metadata exists AND at least one of app/dat/extdat/exp/med exists.
 * - Delete libs/splits archives when newer APK has none.
 */
data class SbaPermissionState(
    val id: String,
    val granted: Boolean,
    val flags: Int = 0
)

data class SbaPartMetadata(
    val backupDate: Long,
    val backupSize: Long,
    val sizeMirrored: Long = 0L,
    val requiredMinAppVersion: Long = 0L,
    val isEncrypted: Boolean = false,
    val encryptionMethod: Int = SbaContainerFormat.ENC_NONE,
    val passwordHash: String = ""
)

data class SbaAppOpState(
    val op: String,
    val mode: String
)

data class LocalMetadata(
    val packageName: String,
    val name: String,
    val versionCode: Long,
    val versionName: String,
    val installerPackage: String = "",
    val userId: Int = 0,
    val ssaid: String = "",
    val permissions: List<SbaPermissionState> = emptyList(),
    val appOps: List<SbaAppOpState> = emptyList(),
    val uidAppOps: List<SbaAppOpState> = emptyList(),
    val batteryWhitelisted: Boolean = false,
    val notificationAllowed: Boolean? = null,
    val notificationPolicyXml: String = "",
    val appEnabledState: Int = 0,
    val accessibilityComponents: List<String> = emptyList(),
    val notificationAccessComponents: List<String> = emptyList(),
    val isProtected: Boolean = false,
    val note: String = "",
    val dateBackup: Long = System.currentTimeMillis(),
    val dateBackupUpdated: Long = dateBackup,
    val parts: Map<String, SbaPartMetadata> = emptyMap()
) {
    private fun buildJsonObject(includeNotifXml: Boolean): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("name", name)
        put("versionCode", versionCode)
        put("versionName", versionName)
        put("installerPackage", installerPackage)
        put("userId", userId)
        put("ssaid", ssaid)
        put("protected", isProtected)
        put("note", note)
        put("dateBackup", dateBackup)
        put("dateBackupUpdated", dateBackupUpdated)
        put("batteryWhitelisted", batteryWhitelisted)
        if (notificationAllowed != null) put("notificationAllowed", notificationAllowed)
        if (includeNotifXml && notificationPolicyXml.isNotBlank()) {
            put("notificationPolicyXml", notificationPolicyXml)
        }
        put("appEnabledState", appEnabledState)
        put("permissions", JSONArray().apply {
            permissions.forEach { p ->
                put(JSONObject().apply {
                    put("id", p.id)
                    put("granted", p.granted)
                    put("flags", p.flags)
                })
            }
        })
        if (appOps.isNotEmpty()) {
            put("appOps", JSONArray().apply {
                appOps.forEach { ao ->
                    put(JSONObject().apply {
                        put("op", ao.op)
                        put("mode", ao.mode)
                    })
                }
            })
        }
        if (uidAppOps.isNotEmpty()) {
            put("uidAppOps", JSONArray().apply {
                uidAppOps.forEach { ao ->
                    put(JSONObject().apply {
                        put("op", ao.op)
                        put("mode", ao.mode)
                    })
                }
            })
        }
        put("accessibilityComponents", JSONArray(accessibilityComponents))
        put("notificationAccessComponents", JSONArray(notificationAccessComponents))
        put("parts", JSONObject().apply {
            parts.forEach { (code, pm) ->
                put(code, JSONObject().apply {
                    put("backupDate", pm.backupDate)
                    put("backupSize", pm.backupSize)
                    put("sizeMirrored", pm.sizeMirrored)
                    put("requiredMinAppVersion", pm.requiredMinAppVersion)
                    put("isEncrypted", pm.isEncrypted)
                    put("encryptionMethod", pm.encryptionMethod)
                    put("passwordHash", pm.passwordHash)
                })
            }
        })
    }

    fun toJsonBytes(): ByteArray {
        var bytes = buildJsonObject(includeNotifXml = true).toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > SbaContainerFormat.MAX_LOCAL_METADATA_BYTES && notificationPolicyXml.isNotBlank()) {
            bytes = buildJsonObject(includeNotifXml = false).toString().toByteArray(Charsets.UTF_8)
        }
        require(bytes.size <= SbaContainerFormat.MAX_LOCAL_METADATA_BYTES) {
            "LocalMetadata exceeds 100 KiB limit (${bytes.size} bytes)"
        }
        return bytes
    }

    companion object {
        fun parse(bytes: ByteArray): LocalMetadata {
            require(bytes.size <= SbaContainerFormat.MAX_LOCAL_METADATA_BYTES) {
                "LocalMetadata exceeds 100 KiB limit (${bytes.size} bytes)"
            }
            val obj = JSONObject(String(bytes, Charsets.UTF_8))
            val perms = buildList {
                val arr = obj.optJSONArray("permissions")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(SbaPermissionState(o.optString("id"), o.optBoolean("granted"), o.optInt("flags")))
                    }
                }
            }
            fun readAppOps(key: String): List<SbaAppOpState> = buildList {
                val arr = obj.optJSONArray(key) ?: return@buildList
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val op = o.optString("op")
                    val mode = o.optString("mode")
                    if (op.isNotBlank() && mode.isNotBlank()) add(SbaAppOpState(op, mode))
                }
            }
            val acc = buildList {
                val arr = obj.optJSONArray("accessibilityComponents")
                if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
            }
            val notif = buildList {
                val arr = obj.optJSONArray("notificationAccessComponents")
                if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
            }
            val parts = linkedMapOf<String, SbaPartMetadata>()
            val po = obj.optJSONObject("parts")
            if (po != null) {
                val keys = po.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = po.optJSONObject(k) ?: continue
                    parts[k] = SbaPartMetadata(
                        backupDate = v.optLong("backupDate"),
                        backupSize = v.optLong("backupSize"),
                        sizeMirrored = v.optLong("sizeMirrored"),
                        requiredMinAppVersion = v.optLong("requiredMinAppVersion"),
                        isEncrypted = v.optBoolean("isEncrypted"),
                        encryptionMethod = v.optInt("encryptionMethod", SbaContainerFormat.ENC_NONE),
                        passwordHash = v.optString("passwordHash")
                    )
                }
            }
            return LocalMetadata(
                packageName = obj.optString("packageName"),
                name = obj.optString("name"),
                versionCode = obj.optLong("versionCode"),
                versionName = obj.optString("versionName"),
                installerPackage = obj.optString("installerPackage"),
                userId = obj.optInt("userId", 0),
                ssaid = obj.optString("ssaid"),
                permissions = perms,
                appOps = readAppOps("appOps"),
                uidAppOps = readAppOps("uidAppOps"),
                batteryWhitelisted = obj.optBoolean("batteryWhitelisted", false),
                notificationAllowed = if (obj.has("notificationAllowed")) obj.optBoolean("notificationAllowed") else null,
                notificationPolicyXml = obj.optString("notificationPolicyXml", ""),
                appEnabledState = obj.optInt("appEnabledState", 0),
                accessibilityComponents = acc,
                notificationAccessComponents = notif,
                isProtected = obj.optBoolean("protected"),
                note = obj.optString("note"),
                dateBackup = obj.optLong("dateBackup"),
                dateBackupUpdated = obj.optLong("dateBackupUpdated", obj.optLong("dateBackup")),
                parts = parts
            )
        }
    }
}

object SbaLayoutManager {
    const val METADATA_FILE_NAME = "metadata.json"
    private val rng = SecureRandom()
    val BACKUP_DIR_REGEX = Regex("""^\d{8}-\d{6}-([A-Z])([A-Z])$""")

    fun generateBackupFolderName(timestampMs: Long = System.currentTimeMillis()): String {
        val sdf = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val first = ('A'.code + rng.nextInt(26)).toChar()
        var second = ('A'.code + rng.nextInt(26)).toChar()
        while (second == first) {
            second = ('A'.code + rng.nextInt(26)).toChar()
        }
        return "${sdf.format(Date(timestampMs))}-$first$second"
    }

    fun isValidBackupFolderName(name: String): Boolean {
        val match = BACKUP_DIR_REGEX.matchEntire(name) ?: return false
        return match.groupValues[1] != match.groupValues[2]
    }

    fun allocateBackupDir(backupRoot: File, packageName: String, timestampMs: Long = System.currentTimeMillis()): File {
        val pkgDir = File(backupRoot, packageName).apply { mkdirs() }
        repeat(64) {
            val candidate = File(pkgDir, generateBackupFolderName(timestampMs))
            if (!candidate.exists() && candidate.mkdirs()) return candidate
        }
        error("Failed to allocate unique backup folder for $packageName")
    }

    fun tempSiblingFile(target: File): File =
        File(target.parentFile ?: File("."), ".${target.name}.root-${System.nanoTime()}")

    private fun inferPackageName(backupDir: File): String {
        val metaFile = File(backupDir, METADATA_FILE_NAME)
        if (metaFile.isFile && metaFile.length() in 1L..SbaContainerFormat.MAX_LOCAL_METADATA_BYTES) {
            val pkg = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)).optString("packageName") }
                .getOrDefault("")
            if (pkg.isNotBlank()) return pkg
        }
        return backupDir.parentFile?.name.orEmpty()
    }

    /**
     * Valid iff metadata file exists AND <= 100 KiB AND at least one of
     * app/dat/extdat/exp/med part files exists in the backup directory.
     */
    fun isValidBackupDir(backupDir: File): Boolean {
        if (!backupDir.isDirectory) return false
        val metaFile = File(backupDir, METADATA_FILE_NAME)
        if (!metaFile.isFile || metaFile.length() <= 0L || metaFile.length() > SbaContainerFormat.MAX_LOCAL_METADATA_BYTES) {
            return false
        }
        return SbaContainerFormat.VALID_PRIMARY_PARTS.any { code ->
            findPartFile(backupDir, code) != null
        }
    }

    /**
     * If a run ends without committed metadata or valid primary parts, delete the entire backup dir.
     */
    fun cleanupIfInvalid(backupDir: File): Boolean {
        if (!isValidBackupDir(backupDir)) {
            backupDir.deleteRecursively()
            return true
        }
        return false
    }

    /**
     * Delete stale `<pkg>.libs` / `<pkg>.splits` (and bare fallback) archives when the newer APK has none.
     */
    fun pruneStaleApkSidecars(
        backupDir: File,
        hasSplits: Boolean,
        hasLibs: Boolean,
        packageName: String = inferPackageName(backupDir)
    ) {
        if (!hasSplits) {
            if (packageName.isNotBlank()) {
                File(backupDir, SbaContainerFormat.partFileName(packageName, SbaContainerFormat.PART_SPLITS)).delete()
            }
            File(backupDir, SbaContainerFormat.PART_SPLITS).delete()
            File(backupDir, "${SbaContainerFormat.PART_SPLITS}.sba").delete()
        }
        if (!hasLibs) {
            if (packageName.isNotBlank()) {
                File(backupDir, SbaContainerFormat.partFileName(packageName, SbaContainerFormat.PART_LIBS)).delete()
            }
            File(backupDir, SbaContainerFormat.PART_LIBS).delete()
            File(backupDir, "${SbaContainerFormat.PART_LIBS}.sba").delete()
        }
    }

    fun writeMetadataAtomic(backupDir: File, metadata: LocalMetadata): File {
        val bytes = metadata.toJsonBytes()
        backupDir.mkdirs()
        val dest = File(backupDir, METADATA_FILE_NAME)
        val tmp = tempSiblingFile(dest)
        var ok = false
        try {
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            ok = true
            return dest
        } finally {
            if (!ok) tmp.delete()
        }
    }

    fun readMetadata(backupDir: File): LocalMetadata {
        val metaFile = File(backupDir, METADATA_FILE_NAME)
        require(metaFile.isFile) { "Missing $METADATA_FILE_NAME" }
        require(metaFile.length() <= SbaContainerFormat.MAX_LOCAL_METADATA_BYTES) {
            "LocalMetadata exceeds 100 KiB limit (${metaFile.length()} bytes)"
        }
        return LocalMetadata.parse(metaFile.readBytes())
    }

    private val nativeFallbackLogged = AtomicBoolean(false)

    /**
     * Logs the JVM fallback message strictly once per process.
     */
    fun logNativeFallbackOnce(logger: (String) -> Unit) {
        if (nativeFallbackLogged.compareAndSet(false, true)) {
            logger("Native librevbackup_native.so unavailable; falling back to legacy JVM backup/restore engine")
        }
    }

    fun resetNativeFallbackLogForTests() {
        nativeFallbackLogged.set(false)
    }

    /**
     * Returns true if [file] begins with the 4-byte SBA1/SBA2 container magic (`SBA1`).
     */
    fun hasSbaMagic(file: File): Boolean = hasMagic(file, SbaContainerFormat.MAGIC_FILE_BYTES)

    /**
     * Returns true if [file] begins with the 4-byte ZIP/APK magic (`PK\x03\x04`).
     */
    fun hasApkZipMagic(file: File): Boolean = hasMagic(file, SbaContainerFormat.APK_ZIP_MAGIC_BYTES)

    private fun hasMagic(file: File, expected: ByteArray): Boolean {
        if (!file.isFile || file.length() < expected.size.toLong()) return false
        return runCatching {
            val magic = ByteArray(expected.size)
            FileInputStream(file).use { fis ->
                if (fis.read(magic) != expected.size) return@use false
                magic.contentEquals(expected)
            }
        }.getOrDefault(false)
    }

    /**
     * Looks up `<pkg>.<partCode>` first (Swift Backup v5.1.1 sample naming), then falls back to
     * bare `<partCode>` / `<partCode>.sba`.
     */
    fun findPartFile(backupDir: File, partCode: String, packageName: String = inferPackageName(backupDir)): File? {
        if (packageName.isNotBlank()) {
            val named = File(backupDir, SbaContainerFormat.partFileName(packageName, partCode))
            if (named.isFile && named.length() > 0L) return named
        }
        val bare = File(backupDir, partCode)
        if (bare.isFile && bare.length() > 0L) return bare
        val withExt = File(backupDir, "$partCode.sba")
        if (withExt.isFile && withExt.length() > 0L) return withExt
        // Last resort: match any `*.<partCode>` file inside backupDir
        if (partCode != SbaContainerFormat.PART_EXTRA) {
            val suffix = ".$partCode"
            val matched = backupDir.listFiles()?.firstOrNull { f ->
                f.isFile && f.length() > 0L && f.name.endsWith(suffix) && !f.name.startsWith(".")
            }
            if (matched != null) return matched
        }
        return null
    }

    /**
     * Swift Backup v5.1.1 parity: when the chosen backup directory has no APK part, locate the newest
     * sibling backup of [packageName] across [backupRoots] that contains a valid APK (`<pkg>.app` or legacy `apk.zip`).
     */
    fun findFallbackApkBackupDir(
        backupRoots: List<File>,
        packageName: String,
        chosenDir: File
    ): File? {
        if (packageName.isBlank()) return null
        val chosenCanon = runCatching { chosenDir.canonicalPath }.getOrDefault(chosenDir.absolutePath)
        val candidates = mutableListOf<Pair<Long, File>>()
        val dirsToScan = buildList {
            chosenDir.parentFile?.takeIf { it.isDirectory }?.let { add(it) }
            for (root in backupRoots) {
                File(root, packageName).takeIf { it.isDirectory }?.let { add(it) }
                File(root, "apps/$packageName").takeIf { it.isDirectory }?.let { add(it) }
            }
        }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

        for (pkgParent in dirsToScan) {
            for (snap in pkgParent.listFiles().orEmpty()) {
                if (!snap.isDirectory || snap.name.startsWith(".")) continue
                if (File(snap, ".pending_backup").exists()) continue
                val canon = runCatching { snap.canonicalPath }.getOrDefault(snap.absolutePath)
                if (canon == chosenCanon) continue
                if (isSbaBackupDir(snap) && !isLegacyBackupDir(snap)) {
                    if (findPartFile(snap, SbaContainerFormat.PART_APP, packageName) != null) {
                        val ts = runCatching { readMetadata(snap).dateBackupUpdated }.getOrDefault(snap.lastModified())
                        candidates.add(ts to snap)
                    }
                } else if (isLegacyBackupDir(snap)) {
                    val hasLegacyApk = File(snap, "apk.zip").isFile ||
                        snap.listFiles()?.any { f -> f.isFile && (f.name == "apk.zip" || f.name.startsWith("apk.zip.")) } == true
                    if (hasLegacyApk) {
                        candidates.add(snap.lastModified() to snap)
                    }
                }
            }
        }
        return candidates.maxByOrNull { it.first }?.second
    }

    fun isLegacyBackupDir(backupDir: File): Boolean =
        backupDir.isDirectory && File(backupDir, "manifest.json").isFile

    /**
     * Detects an SBA1/SBA2 layout backup directory by checking for `metadata.json`
     * (with at least one valid part file) OR any part file with `SBA1` magic.
     */
    fun isSbaBackupDir(backupDir: File): Boolean {
        if (!backupDir.isDirectory) return false
        val pkg = inferPackageName(backupDir)
        val hasMeta = File(backupDir, METADATA_FILE_NAME).isFile
        if (hasMeta) {
            return SbaContainerFormat.VALID_PRIMARY_PARTS.any { code ->
                findPartFile(backupDir, code, pkg) != null
            } || SbaContainerFormat.ALL_PART_CODES.any { code ->
                findPartFile(backupDir, code, pkg)?.let { hasSbaMagic(it) } == true
            }
        }
        return !isLegacyBackupDir(backupDir) && SbaContainerFormat.ALL_PART_CODES.any { code ->
            findPartFile(backupDir, code, pkg)?.let { hasSbaMagic(it) } == true
        }
    }

    fun mapSbaPartToLegacyId(partCode: String): String = when (partCode) {
        SbaContainerFormat.PART_APP -> "apk"
        SbaContainerFormat.PART_SPLITS -> "splits"
        SbaContainerFormat.PART_LIBS -> "libs"
        SbaContainerFormat.PART_DAT -> "data"
        SbaContainerFormat.PART_EXTDAT -> "external"
        SbaContainerFormat.PART_EXP -> "obb"
        SbaContainerFormat.PART_MED -> "media"
        SbaContainerFormat.PART_EXTRA -> "profiles"
        else -> partCode
    }

    fun toUnifiedManifest(metadata: LocalMetadata, backupDir: File): UnifiedManifest {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val pkg = metadata.packageName.ifBlank { backupDir.parentFile?.name.orEmpty() }
        val createdMs = if (metadata.dateBackupUpdated > 0L) metadata.dateBackupUpdated else metadata.dateBackup
        val parts = mutableListOf<UnifiedBackupPart>()
        var totalSize = 0L
        var anyEncrypted = false
        for ((code, pm) in metadata.parts) {
            val file = findPartFile(backupDir, code, pkg)
            val actualSize = file?.length() ?: pm.backupSize
            totalSize += actualSize
            if (pm.isEncrypted) anyEncrypted = true
            parts.add(
                UnifiedBackupPart(
                    partId = mapSbaPartToLegacyId(code),
                    archiveFile = file?.name ?: SbaContainerFormat.partFileName(pkg, code),
                    sha256 = "",
                    sizeBytes = actualSize,
                    status = if (file != null) PartStatus.SUCCESS else PartStatus.SKIPPED
                )
            )
        }
        if (parts.isEmpty()) {
            for (code in SbaContainerFormat.ALL_PART_CODES) {
                val file = findPartFile(backupDir, code, pkg) ?: continue
                totalSize += file.length()
                parts.add(
                    UnifiedBackupPart(
                        partId = mapSbaPartToLegacyId(code),
                        archiveFile = file.name,
                        sha256 = "",
                        sizeBytes = file.length(),
                        status = PartStatus.SUCCESS
                    )
                )
            }
        }
        val isLocked = metadata.isProtected || File(backupDir, ".protectedBackup").exists() || File(backupDir, ".locked").exists()
        val isPinned = File(backupDir, ".pinned").exists()
        return UnifiedManifest(
            backupId = backupDir.name,
            ref = backupDir.absolutePath,
            kind = BackupKind.APP,
            scopeId = pkg,
            title = metadata.name.ifBlank { pkg },
            createdAt = sdf.format(Date(createdMs)),
            createdAtMs = createdMs,
            mode = "sba2",
            compression = "zstd",
            encrypted = anyEncrypted,
            locked = isLocked,
            pinned = isPinned,
            verified = true,
            sizeBytes = totalSize,
            dest = "local",
            userId = metadata.userId,
            runStatus = RunStatus.SUCCESS,
            parts = parts,
            note = metadata.note,
            appMeta = UnifiedAppMeta(
                packageName = pkg,
                versionName = metadata.versionName,
                versionCode = metadata.versionCode,
                installerPackage = metadata.installerPackage,
                isSplitApk = findPartFile(backupDir, SbaContainerFormat.PART_SPLITS, pkg) != null,
                grantedPermissions = metadata.permissions.filter { it.granted }.map { it.id },
                deniedPermissions = metadata.permissions.filter { !it.granted }.map { it.id },
                requestedPermissionsCount = metadata.permissions.size,
                hasSsaid = metadata.ssaid.isNotBlank(),
                hasAccessibilityService = metadata.accessibilityComponents.isNotEmpty(),
                hasNotificationListener = metadata.notificationAccessComponents.isNotEmpty()
            )
        )
    }
}
