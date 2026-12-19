package com.revbackup.core.engine

import android.content.pm.PackageManager
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupMode
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.CompressionCodec
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.privilege.PrivilegeManager
import com.revbackup.core.security.RevSecurityGuards
import java.util.Locale

/**
 * Swift Backup v5.1.1 Quick Actions engine (`101..104`, `201..203`, `301`, `302`, plus
 * Messages/Calls/Folders quick action keys) shared by scheduled quick-action jobs and
 * pinned launcher shortcuts.
 */
object RevQuickActionsEngine {

    const val ID_BACKUP_ALL_APPS = 101
    const val ID_BACKUP_PENDING_APPS = 102
    const val ID_BACKUP_UPDATED_APPS = 103
    const val ID_BACKUP_REDO_APPS = 104
    const val ID_RESTORE_ALL_APPS = 201
    const val ID_RESTORE_MISSING_APPS = 202
    const val ID_RESTORE_NEW_VERSIONS_APPS = 203
    const val ID_DELETE_BACKUPS_UNINSTALLED_APPS = 301
    const val ID_ENABLE_DISABLE_APPS = 302

    const val KEY_BACKUP_MESSAGES = "ID_BACKUP_MESSAGES"
    const val KEY_RESTORE_MESSAGES = "ID_RESTORE_MESSAGES"
    const val KEY_BACKUP_CALLS = "ID_BACKUP_CALLS"
    const val KEY_RESTORE_CALLS = "ID_RESTORE_CALLS"
    const val KEY_BACKUP_FOLDERS = "ID_BACKUP_FOLDERS"
    const val KEY_RESTORE_FOLDERS = "ID_RESTORE_FOLDERS"

    const val FILTER_USER = "user"
    const val FILTER_SYSTEM = "system"
    const val FILTER_FAVORITE = "favorite"

    data class QuickActionExecutionResult(
        val runStatus: OperationRunStatus,
        val succeededCount: Int,
        val failedCount: Int,
        val summary: String,
        val errorMessage: String = "",
        val opid: String = ""
    )

    fun resolveAppQuickActionId(rawKeyOrId: String): Int? {
        val trimmed = rawKeyOrId.trim()
        trimmed.toIntOrNull()?.let { num ->
            if (num in setOf(101, 102, 103, 104, 201, 202, 203, 301, 302)) return num
        }
        return when (trimmed.uppercase(Locale.US)) {
            "ID_BACKUP_ALL_APPS", "BACKUP_ALL", "BACKUP_ALL_APPS" -> ID_BACKUP_ALL_APPS
            "ID_BACKUP_PENDING_APPS", "BACKUP_UNBACKED", "BACKUP_PENDING", "BACKUP_PENDING_APPS" -> ID_BACKUP_PENDING_APPS
            "ID_BACKUP_UPDATED_APPS", "BACKUP_UPDATED", "BACKUP_UPDATED_APPS" -> ID_BACKUP_UPDATED_APPS
            "ID_BACKUP_REDO_APPS", "BACKUP_REDO", "BACKUP_REDO_APPS" -> ID_BACKUP_REDO_APPS
            "ID_RESTORE_ALL_APPS", "RESTORE_APPS", "RESTORE_ALL_APPS" -> ID_RESTORE_ALL_APPS
            "ID_RESTORE_MISSING_APPS", "RESTORE_MISSING", "RESTORE_MISSING_APPS" -> ID_RESTORE_MISSING_APPS
            "ID_RESTORE_NEW_VERSIONS_APPS", "RESTORE_NEW_VERSIONS", "RESTORE_NEWER_APPS" -> ID_RESTORE_NEW_VERSIONS_APPS
            "ID_DELETE_BACKUPS_UNINSTALLED_APPS", "DELETE_UNINSTALLED_BACKUPS" -> ID_DELETE_BACKUPS_UNINSTALLED_APPS
            "ID_ENABLE_DISABLE_APPS_APPS", "ID_ENABLE_DISABLE_APPS", "ENABLE_DISABLE_APPS" -> ID_ENABLE_DISABLE_APPS
            else -> null
        }
    }

    fun normalizeAllowedAppTypes(raw: Collection<String>): Set<String> {
        val normalized = linkedSetOf<String>()
        for (token in raw) {
            when (token.trim().lowercase(Locale.US)) {
                "user", "users" -> normalized.add(FILTER_USER)
                "system", "bundled" -> normalized.add(FILTER_SYSTEM)
                "favorite", "favorites", "fav", "favs" -> normalized.add(FILTER_FAVORITE)
            }
        }
        return normalized.ifEmpty { setOf(FILTER_USER) }
    }

