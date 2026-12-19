package com.revbackup.core.model

enum class RootBackend(val displayName: String) {
    KERNEL_SU("KernelSU"),
    APATCH("APatch"),
    MAGISK("Magisk"),
    GENERIC_SU("Root (su)"),
    NONE("Non-Root Mode")
}

data class ToolBinaryStatus(
    val name: String,
    val available: Boolean,
    val resolvedPath: String = "",
    val purpose: String = "",
    val hasKotlinFallback: Boolean = false
)

data class AndroidUser(
    val id: Int,
    val name: String
)

data class EnvironmentOverview(
    val rootBackend: RootBackend = RootBackend.NONE,
    val isRooted: Boolean = false,
    val rootBinaryDenied: Boolean = false,
    val rootBinaryPath: String = "",
    val engineVersion: String = "1.0.0-native",
    val abi: String = "",
    val appsWithBackups: Int = 0,
    val backupInstances: Int = 0,
    val pathBackupsCount: Int = 0,
    val scheduledJobsCount: Int = 0,
    val backupsSizeBytes: Long = 0L,
    val freeStorageBytes: Long = 0L,
    val totalStorageBytes: Long = 0L,
    val backupsDirectory: String = "",
    val engineDirectory: String = "",
    val tools: List<ToolBinaryStatus> = emptyList(),
    val users: List<AndroidUser> = listOf(AndroidUser(0, "Owner (User 0)")),
    val hasVdModuleInstalled: Boolean = false,
    val hasAllFilesAccess: Boolean = false,
    val kdfAlgorithm: String = "Argon2id"
)

enum class BackupItemType(val apiKey: String, val label: String, val requiresRoot: Boolean) {
    APK("apk", "APK (Base + Splits)", false),
    DATA("data", "App Data (/data/data)", true),
    DATA_DE("data_de", "Device-Protected (/data/user_de)", true),
    EXTERNAL("external", "External (Android/data)", true),
    OBB("obb", "OBB Expansion", true),
    MEDIA("media", "External Media", true),
    PERMISSIONS("permissions", "Permissions & AppOps", true),
    PROFILES("profiles", "ART Profiles (Fast launch)", true),
    SSAID("ssaid", "SSAID (Opt-in, Reboot)", true)
}

enum class BackupMode(val apiKey: String, val label: String, val subtitle: String) {
    FULL("full", "Full", "Portable tar archive + SHA-256 manifest"),
    SNAPSHOT("snapshot", "Snapshot", "Incremental versioned via restic"),
    MIRROR("mirror", "Mirror", "1:1 delta sync via rclone/rsync")
}

enum class CompressionCodec(val apiKey: String, val label: String) {
    NONE("none", "No compression"),
    ZSTD_FAST("zstd:1", "Fastest (Default)"),
    ZSTD("zstd:3", "Fast"),
    ZSTD_NORMAL("zstd:5", "Normal"),
    ZSTD_MAX("zstd:7", "Maximum"),
    ZSTD_ULTRA("zstd:9", "Ultra"),
    LZ4("lz4", "Fastest (Default)"),
    GZIP("gzip", "Fastest (Default)");

    val zstdLevel: Int
        get() = when (this) {
            NONE -> 0
            ZSTD_FAST -> 1
            ZSTD -> 3
            ZSTD_NORMAL -> 5
            ZSTD_MAX -> 7
            ZSTD_ULTRA -> 9
            LZ4, GZIP -> 1
        }

    val summaryLabel: String
        get() = when (this) {
            NONE -> "No compression"
            ZSTD_FAST, LZ4, GZIP -> "Fastest"
            ZSTD -> "Fast"
            ZSTD_NORMAL -> "Normal"
            ZSTD_MAX -> "Maximum"
            ZSTD_ULTRA -> "Ultra"
        }

    val dialogLabel: String
        get() = if (this == ZSTD_FAST) "Fastest (Default)" else summaryLabel

