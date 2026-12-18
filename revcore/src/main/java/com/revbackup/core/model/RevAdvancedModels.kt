package com.revbackup.core.model

/**
 * Controls how multiple backups for the same app are created and retained.
 */
enum class MultipleBackupStrategy(
    val wireKey: String,
    val label: String,
    val subtitle: String
) {
    SINGLE(
        wireKey = "single",
        label = "Single backup",
        subtitle = "Keep only one latest backup per app (overwrite in place)"
    ),
    DATED(
        wireKey = "dated",
        label = "Dated history",
        subtitle = "Create a new dated backup every time and prune older ones"
    ),
    CONDITIONAL_APK(
        wireKey = "conditional_apk",
        label = "Conditional (APK changes)",
        subtitle = "Create a new snapshot only when the APK version changes; otherwise update latest"
    ),
    CONDITIONAL_DATA(
        wireKey = "conditional_data",
        label = "Conditional (Data changes)",
        subtitle = "Create a new snapshot only when app data changed; otherwise update latest"
    ),
    CONDITIONAL_APK_OR_DATA(
        wireKey = "conditional_apk_or_data",
        label = "Conditional (APK or Data)",
        subtitle = "Create a new snapshot when either APK or app data changed"
    );

    companion object {
        fun fromWire(value: String?): MultipleBackupStrategy =
            entries.firstOrNull { it.wireKey.equals(value?.trim(), ignoreCase = true) } ?: SINGLE
    }
}

/**
 * Per-part local backup size limits in MiB (0 = unlimited).
 */
data class PerPartSizeLimits(
    val dataMb: Int = 0,
    val externalMb: Int = 0,
    val mediaMb: Int = 0,
    val obbMb: Int = 0
) {
    fun limitMbForPart(partId: String): Int = when (partId.lowercase()) {
        "data", "data_de" -> dataMb
        "external" -> externalMb
        "media" -> mediaMb
        "obb" -> obbMb
        else -> 0
    }

    fun hasAnyLimit(): Boolean = dataMb > 0 || externalMb > 0 || mediaMb > 0 || obbMb > 0
}

/**
 * Per-label custom app backup configuration overriding global defaults.
 * Runnable on-demand or referenced by a ScheduleJob (category = "app_config").
 */
data class AppLabelConfig(
    val id: String,
    val name: String,
    val labelName: String,
    val items: List<String> = listOf("apk", "data", "permissions"),
    val mode: String = "full",
    val compression: String = "zstd:1",
    val multipleBackupStrategy: MultipleBackupStrategy = MultipleBackupStrategy.SINGLE,
    val maxBackups: Int = 5,
    val maxAgeDays: Int = 30,
    val backupCache: Boolean = false,
    val encryptData: Boolean = true,
    val includeRuntimePerms: Boolean = true,
    val includeSpecialData: Boolean = true,
    val includeSsaid: Boolean = false,
    val includeMagiskDenyList: Boolean = false,
    val sizeLimits: PerPartSizeLimits = PerPartSizeLimits(),
    val enabled: Boolean = true
)

/**
 * Catalog entry describing each of the 13 special app metadata items captured/restored.
 */
data class SpecialDataCatalogItem(
    val id: String,
    val title: String,
    val description: String,
    val requiresRoot: Boolean,
    val requiresReboot: Boolean = false,
    val defaultEnabled: Boolean = true
)

object SpecialDataCatalog {
    val ALL_ITEMS: List<SpecialDataCatalogItem> = listOf(
        SpecialDataCatalogItem(
            id = "runtime_permissions",
            title = "Runtime Permissions",
            description = "Granted dangerous permissions (Camera, Storage, Contacts, Location, etc.)",
            requiresRoot = false
        ),
        SpecialDataCatalogItem(
            id = "appops",
            title = "AppOps Overrides",
            description = "Fine-grained AppOps allowances (overlay, usage stats, background run, etc.)",
            requiresRoot = false
        ),
        SpecialDataCatalogItem(
            id = "battery_whitelist",
            title = "Battery Optimization Exemption",
            description = "Doze / battery unrestricted whitelist state",
            requiresRoot = false
        ),
        SpecialDataCatalogItem(
            id = "notification_policy",
            title = "Notification Allowance",
            description = "App-level notification enabled/blocked state",
            requiresRoot = false
        ),
        SpecialDataCatalogItem(
            id = "notification_channels",
            title = "Notification Channels XML",
            description = "Per-channel notification sound, vibration, importance, and DND rules",
            requiresRoot = true,
            requiresReboot = true
        ),
        SpecialDataCatalogItem(
            id = "accessibility_services",
            title = "Accessibility Services",
            description = "Enabled accessibility service components registered for this app",
            requiresRoot = false
        ),
        SpecialDataCatalogItem(
            id = "notification_listeners",
            title = "Notification Listeners",
            description = "Notification access listener bindings for this app",
            requiresRoot = false
        ),
        SpecialDataCatalogItem(
            id = "netpolicy",
            title = "Network & Data Restriction Policy",
            description = "Metered background data restriction and saver whitelist rules",
            requiresRoot = true
        ),
        SpecialDataCatalogItem(
            id = "install_source",
            title = "Installer Package Attribution",
            description = "Original installer package (or Play Store spoofing on restore)",
            requiresRoot = true
        ),
        SpecialDataCatalogItem(
            id = "shared_libs",
            title = "Shared Library References",
            description = "Recorded static/dynamic shared library links for verification",
            requiresRoot = false
        ),
        SpecialDataCatalogItem(
            id = "ssaid",
            title = "Android ID (SSAID)",
            description = "Per-app Settings.Secure.ANDROID_ID value (opt-in; reboot recommended)",
            requiresRoot = true,
            requiresReboot = true,
            defaultEnabled = false
        ),
        SpecialDataCatalogItem(
            id = "magisk_denylist",
            title = "Magisk Hide / DenyList Entries",
            description = "Root hide / DenyList process entries for banking & integrity-sensitive apps",
            requiresRoot = true,
            defaultEnabled = false
        ),
        SpecialDataCatalogItem(
            id = "art_profiles",
            title = "ART Compiler Profiles",
            description = "AOT profile metadata to speed up first launch after restore",
            requiresRoot = true,
            defaultEnabled = false
        )
    )
}