    /**
     * Exact Swift v5.1.1 `Lzc7.a(allowUser, allowSystem, allowFavorite, app)` union predicate:
     * `(allowUser && !app.isSystem) || (allowSystem && app.isSystem) || (allowFavorite && isFavorite)`
     */
    fun matchesAllowedAppTypes(
        isSystem: Boolean,
        packageName: String,
        allowedTypes: Set<String>,
        favoritePackages: Set<String>
    ): Boolean {
        val norm = normalizeAllowedAppTypes(allowedTypes)
        val allowUser = FILTER_USER in norm
        val allowSystem = FILTER_SYSTEM in norm
        val allowFav = FILTER_FAVORITE in norm
        if (allowUser && !isSystem) return true
        if (allowSystem && isSystem) return true
        if (allowFav && packageName in favoritePackages) return true
        return false
    }

    /**
     * Deduplicates by `(userId, packageName)` and sorts case-insensitively by label (`String.CASE_INSENSITIVE_ORDER`)
     * then `packageName`, matching Swift `ScheduleAppsLoader` (`Loe7`).
     */
    fun deduplicateAndSortApps(apps: Iterable<AppEntry>): List<AppEntry> {
        val seen = HashSet<String>()
        val unique = ArrayList<AppEntry>()
        for (app in apps) {
            val key = "${app.userId}:${app.packageName}"
            if (seen.add(key)) {
                unique.add(app)
            }
        }
        return unique.sortedWith(
            Comparator<AppEntry> { a, b ->
                val cmp = String.CASE_INSENSITIVE_ORDER.compare(a.label, b.label)
                if (cmp != 0) cmp else a.packageName.compareTo(b.packageName)
            }.thenBy { it.userId }
        )
    }

    /**
     * Compiles target [AppEntry] list for app-backup quick actions (`101..104`) and enable/disable (`302`).
     * Enforces installed-only, excludes blacklisted/protected packages, applies the `USER | SYSTEM | FAVORITE`
     * union filter, deduplicates, and sorts case-insensitively by label.
     */
    fun selectAppsForQuickAction(
        actionId: Int,
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        allowedTypes: Set<String>,
        favoritePackages: Set<String>,
        selfPackageName: String = ""
    ): List<AppEntry> {
        val latestBackupByPkg = backups
            .groupBy { "${it.userId}:${it.packageName}" }
            .mapValues { (_, list) -> list.maxByOrNull { it.createdAt } }

        val eligibleInstalled = apps.filter { app ->
            app.isInstalled &&
                !app.excluded &&
                (selfPackageName.isBlank() || app.packageName != selfPackageName) &&
                !RevSecurityGuards.isProtectedDaemonTarget(app.packageName) &&
                matchesAllowedAppTypes(app.isSystem, app.packageName, allowedTypes, favoritePackages)
        }

        val selected = when (actionId) {
            ID_BACKUP_ALL_APPS, ID_ENABLE_DISABLE_APPS -> eligibleInstalled
            ID_BACKUP_PENDING_APPS -> eligibleInstalled.filter { app ->
                latestBackupByPkg["${app.userId}:${app.packageName}"] == null && app.backupCount <= 0
            }
            ID_BACKUP_REDO_APPS -> eligibleInstalled.filter { app ->
                latestBackupByPkg["${app.userId}:${app.packageName}"] != null || app.backupCount > 0
            }
            ID_BACKUP_UPDATED_APPS -> eligibleInstalled.filter { app ->
                val latest = latestBackupByPkg["${app.userId}:${app.packageName}"]
                latest != null && app.versionCode > latest.versionCode
            }
            else -> emptyList()
        }
        return deduplicateAndSortApps(selected)
    }

