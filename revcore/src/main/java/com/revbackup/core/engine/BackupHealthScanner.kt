package com.revbackup.core.engine

import com.revbackup.core.api.RevFormatters

import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupHealthIssue
import com.revbackup.core.model.BackupHealthReport
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.DestinationConfig
import com.revbackup.core.model.EnvironmentOverview
import com.revbackup.core.model.HealthSeverity
import com.revbackup.core.model.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.revbackup.core.installer.LocalPackageInstaller
import java.io.File

/**
 * Swift-style Backup Health Scanner:
 * Performs a 1-tap diagnostic across permissions, battery optimization, access mode,
 * unbacked/outdated user apps, archive integrity, and cloud readiness.
 */
object BackupHealthScanner {

    suspend fun scan(
        context: Context,
        overview: EnvironmentOverview,
        shizukuStatus: ShizukuStatus,
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        destinations: List<DestinationConfig>,
        installer: LocalPackageInstaller,
        store: RevVaultStore,
        inspector: RevAppInspectorEngine
    ): BackupHealthReport = withContext(Dispatchers.IO) {
        val issues = mutableListOf<BackupHealthIssue>()
        var score = 100

        // 1. Install permission check
        if (!installer.canInstallPackages()) {
            score -= 15
            issues.add(
                BackupHealthIssue(
                    id = "install_perm",
                    title = "Install permission disabled",
                    detail = "Allow 'Install unknown apps' so RevBackup can restore & install APK bundles seamlessly.",
                    severity = HealthSeverity.WARNING,
                    actionLabel = "Allow",
                    actionKey = "open_install_settings"
                )
            )
        } else {
            issues.add(
                BackupHealthIssue(
                    id = "install_perm_ok",
                    title = "APK restore permission granted",
                    detail = "PackageInstaller can restore apps and split bundles.",
                    severity = HealthSeverity.OK
                )
            )
        }

        // 2. Battery optimization check (crucial for scheduled background backups)
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoringBattery = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } else true
        if (!ignoringBattery) {
            score -= 10
            issues.add(
                BackupHealthIssue(
                    id = "battery_opt",
                    title = "Battery optimization active",
                    detail = "Scheduled nightly backups may be delayed by Android Doze unless RevBackup is exempted.",
                    severity = HealthSeverity.WARNING,
                    actionLabel = "Optimize",
                    actionKey = "open_battery_settings"
                )
            )
        }

        // 3. Access mode check (Root / Shizuku / Standard)
        when {
            overview.isRooted -> {
                issues.add(
                    BackupHealthIssue(
                        id = "access_mode_root",
                        title = "${overview.rootBackend.displayName} active",
                        detail = "Full app + private /data/data + silent restore enabled.",
                        severity = HealthSeverity.OK
                    )
                )
            }
            shizukuStatus.running && shizukuStatus.permissionGranted -> {
                issues.add(
                    BackupHealthIssue(
                        id = "access_mode_shizuku",
                        title = "Shizuku (${shizukuStatus.privilegeMode}) connected",
                        detail = "Elevated binder channel active (API v${shizukuStatus.apiVersion}).",
                        severity = HealthSeverity.OK
                    )
                )
            }
            shizukuStatus.running && !shizukuStatus.permissionGranted -> {
                score -= 5
                issues.add(
                    BackupHealthIssue(
                        id = "shizuku_perm",
                        title = "Shizuku running — permission needed",
                        detail = "Grant Shizuku authorization to unlock elevated device features without root.",
                        severity = HealthSeverity.WARNING,
                        actionLabel = "Authorize",
                        actionKey = "request_shizuku"
                    )
                )
            }
            else -> {
                issues.add(
                    BackupHealthIssue(
                        id = "access_mode_standard",
                        title = "Standard Mode (No Root)",
                        detail = "Backing up APKs, shared media, contacts, messages, call logs, and folders.",
                        severity = HealthSeverity.OK
                    )
                )
            }
        }

        // 4. Local vault integrity verification (SHA-256 check across all local backups)
        val (okCnt, badCnt, errMsgs) = inspector.verifyAllLocalBackups { _, _, _ -> }
        val verified = okCnt
        val corrupted = badCnt
        if (badCnt > 0) {
            score -= 25
            issues.add(
                BackupHealthIssue(
                    id = "corrupt_archives",
                    title = "$badCnt corrupted snapshot(s) found",
                    detail = errMsgs.take(2).joinToString(" · ").ifBlank { "Checksum verification failed." },
                    severity = HealthSeverity.CRITICAL
                )
            )
        } else if (okCnt > 0) {
            issues.add(
                BackupHealthIssue(
                    id = "archives_ok",
                    title = "$okCnt backup(s) SHA-256 verified",
                    detail = "Every local snapshot archive matches its manifest checksum.",
                    severity = HealthSeverity.OK
                )
            )
        }

