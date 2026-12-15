package com.revbackup.core.store

import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BulkDeleteOptions
import com.revbackup.core.model.BulkDeleteResult
import com.revbackup.core.model.MultipleBackupStrategy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Resolves conditional multiple-backup creation vs. in-place update, retention strategy mapping,
 * and safe bulk deletion preserving protected/latest snapshots.
 */
object RevMultipleBackupEngine {

    enum class BackupPlacementAction {
        /** Create a brand-new dated snapshot directory. */
        CREATE_NEW_SNAPSHOT,
        /** Replace/update the latest non-locked snapshot in place. */
        UPDATE_LATEST_IN_PLACE
    }

    data class PlacementDecision(
        val action: BackupPlacementAction,
        val replaceRef: String? = null,
        val reason: String
    )

    /**
     * Evaluates [strategy] against the existing backups for [app].
     * Protected/locked snapshots are NEVER overwritten in place.
     */
    fun decidePlacement(
        strategy: MultipleBackupStrategy,
        app: AppEntry,
        existingBackups: List<BackupRecord>,
        dataChangedSinceLatest: Boolean
    ): PlacementDecision {
        val sorted = existingBackups.sortedByDescending { it.createdAt }
        val latest = sorted.firstOrNull()
            ?: return PlacementDecision(BackupPlacementAction.CREATE_NEW_SNAPSHOT, null, "First backup for app")

        val apkChanged = (app.versionCode > 0L && latest.versionCode > 0L && app.versionCode != latest.versionCode) ||
            (app.versionName.isNotBlank() && latest.versionName.isNotBlank() && app.versionName != latest.versionName)

        val latestMutable = !latest.locked && !latest.pinned

        return when (strategy) {
            MultipleBackupStrategy.SINGLE -> {
                if (latestMutable) {
                    PlacementDecision(
                        BackupPlacementAction.UPDATE_LATEST_IN_PLACE,
                        latest.ref,
                        "Single-backup mode updates latest snapshot"
                    )
                } else {
                    PlacementDecision(
                        BackupPlacementAction.CREATE_NEW_SNAPSHOT,
                        null,
                        "Latest backup is locked; creating new snapshot"
                    )
                }
            }
            MultipleBackupStrategy.DATED -> {
                PlacementDecision(
                    BackupPlacementAction.CREATE_NEW_SNAPSHOT,
                    null,
                    "Dated history creates a new snapshot each run"
                )
            }
            MultipleBackupStrategy.CONDITIONAL_APK -> {
                if (apkChanged || !latestMutable) {
                    PlacementDecision(
                        BackupPlacementAction.CREATE_NEW_SNAPSHOT,
                        null,
                        if (apkChanged) "APK version changed (${latest.versionName} -> ${app.versionName})"
                        else "Latest backup is locked"
                    )
                } else {
                    PlacementDecision(
                        BackupPlacementAction.UPDATE_LATEST_IN_PLACE,
                        latest.ref,
                        "APK unchanged; updating latest snapshot in place"
                    )
                }
            }
            MultipleBackupStrategy.CONDITIONAL_DATA -> {
                if (dataChangedSinceLatest || !latestMutable) {
                    PlacementDecision(
                        BackupPlacementAction.CREATE_NEW_SNAPSHOT,
                        null,
                        if (dataChangedSinceLatest) "App data changed since latest backup"
                        else "Latest backup is locked"
                    )
                } else {
                    PlacementDecision(
                        BackupPlacementAction.UPDATE_LATEST_IN_PLACE,
                        latest.ref,
                        "App data unchanged; updating latest snapshot in place"
                    )
                }
            }
            MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA -> {
                if (apkChanged || dataChangedSinceLatest || !latestMutable) {
                    PlacementDecision(
                        BackupPlacementAction.CREATE_NEW_SNAPSHOT,
                        null,
                        when {
                            apkChanged && dataChangedSinceLatest -> "Both APK and data changed"
                            apkChanged -> "APK changed"
                            dataChangedSinceLatest -> "App data changed"
                            else -> "Latest backup is locked"
                        }
                    )
                } else {
                    PlacementDecision(
                        BackupPlacementAction.UPDATE_LATEST_IN_PLACE,
                        latest.ref,
                        "Neither APK nor data changed; updating latest in place"
                    )
                }
            }
        }
    }

    /**
     * Maps [MultipleBackupStrategy] + limits to the corresponding [BackupRetentionStrategy].
     */
    fun toRetentionStrategy(
        strategy: MultipleBackupStrategy,
        maxBackups: Int,
        maxAgeDays: Int
    ): BackupRetentionStrategy = when (strategy) {
        MultipleBackupStrategy.SINGLE -> BackupRetentionStrategy.Single
        MultipleBackupStrategy.DATED -> {
            if (maxAgeDays > 0 && maxBackups <= 0) {
                BackupRetentionStrategy.Dated(maxAgeDays)
            } else {
                BackupRetentionStrategy.Conditional(maxBackups.coerceAtLeast(1))
            }
        }
        MultipleBackupStrategy.CONDITIONAL_APK,
        MultipleBackupStrategy.CONDITIONAL_DATA,
        MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA ->
            BackupRetentionStrategy.Conditional(maxBackups.coerceAtLeast(1))
    }

    /**
     * Deletes local app backups across packages while honoring `keepProtected` and `keepLatest`.
     */
    suspend fun bulkDeleteBackups(
        unified: UnifiedBackupStore,
        options: BulkDeleteOptions
    ): BulkDeleteResult = withContext(Dispatchers.IO) {
        val all = unified.listBackups(BackupKind.APP, refreshIndex = false)
        val filtered = if (options.packageFilter.isEmpty()) {
            all
        } else {
            all.filter { it.scopeId in options.packageFilter }
        }

        var deleted = 0
        var skippedProtected = 0
        var keptLatest = 0
        var freedBytes = 0L

        val effectiveKeepCount = when {
            options.keepMaxPerApp > 0 -> options.keepMaxPerApp
            options.keepLatest -> 1
            else -> 0
        }
        filtered.groupBy { it.scopeId }.forEach { (_, list) ->
            val sorted = list.sortedByDescending { it.createdAtMs }
            sorted.forEachIndexed { idx, mf ->
                if (effectiveKeepCount > 0 && idx < effectiveKeepCount) {
                    keptLatest++
                    return@forEachIndexed
                }
                if (options.keepProtected && (mf.locked || mf.pinned)) {
                    skippedProtected++
                    return@forEachIndexed
                }
                val size = mf.sizeBytes.takeIf { it > 0L } ?: File(mf.ref).walkTopDown().filter { it.isFile }.sumOf { it.length() }
                if (unified.deleteBackup(mf.ref, forceUnlock = !options.keepProtected)) {
                    deleted++
                    freedBytes += size
                }
            }
        }

        BulkDeleteResult(
            deletedCount = deleted,
            skippedProtectedCount = skippedProtected,
            keptLatestCount = keptLatest,
            freedBytes = freedBytes
        )
    }
}