    /**
     * Compiles newest [BackupRecord] per `(userId, packageName)` for restore quick actions (`201..203`).
     */
    fun selectBackupsForRestoreQuickAction(
        actionId: Int,
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        allowedTypes: Set<String>,
        favoritePackages: Set<String>,
        excludedPackages: Set<String> = emptySet(),
        selfPackageName: String = ""
    ): List<BackupRecord> {
        val appByKey = apps.associateBy { "${it.userId}:${it.packageName}" }
        val appByPkg = apps.associateBy { it.packageName }

        val newestPerPkg = backups
            .filter { rec ->
                rec.packageName !in excludedPackages &&
                    (selfPackageName.isBlank() || rec.packageName != selfPackageName) &&
                    !RevSecurityGuards.isProtectedDaemonTarget(rec.packageName)
            }
            .groupBy { "${it.userId}:${it.packageName}" }
            .values
            .mapNotNull { list -> list.maxByOrNull { it.createdAt } }

        val filtered = newestPerPkg.filter { rec ->
            val installedApp = appByKey["${rec.userId}:${rec.packageName}"] ?: appByPkg[rec.packageName]
            val isSystem = installedApp?.isSystem ?: false
            if (installedApp?.excluded == true) return@filter false
            if (!matchesAllowedAppTypes(isSystem, rec.packageName, allowedTypes, favoritePackages)) {
                return@filter false
            }
            val isCurrentlyInstalled = installedApp?.isInstalled == true
            when (actionId) {
                ID_RESTORE_ALL_APPS -> true
                ID_RESTORE_MISSING_APPS -> !isCurrentlyInstalled
                ID_RESTORE_NEW_VERSIONS_APPS -> installedApp != null && installedApp.isInstalled && rec.versionCode > installedApp.versionCode
                else -> false
            }
        }

        return filtered.sortedWith(
            Comparator<BackupRecord> { a, b ->
                val cmp = String.CASE_INSENSITIVE_ORDER.compare(a.label.ifBlank { a.packageName }, b.label.ifBlank { b.packageName })
                if (cmp != 0) cmp else a.packageName.compareTo(b.packageName)
            }.thenBy { it.userId }
        )
    }

    /**
     * Selects deletable (unlocked & unpinned) local [BackupRecord]s belonging to uninstalled apps for action `301`.
     */
    fun selectUninstalledBackupsForDelete(
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        allowedTypes: Set<String>,
        favoritePackages: Set<String>
    ): List<BackupRecord> {
        val installedByKey = apps.filter { it.isInstalled }.associateBy { "${it.userId}:${it.packageName}" }
        val installedPkgs = apps.filter { it.isInstalled }.map { it.packageName }.toSet()
        val anyAppMeta = apps.associateBy { it.packageName }

        return backups.filter { rec ->
            val isInstalled = "${rec.userId}:${rec.packageName}" in installedByKey || rec.packageName in installedPkgs
            if (isInstalled) return@filter false
            if (rec.locked || rec.pinned) return@filter false
            val isSystem = anyAppMeta[rec.packageName]?.isSystem ?: false
            matchesAllowedAppTypes(isSystem, rec.packageName, allowedTypes, favoritePackages)
        }
    }

