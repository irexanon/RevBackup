package com.revbackup.core.engine

import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.AppFilterCriteria
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.privilege.Capability
import com.revbackup.core.privilege.PrivilegeProvider
import com.revbackup.core.privilege.SecurityValidators
import com.revbackup.core.security.RevSecurityGuards

/**
 * Capability-driven backup & restore planner.
 * Never checks mode names directly — only asks [PrivilegeProvider] which capabilities exist,
 * returning explicit enabled/skipped/unavailable entries with human-readable reasons.
 */
data class PlannedPart(
    val itemType: BackupItemType,
    val status: PlanPartStatus,
    val reason: String = ""
)

enum class PlanPartStatus {
    INCLUDED,
    SKIPPED_UNCHANGED,
    UNAVAILABLE_MODE,
    SKIPPED_INVALID
}

data class BackupPlan(
    val packageName: String,
    val allowed: Boolean,
    val blockReason: String = "",
    val parts: List<PlannedPart> = emptyList()
) {
    val includedItems: Set<BackupItemType>
        get() = parts.filter { it.status == PlanPartStatus.INCLUDED }.map { it.itemType }.toSet()
}

object BackupPlanner {

    fun planAppBackup(
        app: AppEntry,
        requestedItems: Set<BackupItemType>,
        provider: PrivilegeProvider,
        latestBackup: BackupRecord? = null,
        skipIfUnchanged: Boolean = false,
        maxSizeMb: Int = 0
    ): BackupPlan {
        if (!SecurityValidators.isValidPackageName(app.packageName)) {
            return BackupPlan(
                packageName = app.packageName,
                allowed = false,
                blockReason = "Invalid package name."
            )
        }
        val skipPkgReason = RevSecurityGuards.skipReasonForPackage(app.packageName, provider.mode)
        if (skipPkgReason != null) {
            return BackupPlan(
                packageName = app.packageName,
                allowed = false,
                blockReason = skipPkgReason,
                parts = requestedItems.map { PlannedPart(it, PlanPartStatus.UNAVAILABLE_MODE, skipPkgReason) }
            )
        }
        if (!app.isInstalled) {
            return BackupPlan(
                packageName = app.packageName,
                allowed = false,
                blockReason = "App is not currently installed."
            )
        }
        if (maxSizeMb > 0 && app.apkSizeBytes > maxSizeMb.toLong() * 1024L * 1024L) {
            return BackupPlan(
                packageName = app.packageName,
                allowed = false,
                blockReason = "Exceeds per-app max size limit ($maxSizeMb MiB)."
            )
        }

        val parts = requestedItems.map { item ->
            val requiredCap = requiredBackupCapability(item)
            val missing = requiredCap?.let { provider.missingReason(it) }
            when {
                missing != null -> PlannedPart(item, PlanPartStatus.UNAVAILABLE_MODE, missing)
                skipIfUnchanged && isApkUnchanged(app, latestBackup, item) ->
                    PlannedPart(item, PlanPartStatus.SKIPPED_UNCHANGED, "Matches latest backup version.")
                else -> PlannedPart(item, PlanPartStatus.INCLUDED)
            }
        }
        return BackupPlan(
            packageName = app.packageName,
            allowed = parts.any { it.status == PlanPartStatus.INCLUDED },
            blockReason = if (parts.none { it.status == PlanPartStatus.INCLUDED }) {
                "No requested parts can be backed up in the current mode."
            } else "",
            parts = parts
        )
    }

    fun planAppRestore(
        record: BackupRecord,
        requestedItems: Set<BackupItemType>,
        provider: PrivilegeProvider
    ): BackupPlan {
        if (!SecurityValidators.isValidPackageName(record.packageName)) {
            return BackupPlan(
                packageName = record.packageName,
                allowed = false,
                blockReason = "Invalid package name in backup record."
            )
        }
        val skipPkgReason = RevSecurityGuards.skipReasonForPackage(record.packageName, provider.mode)
        if (skipPkgReason != null) {
            return BackupPlan(
                packageName = record.packageName,
                allowed = false,
                blockReason = skipPkgReason,
                parts = requestedItems.map { PlannedPart(it, PlanPartStatus.UNAVAILABLE_MODE, skipPkgReason) }
            )
        }
        val parts = requestedItems.map { item ->
            val requiredCap = requiredRestoreCapability(item)
            val missing = requiredCap?.let { provider.missingReason(it) }
            if (missing != null) {
                PlannedPart(item, PlanPartStatus.UNAVAILABLE_MODE, missing)
            } else {
                PlannedPart(item, PlanPartStatus.INCLUDED)
            }
        }
        return BackupPlan(
            packageName = record.packageName,
            allowed = parts.any { it.status == PlanPartStatus.INCLUDED },
            blockReason = if (parts.none { it.status == PlanPartStatus.INCLUDED }) {
                "No requested parts can be restored in the current mode."
            } else "",
            parts = parts
        )
    }

