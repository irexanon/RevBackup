package com.revbackup.core.store

import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.model.AdbBackupRecord
import com.revbackup.core.model.BackupDetailInfo
import com.revbackup.core.model.BackupDetailItemInfo
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.model.PathBackupRecord
import com.revbackup.core.model.SpecialBackupRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class BackupKind(val wireName: String, val rootSubdir: String) {
    APP("APP", "apps"),
    PHONE_DATA("PHONE_DATA", "phone_data"),
    FOLDER("FOLDER", "folders"),
    ADB("ADB", "adb");

    companion object {
        fun fromWire(value: String?): BackupKind? =
            entries.firstOrNull { it.wireName.equals(value?.trim(), ignoreCase = true) }
    }
}

enum class FolderBackupType(val wireName: String) {
    BASE("BASE"),
    INCREMENTAL("INCREMENTAL");

    companion object {
        fun fromWire(value: String?): FolderBackupType =
            if (value.equals("INCREMENTAL", ignoreCase = true) || value.equals("IncrementalBackup", ignoreCase = true)) {
                INCREMENTAL
            } else {
                BASE
            }
    }
}

enum class PartStatus(val wireName: String) {
    SUCCESS("SUCCESS"),
    SKIPPED("SKIPPED"),
    FAILED("FAILED");

    companion object {
        fun fromWire(value: String?): PartStatus = when (value?.trim()?.uppercase(Locale.US)) {
            "SKIPPED", "UNAVAILABLE" -> SKIPPED
            "FAILED" -> FAILED
            else -> SUCCESS
        }
    }
}

enum class RunStatus(val wireName: String) {
    SUCCESS("SUCCESS"),
    COMPLETED_WITH_ISSUES("COMPLETED_WITH_ISSUES"),
    FAILED("FAILED");

    companion object {
        fun fromWire(value: String?): RunStatus = when (value?.trim()?.uppercase(Locale.US)) {
            "COMPLETED_WITH_ISSUES", "PARTIAL" -> COMPLETED_WITH_ISSUES
            "FAILED" -> FAILED
            else -> SUCCESS
        }
    }
}

sealed interface BackupRetentionStrategy {
    data object Single : BackupRetentionStrategy
    data class Conditional(val maxNumOfBackups: Int) : BackupRetentionStrategy
    data class Dated(val maxAgeDays: Int) : BackupRetentionStrategy
}

data class UnifiedBackupPart(
    val partId: String,
    val archiveFile: String = "",
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    val status: PartStatus = PartStatus.SUCCESS,
    val errorCode: String = "",
    val errorMessage: String = "",
    val durationMs: Long = 0L,
    val snapshotId: String = "",
    val snapshotRepo: String = "",
    val mirrorDir: String = "",
    val sourcePath: String = ""
) {
    val hasIssue: Boolean
        get() = status == PartStatus.FAILED ||
            (status == PartStatus.SKIPPED && errorCode in ISSUE_SKIP_CODES)

    companion object {
        val ISSUE_SKIP_CODES = setOf(
            "ERR_UNAVAILABLE",
            "ERR_MODE_UNAVAILABLE",
            "ERR_UNREADABLE",
            "ERR_PART_SIZE_LIMIT"
        )
    }
}

data class UnifiedAppMeta(
    val packageName: String,
    val versionName: String = "",
    val versionCode: Long = 0L,
    val installerPackage: String = "",
    val isSplitApk: Boolean = false,
    val splitCount: Int = 0,
    val sharedLibs: List<String> = emptyList(),
    val deviceSdk: Int = 0,
    val deviceAbi: String = "",
    val deviceRoot: String = "",
    val grantedPermissions: List<String> = emptyList(),
    val deniedPermissions: List<String> = emptyList(),
    val requestedPermissionsCount: Int = 0,
    val appopsCount: Int = 0,
    val hasSsaid: Boolean = false,
    val hasNotificationPolicyXml: Boolean = false,
    val hasAccessibilityService: Boolean = false,
    val hasNotificationListener: Boolean = false
)