    internal suspend fun executeQuickAction(
        actionKeyOrId: String,
        allowedTypes: Set<String>,
        enableTargetState: Boolean?,
        destId: String,
        awaitCompletion: Boolean,
        env: EngineEnvironment,
        store: RevVaultStore,
        browser: RevVaultBrowserEngine,
        appEngine: RevAppBackupEngine,
        phoneDataEngine: RevPhoneDataEngine,
        backupCoordinator: RevBackupRestoreCoordinator,
        specialCoordinator: RevSpecialAndPathCoordinator,
        tracker: RevOperationTracker,
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        isRooted: Boolean
    ): QuickActionExecutionResult {
        val cfg = store.readConfig()
        val normKey = actionKeyOrId.trim().uppercase(Locale.US)

        // Special phone-data / folder quick actions
        when (normKey) {
            KEY_BACKUP_MESSAGES -> {
                val prefs = env.readHostPrefs()
                val pass = if (prefs.messagesEncrypt) store.readGlobalPassphrase() else ""
                val opid = specialCoordinator.startSpecialBackup(listOf("messages"), pass, destId)
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                return QuickActionExecutionResult(OperationRunStatus.SUCCESS, 1, 0, "Messages backup started", opid = opid)
            }
            KEY_RESTORE_MESSAGES -> {
                val latest = phoneDataEngine.listSpecialBackupsLocal()
                    .filter { "messages" in RevPhoneDataEngine.normalizeCategories(it.categories) }
                    .maxByOrNull { it.createdAt }
                    ?: return QuickActionExecutionResult(OperationRunStatus.FAILED, 0, 1, "No local messages backup found", "ERR_NOT_FOUND")
                val opid = specialCoordinator.startSpecialRestore(latest.ref, listOf("messages"), store.readGlobalPassphrase())
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                return QuickActionExecutionResult(OperationRunStatus.SUCCESS, 1, 0, "Messages restore started", opid = opid)
            }
            KEY_BACKUP_CALLS -> {
                val prefs = env.readHostPrefs()
                val pass = if (prefs.callLogsEncrypt) store.readGlobalPassphrase() else ""
                val opid = specialCoordinator.startSpecialBackup(listOf("call_logs"), pass, destId)
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                return QuickActionExecutionResult(OperationRunStatus.SUCCESS, 1, 0, "Call logs backup started", opid = opid)
            }
            KEY_RESTORE_CALLS -> {
                val latest = phoneDataEngine.listSpecialBackupsLocal()
                    .filter { "call_logs" in RevPhoneDataEngine.normalizeCategories(it.categories) }
                    .maxByOrNull { it.createdAt }
                    ?: return QuickActionExecutionResult(OperationRunStatus.FAILED, 0, 1, "No local call logs backup found", "ERR_NOT_FOUND")
                val opid = specialCoordinator.startSpecialRestore(latest.ref, listOf("call_logs"), store.readGlobalPassphrase())
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                return QuickActionExecutionResult(OperationRunStatus.SUCCESS, 1, 0, "Call logs restore started", opid = opid)
            }
            KEY_BACKUP_FOLDERS -> {
                val folders = store.unifiedStore.listFolderItems()
                if (folders.isEmpty()) {
                    return QuickActionExecutionResult(OperationRunStatus.SUCCESS, 0, 0, "No configured folders to back up")
                }
                val prefs = env.readHostPrefs()
                val pass = if (cfg.foldersEncrypt && prefs.foldersEncrypt) store.readGlobalPassphrase() else ""
                var lastOpId = ""
                var started = 0
                for (f in folders) {
                    val safUri = f.safTreeUri.trim()
                    val path = f.sourcePath.trim()
                    if (safUri.startsWith("content://")) {
                        lastOpId = specialCoordinator.startSafPathBackup(android.net.Uri.parse(safUri), pass, destId)
                        if (awaitCompletion) tracker.runningJobs[lastOpId]?.join()
                        started++
                        continue
                    }
                    if (path.isBlank()) continue
                    val folderId = com.revbackup.core.store.UnifiedManifestCodec.computeFolderId(path)
                    val usesInc = store.unifiedStore.listFolderUnifiedBackups(folderId)
                        .any { it.folderMeta?.engine == "revcore-incremental" }
                    lastOpId = specialCoordinator.startPathBackup(
                        sourcePath = path,
                        compression = cfg.folderCompression,
                        password = pass,
                        destId = destId,
                        mode = if (usesInc) "incremental" else "full"
                    )
                    if (awaitCompletion) tracker.runningJobs[lastOpId]?.join()
                    started++
                }
                return QuickActionExecutionResult(OperationRunStatus.SUCCESS, started, 0, "Backed up $started folder(s)", opid = lastOpId)
            }
            KEY_RESTORE_FOLDERS -> {
                val latestPerPath = browser.listPathBackups()
                    .groupBy { it.sourcePath }
                    .values
                    .mapNotNull { list -> list.maxByOrNull { it.createdAt } }
                if (latestPerPath.isEmpty()) {
                    return QuickActionExecutionResult(OperationRunStatus.FAILED, 0, 1, "No local folder backups found", "ERR_NOT_FOUND")
                }
                val pass = store.readGlobalPassphrase()
                var lastOpId = ""
                for (rec in latestPerPath) {
                    lastOpId = specialCoordinator.startPathRestore(rec.ref, pass)
                    if (awaitCompletion) tracker.runningJobs[lastOpId]?.join()
                }
                return QuickActionExecutionResult(OperationRunStatus.SUCCESS, latestPerPath.size, 0, "Restored ${latestPerPath.size} folder(s)", opid = lastOpId)
            }
        }

        val actionId = resolveAppQuickActionId(actionKeyOrId)
            ?: return QuickActionExecutionResult(
                runStatus = OperationRunStatus.FAILED,
                succeededCount = 0,
                failedCount = 1,
                summary = "Unsupported quick action: $actionKeyOrId",
                errorMessage = "ERR_INVALID_QUICK_ACTION: $actionKeyOrId"
            )

        val normTypes = normalizeAllowedAppTypes(allowedTypes)
        val (_, backend) = PrivilegeManager.resolveProviderAndBackend(env.appContext)

        return when (actionId) {
            ID_BACKUP_ALL_APPS, ID_BACKUP_PENDING_APPS, ID_BACKUP_UPDATED_APPS, ID_BACKUP_REDO_APPS -> {
                val targets = selectAppsForQuickAction(
                    actionId = actionId,
                    apps = apps,
                    backups = backups,
                    allowedTypes = normTypes,
                    favoritePackages = cfg.favoritePackages,
                    selfPackageName = env.appContext.packageName
                )
                if (targets.isEmpty()) {
                    return QuickActionExecutionResult(
                        runStatus = OperationRunStatus.SUCCESS,
                        succeededCount = 0,
                        failedCount = 0,
                        summary = "No apps matching quick action $actionId"
                    )
                }
                val items = if (isRooted) {
                    setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PERMISSIONS)
                } else if (backend != null) {
                    setOf(BackupItemType.APK, BackupItemType.EXTERNAL, BackupItemType.OBB, BackupItemType.MEDIA, BackupItemType.PERMISSIONS)
                } else {
                    setOf(BackupItemType.APK, BackupItemType.MEDIA)
                }
                val opid = backupCoordinator.startBatchBackup(
                    apps = targets,
                    template = BackupRequest(
                        packageName = "",
                        mode = BackupMode.FULL,
                        compression = CompressionCodec.fromApiKey(cfg.compression),
                        items = items,
                        destId = destId,
                        encryptData = cfg.encryptDataDefault,
                        verify = cfg.verifyByDefault,
                        manual = false,
                        multipleBackupStrategy = cfg.multipleBackupStrategy,
                        perPartSizeLimits = cfg.perPartSizeLimits,
                        includeMagiskDenyList = cfg.includeMagiskDenyList
                    )
                )
                if (!awaitCompletion) {
                    return QuickActionExecutionResult(
                        runStatus = OperationRunStatus.SUCCESS,
                        succeededCount = targets.size,
                        failedCount = 0,
                        summary = "Started quick action $actionId for ${targets.size} app(s)",
                        opid = opid
                    )
                }
                awaitTrackerOutcome(tracker, opid, "Quick action $actionId (${targets.size} app(s))")
            }

            ID_RESTORE_ALL_APPS, ID_RESTORE_MISSING_APPS, ID_RESTORE_NEW_VERSIONS_APPS -> {
                val targets = selectBackupsForRestoreQuickAction(
                    actionId = actionId,
                    apps = apps,
                    backups = backups,
                    allowedTypes = normTypes,
                    favoritePackages = cfg.favoritePackages,
                    excludedPackages = cfg.excludedPackages,
                    selfPackageName = env.appContext.packageName
                )
                if (targets.isEmpty()) {
                    return QuickActionExecutionResult(
                        runStatus = OperationRunStatus.SUCCESS,
                        succeededCount = 0,
                        failedCount = 0,
                        summary = "No backups matching quick action $actionId"
                    )
                }
                val items = if (isRooted) {
                    setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.EXTERNAL, BackupItemType.OBB, BackupItemType.MEDIA, BackupItemType.PERMISSIONS)
                } else if (backend != null) {
                    setOf(BackupItemType.APK, BackupItemType.EXTERNAL, BackupItemType.OBB, BackupItemType.MEDIA, BackupItemType.PERMISSIONS)
                } else {
                    setOf(BackupItemType.APK, BackupItemType.MEDIA)
                }
                val opid = backupCoordinator.startBatchRestore(
                    backups = targets,
                    items = items,
                    password = store.readGlobalPassphrase()
                )
                if (!awaitCompletion) {
                    return QuickActionExecutionResult(
                        runStatus = OperationRunStatus.SUCCESS,
                        succeededCount = targets.size,
                        failedCount = 0,
                        summary = "Started restore quick action $actionId for ${targets.size} app(s)",
                        opid = opid
                    )
                }
                awaitTrackerOutcome(tracker, opid, "Restore quick action $actionId (${targets.size} app(s))")
            }