    fun filterApps(
        apps: List<AppEntry>,
        criteria: AppFilterCriteria,
        appTags: Map<String, List<String>> = emptyMap(),
        favoritePackages: Set<String> = emptySet()
    ): List<AppEntry> {
        val q = criteria.searchQuery.trim().lowercase()
        val label = criteria.labelFilter.trim()
        return apps.filter { app ->
            if (!criteria.includeUser && !app.isSystem) return@filter false
            if (!criteria.includeSystem && app.isSystem) return@filter false
            if (criteria.favoritesOnly && app.packageName !in favoritePackages) return@filter false
            if (label.isNotEmpty()) {
                val tags = appTags[app.packageName].orEmpty()
                if (tags.none { it.equals(label, ignoreCase = true) }) return@filter false
            }
            if (q.isNotEmpty()) {
                val match = app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q)
                if (!match) return@filter false
            }
            true
        }
    }

    fun isAppUnchanged(app: AppEntry, latest: BackupRecord?): Boolean {
        if (latest == null) return false
        if (latest.versionCode != app.versionCode || latest.versionName != app.versionName) return false
        val baseApkLen = app.sourceDir.takeIf { it.isNotBlank() }?.let { java.io.File(it).takeIf(java.io.File::isFile)?.length() } ?: app.apkSizeBytes
        val dir = latest.ref.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
        if (dir != null && com.revbackup.core.sba.SbaLayoutManager.isSbaBackupDir(dir) &&
            !com.revbackup.core.sba.SbaLayoutManager.isLegacyBackupDir(dir)
        ) {
            val meta = runCatching { com.revbackup.core.sba.SbaLayoutManager.readMetadata(dir) }.getOrNull()
            val savedBaseLen = meta?.parts?.get(com.revbackup.core.sba.SbaContainerFormat.PART_APP)?.sizeMirrored ?: 0L
            if (savedBaseLen > 0L && baseApkLen > 0L && savedBaseLen != baseApkLen) return false
            val savedHasSplits = com.revbackup.core.sba.SbaLayoutManager.findPartFile(
                dir, com.revbackup.core.sba.SbaContainerFormat.PART_SPLITS, app.packageName
            ) != null
            if (savedHasSplits != app.isSplitApk) return false
        }
        return true
    }

    private fun isApkUnchanged(app: AppEntry, latest: BackupRecord?, item: BackupItemType): Boolean {
        if (latest == null || item != BackupItemType.APK) return false
        return latest.versionCode > 0L && isAppUnchanged(app, latest)
    }

    private fun requiredBackupCapability(item: BackupItemType): Capability? = when (item) {
        BackupItemType.APK -> Capability.BACKUP_APK
        BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PROFILES -> Capability.READ_APP_DATA
        BackupItemType.EXTERNAL, BackupItemType.OBB -> Capability.READ_EXT_DATA
        BackupItemType.MEDIA -> Capability.READ_MEDIA_STORAGE
        BackupItemType.PERMISSIONS -> Capability.GRANT_PERMISSIONS
        BackupItemType.SSAID -> Capability.READ_SSAID
    }

    private fun requiredRestoreCapability(item: BackupItemType): Capability? = when (item) {
        BackupItemType.APK -> null // Standard prompt OR silent install depending on provider
        BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PROFILES -> Capability.WRITE_APP_DATA
        BackupItemType.EXTERNAL, BackupItemType.OBB -> Capability.WRITE_EXT_DATA
        BackupItemType.MEDIA -> Capability.READ_MEDIA_STORAGE
        BackupItemType.PERMISSIONS -> Capability.GRANT_PERMISSIONS
        BackupItemType.SSAID -> Capability.READ_SSAID
    }
}