    companion object {
        /** Swift Backup v5.1.1 Lls1 compression levels: 0, 1, 3, 5, 7, 9. */
        val selectableLevels: List<CompressionCodec> = listOf(NONE, ZSTD_FAST, ZSTD, ZSTD_NORMAL, ZSTD_MAX, ZSTD_ULTRA)

        fun fromApiKey(raw: String?): CompressionCodec {
            val key = raw?.trim()?.lowercase().orEmpty()
            return when {
                key == "none" || key == "raw" || key == "0" -> NONE
                key == "zstd:1" || key == "fastest" || key == "1" -> ZSTD_FAST
                key == "zstd:3" || key == "fast" || key == "3" -> ZSTD
                key == "zstd:5" || key == "normal" || key == "5" -> ZSTD_NORMAL
                key == "zstd:7" || key == "maximum" || key == "7" -> ZSTD_MAX
                key == "zstd:9" || key == "ultra" || key == "9" -> ZSTD_ULTRA
                key == "zstd" -> ZSTD_FAST
                key.startsWith("zstd:") -> {
                    val lvl = key.removePrefix("zstd:").toIntOrNull()?.coerceIn(1, 22) ?: 1
                    when {
                        lvl <= 1 -> ZSTD_FAST
                        lvl <= 3 -> ZSTD
                        lvl <= 5 -> ZSTD_NORMAL
                        lvl <= 7 -> ZSTD_MAX
                        else -> ZSTD_ULTRA
                    }
                }
                else -> entries.firstOrNull { it.apiKey.equals(key, ignoreCase = true) } ?: ZSTD_FAST
            }
        }

        fun normalizeKey(raw: String?): String {
            val key = raw?.trim()?.lowercase().orEmpty()
            if (key == "none" || key == "raw" || key == "0") return NONE.apiKey
            if (key.startsWith("zstd:")) {
                val lvl = key.removePrefix("zstd:").toIntOrNull()
                if (lvl != null) {
                    return if (lvl <= 0) NONE.apiKey else "zstd:${lvl.coerceIn(1, 22)}"
                }
            }
            return fromApiKey(raw).apiKey
        }

        fun summaryLabel(raw: String?): String = fromApiKey(raw).summaryLabel

        fun dialogLabel(codec: CompressionCodec): String = codec.dialogLabel
    }
}

data class BackupPreset(
    val id: String,
    val name: String,
    val items: List<String>
)

enum class EncryptionMode(val label: String) {
    NONE("Unencrypted"),
    AGE_PASSPHRASE("Portable age + Passphrase"),
    AES_256("AES-256 Portable Vault")
}

data class AppEntry(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val isSystem: Boolean,
    val isSplitApk: Boolean,
    val splitCount: Int = 0,
    val apkSizeBytes: Long = 0L,
    val userId: Int = 0,
    val excluded: Boolean = false,
    val installerPackage: String? = null,
    val isSystemMounted: Boolean = false,
    val backupCount: Int = 0,
    val latestBackupAt: String? = null,
    val sourceDir: String = "",
    val splitSourceDirs: List<String> = emptyList(),
    val isInstalled: Boolean = true,
    val isEnabled: Boolean = true,
    val sharedLibs: List<String> = emptyList(),
    val dataSizeBytes: Long = 0L,
    val externalSizeBytes: Long = 0L,
    val obbSizeBytes: Long = 0L,
    val lastUpdateTimeMs: Long = 0L
)

data class AppSizeBreakdown(
    val packageName: String,
    val apkBytes: Long = 0L,
    val dataBytes: Long = 0L,
    val externalBytes: Long = 0L,
    val mediaBytes: Long = 0L,
    val obbBytes: Long = 0L
) {
    val extraMediaAndDataBytes: Long get() = dataBytes + externalBytes + mediaBytes + obbBytes
    val totalBytes: Long get() = apkBytes + extraMediaAndDataBytes
}

enum class PartOutcomeStatus {
    SUCCESS,
    SKIPPED,
    FAILED
}

enum class OperationRunStatus {
    RUNNING,
    SUCCESS,
    COMPLETED_WITH_ISSUES,
    FAILED,
    CANCELLED
}

data class PartOutcome(
    val partId: String,
    val label: String,
    val status: PartOutcomeStatus,
    val bytesProcessed: Long = 0L,
    val durationMs: Long = 0L,
    val errorCode: String = "",
    val errorMessage: String = ""
)