            ID_DELETE_BACKUPS_UNINSTALLED_APPS -> {
                val candidates = selectUninstalledBackupsForDelete(
                    apps = apps,
                    backups = backups,
                    allowedTypes = normTypes,
                    favoritePackages = cfg.favoritePackages
                )
                if (candidates.isEmpty()) {
                    return QuickActionExecutionResult(
                        runStatus = OperationRunStatus.SUCCESS,
                        succeededCount = 0,
                        failedCount = 0,
                        summary = "No uninstalled app backups to delete"
                    )
                }
                var deleted = 0
                var failed = 0
                for (rec in candidates) {
                    if (appEngine.deleteBackup(rec.ref)) deleted++ else failed++
                }
                val status = when {
                    failed == 0 -> OperationRunStatus.SUCCESS
                    deleted > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                    else -> OperationRunStatus.FAILED
                }
                QuickActionExecutionResult(
                    runStatus = status,
                    succeededCount = deleted,
                    failedCount = failed,
                    summary = "Deleted $deleted backup(s) of uninstalled apps" + if (failed > 0) " ($failed failed)" else "",
                    errorMessage = if (failed > 0) "$failed backup(s) could not be deleted" else ""
                )
            }

            ID_ENABLE_DISABLE_APPS -> {
                if (backend == null) {
                    return QuickActionExecutionResult(
                        runStatus = OperationRunStatus.FAILED,
                        succeededCount = 0,
                        failedCount = 1,
                        summary = "Enable/disable apps requires Root or Shizuku",
                        errorMessage = "ERR_PRIVILEGE_REQUIRED: Root or Shizuku required"
                    )
                }
                val targets = selectAppsForQuickAction(
                    actionId = actionId,
                    apps = apps,
                    backups = backups,
                    allowedTypes = normTypes,
                    favoritePackages = cfg.favoritePackages,
                    selfPackageName = env.appContext.packageName
                )
                if (targets.isEmpty()) {
                    return QuickActionExecutionResult(
                        runStatus = OperationRunStatus.SUCCESS,
                        succeededCount = 0,
                        failedCount = 0,
                        summary = "No matching apps to enable/disable"
                    )
                }
                var okCount = 0
                var failCount = 0
                for (app in targets) {
                    val shouldEnable = enableTargetState ?: !app.isEnabled
                    val newState = if (shouldEnable) {
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    } else {
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    }
                    val applied = runCatching {
                        RevDaemonClient.setPackageEnabledState(env.appContext, backend, app.packageName, app.userId, newState)
                    }.getOrDefault(false)
                    if (applied) okCount++ else failCount++
                }
                val status = when {
                    failCount == 0 -> OperationRunStatus.SUCCESS
                    okCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                    else -> OperationRunStatus.FAILED
                }
                QuickActionExecutionResult(
                    runStatus = status,
                    succeededCount = okCount,
                    failedCount = failCount,
                    summary = "Updated enabled state for $okCount/${targets.size} app(s)",
                    errorMessage = if (failCount > 0) "$failCount app(s) failed state change" else ""
                )
            }