        // 5. Coverage check: missing & outdated user apps
        val userApps = apps.filter { !it.isSystem && it.isInstalled && !it.excluded }
        val missingCount = userApps.count { it.backupCount == 0 }
        val latestCodeByPkg = backups.groupBy { it.packageName }
            .mapValues { (_, list) -> list.maxByOrNull { it.createdAt }?.versionCode ?: -1L }
        val updatedCount = userApps.count { app ->
            val savedCode = latestCodeByPkg[app.packageName] ?: -1L
            savedCode > 0L && app.versionCode > savedCode
        }
        if (missingCount > 0 || updatedCount > 0) {
            score -= if (missingCount > 5) 15 else 8
            issues.add(
                BackupHealthIssue(
                    id = "app_coverage",
                    title = "$missingCount unbacked · $updatedCount outdated app(s)",
                    detail = "Back up missing or updated user apps to keep your restore vault current.",
                    severity = HealthSeverity.WARNING,
                    actionLabel = "Back up delta",
                    actionKey = "backup_missing"
                )
            )
        } else if (userApps.isNotEmpty()) {
            issues.add(
                BackupHealthIssue(
                    id = "app_coverage_ok",
                    title = "100% user app coverage",
                    detail = "All ${userApps.size} user apps have up-to-date backups.",
                    severity = HealthSeverity.OK
                )
            )
        }

        // 6. Storage space & vault accessibility check
        val vaultDir = store.backupsRoot
        if (!vaultDir.exists() || !vaultDir.canRead()) {
            score -= 20
            issues.add(
                BackupHealthIssue(
                    id = "vault_inaccessible",
                    title = "Backup folder unavailable",
                    detail = "RevBackup cannot read ${vaultDir.absolutePath}. Re-grant All Files Access or choose a readable backup folder.",
                    severity = HealthSeverity.CRITICAL,
                    actionLabel = "Fix Folder",
                    actionKey = "open_storage_location"
                )
            )
        }
        if (overview.freeStorageBytes in 1L..(500L * 1024 * 1024)) {
            score -= 15
            issues.add(
                BackupHealthIssue(
                    id = "low_storage",
                    title = "Low free storage (${RevFormatters.formatBytes(overview.freeStorageBytes)})",
                    detail = "Move your backup vault or prune older snapshots to avoid failed backups.",
                    severity = HealthSeverity.CRITICAL,
                    actionLabel = "Locations",
                    actionKey = "open_storage_location"
                )
            )
        }

        // 7. Incomplete PC / USB copy & orphaned backup folder detection
        val incompleteDirs = detectIncompleteBackupFolders(store)
        if (incompleteDirs.isNotEmpty()) {
            score -= 12
            val preview = incompleteDirs.take(3).joinToString(", ")
            issues.add(
                BackupHealthIssue(
                    id = "incomplete_copy",
                    title = "${incompleteDirs.size} incomplete backup folder(s) detected",
                    detail = "Possible interrupted PC/USB copy or missing manifest/archive files ($preview). Re-copy the entire RevBackup folder or remove broken snapshots.",
                    severity = HealthSeverity.WARNING,
                    actionLabel = "Guided Fix",
                    actionKey = "open_guided_fix"
                )
            )
        }

        // 8. Android 15+ 6-hour dataSync FGS quota check
        val fgsQuota = DataSyncFgsRuntimeLedger(store.stateDir).computeQuotaStatus()
        if (fgsQuota.exhausted || fgsQuota.nearLimit) {
            score -= if (fgsQuota.exhausted) 12 else 5
            val minsLeft = (fgsQuota.remainingMs / 60_000L).coerceAtLeast(0L)
            issues.add(
                BackupHealthIssue(
                    id = "fgs_quota",
                    title = if (fgsQuota.exhausted) "Background 6h FGS quota reached" else "Background FGS quota low (${minsLeft}m left)",
                    detail = "Android limits dataSync foreground services to 6 hours per 24h. Pause heavy scheduled batches or check Diagnostic Logs.",
                    severity = if (fgsQuota.exhausted) HealthSeverity.CRITICAL else HealthSeverity.WARNING,
                    actionLabel = "Logs",
                    actionKey = "open_diagnostic_logs"
                )
            )
        }

        // 9. Cloud offsite redundancy check (informational)
        val hasCloud = destinations.any { it.id != "local" }
        if (!hasCloud) {
            issues.add(
                BackupHealthIssue(
                    id = "local_vault_ok",
                    title = "Local vault mode active",
                    detail = "${backups.size} local snapshot(s) stored at ${vaultDir.absolutePath}.",
                    severity = HealthSeverity.OK
                )
            )
        } else {
            issues.add(
                BackupHealthIssue(
                    id = "cloud_ok",
                    title = "Offsite sync configured",
                    detail = "${destinations.count { it.id != "local" }} remote destination(s) ready.",
                    severity = HealthSeverity.OK
                )
            )
        }

