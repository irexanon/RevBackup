package com.revbackup.core.engine

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupMode
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Privileged Root / Shizuku app backup & restore engine.
 *
 * Supports:
 * - Full streaming archives (TAR -> Zstd -> RVB2 Argon2id/AES-256-GCM), deduplicated Snapshots,
 *   and 1:1 delta Mirrors across private CE/DE data and External/OBB/Media folders.
 * - Per-app include/exclude globs & maxSizeMb limits.
 * - Skip rules (self, root managers, active Shizuku) on both backup and restore.
 * - Pre-restore installed + hidden-package verification and current UID/GID lookup + SELinux restorecon.
 * - Merge-over staging default with optional cleanRestore.
 * - Install source, SSAID, permissions, AppOps, battery whitelist, netpolicy,
 *   notification policy (AppOps + /data/system/notification_policy.xml),
 *   accessibility services, notification listeners, and shared library metadata.
 */
class RevPrivilegedAppEngine(
    private val store: RevVaultStore,
    private val appEngine: RevAppBackupEngine
) {
    private val context: Context get() = store.context
    private fun resolvePassphrase(pkg: String): String = store.resolvePassphrase(pkg)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)

    private fun privilegeModeForBackend(backend: RevDaemonClient.Backend): PrivilegeMode =
        if (backend == RevDaemonClient.Backend.ROOT) PrivilegeMode.ROOT else PrivilegeMode.SHIZUKU

    suspend fun backupAppWithRevCore(
        app: AppEntry,
        request: BackupRequest,
        backend: RevDaemonClient.Backend,
        systemManager: RevSystemManager? = null,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        val skipReason = RevSecurityGuards.skipReasonForPackage(
            packageName = app.packageName,
            activeMode = privilegeModeForBackend(backend),
            selfPackage = context.packageName
        )
        if (skipReason != null) {
            return@withContext Result.failure(IllegalStateException("ERR_SKIPPED_PACKAGE: $skipReason"))
        }

        val cfg = store.readConfig()
        val includeGlobs = request.includeGlobs.ifEmpty { cfg.appIncludeGlobs[app.packageName].orEmpty() }
        val excludeGlobs = request.excludeGlobs.ifEmpty { cfg.appExcludeGlobs[app.packageName].orEmpty() }
        val excludeCache = !cfg.includeCache
        val maxSizeMb = if (request.maxSizeMb > 0) request.maxSizeMb else (cfg.appMaxSizeMb[app.packageName] ?: 0)
        val effectivePass = request.passphrase.ifBlank { resolvePassphrase(app.packageName) }
        val encryptData = request.encryptData && effectivePass.isNotBlank()

        if (maxSizeMb > 0 && backend == RevDaemonClient.Backend.ROOT &&
            (BackupItemType.DATA in request.items || BackupItemType.DATA_DE in request.items)
        ) {
            val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
            val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""
            val estBytes = app.apkSizeBytes +
                (if (cePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, cePath) else 0L) +
                (if (dePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, dePath) else 0L)
            val limitBytes = maxSizeMb.toLong() * 1024L * 1024L
            if (estBytes > limitBytes) {
                return@withContext Result.failure(
                    IllegalStateException("ERR_SIZE_LIMIT: ${app.packageName} exceeds max size limit (${RevVaultStore.formatBytes(estBytes)} > $maxSizeMb MiB)")
                )
            }
        }

        if (request.dryRun) {
            val baseDry = appEngine.backupAppApk(app, request, onProgress).getOrElse { return@withContext Result.failure(it) }
            if (request.mode == BackupMode.SNAPSHOT && backend == RevDaemonClient.Backend.ROOT && BackupItemType.DATA in request.items) {
                val repoDir = File(store.backupsRoot, ".snapshot_repos/${app.packageName}")
                val snapDry = RevDaemonClient.createDaemonSnapshot(
                    context = context,
                    backend = backend,
                    sourceDir = "/data/user/${request.userId}/${app.packageName}",
                    repoDir = repoDir.absolutePath,
                    excludeCache = excludeCache,
                    includeGlobs = includeGlobs,
                    excludeGlobs = excludeGlobs,
                    passphrase = if (encryptData) effectivePass else "",
                    dryRun = true
                )
                val note = "Dry run snapshot: ${snapDry.optInt("filesProcessed")} files (${snapDry.optInt("reusedChunks")} reused chunks)"
                return@withContext Result.success(baseDry.copy(mode = "dry-run", note = note))
            }
            if (request.mode == BackupMode.MIRROR && backend == RevDaemonClient.Backend.ROOT && BackupItemType.DATA in request.items) {
                val mirrorDir = File(File(store.backupsRoot, app.packageName), "mirror_latest/ce")
                val mirDry = RevDaemonClient.syncDaemonMirror(
                    context = context,
                    backend = backend,
                    sourceDir = "/data/user/${request.userId}/${app.packageName}",
                    mirrorDir = mirrorDir.absolutePath,
                    excludeCache = excludeCache,
                    includeGlobs = includeGlobs,
                    excludeGlobs = excludeGlobs,
                    deleteExtraneous = true,
                    dryRun = true
                )
                val note = "Dry run mirror: ${mirDry.optInt("copiedFiles")} to sync, ${mirDry.optInt("skippedUnchanged")} unchanged, ${mirDry.optInt("deletedFiles")} prune"
                return@withContext Result.success(baseDry.copy(mode = "dry-run", note = note))
            }
            return@withContext Result.success(baseDry)
        }

        val baseResult = appEngine.backupAppApk(app, request, sealMetadata = false) { pct, phase, item ->
            onProgress((pct * 55) / 100, phase, item)
        }
        val baseRecord = baseResult.getOrElse { return@withContext Result.failure(it) }

        runCatching {
            val backupDir = File(baseRecord.ref)
            val manifestFile = File(backupDir, "manifest.json")
            val manifest = JSONObject(manifestFile.readText())
            val itemsMeta = manifest.optJSONArray("items_meta") ?: JSONArray()
            val existingTypes = mutableSetOf<String>()
            for (i in 0 until itemsMeta.length()) {
                existingTypes.add(itemsMeta.getJSONObject(i).optString("type"))
            }

            var totalSize = baseRecord.sizeBytes
            val wantsPrivateData = (BackupItemType.DATA in request.items || BackupItemType.DATA_DE in request.items) &&
                backend == RevDaemonClient.Backend.ROOT
            if (wantsPrivateData) {
                onProgress(60, "stopping", app.packageName)
                RevDaemonClient.forceStop(context, backend, app.packageName)
                val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
                val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""

                when (request.mode) {
                    BackupMode.SNAPSHOT -> {
                        val repoDir = File(store.backupsRoot, ".snapshot_repos/${app.packageName}")
                        if (cePath.isNotBlank()) {
                            val snapRes = RevDaemonClient.createDaemonSnapshot(
                                context = context,
                                backend = backend,
                                sourceDir = cePath,
                                repoDir = repoDir.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                passphrase = if (encryptData) effectivePass else "",
                                dryRun = false
                            ) { pct, _, item, _, _ ->
                                onProgress(62 + (pct * 18) / 100, "snapshot-ce", item)
                            }
                            if (snapRes.optBoolean("ok", false)) {
                                totalSize += snapRes.optLong("bytes", 0L)
                                itemsMeta.put(JSONObject().apply {
                                    put("type", "data")
                                    put("snapshot_id", snapRes.optString("snapshotId"))
                                    put("snapshot_repo", repoDir.absolutePath)
                                    put("source_path", cePath)
                                    put("size", snapRes.optLong("bytes", 0L))
                                    put("new_chunks", snapRes.optInt("newChunks", 0))
                                    put("reused_chunks", snapRes.optInt("reusedChunks", 0))
                                    put("daemon", "revcore-snapshot")
                                })
                                existingTypes.add("data")
                            }
                        }
                        if (dePath.isNotBlank()) {
                            val deRepoDir = File(store.backupsRoot, ".snapshot_repos/${app.packageName}_de")
                            val deSnap = RevDaemonClient.createDaemonSnapshot(
                                context = context,
                                backend = backend,
                                sourceDir = dePath,
                                repoDir = deRepoDir.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                passphrase = if (encryptData) effectivePass else "",
                                dryRun = false
                            )
                            if (deSnap.optBoolean("ok", false)) {
                                totalSize += deSnap.optLong("bytes", 0L)
                                itemsMeta.put(JSONObject().apply {
                                    put("type", "data_de")
                                    put("snapshot_id", deSnap.optString("snapshotId"))
                                    put("snapshot_repo", deRepoDir.absolutePath)
                                    put("source_path", dePath)
                                    put("size", deSnap.optLong("bytes", 0L))
                                    put("daemon", "revcore-snapshot")
                                })
                                existingTypes.add("data_de")
                            }
                        }
                    }

                    BackupMode.MIRROR -> {
                        val mirrorRoot = File(File(store.backupsRoot, app.packageName), "mirror_latest")
                        if (cePath.isNotBlank()) {
                            val ceMirror = File(mirrorRoot, "ce")
                            val res = RevDaemonClient.syncDaemonMirror(
                                context = context,
                                backend = backend,
                                sourceDir = cePath,
                                mirrorDir = ceMirror.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                deleteExtraneous = true,
                                dryRun = false,
                                restoreSelinux = false
                            )
                            if (res.optBoolean("ok", false)) {
                                val mirBytes = store.calculateDirectorySize(ceMirror)
                                totalSize += mirBytes
                                itemsMeta.put(JSONObject().apply {
                                    put("type", "data")
                                    put("mirror_dir", ceMirror.absolutePath)
                                    put("source_path", cePath)
                                    put("size", mirBytes)
                                    put("copied_files", res.optInt("copiedFiles", 0))
                                    put("skipped_unchanged", res.optInt("skippedUnchanged", 0))
                                    put("deleted_files", res.optInt("deletedFiles", 0))
                                    put("daemon", "revcore-mirror")
                                })
                                existingTypes.add("data")
                            }
                        }
                        if (dePath.isNotBlank()) {
                            val deMirror = File(mirrorRoot, "de")
                            val res = RevDaemonClient.syncDaemonMirror(
                                context = context,
                                backend = backend,
                                sourceDir = dePath,
                                mirrorDir = deMirror.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                deleteExtraneous = true,
                                dryRun = false,
                                restoreSelinux = false
                            )
                            if (res.optBoolean("ok", false)) {
                                val mirBytes = store.calculateDirectorySize(deMirror)
                                totalSize += mirBytes
                                itemsMeta.put(JSONObject().apply {
                                    put("type", "data_de")
                                    put("mirror_dir", deMirror.absolutePath)
                                    put("source_path", dePath)
                                    put("size", mirBytes)
                                    put("daemon", "revcore-mirror")
                                })
                                existingTypes.add("data_de")
                            }
                        }
                    }

                    BackupMode.FULL -> {
                        val dataExt = RevArchiveEngine.archiveExtensionForCodec(request.compression.apiKey, encryptData)
                        val dataArchiveName = "data.$dataExt"
                        val dataArchiveFile = File(backupDir, dataArchiveName)

                        val daemonRes = RevDaemonClient.backupAppDataTree(
                            context = context,
                            backend = backend,
                            packageName = app.packageName,
                            sourceDataDir = cePath,
                            sourceDeDataDir = dePath,
                            outArchivePath = dataArchiveFile.absolutePath,
                            excludeCache = excludeCache,
                            passphrase = if (encryptData) effectivePass else "",
                            includeGlobs = includeGlobs,
                            excludeGlobs = excludeGlobs
                        ) { pct, _, item, _, _ ->
                            onProgress(62 + (pct * 28) / 100, "archiving-data", item)
                        }

                        if (daemonRes.optBoolean("ok", false) && dataArchiveFile.exists()) {
                            val dataSize = dataArchiveFile.length()
                            totalSize += dataSize
                            val dataSha = sha256OfFile(dataArchiveFile)
                            if (BackupItemType.DATA in request.items && "data" !in existingTypes) {
                                itemsMeta.put(JSONObject().apply {
                                    put("type", "data")
                                    put("archive", dataArchiveName)
                                    put("sha256", dataSha)
                                    put("size", dataSize)
                                    put("source_path", cePath)
                                    put("daemon", "revcore")
                                })
                                existingTypes.add("data")
                            }
                            if (BackupItemType.DATA_DE in request.items && "data_de" !in existingTypes) {
                                itemsMeta.put(JSONObject().apply {
                                    put("type", "data_de")
                                    put("archive", dataArchiveName)
                                    put("sha256", dataSha)
                                    put("size", dataSize)
                                    put("source_path", dePath)
                                    put("daemon", "revcore")
                                })
                                existingTypes.add("data_de")
                            }
                        } else {
                            dataArchiveFile.delete()
                        }
                    }
                }
            }

            // Capture Android/data, Android/obb, and Android/media via Shizuku or Root
            val extRoot = Environment.getExternalStorageDirectory()?.absolutePath ?: "/sdcard"
            for ((itemType, subDir) in listOf(
                BackupItemType.EXTERNAL to "$extRoot/Android/data/${app.packageName}",
                BackupItemType.OBB to "$extRoot/Android/obb/${app.packageName}",
                BackupItemType.MEDIA to "$extRoot/Android/media/${app.packageName}"
            )) {
                if (itemType in request.items && itemType.apiKey !in existingTypes) {
                    val extExt = RevArchiveEngine.archiveExtensionForCodec(request.compression.apiKey, encryptData)
                    val extArchiveName = "${itemType.apiKey}.$extExt"
                    val extArchiveFile = File(backupDir, extArchiveName)
                    val extRes = RevDaemonClient.backupAppDataTree(
                        context = context,
                        backend = backend,
                        packageName = app.packageName,
                        sourceDataDir = subDir,
                        sourceDeDataDir = "",
                        outArchivePath = extArchiveFile.absolutePath,
                        excludeCache = excludeCache,
                        passphrase = if (encryptData) effectivePass else "",
                        includeGlobs = includeGlobs,
                        excludeGlobs = excludeGlobs
                    )
                    if (extRes.optBoolean("ok", false) && extArchiveFile.exists()) {
                        val extSize = extArchiveFile.length()
                        totalSize += extSize
                        itemsMeta.put(JSONObject().apply {
                            put("type", itemType.apiKey)
                            put("archive", extArchiveName)
                            put("sha256", sha256OfFile(extArchiveFile))
                            put("size", extSize)
                            put("source_path", subDir)
                            put("daemon", "revcore")
                        })
                        existingTypes.add(itemType.apiKey)
                    } else {
                        extArchiveFile.delete()
                    }
                }
            }

            // Record shared libraries metadata
            val sharedLibs = app.sharedLibs.ifEmpty {
                runCatching {
                    val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        store.env.packageManager.getApplicationInfo(
                            app.packageName,
                            PackageManager.ApplicationInfoFlags.of(PackageManager.GET_SHARED_LIBRARY_FILES.toLong())
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        store.env.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_SHARED_LIBRARY_FILES)
                    }
                    ai.sharedLibraryFiles?.toList().orEmpty()
                }.getOrDefault(emptyList())
            }
            if (sharedLibs.isNotEmpty()) {
                manifest.put("shared_libs", JSONArray(sharedLibs))
            }

            if (BackupItemType.PERMISSIONS in request.items) {
                if ("permissions" !in existingTypes) existingTypes.add("permissions")
                if (systemManager != null) {
                    val ops = systemManager.captureAppOps(app.packageName, backend)
                    if (ops.length() > 0) manifest.put("appops", ops)
                    val batteryWhitelisted = systemManager.captureBatteryWhitelist(app.packageName, backend)
                    manifest.put("battery_whitelist", batteryWhitelisted)
                    systemManager.captureNotificationPolicy(app.packageName, backend)?.let { notif ->
                        manifest.put("notification_allowed", notif.optBoolean("allowed", true))
                    }
                    if (backend == RevDaemonClient.Backend.ROOT) {
                        systemManager.captureNotificationPolicyXml(app.packageName)?.let { xmlBlock ->
                            manifest.put("notification_policy_xml", xmlBlock)
                        }
                    }
                    val accServices = systemManager.capturePackageComponentSetting(
                        app.packageName, "enabled_accessibility_services", backend
                    )
                    if (accServices.isNotEmpty()) {
                        manifest.put("accessibility_services", JSONArray(accServices))
                    }
                    val notifListeners = systemManager.capturePackageComponentSetting(
                        app.packageName, "enabled_notification_listeners", backend
                    )
                    if (notifListeners.isNotEmpty()) {
                        manifest.put("notification_listeners", JSONArray(notifListeners))
                    }
                }
            }
            if (request.includeSsaid && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                systemManager.capturePackageSsaid(app.packageName, request.userId)?.let { ssaid ->
                    manifest.put("ssaid", ssaid)
                }
            }
            if (request.includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val uid = runCatching { store.env.packageManager.getApplicationInfo(app.packageName, 0).uid }.getOrDefault(-1)
                systemManager.captureNetpolicy(uid)?.let { np ->
                    manifest.put("netpolicy", np)
                }
            }

            manifest.put("engine", "revcore-daemon")
            manifest.put("mode", request.mode.apiKey)
            manifest.put("compression", RevArchiveEngine.resolveCodecName(request.compression.apiKey))
            manifest.put("size_bytes", totalSize)
            manifest.put("items", JSONArray(existingTypes.toList()))
            manifest.put("items_meta", itemsMeta)
            val finalManifest = if (encryptData && effectivePass.isNotBlank()) {
                RevSealedMetadata.sealManifest(backupDir, manifest, effectivePass)
            } else {
                manifest
            }
            manifestFile.writeText(finalManifest.toString(2))
            RevRecoveryKit.writeRecoveryKit(
                targetDir = backupDir,
                packageName = app.packageName,
                compression = request.compression.apiKey,
                encrypted = encryptData
            )
            onProgress(100, "verified", existingTypes.joinToString("+"))
            baseRecord.copy(sizeBytes = totalSize, items = existingTypes.toList(), mode = request.mode.apiKey)
        }
    }

    /**
     * Resolves whether [pkg] is installed and returns its CURRENT UID for [userId].
     * Cross-checks PackageManager with an elevated `pm list packages -U --user N` call
     * so hidden packages fail clearly instead of silently mis-restoring.
     */
    private suspend fun verifyInstalledAndResolveUid(
        pkg: String,
        userId: Int,
        backend: RevDaemonClient.Backend
    ): Int {
        val pmUid = runCatching { store.env.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
        if (pmUid > 0) return pmUid

        val state = RevDaemonClient.queryPackageState(context, backend, pkg, userId)
        val installed = state.optBoolean("installed", false)
        val hidden = state.optBoolean("hidden", false)
        val daemonUid = state.optInt("uid", -1)

        if (hidden && !installed) {
            error("ERR_PACKAGE_HIDDEN: Package $pkg exists in a hidden/uninstalled state for user $userId. Reinstall or unhide it before restoring data.")
        }
        if (!installed) {
            error("ERR_PACKAGE_NOT_INSTALLED: Package $pkg is not installed for user $userId. Install the APK first.")
        }
        if (daemonUid <= 0) {
            error("ERR_UID_NOT_FOUND: Cannot resolve current UID for installed package $pkg.")
        }
        return daemonUid
    }

    /**
     * Unified RevCore privileged restore:
     * 1. Enforces self/root-manager/Shizuku skip rules.
     * 2. Installs APKs (preserving original install source unless spoofed).
     * 3. Verifies installed/hidden state and resolves CURRENT UID (failing if hidden or UID missing).
     * 4. Restores CE/DE data from Full archives, Snapshots, or Mirrors via merge-over or cleanRestore,
     *    applying current UID/GID ownership and SELinux restorecon.
     * 5. Restores permissions, AppOps, notification policy (AppOps + XML), accessibility services,
     *    notification listeners, battery whitelist, SSAID, and netpolicy.
     */
    suspend fun restoreAppWithRevCore(
        ref: String,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        backend: RevDaemonClient.Backend,
        installer: LocalPackageInstaller,
        spoofInstaller: Boolean = false,
        systemManager: RevSystemManager? = null,
        includeSsaid: Boolean = false,
        includeNetpolicy: Boolean = false,
        deepSpoof: Boolean = false,
        asSystem: Boolean = false,
        cleanRestore: Boolean = false,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return@withContext Result.failure(IllegalStateException("ERR_BAD_REF: Missing manifest.json"))
        val rawManifest = JSONObject(mf.readText())
        val pkg = rawManifest.optString("package")
        val initialPass = passphrase.ifBlank { resolvePassphrase(pkg) }
        val manifest = runCatching {
            RevSealedMetadata.unsealManifest(dir, rawManifest, initialPass, strict = true).first
        }.getOrElse { return@withContext Result.failure(it) }
        val skipReason = RevSecurityGuards.skipReasonForPackage(
            packageName = pkg,
            activeMode = privilegeModeForBackend(backend),
            selfPackage = context.packageName
        )
        if (skipReason != null) {
            return@withContext Result.failure(IllegalStateException("ERR_SKIPPED_PACKAGE: $skipReason"))
        }

        val originalInstaller = manifest.optString("installer_package", "")
        val targetInstaller = if (spoofInstaller) "com.android.vending" else originalInstaller

        val baseRes = appEngine.restoreAppLocal(
            ref = ref,
            passphrase = passphrase,
            selectedItems = selectedItems,
            installer = installer,
            silentBackend = backend,
            installerPackage = targetInstaller
        ) { pct, phase, item ->
            onProgress((pct * 60) / 100, phase, item)
        }
        val baseMsg = baseRes.getOrElse { return@withContext Result.failure(it) }

        runCatching {
            val userId = manifest.optInt("user", 0)
            val effectivePass = passphrase.ifBlank { resolvePassphrase(pkg) }
            val wantedKeys = if (selectedItems.isEmpty()) setOf("apk") else selectedItems.map { it.apiKey }.toSet()
            val itemsMeta = manifest.optJSONArray("items_meta") ?: JSONArray()
            val extraSummary = mutableListOf<String>()
            var restoredDataArchive = false

            val needsInstalledPackage = "data" in wantedKeys || "data_de" in wantedKeys ||
                "permissions" in wantedKeys || includeSsaid || includeNetpolicy
            val currentUid = if (needsInstalledPackage) {
                verifyInstalledAndResolveUid(pkg, userId, backend)
            } else {
                -1
            }

            for (i in 0 until itemsMeta.length()) {
                val io = itemsMeta.getJSONObject(i)
                val type = io.optString("type")
                val daemonKind = io.optString("daemon")
                if (type !in wantedKeys) continue

                when (daemonKind) {
                    "revcore-snapshot" -> {
                        if ((type == "data" || type == "data_de") && backend == RevDaemonClient.Backend.ROOT) {
                            if (currentUid <= 0) error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                            RevDaemonClient.forceStop(context, backend, pkg)
                            val targetPath = if (type == "data") "/data/user/$userId/$pkg" else "/data/user_de/$userId/$pkg"
                            val snapRes = RevDaemonClient.restoreDaemonSnapshot(
                                context = context,
                                backend = backend,
                                repoDir = io.optString("snapshot_repo"),
                                snapshotId = io.optString("snapshot_id"),
                                targetDir = targetPath,
                                targetUid = currentUid,
                                targetGid = currentUid,
                                restoreSelinux = true,
                                cleanRestore = cleanRestore,
                                passphrase = effectivePass
                            )
                            if (!snapRes.optBoolean("ok", false)) {
                                error(snapRes.optString("message", "Snapshot restore failed"))
                            }
                            extraSummary.add("snapshot $type (${snapRes.optInt("entries")} files)")
                        }
                    }

                    "revcore-mirror" -> {
                        if ((type == "data" || type == "data_de") && backend == RevDaemonClient.Backend.ROOT) {
                            if (currentUid <= 0) error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                            RevDaemonClient.forceStop(context, backend, pkg)
                            val targetPath = if (type == "data") "/data/user/$userId/$pkg" else "/data/user_de/$userId/$pkg"
                            val mirRes = RevDaemonClient.syncDaemonMirror(
                                context = context,
                                backend = backend,
                                sourceDir = io.optString("mirror_dir"),
                                mirrorDir = targetPath,
                                excludeCache = false,
                                deleteExtraneous = cleanRestore,
                                dryRun = false,
                                targetUid = currentUid,
                                targetGid = currentUid,
                                restoreSelinux = true
                            )
                            if (!mirRes.optBoolean("ok", false)) {
                                error(mirRes.optString("message", "Mirror restore failed"))
                            }
                            extraSummary.add("mirror $type (${mirRes.optInt("copiedFiles")} files)")
                        }
                    }

                    "revcore" -> {
                        val arcFile = File(dir, io.optString("archive"))
                        val expectedSha = io.optString("sha256", "")
                        if (!arcFile.exists()) continue
                        if (expectedSha.isNotBlank() && sha256OfFile(arcFile) != expectedSha) {
                            error("ERR_VERIFY: Checksum mismatch for $type")
                        }
                        if ((type == "data" || type == "data_de") && !restoredDataArchive && backend == RevDaemonClient.Backend.ROOT) {
                            restoredDataArchive = true
                            if (currentUid <= 0) {
                                error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                            }
                            RevDaemonClient.forceStop(context, backend, pkg)
                            val ceTarget = if ("data" in wantedKeys) "/data/user/$userId/$pkg" else ""
                            val deTarget = if ("data_de" in wantedKeys) "/data/user_de/$userId/$pkg" else ""
                            val res = RevDaemonClient.restoreAppDataTree(
                                context = context,
                                backend = backend,
                                packageName = pkg,
                                archivePath = arcFile.absolutePath,
                                targetDataDir = ceTarget,
                                targetDeDataDir = deTarget,
                                targetUid = currentUid,
                                targetGid = currentUid,
                                restoreSelinux = true,
                                cleanRestore = cleanRestore,
                                passphrase = effectivePass
                            ) { pct, _, item, _, _ ->
                                onProgress(65 + (pct * 25) / 100, "restoring-data", item)
                            }
                            if (!res.optBoolean("ok", false)) {
                                error(res.optString("message", "Data restore failed via RevCore daemon"))
                            }
                            val modeTag = if (cleanRestore) "clean" else "merged"
                            extraSummary.add("app data (${res.optInt("entries")} entries, $modeTag)")
                        } else if (type == "external" || type == "obb" || type == "media") {
                            val targetPath = io.optString("source_path")
                            if (targetPath.isNotBlank()) {
                                val res = RevDaemonClient.restoreAppDataTree(
                                    context = context,
                                    backend = backend,
                                    packageName = pkg,
                                    archivePath = arcFile.absolutePath,
                                    targetDataDir = targetPath,
                                    targetDeDataDir = "",
                                    targetUid = -1,
                                    targetGid = -1,
                                    restoreSelinux = false,
                                    cleanRestore = cleanRestore,
                                    passphrase = effectivePass
                                )
                                if (res.optBoolean("ok", false)) {
                                    extraSummary.add(type)
                                }
                            }
                        }
                    }
                }
            }

            if ("permissions" in wantedKeys) {
                val permsArr = manifest.optJSONArray("granted_permissions")
                if (permsArr != null && permsArr.length() > 0) {
                    val perms = Array(permsArr.length()) { idx -> permsArr.getString(idx) }
                    val daemon = RevDaemonClient.getOrBind(context, backend)
                    if (daemon != null) {
                        daemon.grantPermissions(pkg, perms)
                        extraSummary.add("${perms.size} permissions")
                    }
                }
                val opsArr = manifest.optJSONArray("appops")
                if (opsArr != null && opsArr.length() > 0 && systemManager != null) {
                    val restoredOps = systemManager.restoreAppOps(pkg, opsArr, backend)
                    if (restoredOps > 0) extraSummary.add("$restoredOps appops")
                }
                if (systemManager != null && manifest.has("battery_whitelist")) {
                    if (manifest.optBoolean("battery_whitelist", false)) {
                        if (systemManager.restoreBatteryWhitelist(pkg, true, backend)) {
                            extraSummary.add("battery whitelist")
                        }
                    }
                }
                if (systemManager != null && manifest.has("notification_allowed")) {
                    val allowed = manifest.optBoolean("notification_allowed", true)
                    if (systemManager.restoreNotificationPolicy(pkg, allowed, backend)) {
                        extraSummary.add("notification policy")
                    }
                }
                if (systemManager != null && backend == RevDaemonClient.Backend.ROOT) {
                    val xmlBlock = manifest.optString("notification_policy_xml", "")
                    if (xmlBlock.isNotBlank() && systemManager.restoreNotificationPolicyXml(pkg, xmlBlock)) {
                        extraSummary.add("notification channels")
                    }
                }
                if (systemManager != null) {
                    val accArr = manifest.optJSONArray("accessibility_services")
                    if (accArr != null && accArr.length() > 0) {
                        val entries = (0 until accArr.length()).map { accArr.getString(it) }
                        if (systemManager.restorePackageComponentSetting("enabled_accessibility_services", entries, backend)) {
                            extraSummary.add("accessibility")
                        }
                    }
                    val nlArr = manifest.optJSONArray("notification_listeners")
                    if (nlArr != null && nlArr.length() > 0) {
                        val entries = (0 until nlArr.length()).map { nlArr.getString(it) }
                        if (systemManager.restorePackageComponentSetting("enabled_notification_listeners", entries, backend)) {
                            extraSummary.add("notification listener")
                        }
                    }
                }
            }
            if (deepSpoof && backend == RevDaemonClient.Backend.ROOT) {
                val desiredInstaller = if (spoofInstaller) "com.android.vending" else originalInstaller.ifBlank { "com.android.vending" }
                RevDaemonClient.setInstallSource(context, backend, pkg, desiredInstaller)
                extraSummary.add("install-source")
            }
            if (includeSsaid && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val ssaidVal = manifest.optString("ssaid", "")
                if (ssaidVal.isNotBlank() && systemManager.restorePackageSsaid(pkg, userId, ssaidVal)) {
                    extraSummary.add("SSAID")
                }
            }
            if (includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val np = manifest.optJSONObject("netpolicy")
                if (np != null && currentUid > 0 && systemManager.restoreNetpolicy(currentUid, np)) {
                    extraSummary.add("netpolicy")
                }
            }
            if (asSystem && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                systemManager.mountInstalledApp(pkg, privApp = false)
                extraSummary.add("sysmount")
            }
            onProgress(100, "restored", pkg)
            if (extraSummary.isEmpty()) baseMsg else "$baseMsg + ${extraSummary.joinToString(", ")}"
        }
    }
}