data class UnifiedPhoneDataMeta(
    val categories: List<String> = emptyList(),
    val portableJson: Boolean = true,
    val summary: String = ""
)

data class UnifiedFolderMeta(
    val folderId: String,
    val displayName: String,
    val sourcePath: String,
    val safTreeUri: String = "",
    val backupType: FolderBackupType = FolderBackupType.BASE,
    val parentBackupId: String = "",
    val baseBackupId: String = "",
    val baseRef: String = "",
    val parentRef: String = "",
    val changedCount: Int = 0,
    val addedCount: Int = 0,
    val modifiedCount: Int = 0,
    val unchangedSkipped: Int = 0,
    val filesAdded: List<String> = emptyList(),
    val filesModified: List<String> = emptyList(),
    val deletedPaths: List<String> = emptyList(),
    val directoriesDeleted: List<String> = emptyList(),
    val includeHidden: Boolean = false,
    val skipCache: Boolean = true,
    val preserveTimestamps: Boolean = true,
    val engine: String = "revcore-path"
)

data class FolderItemSetup(
    val folderId: String,
    val displayName: String,
    val sourcePath: String,
    val safTreeUri: String = "",
    val setupCreationTimeMs: Long = System.currentTimeMillis(),
    val latestBackupAt: String = "",
    val backupCount: Int = 0,
    val latestRef: String = ""
)