        BackupHealthReport(
            scannedAt = store.nowIso(),
            score = score.coerceIn(0, 100),
            verifiedSnapshots = verified,
            corruptedSnapshots = corrupted,
            missingAppsCount = missingCount,
            updatedAppsCount = updatedCount,
            issues = issues
        )
    }

    private fun detectIncompleteBackupFolders(store: RevVaultStore): List<String> {
        val incomplete = mutableListOf<String>()
        val roots = store.allBackupRoots().filter { it.exists() && it.isDirectory }
        val v3KindDirs = setOf("apps", "phone_data", "folders")
        val v3FlatKindDirs = setOf("adb")
        val ignoredTopDirs = setOf("saved_apks", "exports", "cloud_stage")
        val nowMs = System.currentTimeMillis()

        fun inspectSnapshotDir(snap: File, labelPath: String) {
            val pendingMarker = File(snap, ".pending_backup")
            if (pendingMarker.exists()) {
                val ageMs = nowMs - maxOf(snap.lastModified(), pendingMarker.lastModified())
                if (ageMs >= 2L * 3600_000L) {
                    incomplete.add(labelPath)
                }
                return
            }
            val hasAnyManifest = File(snap, "manifest.json").exists() ||
                File(snap, "meta.rvb2").exists() ||
                File(snap, "manifest.json.rvb2").exists() ||
                File(snap, ".manifest").exists()
            val hasArchiveFile = snap.listFiles()?.any { f ->
                f.isFile && f.name != "meta.rvb2" && f.name != "manifest.json.rvb2" && (
                    f.name.endsWith(".apk") ||
                        f.name.endsWith(".zip") ||
                        f.name.endsWith(".tar") ||
                        f.name.endsWith(".zst") ||
                        f.name.endsWith(".lz4") ||
                        f.name.endsWith(".gz") ||
                        f.name.endsWith(".rvb2")
                    )
            } == true
            val hasMirrorOrSnapshotPayload = File(snap, "mirror_data").isDirectory ||
                File(snap, "mirror_tree").isDirectory ||
                snap.name == "mirror_latest" ||
                runCatching {
                    store.unifiedStore.inspectBackupWithStoredKeys(snap)?.parts?.any { p ->
                        (p.snapshotRepo.isNotBlank() && File(p.snapshotRepo).isDirectory) ||
                            (p.mirrorDir.isNotBlank() && File(p.mirrorDir).isDirectory)
                    } == true
                }.getOrDefault(false)
            if (!hasAnyManifest || (!hasArchiveFile && !hasMirrorOrSnapshotPayload)) {
                incomplete.add(labelPath)
            }
        }

        for (root in roots) {
            val topDirs = root.listFiles()?.filter {
                it.isDirectory && !it.name.startsWith("_") && !it.name.startsWith(".") && it.name !in ignoredTopDirs
            }.orEmpty()
            for (top in topDirs) {
                when (top.name) {
                    in v3KindDirs -> {
                        val scopeDirs = top.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                        for (scope in scopeDirs) {
                            val snaps = scope.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                            for (snap in snaps) {
                                inspectSnapshotDir(snap, "${top.name}/${scope.name}/${snap.name}")
                            }
                        }
                    }
                    in v3FlatKindDirs -> {
                        val snaps = top.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                        for (snap in snaps) {
                            inspectSnapshotDir(snap, "${top.name}/${snap.name}")
                        }
                    }
                    else -> {
                        // Legacy 2-level <pkg>/<backupId>
                        val snapDirs = top.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
                        if (snapDirs.isEmpty()) {
                            val hasLooseFiles = top.listFiles()?.any { it.isFile && !it.name.startsWith(".") } == true
                            if (hasLooseFiles) incomplete.add(top.name)
                        } else {
                            for (snap in snapDirs) {
                                inspectSnapshotDir(snap, "${top.name}/${snap.name}")
                            }
                        }
                    }
                }
            }
        }
        return incomplete.distinct()
    }

    fun buildShareableReport(report: BackupHealthReport, vaultPath: String = ""): String = buildString {
        appendLine("=== RevBackup Health Scan Report ===")
        appendLine("Scanned: ${report.scannedAt}")
        appendLine("Score: ${report.score}/100")
        if (vaultPath.isNotBlank()) appendLine("Vault: $vaultPath")
        appendLine("Verified: ${report.verifiedSnapshots} | Corrupted: ${report.corruptedSnapshots}")
        appendLine("Unbacked User Apps: ${report.missingAppsCount} | Outdated: ${report.updatedAppsCount}")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        appendLine("------------------------------------")
        report.issues.forEach { issue ->
            appendLine("[${issue.severity.name}] ${issue.title}")
            appendLine("  ${issue.detail}")
        }
    }
}