data class BackupRecord(
    val ref: String,
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val createdAt: String,
    val mode: String = "full",
    val compression: String = "gzip",
    val sizeBytes: Long = 0L,
    val note: String = "",
    val tags: List<String> = emptyList(),
    val encrypted: Boolean = false,
    val locked: Boolean = false,
    val verified: Boolean = true,
    val items: List<String> = listOf("apk"),
    val pinned: Boolean = false,
    val dest: String = "local",
    val userId: Int = 0,
    val runStatus: OperationRunStatus = OperationRunStatus.SUCCESS,
    val partResults: List<PartOutcome> = emptyList(),
    val timingSpans: Map<String, Long> = emptyMap()
)

data class BackupRequest(
    val packageName: String,
    val userId: Int = 0,
    val mode: BackupMode = BackupMode.FULL,
    val compression: CompressionCodec = CompressionCodec.ZSTD_FAST,
    val items: Set<BackupItemType> = setOf(BackupItemType.APK, BackupItemType.DATA),
    val encryptData: Boolean = true,
    val encryptApk: Boolean = false,
    val passphrase: String = "",
    val destId: String = "local",
    val verify: Boolean = true,
    val dryRun: Boolean = false,
    val includeSsaid: Boolean = false,
    val includeNetpolicy: Boolean = false,
    val manual: Boolean = true,
    val note: String = "",
    val skipIfUnchanged: Boolean = false,
    val includeGlobs: List<String> = emptyList(),
    val excludeGlobs: List<String> = emptyList(),
    val maxSizeMb: Int = 0,
    val profileId: String = "",
    val multipleBackupStrategy: MultipleBackupStrategy? = null,
    val backupCacheOverride: Boolean? = null,
    val perPartSizeLimits: PerPartSizeLimits? = null,
    val includeMagiskDenyList: Boolean = false
)

data class RestoreRequest(
    val ref: String,
    val packageName: String,
    val items: Set<BackupItemType> = emptySet(),
    val testOnly: Boolean = false,
    val passphrase: String = "",
    val includeSsaid: Boolean = false,
    val includeNetpolicy: Boolean = false,
    val spoofInstaller: Boolean = false,
    val deepSpoof: Boolean = false,
    val asSystem: Boolean = false,
    val dataOnly: Boolean = false,
    val cleanRestore: Boolean = false,
    val allowDowngrade: Boolean = false,
    val inPlaceDowngrade: Boolean = false,
    val includeMagiskDenyList: Boolean = false,
    val userId: Int = -1
)

data class OperationProgress(
    val opid: String,
    val title: String,
    val type: String,
    val percent: Int = 0,
    val phase: String = "starting",
    val item: String = "",
    val done: Boolean = false,
    val ok: Boolean = true,
    val errorCode: String = "",
    val errorMessage: String = "",
    val rate: String = "",
    val eta: String = "",
    val n: Int = 0,
    val of: Int = 0,
    val cur: String = "",
    val fails: Map<String, Int> = emptyMap(),
    val freeBytes: Long = 0L,
    val summaryDetail: String = "",
    val runStatus: OperationRunStatus = OperationRunStatus.RUNNING,
    val partResults: List<PartOutcome> = emptyList(),
    val timingSpans: Map<String, Long> = emptyMap()
)

data class SpecialCategoryInfo(
    val id: String,
    val title: String,
    val subtitle: String,
    val available: Boolean,
    val supportsPortableJson: Boolean = false,
    val destructiveOptIn: Boolean = false,
    val rebootRequiredOnRestore: Boolean = false,
    val itemCount: Int? = null
)

data class SpecialBackupRecord(
    val ref: String,
    val createdAt: String,
    val categories: List<String>,
    val encrypted: Boolean = false,
    val portableJson: Boolean = false,
    val sizeBytes: Long = 0L,
    val runStatus: OperationRunStatus = OperationRunStatus.SUCCESS,
    val partResults: List<PartOutcome> = emptyList(),
    val timingSpans: Map<String, Long> = emptyMap()
)

data class StorageVolumeInfo(
    val path: String,
    val label: String,
    val removable: Boolean,
    val id: String = ""
)

