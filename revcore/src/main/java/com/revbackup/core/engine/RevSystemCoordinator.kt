package com.revbackup.core.engine

import android.os.Build
import com.revbackup.core.api.RevError
import com.revbackup.core.api.RevResult
import com.revbackup.core.api.RevSystemFacade
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.*
import com.revbackup.core.privilege.ShizukuBridge
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Coordinates system tools: Shizuku, ADB tree, SysMount, InstallSource, Config/Export,
 * AppLabelConfigs, Labs Tools, Persistent SLog diagnostics, FGS Quota, and BootSweep.
 */
internal class RevSystemCoordinator(
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine,
    private val appEngine: RevAppBackupEngine,
    private val systemManager: RevSystemManager,
    private val labsEngine: RevLabsToolsEngine,
    private val backupCoordinator: RevBackupRestoreCoordinator,
    private val tracker: RevOperationTracker,
    private val loadAppsProvider: suspend (Int) -> Pair<List<AppEntry>, List<BackupRecord>>,
    private val isRootedProvider: () -> Boolean,
    private val onRefreshVault: suspend () -> Unit
) : RevSystemFacade {

    private val isRooted: Boolean get() = isRootedProvider()

    override fun probeShizukuStatus(): ShizukuStatus = ShizukuBridge.probeStatus(store.context)

    override fun requestShizukuPermission(): Boolean = ShizukuBridge.requestPermission()

    override suspend fun listAdbTree(subPath: String): RevResult<List<AdbTreeNode>> = RevResult.catching {
        if (!isRooted) return RevResult.Ok(emptyList())
        systemManager.listAdbTree(subPath.ifBlank { "/data/adb" })
    }

    override suspend fun measureAdbSubtree(path: String): RevResult<Long> = RevResult.catching {
        if (!isRooted) return RevResult.Ok(0L)
        systemManager.measureAdbSubtree(path)
    }

    override suspend fun loadAdbBackups(): RevResult<List<AdbBackupRecord>> =
        RevResult.catching { systemManager.loadAdbBackups() }

    override suspend fun loadAdbBackupIndex(ref: String): RevResult<List<String>> =
        RevResult.catching { systemManager.loadAdbBackupIndex(ref) }

    override suspend fun loadSysMountInfo(): RevResult<Pair<SysMountStatus, List<SysMountEntry>>> = RevResult.catching {
        if (!isRooted) return RevResult.Ok(SysMountStatus() to emptyList())
        systemManager.loadSysMountInfo()
    }

    override suspend fun mountInstalledApp(packageName: String, privApp: Boolean, force: Boolean): RevResult<String> =
        if (!isRooted) RevResult.Err(RevError.PrivilegeRequired("Mounting system apps requires root access."))
        else RevResult.catching { systemManager.mountInstalledApp(packageName, privApp) }

    override suspend fun mountSideloadedApk(
        apkPath: String,
        splits: List<String>,
        privApp: Boolean,
        packageName: String
    ): RevResult<String> =
        if (!isRooted) RevResult.Err(RevError.PrivilegeRequired("Mounting sideloaded APKs requires root access."))
        else RevResult.catching { systemManager.mountSideloadedApk(apkPath, splits, privApp, packageName) }

    override suspend fun unmountSystemApp(packageName: String): RevResult<String> =
        if (!isRooted) RevResult.Err(RevError.PrivilegeRequired("Unmounting system apps requires root access."))
        else RevResult.catching { systemManager.unmountSystemApp(packageName) }

    override suspend fun runSysMountMaintenance(verb: String): RevResult<String> =
        if (!isRooted) RevResult.Err(RevError.PrivilegeRequired("SysMount maintenance requires root access."))
        else RevResult.catching { systemManager.runSysMountMaintenance() }

    override suspend fun getInstallSourceStatus(packageName: String): RevResult<InstallSourceInfo> =
        RevResult.catching { systemManager.getInstallSourceStatus(packageName) }

    override fun applyInstallSourceMode(packageName: String, mode: String) {
        if (!isRooted) {
            tracker.emitMessage("Modifying package install source requires root access.")
            return
        }
        tracker.scope.launch {
            val targetInstaller = if (mode.equals("play", true)) "com.android.vending" else "com.android.shell"
            val res = RevDaemonClient.setInstallSource(
                store.context,
                RevDaemonClient.Backend.ROOT,
                packageName,
                targetInstaller
            )
            if (res.optBoolean("ok", false)) {
                tracker.emitMessage("Updated install source for $packageName -> $targetInstaller")
            } else {
                tracker.emitMessage("Install source update failed: ${res.optString("output")}")
            }
        }
    }

    override suspend fun loadConfig(): RevResult<AppEngineConfig> = RevResult.catching { store.readConfig() }

    override suspend fun saveConfig(config: AppEngineConfig): RevResult<Boolean> = RevResult.catching {
        store.writeConfig(config)
        true
    }

    override suspend fun setAppDefaultItems(packageName: String, items: List<String>): RevResult<AppEngineConfig> =
        RevResult.catching {
            store.updateConfig { current ->
                val updatedMap = current.appItems.toMutableMap().apply {
                    if (items.isEmpty()) remove(packageName) else put(packageName, items)
                }
                current.copy(appItems = updatedMap)
            }
        }

    override suspend fun saveBackupProfile(profile: BackupConfigProfile): RevResult<AppEngineConfig> =
        RevResult.catching {
            store.updateConfig { current ->
                val updatedProfiles = current.backupProfiles.filterNot { it.id == profile.id } + profile
                current.copy(backupProfiles = updatedProfiles)
            }
        }

    override suspend fun deleteBackupProfile(profileId: String): RevResult<AppEngineConfig> =
        RevResult.catching {
            store.updateConfig { current ->
                current.copy(backupProfiles = current.backupProfiles.filterNot { it.id == profileId })
            }
        }

    override suspend fun saveAppLabelConfig(config: AppLabelConfig): RevResult<AppEngineConfig> =
        RevResult.catching {
            val updated = store.updateConfig { current ->
                val updatedList = current.appLabelConfigs.filterNot { it.id == config.id } + config
                current.copy(appLabelConfigs = updatedList)
            }
            store.appendAudit("app-config-save", config.name, "ok", "Saved App Config for label '${config.labelName}'", "ERR_NONE")
            updated
        }

    override suspend fun deleteAppLabelConfig(configId: String): RevResult<AppEngineConfig> =
        RevResult.catching {
            val updated = store.updateConfig { current ->
                current.copy(appLabelConfigs = current.appLabelConfigs.filterNot { it.id == configId })
            }
            store.appendAudit("app-config-delete", configId, "ok", "Deleted App Config $configId", "ERR_NONE")
            updated
        }

    override suspend fun runAppLabelConfig(
        config: AppLabelConfig,
        appTags: Map<String, List<String>>
    ): RevResult<String> = RevResult.catching {
        val cfg = store.readConfig()
        val (apps, _) = loadAppsProvider(0)
        val targets = RevScheduleRunner.selectAppsForLabelConfig(apps, config, appTags, cfg.favoritePackages)
        if (targets.isEmpty()) {
            return@catching "No installed apps matched label '${config.labelName}'."
        }
        val req = RevScheduleRunner.buildRequestFromLabelConfig(config, "local", cfg)
        backupCoordinator.startBatchBackup(apps = targets, template = req)
        "Started '${config.name}' for ${targets.size} app(s)…"
    }

    override suspend fun toggleExcludedPackage(packageName: String): RevResult<AppEngineConfig> =
        RevResult.catching {
            store.updateConfig { current ->
                val next = current.excludedPackages.toMutableSet().apply {
                    if (!add(packageName)) remove(packageName)
                }
                current.copy(excludedPackages = next)
            }
        }

    override suspend fun generateAgeKeypair(): RevResult<String> = RevResult.catching {
        val pub = store.generateLocalKeypair()
        "Generated RevCore vault keypair (${pub.take(18)}…)"
    }

    override suspend fun exportEncryptedConfig(passphrase: String): RevResult<String> =
        browser.exportEncryptedConfig(passphrase).fold(
            onSuccess = { RevResult.Ok("Exported encrypted settings to ${it.name}") },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_CONFIG_EXPORT")) }
        )

    override suspend fun listConfigExports(): RevResult<List<ConfigExportEntry>> =
        RevResult.catching { browser.listConfigExports() }

    override suspend fun importEncryptedConfig(ref: String, passphrase: String): RevResult<String> =
        browser.importEncryptedConfig(ref, passphrase).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_CONFIG_IMPORT")) }
        )

    override suspend fun exportPortableSettingsJson(hostPrefsJson: String): RevResult<File> =
        labsEngine.exportPortableSettingsJson(
            runCatching { JSONObject(hostPrefsJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        ).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_SETTINGS_EXPORT")) }
        )

    override suspend fun importPortableSettingsJson(rawJsonText: String): RevResult<String> =
        labsEngine.importPortableSettingsJson(rawJsonText).fold(
            onSuccess = { RevResult.Ok(it.toString()) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_SETTINGS_IMPORT")) }
        )

    override suspend fun deleteGmsFilesForApps(packages: List<String>, userId: Int): RevResult<GmsCleanupResult> =
        if (!isRooted) RevResult.Err(RevError.PrivilegeRequired("Deleting GMS/FCM files requires root access."))
        else labsEngine.deleteGmsFilesForApps(packages, userId).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_GMS_CLEAN")) }
        )

    override suspend fun collectRawPackageVisibility(): RevResult<RawPackageVisibilityReport> =
        RevResult.catching { labsEngine.collectRawPackageVisibility() }

    override suspend fun scanLocalAppBackupsDiagnostic(): RevResult<String> =
        RevResult.catching { labsEngine.scanLocalAppBackupsDiagnostic() }

    override suspend fun grantReadRestrictedMessagesAppOp(): RevResult<String> = RevResult.catching {
        val shizuku = ShizukuBridge.probeStatus(store.context)
        val backend = when {
            isRooted -> RevDaemonClient.Backend.ROOT
            shizuku.running && shizuku.permissionGranted -> RevDaemonClient.Backend.SHIZUKU
            else -> return RevResult.Err(RevError.PrivilegeRequired("Root or Shizuku is required to grant restricted messages AppOp."))
        }
        val ok = systemManager.grantReadRestrictedMessagesAppOp(backend)
        if (!ok) return RevResult.Err(RevError.IoError("Failed to grant READ_RESTRICTED_MESSAGES AppOp via $backend"))
        "Granted READ_RESTRICTED_MESSAGES AppOp via ${backend.name}"
    }

    override fun observeDiagnosticLogs(limit: Int): Flow<List<DiagnosticLogEntry>> =
        store.indexRepository.observeDiagnosticLogs(limit)

    override suspend fun clearDiagnosticLogs(): RevResult<Boolean> = RevResult.catching {
        store.indexRepository.clearDiagnosticLogs()
        true
    }

    override suspend fun exportDiagnosticLogsText(limit: Int): RevResult<String> = RevResult.catching {
        store.indexRepository.exportDiagnosticLogsText(limit)
    }

    override suspend fun getFgsQuotaStatus(): RevResult<FgsQuotaStatus> = RevResult.catching {
        DataSyncFgsRuntimeLedger(store.stateDir).computeQuotaStatus()
    }

    override fun observePersistedTaskErrors(): StateFlow<List<PersistedTaskError>> = tracker.persistedErrors

    override fun dismissPersistedTaskError(id: String) = tracker.dismissPersistedError(id)

    override fun clearPersistedTaskErrors() = tracker.clearPersistedErrors()

    override suspend fun loadAuditLog(): RevResult<List<AuditLogEntry>> =
        RevResult.catching { store.readAuditLog() }

    override suspend fun exportAuditLogFile(): RevResult<File> =
        RevResult.catching { store.exportAuditReport() }

    override suspend fun clearAuditLog(): RevResult<Boolean> =
        RevResult.catching { store.clearAuditLog() }

    override suspend fun runMaintenanceVerb(verb: String): RevResult<String> = RevResult.catching {
        when (verb) {
            "prune-logs" -> "Pruned ${store.pruneAuditLog(100)} old audit log entries."
            "prune-stale" -> {
                val cfg = store.readConfig()
                val keep = cfg.autoBackupKeep.coerceAtLeast(1)
                val all = browser.listLocalBackups()
                val pkgs = all.map { it.packageName }.distinct()
                var total = 0
                for (p in pkgs) total += appEngine.prunePackageBackups(p, keep)
                onRefreshVault()
                "Pruned $total older backup(s) across ${pkgs.size} app(s) (kept $keep per app)."
            }
            "wipe-credentials" -> {
                val n = store.wipeLocalCredentials()
                "Cleared $n stored credential/passphrase store(s)."
            }
            "boot-sweep" -> {
                systemManager.bootSweep()
                "Completed boot sweep & orphan stage cleanup."
            }
            else -> "Completed $verb"
        }
    }

    override suspend fun checkVerifierHealth(): RevResult<VerifierHealth?> =
        RevResult.catching { if (isRooted) systemManager.checkVerifierHealth() else null }

    override suspend fun cleanVerifierHealth(): RevResult<String> =
        if (!isRooted) RevResult.Err(RevError.PrivilegeRequired("Cleaning package verifier state requires root."))
        else RevResult.catching { systemManager.cleanVerifierHealth() }

    override suspend fun checkModuleUpdate(): RevResult<ModuleUpdateInfo> = RevResult.Ok(
        ModuleUpdateInfo(
            currentVersion = "RevCore 2.7.16",
            latestVersion = "RevCore 2.7.16",
            updateAvailable = false,
            notes = "Self-contained RevCore engine bundled directly inside RevBackup — no external root module needed."
        )
    )

    override suspend fun resetEngineData(resetConfig: Boolean, resetBackups: Boolean): RevResult<String> =
        RevResult.catching {
            withContext(Dispatchers.IO) {
                if (resetConfig) {
                    store.stateDir.listFiles()
                        ?.filter { it.name != "backups" || resetBackups }
                        ?.forEach { it.deleteRecursively() }
                    tracker.clearPersistedErrors()
                    runCatching { store.indexRepository.clearDiagnosticLogs() }
                }
                if (resetBackups) {
                    store.allBackupRoots().forEach { root -> root.listFiles()?.forEach { it.deleteRecursively() } }
                    runCatching { store.indexRepository.syncUnifiedBackups(emptyList()) }
                }
                onRefreshVault()
                "Reset complete."
            }
        }

    override suspend fun readProvenanceJson(): RevResult<String> = RevResult.catching {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        systemManager.readProvenanceJson(abi)
    }

    override suspend fun bootSweep(): RevResult<Unit> = RevResult.catching {
        systemManager.bootSweep()
    }

    override fun licenseText(): String = RevSystemManager.readLicenseText()
}