data class UnifiedManifest(
    val schemaVersion: Int = SCHEMA_VERSION,
    val backupId: String,
    val ref: String,
    val kind: BackupKind,
    val scopeId: String,
    val title: String,
    val createdAt: String,
    val createdAtMs: Long,
    val mode: String = "full",
    val compression: String = "zstd",
    val encrypted: Boolean = false,
    val locked: Boolean = false,
    val pinned: Boolean = false,
    val verified: Boolean = true,
    val sizeBytes: Long = 0L,
    val dest: String = "local",
    val userId: Int = 0,
    val runStatus: RunStatus = RunStatus.SUCCESS,
    val parts: List<UnifiedBackupPart> = emptyList(),
    val timingSpans: Map<String, Long> = emptyMap(),
    val note: String = "",
    val tags: List<String> = emptyList(),
    val appMeta: UnifiedAppMeta? = null,
    val phoneDataMeta: UnifiedPhoneDataMeta? = null,
    val folderMeta: UnifiedFolderMeta? = null,
    val adbPaths: List<String> = emptyList()
) {
    val succeededPartIds: List<String>
        get() = parts.filter { it.status == PartStatus.SUCCESS }.map { it.partId }

    val failedParts: List<UnifiedBackupPart>
        get() = parts.filter { it.status == PartStatus.FAILED }

    fun toPartOutcomes(): List<PartOutcome> = parts.map { p ->
        PartOutcome(
            partId = p.partId,
            label = p.partId.replace('_', ' ').replaceFirstChar { it.uppercase() },
            status = when (p.status) {
                PartStatus.SUCCESS -> PartOutcomeStatus.SUCCESS
                PartStatus.SKIPPED -> PartOutcomeStatus.SKIPPED
                PartStatus.FAILED -> PartOutcomeStatus.FAILED
            },
            bytesProcessed = p.sizeBytes,
            durationMs = p.durationMs,
            errorCode = p.errorCode,
            errorMessage = p.errorMessage
        )
    }

    fun toOperationRunStatus(): OperationRunStatus = when {
        runStatus == RunStatus.FAILED -> OperationRunStatus.FAILED
        runStatus == RunStatus.COMPLETED_WITH_ISSUES || parts.any { it.hasIssue } -> {
            if (parts.none { it.status == PartStatus.SUCCESS } && parts.any { it.status == PartStatus.FAILED }) {
                OperationRunStatus.FAILED
            } else {
                OperationRunStatus.COMPLETED_WITH_ISSUES
            }
        }
        else -> OperationRunStatus.SUCCESS
    }

    fun toBackupRecord(): BackupRecord {
        val pkg = appMeta?.packageName ?: scopeId
        val itemNames = parts
            .filter { it.status == PartStatus.SUCCESS }
            .map { it.partId }
            .ifEmpty { listOf("apk") }
        return BackupRecord(
            ref = ref,
            packageName = pkg,
            label = title.ifBlank { pkg },
            versionName = appMeta?.versionName.orEmpty(),
            versionCode = appMeta?.versionCode ?: 0L,
            createdAt = createdAt,
            mode = mode,
            compression = compression,
            sizeBytes = sizeBytes,
            note = note,
            tags = tags,
            encrypted = encrypted,
            locked = locked,
            verified = verified,
            items = itemNames,
            pinned = pinned,
            dest = dest,
            userId = userId,
            runStatus = toOperationRunStatus(),
            partResults = toPartOutcomes(),
            timingSpans = timingSpans
        )
    }

    fun toSpecialBackupRecord(): SpecialBackupRecord = SpecialBackupRecord(
        ref = ref,
        createdAt = createdAt,
        categories = phoneDataMeta?.categories
            ?: parts.filter { it.status == PartStatus.SUCCESS }.map { it.partId },
        encrypted = encrypted,
        portableJson = phoneDataMeta?.portableJson ?: true,
        sizeBytes = sizeBytes,
        runStatus = toOperationRunStatus(),
        partResults = toPartOutcomes(),
        timingSpans = timingSpans
    )

    fun toPathBackupRecord(): PathBackupRecord = PathBackupRecord(
        ref = ref,
        sourcePath = folderMeta?.sourcePath?.ifBlank { title } ?: title,
        createdAt = createdAt,
        sizeBytes = sizeBytes,
        encrypted = encrypted,
        compression = compression,
        runStatus = toOperationRunStatus(),
        partResults = toPartOutcomes(),
        timingSpans = timingSpans,
        mode = when (folderMeta?.backupType) {
            FolderBackupType.INCREMENTAL -> "incremental"
            FolderBackupType.BASE -> if (mode.equals("full", ignoreCase = true) || mode.equals("base", ignoreCase = true)) "base" else mode
            else -> mode
        },
        chainId = folderMeta?.baseBackupId?.ifBlank { folderMeta.baseRef }.orEmpty()
    )

    fun toAdbBackupRecord(): AdbBackupRecord = AdbBackupRecord(
        ref = ref,
        createdAt = createdAt,
        mode = mode,
        paths = adbPaths,
        encrypted = encrypted,
        sizeBytes = sizeBytes
    )

    fun toBackupDetailInfo(unlocked: Boolean = true): BackupDetailInfo {
        val items = parts.map { p ->
            BackupDetailItemInfo(
                type = p.partId,
                archive = p.archiveFile,
                sha256 = p.sha256,
                sizeBytes = p.sizeBytes
            )
        }
        return BackupDetailInfo(
            ref = ref,
            createdAt = createdAt,
            mode = mode,
            userId = userId,
            sizeBytes = sizeBytes,
            packageName = appMeta?.packageName ?: scopeId,
            label = title.ifBlank { scopeId },
            versionName = appMeta?.versionName.orEmpty(),
            versionCode = appMeta?.versionCode ?: 0L,
            deviceSdk = appMeta?.deviceSdk ?: 0,
            deviceAbi = appMeta?.deviceAbi.orEmpty(),
            deviceRoot = appMeta?.deviceRoot.orEmpty(),
            items = items,
            runtimePermsCount = appMeta?.requestedPermissionsCount ?: 0,
            grantedPermsCount = appMeta?.grantedPermissions?.size ?: 0,
            appopsCount = appMeta?.appopsCount ?: 0,
            hasSsaid = appMeta?.hasSsaid == true,
            encrypted = encrypted,
            locked = locked,
            unlocked = unlocked,
            hasAccessibilityService = appMeta?.hasAccessibilityService == true,
            hasNotificationListener = appMeta?.hasNotificationListener == true,
            hasNotificationPolicyXml = appMeta?.hasNotificationPolicyXml == true,
            sharedLibs = appMeta?.sharedLibs.orEmpty()
        )
    }

    companion object {
        const val SCHEMA_VERSION = 3
    }
}