/**
 * Bulk backup deletion options respecting protected snapshots and latest-version retention.
 */
data class BulkDeleteOptions(
    val keepProtected: Boolean = true,
    val keepLatest: Boolean = true,
    val packageFilter: Set<String> = emptySet(),
    val keepMaxPerApp: Int = 0
)

data class BulkDeleteResult(
    val deletedCount: Int,
    val skippedProtectedCount: Int,
    val keptLatestCount: Int,
    val freedBytes: Long
)

/**
 * Raw PackageManager visibility diagnostic dump (including MIUI GET_INSTALLED_APPS check).
 */
data class RawPackageVisibilityEntry(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val isSystem: Boolean,
    val isEnabled: Boolean,
    val installerPackage: String
)

data class RawPackageVisibilityReport(
    val generatedAtIso: String,
    val totalVisible: Int,
    val userAppsCount: Int,
    val systemAppsCount: Int,
    val disabledCount: Int,
    val miuiGetInstalledAppsStatus: String,
    val entries: List<RawPackageVisibilityEntry>,
    val shareableText: String
)

/**
 * Standalone saved APK / split bundle entry under `<Vault>/saved_apks/`.
 */
data class SavedApkEntry(
    val fileName: String,
    val absolutePath: String,
    val packageName: String,
    val versionName: String,
    val sizeBytes: Long,
    val sha256: String,
    val savedAtMs: Long
)

/**
 * Result of root GMS FCM/IID token cleanup for repaired push notifications.
 */
data class GmsCleanupResult(
    val packagesProcessed: Int,
    val filesDeleted: Int,
    val failedPackages: List<String> = emptyList()
)

/**
 * Offline SMS/MMS conversation & chat message models decoded from local backups.
 */
data class OfflineConversationSummary(
    val threadId: String,
    val address: String,
    val displayName: String,
    val snippet: String,
    val messageCount: Int,
    val lastDateMs: Long
)

data class OfflineChatMessage(
    val address: String,
    val body: String,
    val dateMs: Long,
    val isSent: Boolean,
    val typeCode: Int,
    val subject: String = "",
    val rawJson: String = ""
)

/**
 * Persistent diagnostic log entry (Room `SLog`).
 */
data class DiagnosticLogEntry(
    val id: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
    val level: String = "INFO", // DEBUG | INFO | WARN | ERROR
    val category: String = "GENERAL",
    val tag: String = "RevBackup",
    val message: String,
    val detail: String = ""
)

/**
 * Android 15+ 6-hour rolling 24h dataSync FGS runtime quota ledger models.
 */
data class FgsRuntimeEntry(
    val sessionId: String,
    val startMs: Long,
    val endMs: Long,
    val outcome: String  // running | completed | cancelled | timeout | interrupted | error
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

data class FgsQuotaStatus(
    val usedMsInLast24h: Long,
    val maxQuotaMs: Long = SIX_HOURS_MS,
    val remainingMs: Long = (SIX_HOURS_MS - usedMsInLast24h).coerceAtLeast(0L),
    val nearLimit: Boolean = usedMsInLast24h >= WARNING_THRESHOLD_MS,
    val exhausted: Boolean = usedMsInLast24h >= SIX_HOURS_MS,
    val timeoutCount24h: Int = 0,
    val recentSessions: List<FgsRuntimeEntry> = emptyList()
) {
    companion object {
        const val SIX_HOURS_MS = 6L * 60L * 60L * 1000L
        const val WARNING_THRESHOLD_MS = 5L * 60L * 60L * 1000L
        const val WINDOW_24H_MS = 24L * 60L * 60L * 1000L
    }
}

/**
 * Persisted operation error summary (`TaskErrors.txt`) surviving OS process death.
 */
data class PersistedTaskError(
    val id: String,
    val timestampMs: Long,
    val opTitle: String,
    val opType: String,
    val item: String = "",
    val errorMessage: String,
    val summaryDetail: String = ""
)