data class DirectoryEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L
)

data class PathBackupRecord(
    val ref: String,
    val sourcePath: String,
    val createdAt: String,
    val sizeBytes: Long = 0L,
    val encrypted: Boolean = false,
    val compression: String = "zstd",
    val runStatus: OperationRunStatus = OperationRunStatus.SUCCESS,
    val partResults: List<PartOutcome> = emptyList(),
    val timingSpans: Map<String, Long> = emptyMap(),
    val mode: String = "full",
    val chainId: String = ""
)

data class AdbTreeNode(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = -1L,
    val hasChildren: Boolean = false
)

data class AdbBackupRecord(
    val ref: String,
    val createdAt: String,
    val mode: String,
    val paths: List<String>,
    val encrypted: Boolean = false,
    val sizeBytes: Long = 0L
)

data class SysMountStatus(
    val nomount: Boolean = false,
    val ksu: Boolean = false,
    val liveCapable: Boolean = false
)

data class SysMountEntry(
    val packageName: String,
    val label: String = "",
    val sub: String = "app",
    val ctxOk: Boolean = true,
    val mountedSystem: Boolean = false,
    val rebootPending: Boolean = false,
    val healthy: Boolean = true,
    val hmaHidden: Boolean? = null
)

data class InstallSourceInfo(
    val packageName: String,
    val installer: String,
    val initiating: String,
    val originating: String,
    val packageSource: String,
    val isSystem: Boolean,
    val isSystemMounted: Boolean,
    val isTell: Boolean
)

data class DestinationConfig(
    val id: String,
    val name: String,
    val type: String, // local, sftp, scp, smb, webdav, ftp, s3, rclone, restic, rsync, drive, telegram
    val pathOrRemote: String,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val lastTestStatus: String = ""
)

data class RcloneRemoteConfig(
    val name: String,
    val backend: String,
    val summary: String = ""
)

data class RcloneBackupEntry(
    val destId: String,
    val rref: String,
    val packageName: String,
    val timestampVersion: String
)

data class GdriveBackupEntry(
    val destId: String,
    val rref: String,
    val packageName: String,
    val timestampVersion: String,
    val folderId: String
)

data class TelegramSessionState(
    val loggedIn: Boolean = false,
    val userDisplay: String = "",
    val channelDisplay: String = "",
    val botTokenMask: String = "",
    val chatId: String = "",
    val detectedChatId: String = "",
    val detectedChatTitle: String = ""
)

data class TelegramBackupEntry(
    val messageId: String,
    val name: String,
    val sizeBytes: Long,
    val date: String,
    val fileId: String = "",
    val subFolder: String = "apps",
    val partMessageIds: List<String> = emptyList(),
    val partFileIds: List<String> = emptyList()
)

enum class ImportSourceType(val apiKey: String, val label: String) {
    SWIFT_BACKUP("swift", "Swift Backup"),
    NEO_BACKUP("neo", "Neo-Backup"),
    ANDROID_DATABACKUP("databackup", "Android-DataBackup")
}

data class ImportCandidate(
    val ref: String,
    val packageName: String,
    val label: String,
    val source: ImportSourceType,
    val encrypted: Boolean,
    val sizeBytes: Long,
    val timestamp: String,
    val summary: String = "",
    val kind: String = "app" // app | messages | call_logs | contacts | wallpaper | wifi
)