object UnifiedManifestCodec {

    private val isoUtcFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

    fun parseIsoToMs(iso: String): Long = runCatching {
        if (iso.isBlank()) 0L else isoUtcFormat.parse(iso)?.time ?: 0L
    }.getOrDefault(0L)

    fun formatMsToIso(ms: Long): String = isoUtcFormat.format(Date(ms))

    fun toJson(manifest: UnifiedManifest): JSONObject {
        val partsArr = JSONArray()
        manifest.parts.forEach { p ->
            partsArr.put(JSONObject().apply {
                put("part_id", p.partId)
                put("type", p.partId)
                put("archive", p.archiveFile)
                put("archive_file", p.archiveFile)
                put("sha256", p.sha256)
                put("size", p.sizeBytes)
                put("size_bytes", p.sizeBytes)
                put("status", p.status.wireName)
                if (p.errorCode.isNotBlank()) put("error_code", p.errorCode)
                if (p.errorMessage.isNotBlank()) put("error_message", p.errorMessage)
                if (p.durationMs > 0L) put("duration_ms", p.durationMs)
                if (p.snapshotId.isNotBlank()) put("snapshot_id", p.snapshotId)
                if (p.snapshotRepo.isNotBlank()) put("snapshot_repo", p.snapshotRepo)
                if (p.mirrorDir.isNotBlank()) put("mirror_dir", p.mirrorDir)
                if (p.sourcePath.isNotBlank()) put("source_path", p.sourcePath)
            })
        }

        val primaryPart = manifest.parts.firstOrNull { it.archiveFile.isNotBlank() }

        return JSONObject().apply {
            put("schema_version", manifest.schemaVersion)
            put("format_version", manifest.schemaVersion)
            put("backup_id", manifest.backupId)
            put("kind", manifest.kind.wireName)
            put("scope_id", manifest.scopeId)
            put("title", manifest.title)
            put("created_at", manifest.createdAt)
            put("created_at_ms", manifest.createdAtMs)
            put("mode", manifest.mode)
            put("compression", manifest.compression)
            put("encrypted", manifest.encrypted)
            put("locked", manifest.locked)
            put("pinned", manifest.pinned)
            put("verified", manifest.verified)
            put("size_bytes", manifest.sizeBytes)
            put("dest", manifest.dest)
            put("user_id", manifest.userId)
            put("run_status", manifest.runStatus.wireName)
            if (manifest.timingSpans.isNotEmpty()) {
                put("timing_spans", JSONObject().apply {
                    manifest.timingSpans.forEach { (k, v) -> put(k, v) }
                })
            }
            put("parts", partsArr)
            put("items_meta", partsArr)
            put("note", manifest.note)
            put("tags", JSONArray(manifest.tags))

            if (primaryPart != null) {
                put("archive_file", primaryPart.archiveFile)
                if (primaryPart.sha256.isNotBlank()) put("sha256", primaryPart.sha256)
            }

            manifest.appMeta?.let { a ->
                put("package", a.packageName)
                put("label", manifest.title)
                put("versionName", a.versionName)
                put("versionCode", a.versionCode)
                put("installer_package", a.installerPackage)
                put("is_split_apk", a.isSplitApk)
                put("split_count", a.splitCount)
                put("shared_libs", JSONArray(a.sharedLibs))
                put("device_sdk", a.deviceSdk)
                put("device_abi", a.deviceAbi)
                put("device_root", a.deviceRoot)
                put("granted_permissions", JSONArray(a.grantedPermissions))
                if (a.deniedPermissions.isNotEmpty()) {
                    put("denied_permissions", JSONArray(a.deniedPermissions))
                }
                put("requested_permissions_count", a.requestedPermissionsCount)
                put("appops_count", a.appopsCount)
                put("has_ssaid", a.hasSsaid)
                put("has_notification_policy_xml", a.hasNotificationPolicyXml)
                put("has_accessibility_service", a.hasAccessibilityService)
                put("has_notification_listener", a.hasNotificationListener)
            }

            manifest.phoneDataMeta?.let { pd ->
                put("categories", JSONArray(pd.categories))
                put("portable", pd.portableJson)
                put("summary", pd.summary)
                put("engine", "revbackup-native")
            }

            manifest.folderMeta?.let { fm ->
                put("folder_id", fm.folderId)
                put("display_name", fm.displayName)
                put("source_path", fm.sourcePath)
                if (fm.safTreeUri.isNotBlank()) put("saf_tree_uri", fm.safTreeUri)
                put("backup_type", fm.backupType.wireName)
                put("parent_backup_id", fm.parentBackupId)
                put("base_backup_id", fm.baseBackupId)
                put("base_ref", fm.baseRef)
                put("parent_ref", fm.parentRef)
                put("changed_count", fm.changedCount)
                put("added_count", fm.addedCount)
                put("modified_count", fm.modifiedCount)
                put("unchanged_skipped", fm.unchangedSkipped)
                put("files_added", JSONArray(fm.filesAdded))
                put("files_modified", JSONArray(fm.filesModified))
                put("deleted_paths", JSONArray(fm.deletedPaths))
                put("directories_deleted", JSONArray(fm.directoriesDeleted))
                put("include_hidden", fm.includeHidden)
                put("skip_cache", fm.skipCache)
                put("preserve_timestamps", fm.preserveTimestamps)
                put("engine", fm.engine)
            }

            if (manifest.kind == BackupKind.ADB) {
                put("paths", JSONArray(manifest.adbPaths))
                put("engine", "revcore-adb")
            }
        }
    }