            else -> QuickActionExecutionResult(
                runStatus = OperationRunStatus.FAILED,
                succeededCount = 0,
                failedCount = 1,
                summary = "Quick action $actionId not supported",
                errorMessage = "ERR_INVALID_QUICK_ACTION"
            )
        }
    }

    private suspend fun awaitTrackerOutcome(
        tracker: RevOperationTracker,
        opid: String,
        label: String
    ): QuickActionExecutionResult {
        if (opid.isBlank()) {
            return QuickActionExecutionResult(OperationRunStatus.FAILED, 0, 1, "$label failed to start", "Failed to start")
        }
        tracker.runningJobs[opid]?.join()
        val op = tracker.activeOps.value.firstOrNull { it.opid == opid }
            ?: return QuickActionExecutionResult(OperationRunStatus.FAILED, 0, 1, "$label lost progress state", "Missing operation result", opid)
        val failCount = op.fails.values.sum().let { f ->
            if (f > 0) f else op.partResults.count { it.status == PartOutcomeStatus.FAILED }
        }
        val okCount = if (op.of > 0) op.n else op.partResults.count { it.status == PartOutcomeStatus.SUCCESS }.let { c ->
            if (c > 0) c else if (op.ok) 1 else 0
        }
        val status = when {
            op.runStatus == OperationRunStatus.CANCELLED || op.phase == "cancelled" -> OperationRunStatus.FAILED
            op.runStatus == OperationRunStatus.FAILED || !op.ok -> OperationRunStatus.FAILED
            op.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES -> OperationRunStatus.COMPLETED_WITH_ISSUES
            else -> OperationRunStatus.SUCCESS
        }
        val err = op.errorMessage.ifBlank { if (status == OperationRunStatus.FAILED) op.summaryDetail else "" }
        return QuickActionExecutionResult(
            runStatus = status,
            succeededCount = okCount,
            failedCount = if (status == OperationRunStatus.FAILED) maxOf(1, failCount) else failCount,
            summary = op.summaryDetail.ifBlank { label },
            errorMessage = err,
            opid = opid
        )
    }
}