data class ScheduleJob(
    val id: String,
    val name: String,
    val category: String = "apps", // apps | phone_data | folder
    val action: String = "backup", // backup | restore
    val targetMode: String = "all", // single | set | all | tag
    val packages: List<String> = emptyList(),
    val tagFilter: String = "",
    val specialCategories: List<String> = emptyList(), // messages, call_logs, contacts, calendar, wallpaper, wifi, bluetooth
    val folderPath: String = "",
    val usersSpec: String = "0", // "0", "all", or comma-separated ids
    val cron: String = "daily", // hourly | daily | weekly
    val atTime: String = "02:30",
    val mode: String = "full",
    val destId: String = "local",
    val keepCount: Int = 5,
    val items: List<String> = listOf("apk", "data"),
    val requireWifi: Boolean = true,
    val requireCharging: Boolean = false,
    val minBattery: Int = 20,
    val days: List<Int> = listOf(0, 1, 2, 3, 4, 5, 6),
    val enabled: Boolean = true,
    val lastRun: String = "",
    val lastRunStatus: String = "",
    val lastBlockReason: String = "",
    val consecutiveFailures: Int = 0,
    val nextRunAtMs: Long = 0L,
    val sortOrder: Int = 0,
    val configId: String = "",
    val batteryCondition: String = "", // "" (legacy) | "none" | "charging" | "minimum_percent"
    val quickActionIds: List<Int> = emptyList(), // 101..104, 201..203, 301, 302
    val allowedAppTypes: Set<String> = emptySet() // union of "user", "system", "favorite"
)

data class AuditLogEntry(
    val timestamp: String,
    val op: String,
    val target: String,
    val status: String,
    val detail: String,
    val code: String = ""
)

data class AppEngineConfig(
    val defaultBackupMode: String = "full", // full | snapshot | mirror
    val compression: String = "zstd:1",
    val folderCompression: String = "zstd:1",
    val networkPolicy: String = "any", // any | wifi | mobile | off
    val batchAppTimeoutSec: Int = 1800,
    val thermalThrottle: Boolean = true,
    val spacePreflight: Boolean = true,
    val spoofInstallerDefault: Boolean = false,
    val spoofInstallerPkg: String = "com.android.vending",
    val autoBackupOnInstall: Boolean = false,
    val autoBackupKeep: Int = 5,
    val manualKeep: Boolean = false,
    val verifyByDefault: Boolean = true,
    val includeCache: Boolean = false,
    val includeSsaidDefault: Boolean = false,
    val includeNetpolicyDefault: Boolean = false,
    val localCopy: Boolean = false,
    val encryptDataDefault: Boolean = true,
    val encryptApkDefault: Boolean = false,
    val relaunchApps: Boolean = false,
    val appItems: Map<String, List<String>> = emptyMap(),
    val hasAgeKeypair: Boolean = false,
    val agePublicKey: String = "",
    val excludedPackages: Set<String> = emptySet(),
    val dataExcludedPackages: Set<String> = emptySet(),
    val favoritePackages: Set<String> = emptySet(),
    val appIncludeGlobs: Map<String, List<String>> = emptyMap(),
    val appExcludeGlobs: Map<String, List<String>> = emptyMap(),
    val appMaxSizeMb: Map<String, Int> = emptyMap(),
    val backupProfiles: List<BackupConfigProfile> = emptyList(),
    val backupsDir: String = "/sdcard/RevBackup",
    val multipleBackupStrategy: MultipleBackupStrategy = MultipleBackupStrategy.SINGLE,
    val maxBackupAgeDays: Int = 30,
    val allowBatchApkDowngrades: Boolean = false,
    val inPlaceApkDowngrades: Boolean = false,
    val forcePlayStoreInstaller: Boolean = false,
    val includeMagiskDenyList: Boolean = false,
    val perPartSizeLimits: PerPartSizeLimits = PerPartSizeLimits(),
    val appLabelConfigs: List<AppLabelConfig> = emptyList(),
    val runtimePermissionsRestoreMode: String = "backed_up", // backed_up | all | none
    val restoreSpecialDataDefault: Boolean = true,
    val encryptionPasswordStrategy: String = "standard", // standard | advanced
    val showSystemApps: Boolean = false,
    val messagesIncludeMms: Boolean = true,
    val messagesIncludeRcs: Boolean = true,
    val messagesPortableJson: Boolean = true,
    val messagesMaxCount: Int = 0,
    val messagesMaxBackups: Int = 0,
    val messagesCompression: String = "zstd:1",
    val callLogsMaxCount: Int = 0,
    val callLogsMaxBackups: Int = 0,
    val callLogsIncludeBlocked: Boolean = true,
    val callLogsCompression: String = "zstd:1",
    val foldersIncludeHidden: Boolean = false,
    val foldersSkipCache: Boolean = true,
    val foldersPreserveTimestamps: Boolean = true,
    val foldersEncrypt: Boolean = true,
    val autoCloudUpload: Boolean = false,
    val autoCloudWifiOnly: Boolean = true,
    val testPdras: Boolean = false,
    val extraLogging: Boolean = false,
    val skipSpaceChecks: Boolean = false,
    val extendScheduleDataSyncTimeout: Boolean = false
) {
    /**
     * Resolves installer package attribution consistently across SBA and legacy restore paths.
     */
    fun resolveTargetInstaller(spoofInstallerRequested: Boolean, fallbackInstaller: String): String = when {
        forcePlayStoreInstaller -> "com.android.vending"
        spoofInstallerRequested || spoofInstallerDefault -> spoofInstallerPkg.ifBlank { "com.android.vending" }
        else -> fallbackInstaller
    }

    /**
     * Applies Swift `blacklist_data` (APK-only) and per-app item/glob/size overrides for batch backups.
     */
    fun applyPerAppBatchOverrides(packageName: String, template: BackupRequest): BackupRequest {
        val customItems = appItems[packageName]
            ?.mapNotNull { key -> BackupItemType.entries.firstOrNull { it.apiKey.equals(key, ignoreCase = true) } }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
        var effectiveItems = customItems ?: template.items
        if (packageName in dataExcludedPackages) {
            val apkOnly = effectiveItems.filter { it == BackupItemType.APK }.toSet()
            effectiveItems = apkOnly.ifEmpty { setOf(BackupItemType.APK) }
        }
        val effIncGlobs = template.includeGlobs.ifEmpty { appIncludeGlobs[packageName].orEmpty() }
        val effExcGlobs = template.excludeGlobs.ifEmpty { appExcludeGlobs[packageName].orEmpty() }
        val effMaxMb = if (template.maxSizeMb > 0) template.maxSizeMb else (appMaxSizeMb[packageName] ?: 0)
        return template.copy(
            packageName = packageName,
            items = effectiveItems,
            includeGlobs = effIncGlobs,
            excludeGlobs = effExcGlobs,
            maxSizeMb = effMaxMb
        )
    }
}