    fun fromDirectory(dir: File, inferredKind: BackupKind? = null, passphrase: String = ""): UnifiedManifest? {
        if (!dir.exists() || !dir.isDirectory) return null
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return null

        val rawJson = runCatching { JSONObject(mf.readText()) }.getOrNull() ?: return null
        val (json, unsealedOk) = if (rawJson.optBoolean("metadata_sealed", false) || RevSealedMetadata.hasSealedMetadata(dir)) {
            RevSealedMetadata.unsealManifest(dir, rawJson, passphrase, strict = false)
        } else {
            rawJson to true
        }
        return fromJson(json, dir, inferredKind)
    }

    fun fromJson(json: JSONObject, dir: File = File(json.optString("ref", ".").ifBlank { "." }), inferredKind: BackupKind? = null): UnifiedManifest {
        val kind = BackupKind.fromWire(json.optString("kind"))
            ?: inferLegacyKind(dir, json, inferredKind)

        val sidecarNote = runCatching {
            val nf = File(dir, "note.json")
            if (nf.exists()) JSONObject(nf.readText()) else null
        }.getOrNull()

        val note = sidecarNote?.optString("note").takeUnless { it.isNullOrBlank() }
            ?: json.optString("note", "")
        val tags = buildList {
            val tArr = sidecarNote?.optJSONArray("tags") ?: json.optJSONArray("tags")
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    val v = tArr.optString(i)
                    if (v.isNotBlank()) add(v)
                }
            }
        }

        val locked = File(dir, ".protectedBackup").exists() ||
            File(dir, ".locked").exists() ||
            json.optBoolean("locked", false)
        val pinned = File(dir, ".pinned").exists() || json.optBoolean("pinned", false)
        val verified = json.optBoolean("verified", true)
        val encrypted = json.optBoolean("encrypted", false) ||
            File(dir, "apk.zip.rvb2").exists() ||
            File(dir, "special.zip.rvb2").exists() ||
            File(dir, "path.zip.rvb2").exists()

        val createdAt = json.optString("created_at", "").ifBlank { formatMsToIso(dir.lastModified()) }
        val createdAtMs = json.optLong("created_at_ms", 0L).takeIf { it > 0L }
            ?: parseIsoToMs(createdAt).takeIf { it > 0L }
            ?: dir.lastModified()

        val backupId = json.optString("backup_id", "").ifBlank { dir.name }
        val sizeBytes = json.optLong("size_bytes", 0L).takeIf { it > 0L }
            ?: dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

        val parts = parseParts(dir, json, kind)
        val parsedStatus = RunStatus.fromWire(json.optString("run_status", "").ifBlank {
            if (parts.any { it.hasIssue }) "COMPLETED_WITH_ISSUES" else "SUCCESS"
        })
        val runStatus = if (parsedStatus == RunStatus.SUCCESS && parts.any { it.hasIssue }) {
            RunStatus.COMPLETED_WITH_ISSUES
        } else {
            parsedStatus
        }
        val timingSpans: Map<String, Long> = json.optJSONObject("timing_spans")?.let { tsObj ->
            buildMap {
                val keys = tsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, tsObj.optLong(k, 0L))
                }
            }
        } ?: emptyMap()

        return when (kind) {
            BackupKind.APP -> {
                val pkg = json.optString("package", "").ifBlank {
                    json.optString("scope_id", "").ifBlank { dir.parentFile?.name.orEmpty() }
                }
                val title = json.optString("title", "").ifBlank { json.optString("label", pkg) }
                UnifiedManifest(
                    schemaVersion = json.optInt("schema_version", 2),
                    backupId = backupId,
                    ref = dir.absolutePath,
                    kind = BackupKind.APP,
                    scopeId = pkg,
                    title = title,
                    createdAt = createdAt,
                    createdAtMs = createdAtMs,
                    mode = json.optString("mode", "full"),
                    compression = json.optString("compression", "zstd"),
                    encrypted = encrypted,
                    locked = locked,
                    pinned = pinned,
                    verified = verified,
                    sizeBytes = sizeBytes,
                    dest = json.optString("dest", "local"),
                    userId = json.optInt("user_id", 0),
                    runStatus = runStatus,
                    parts = parts,
                    timingSpans = timingSpans,
                    note = note,
                    tags = tags,
                    appMeta = UnifiedAppMeta(
                        packageName = pkg,
                        versionName = json.optString("versionName", "").ifBlank { json.optString("version_name", "") },
                        versionCode = json.optLong("versionCode", 0L).let { if (it > 0L) it else json.optLong("version_code", 0L) },
                        installerPackage = json.optString("installer_package", ""),
                        isSplitApk = json.optBoolean("is_split_apk", false),
                        splitCount = json.optInt("split_count", 0),
                        sharedLibs = readStringList(json, "shared_libs"),
                        deviceSdk = json.optInt("device_sdk", 0),
                        deviceAbi = json.optString("device_abi", ""),
                        deviceRoot = json.optString("device_root", ""),
                        grantedPermissions = readStringList(json, "granted_permissions"),
                        deniedPermissions = readStringList(json, "denied_permissions"),
                        requestedPermissionsCount = json.optInt("requested_permissions_count", 0),
                        appopsCount = json.optInt("appops_count", 0),
                        hasSsaid = json.optBoolean("has_ssaid", false) || json.optString("ssaid", "").isNotBlank(),
                        hasNotificationPolicyXml = json.optBoolean("has_notification_policy_xml", false) ||
                            json.optString("notification_policy_xml", "").isNotBlank(),
                        hasAccessibilityService = json.optBoolean("has_accessibility_service", false) ||
                            readStringList(json, "accessibility_services").isNotEmpty(),
                        hasNotificationListener = json.optBoolean("has_notification_listener", false) ||
                            readStringList(json, "notification_listeners").isNotEmpty()
                    )
                )
            }

            BackupKind.PHONE_DATA -> {
                val cats = readStringList(json, "categories").ifEmpty {
                    parts.filter { it.status == PartStatus.SUCCESS }.map { it.partId }
                }
                val title = json.optString("title", "").ifBlank {
                    "Phone Data (${cats.joinToString(", ").ifBlank { "Bundle" }})"
                }
                UnifiedManifest(
                    schemaVersion = json.optInt("schema_version", 2),
                    backupId = backupId,
                    ref = dir.absolutePath,
                    kind = BackupKind.PHONE_DATA,
                    scopeId = json.optString("scope_id", "phone_data").ifBlank { "phone_data" },
                    title = title,
                    createdAt = createdAt,
                    createdAtMs = createdAtMs,
                    mode = json.optString("mode", "full"),
                    compression = json.optString("compression", "zip"),
                    encrypted = encrypted,
                    locked = locked,
                    pinned = pinned,
                    verified = verified,
                    sizeBytes = sizeBytes,
                    dest = json.optString("dest", "local"),
                    userId = json.optInt("user_id", 0),
                    runStatus = runStatus,
                    parts = parts,
                    timingSpans = timingSpans,
                    note = note,
                    tags = tags,
                    phoneDataMeta = UnifiedPhoneDataMeta(
                        categories = cats,
                        portableJson = json.optBoolean("portable", true),
                        summary = json.optString("summary", "")
                    )
                )
            }

            BackupKind.FOLDER -> {
                val sourcePath = json.optString("source_path", "").ifBlank { dir.name }
                val safUri = json.optString("saf_tree_uri", "")
                val folderId = json.optString("folder_id", "").ifBlank {
                    computeFolderId(safUri.ifBlank { sourcePath })
                }
                val displayName = json.optString("display_name", "").ifBlank {
                    File(sourcePath).name.ifBlank { sourcePath }
                }
                val backupType = FolderBackupType.fromWire(
                    json.optString("backup_type", json.optString("kind", "BASE"))
                )
                UnifiedManifest(
                    schemaVersion = json.optInt("schema_version", 2),
                    backupId = backupId,
                    ref = dir.absolutePath,
                    kind = BackupKind.FOLDER,
                    scopeId = folderId,
                    title = json.optString("title", displayName),
                    createdAt = createdAt,
                    createdAtMs = createdAtMs,
                    mode = json.optString("mode", if (backupType == FolderBackupType.INCREMENTAL) "incremental" else "base"),
                    compression = json.optString("compression", "zstd"),
                    encrypted = encrypted,
                    locked = locked,
                    pinned = pinned,
                    verified = verified,
                    sizeBytes = sizeBytes,
                    dest = json.optString("dest", "local"),
                    userId = json.optInt("user_id", 0),
                    runStatus = runStatus,
                    parts = parts,
                    timingSpans = timingSpans,
                    note = note,
                    tags = tags,
                    folderMeta = UnifiedFolderMeta(
                        folderId = folderId,
                        displayName = displayName,
                        sourcePath = sourcePath,
                        safTreeUri = safUri,
                        backupType = backupType,
                        parentBackupId = json.optString("parent_backup_id", ""),
                        baseBackupId = json.optString("base_backup_id", ""),
                        baseRef = json.optString("base_ref", ""),
                        parentRef = json.optString("parent_ref", ""),
                        changedCount = json.optInt("changed_count", 0),
                        addedCount = json.optInt("added_count", 0),
                        modifiedCount = json.optInt("modified_count", 0),
                        unchangedSkipped = json.optInt("unchanged_skipped", 0),
                        filesAdded = readStringList(json, "files_added"),
                        filesModified = readStringList(json, "files_modified"),
                        deletedPaths = readStringList(json, "deleted_paths"),
                        directoriesDeleted = readStringList(json, "directories_deleted"),
                        includeHidden = json.optBoolean("include_hidden", false),
                        skipCache = json.optBoolean("skip_cache", true),
                        preserveTimestamps = json.optBoolean("preserve_timestamps", true),
                        engine = json.optString("engine", "revcore-path")
                    )
                )
            }

            BackupKind.ADB -> {
                val paths = readStringList(json, "paths")
                UnifiedManifest(
                    schemaVersion = json.optInt("schema_version", 2),
                    backupId = backupId,
                    ref = dir.absolutePath,
                    kind = BackupKind.ADB,
                    scopeId = "adb",
                    title = json.optString("title", "/data/adb (${paths.size} paths)"),
                    createdAt = createdAt,
                    createdAtMs = createdAtMs,
                    mode = json.optString("mode", "full"),
                    compression = json.optString("compression", "zstd"),
                    encrypted = encrypted,
                    locked = locked,
                    pinned = pinned,
                    verified = verified,
                    sizeBytes = sizeBytes,
                    dest = json.optString("dest", "local"),
                    userId = json.optInt("user_id", 0),
                    runStatus = runStatus,
                    parts = parts,
                    timingSpans = timingSpans,
                    note = note,
                    tags = tags,
                    adbPaths = paths
                )
            }
        }
    }

    private fun inferLegacyKind(dir: File, json: JSONObject, hinted: BackupKind?): BackupKind {
        if (hinted != null) return hinted
        val path = dir.absolutePath
        return when {
            json.has("categories") || path.contains("/.special_backups/") || path.contains("/.special/") -> BackupKind.PHONE_DATA
            json.has("source_path") || json.has("saf_tree_uri") || path.contains("/.paths/") || path.contains("/folders/") -> BackupKind.FOLDER
            json.has("paths") || path.contains("/.adb_backups/") || path.contains("/adb/") -> BackupKind.ADB
            else -> BackupKind.APP
        }
    }

    private fun parseParts(dir: File, json: JSONObject, kind: BackupKind): List<UnifiedBackupPart> {
        val arr = json.optJSONArray("parts") ?: json.optJSONArray("items_meta")
        if (arr != null && arr.length() > 0) {
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val partId = o.optString("part_id", o.optString("type", "")).ifBlank { "payload" }
                    add(
                        UnifiedBackupPart(
                            partId = partId,
                            archiveFile = o.optString("archive_file", o.optString("archive", "")),
                            sha256 = o.optString("sha256", ""),
                            sizeBytes = o.optLong("size_bytes", o.optLong("size", 0L)),
                            status = PartStatus.fromWire(o.optString("status", "SUCCESS")),
                            errorCode = o.optString("error_code", ""),
                            errorMessage = o.optString("error_message", ""),
                            durationMs = o.optLong("duration_ms", 0L),
                            snapshotId = o.optString("snapshot_id", ""),
                            snapshotRepo = o.optString("snapshot_repo", ""),
                            mirrorDir = o.optString("mirror_dir", ""),
                            sourcePath = o.optString("source_path", "")
                        )
                    )
                }
            }
        }
        val archiveFile = json.optString("archive_file", "")
        val sha = json.optString("sha256", "")
        val size = if (archiveFile.isNotBlank()) File(dir, archiveFile).length() else json.optLong("size_bytes", 0L)
        return when (kind) {
            BackupKind.APP -> {
                val list = mutableListOf<UnifiedBackupPart>()
                if (archiveFile.isNotBlank()) {
                    list.add(UnifiedBackupPart("apk", archiveFile, sha, size, PartStatus.SUCCESS))
                }
                list
            }
            BackupKind.PHONE_DATA -> {
                val cats = readStringList(json, "categories")
                if (cats.isNotEmpty()) {
                    cats.map { UnifiedBackupPart(it, archiveFile, sha, size, PartStatus.SUCCESS) }
                } else {
                    listOf(UnifiedBackupPart("phone_data", archiveFile, sha, size, PartStatus.SUCCESS))
                }
            }
            BackupKind.FOLDER -> listOf(
                UnifiedBackupPart(
                    partId = "folder_payload",
                    archiveFile = archiveFile,
                    sha256 = sha,
                    sizeBytes = size,
                    status = PartStatus.SUCCESS,
                    sourcePath = json.optString("source_path", "")
                )
            )
            BackupKind.ADB -> listOf(
                UnifiedBackupPart("adb_payload", archiveFile, sha, size, PartStatus.SUCCESS)
            )
        }
    }

    private fun readStringList(json: JSONObject, key: String): List<String> = buildList {
        val arr = json.optJSONArray(key) ?: return@buildList
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotBlank()) add(s)
        }
    }

    fun computeFolderId(sourcePathOrUri: String): String {
        val norm = sourcePathOrUri.trim().trimEnd('/')
        val base = File(norm).name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "folder" }.take(32)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(norm.toByteArray(Charsets.UTF_8))
            .take(4)
            .joinToString("") { "%02x".format(it) }
        return "${base}_$digest"
    }
}