data class BackupDetailItemInfo(
    val type: String,
    val archive: String,
    val sha256: String,
    val sizeBytes: Long
)

data class BackupDetailInfo(
    val ref: String,
    val createdAt: String,
    val mode: String,
    val userId: Int,
    val sizeBytes: Long,
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val deviceSdk: Int = 0,
    val deviceAbi: String = "",
    val deviceRoot: String = "",
    val items: List<BackupDetailItemInfo> = emptyList(),
    val runtimePermsCount: Int = 0,
    val grantedPermsCount: Int = 0,
    val appopsCount: Int = 0,
    val hasSsaid: Boolean = false,
    val encrypted: Boolean = false,
    val locked: Boolean = false,
    val unlocked: Boolean = true,
    val hasAccessibilityService: Boolean = false,
    val hasNotificationListener: Boolean = false,
    val hasNotificationPolicyXml: Boolean = false,
    val sharedLibs: List<String> = emptyList()
)

data class PassphraseStatus(
    val globalSet: Boolean = false,
    val appSet: Boolean = false
)

data class CloudBinaryStatus(
    val rcloneAvailable: Boolean = false,
    val resticAvailable: Boolean = false,
    val companionInstalled: Boolean = false,
    val companionBundled: Boolean = false,
    val companionVersionCode: String = ""
)

data class VerifierHealth(
    val packageVerifierEnable: String = "",
    val userConsent: String = "",
    val adbInstalls: String = "",
    val hasTell: Boolean = false
)

data class ModuleUpdateInfo(
    val currentVersion: String = "",
    val latestVersion: String = "",
    val updateAvailable: Boolean = false,
    val zipUrl: String = "",
    val changelog: String = "",
    val notes: String = ""
)

data class ConfigExportEntry(
    val ref: String,
    val name: String,
    val sizeBytes: Long
)

data class EngineResponse(
    val ok: Boolean,
    val json: String = "{}",
    val code: String = "",
    val message: String = ""
)

data class FolderBookmark(
    val id: String,
    val name: String,
    val uriOrPath: String,
    val isSafUri: Boolean,
    val addedAt: String = ""
)

data class ShizukuStatus(
    val installed: Boolean = false,
    val running: Boolean = false,
    val permissionGranted: Boolean = false,
    val apiVersion: Int = 0,
    val privilegeMode: String = "", // "ADB" or "Root" or ""
    val uid: Int = -1
)

data class MessagePreviewItem(
    val address: String,
    val body: String,
    val dateMs: Long,
    val isSent: Boolean,
    /** Number of messages in this conversation (1 when the item is a single message). */
    val count: Int = 1
)

data class CallLogPreviewItem(
    val number: String,
    val cachedName: String,
    val type: Int,
    val durationSec: Long,
    val dateMs: Long
)

data class WifiNetworkEntry(
    val ssid: String,
    val security: String,
    val preSharedKey: String = "",
    val hidden: Boolean = false,
    val isEnterprise: Boolean = false,
    val eapMethod: String = "",
    val phase2Method: String = "",
    val identity: String = "",
    val domainSuffixMatch: String = "",
    val caCertAlias: String = ""
)

enum class HealthSeverity { OK, WARNING, CRITICAL }

data class BackupHealthIssue(
    val id: String,
    val title: String,
    val detail: String,
    val severity: HealthSeverity,
    val actionLabel: String = "",
    val actionKey: String = ""
)

data class BackupHealthReport(
    val scannedAt: String = "",
    val score: Int = 100,
    val verifiedSnapshots: Int = 0,
    val corruptedSnapshots: Int = 0,
    val missingAppsCount: Int = 0,
    val updatedAppsCount: Int = 0,
    val issues: List<BackupHealthIssue> = emptyList()
)



data class ScheduleRunRecord(
    val id: String,
    val scheduleId: String,
    val scheduleName: String,
    val timestamp: String,
    val status: String, // ok | partial | failed | skipped
    val attempts: Int = 1,
    val succeededCount: Int = 0,
    val failedCount: Int = 0,
    val durationMs: Long = 0L,
    val summary: String = ""
)

data class AppFilterCriteria(
    val includeUser: Boolean = true,
    val includeSystem: Boolean = false,
    val labelFilter: String = "",
    val favoritesOnly: Boolean = false,
    val searchQuery: String = ""
)

data class BackupConfigProfile(
    val id: String,
    val name: String,
    val mode: String = "full",
    val compression: String = "zstd:1",
    val items: List<String> = listOf("apk", "data", "permissions"),
    val keepCount: Int = 5,
    val encryptData: Boolean = true,
    val includeGlobs: List<String> = emptyList(),
    val excludeGlobs: List<String> = emptyList(),
    val maxSizeMb: Int = 0,
    val cleanRestore: Boolean = false
)

data class CloudOrphanEntry(
    val destId: String,
    val remoteRef: String,
    val packageName: String,
    val timestampVersion: String,
    val reason: String
)

data class CloudDiagnosticReport(
    val destId: String,
    val reachable: Boolean,
    val authenticated: Boolean,
    val latencyMs: Long,
    val protocol: String,
    val serverBanner: String = "",
    val detail: String = ""
)

data class FolderIncrementalChainResult(
    val ref: String,
    val isDelta: Boolean,
    val baseRef: String,
    val changedFiles: Int,
    val unchangedSkipped: Int,
    val deletedTracked: Int,
    val sizeBytes: Long
)

/**
 * Swift-parity folder restore strategies:
 * - [OVERWRITE]: Overwrite existing files while preserving extra local files (default).
 * - [CLEAN_SYNC]: Wipe target directory first so restored state matches the backup 1:1.
 * - [MISSING_ONLY]: Restore only files that do not currently exist on disk (`skipExisting = true`).
 */
enum class FolderRestoreStrategy(val apiKey: String) {
    OVERWRITE("overwrite"),
    CLEAN_SYNC("clean_sync"),
    MISSING_ONLY("missing_only");

    companion object {
        fun fromKey(key: String?): FolderRestoreStrategy =
            entries.firstOrNull { it.apiKey.equals(key?.trim(), ignoreCase = true) } ?: OVERWRITE
    }
}

