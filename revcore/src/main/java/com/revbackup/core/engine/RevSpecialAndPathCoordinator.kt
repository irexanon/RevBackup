package com.revbackup.core.engine

import android.net.Uri
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.*
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.privilege.ShizukuBridge
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Coordinates special phone data, local/SAF folder, and root /data/adb backups & restores.
 */
internal class RevSpecialAndPathCoordinator(
    private val env: EngineEnvironment,
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine,
    private val phoneDataEngine: RevPhoneDataEngine,
    private val systemManager: RevSystemManager,
    private val cloudCoordinator: RevCloudCoordinator,
    private val tracker: RevOperationTracker,
    private val isRootedProvider: () -> Boolean,
    private val onRefreshVault: suspend () -> Unit
) {
    private val isRooted: Boolean get() = isRootedProvider()

    private suspend fun resolveActiveDaemonBackend(): RevDaemonClient.Backend? {
        if (isRooted && RevDaemonClient.ping(env.appContext, RevDaemonClient.Backend.ROOT) != null) {
            return RevDaemonClient.Backend.ROOT
        }
        val shizuku = ShizukuBridge.probeStatus(env.appContext)
        if (shizuku.running && shizuku.permissionGranted) {
            val sb = if (shizuku.privilegeMode == "Root") RevDaemonClient.Backend.ROOT else RevDaemonClient.Backend.SHIZUKU
            if (RevDaemonClient.ping(env.appContext, sb) != null) return sb
        }
        return null
    }

    fun startSpecialBackup(
        categories: List<String>,
        password: String,
        destId: String = "local",
        wallpaperPickUri: Uri? = null,
        portableJson: Boolean = true
    ): String {
        val opid = "spbk-${UUID.randomUUID().toString().take(8)}"
        val title = "Phone Data Backup"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 10, phase = "exporting"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val prefs = env.readHostPrefs()
            val wantsEncrypt = (categories.contains("messages") && prefs.messagesEncrypt) ||
                (categories.contains("call_logs") && prefs.callLogsEncrypt)
            val effectivePass = password.ifBlank { if (wantsEncrypt) store.readGlobalPassphrase() else "" }
            val res = phoneDataEngine.backupSpecialLocal(
                categories = categories,
                passphrase = effectivePass,
                wallpaperPickUri = wallpaperPickUri,
                includeMms = prefs.messagesIncludeMms,
                messagesMaxCount = prefs.messagesMaxCount,
                portableJson = portableJson && prefs.messagesPortableJson,
                callLogsMaxCount = prefs.callLogsMaxCount,
                callLogsIncludeBlocked = prefs.callLogsIncludeBlocked,
                systemManager = systemManager,
                isRooted = isRooted
            ) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                val uploadTarget = cloudCoordinator.resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "Saved ${rec.categories.joinToString(", ")}$cloudNote"))
                tracker.emitMessage("Backed up ${rec.categories.joinToString(", ")}$cloudNote")
                onRefreshVault()
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_SPECIAL_BACKUP", err.message.orEmpty())
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                tracker.emitMessage(friendly)
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startSpecialRestore(ref: String, categories: List<String>, password: String): String {
        val opid = "sprest-${UUID.randomUUID().toString().take(8)}"
        val title = "Phone Data Restore"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 10, phase = "restoring"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val res = phoneDataEngine.restoreSpecialLocal(
                ref = ref, categories = categories, passphrase = password,
                onProgress = { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = pct, phase = phase, item = item))
                },
                systemManager = systemManager, isRooted = isRooted
            )
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                tracker.emitMessage(msg)
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_SPECIAL_RESTORE", err.message.orEmpty())
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                tracker.emitMessage(friendly)
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startPathBackup(sourcePath: String, compression: String, password: String, destId: String = "local"): String {
        val opid = "pbk-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Backup: ${File(sourcePath).name}"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 10, phase = "scanning"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val prefs = env.readHostPrefs()
            val effectivePass = password.ifBlank { if (prefs.foldersEncrypt) store.readGlobalPassphrase() else "" }
            val backend = resolveActiveDaemonBackend()
            val res = if (backend != null && isRooted && !File(sourcePath).canRead()) {
                runCatching {
                    val stamp = store.stampNow
                    val slug = File(sourcePath).name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "folder" }
                    val outDir = File(store.pathBackupsRoot, "${slug}_$stamp").apply { mkdirs() }
                    val rawTar = File(outDir, "path.tar.zst")
                    val daemonRes = RevDaemonClient.packDirectory(env.appContext, backend, sourcePath, rawTar.absolutePath, excludeCache = prefs.foldersSkipCache)
                    if (!daemonRes.optBoolean("ok", false)) error(daemonRes.optString("error", "RevCore folder archive failed"))
                    var archiveFile = rawTar
                    var enc = false
                    if (effectivePass.isNotBlank()) {
                        val encFile = File(outDir, "path.tar.zst.rvb2")
                        store.encryptFileAesGcmPublic(rawTar, encFile, effectivePass)
                        rawTar.delete()
                        archiveFile = encFile
                        enc = true
                    }
                    val createdAt = store.nowIso()
                    File(outDir, "manifest.json").writeText(
                        JSONObject().put("source_path", sourcePath).put("created_at", createdAt)
                            .put("size_bytes", archiveFile.length()).put("encrypted", enc)
                            .put("compression", "zstd").put("archive_file", archiveFile.name)
                            .put("engine", "revcore-path").toString(2)
                    )
                    PathBackupRecord(outDir.absolutePath, sourcePath, createdAt, archiveFile.length(), enc, "zstd")
                }
            } else {
                browser.backupPath(
                    sourcePath = sourcePath, passphrase = effectivePass,
                    includeHidden = prefs.foldersIncludeHidden, skipCache = prefs.foldersSkipCache,
                    preserveTimestamps = prefs.foldersPreserveTimestamps
                ) { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = phase, item = item))
                }
            }
            res.onSuccess { rec ->
                val uploadTarget = cloudCoordinator.resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "${rec.sourcePath}$cloudNote"))
                tracker.emitMessage("Backed up ${File(sourcePath).name}$cloudNote")
                onRefreshVault()
            }.onFailure { err ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "Folder backup failed")
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startPathRestore(ref: String, password: String): String {
        val opid = "prest-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Restore"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 10))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val mfFile = File(ref, "manifest.json")
            val mfObj = runCatching { if (mfFile.exists()) JSONObject(mfFile.readText()) else null }.getOrNull()
            val hasSafUri = mfObj?.optString("saf_tree_uri", "").orEmpty().isNotBlank()
            val isRevCorePath = mfObj?.optString("engine", "") == "revcore-path"
            val res = when {
                hasSafUri -> phoneDataEngine.restoreSafFolderTree(ref, null, password) { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                }
                isRevCorePath && isRooted -> runCatching {
                    val srcPath = mfObj?.optString("source_path").orEmpty()
                    val archName = mfObj?.optString("archive_file", "path.tar.zst").orEmpty()
                    val enc = mfObj?.optBoolean("encrypted", false) == true
                    val archFile = File(ref, archName)
                    val tmpDec = if (enc) {
                        val effectivePass = password.ifBlank { store.readGlobalPassphrase() }
                        File(env.appContext.cacheDir, "path_dec_${System.currentTimeMillis()}.tar.zst").also {
                            store.decryptFileAesGcmPublic(archFile, it, effectivePass)
                        }
                    } else archFile
                    try {
                        val d = RevDaemonClient.unpackDirectory(env.appContext, RevDaemonClient.Backend.ROOT, tmpDec.absolutePath, srcPath, "")
                        if (!d.optBoolean("ok", false)) error(d.optString("error", "RevCore folder restore failed"))
                        "Restored folder to $srcPath"
                    } finally {
                        if (enc) tmpDec.delete()
                    }
                }
                else -> browser.restorePathBackup(ref, password) { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                }
            }
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                tracker.emitMessage(msg)
            }.onFailure { err ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "Folder restore failed")
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startSafPathBackup(treeUri: Uri, password: String, destId: String = "local"): String {
        val opid = "safbk-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Backup (SAF)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 8, phase = "scanning"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val prefs = env.readHostPrefs()
            val effectivePass = password.ifBlank { if (prefs.foldersEncrypt) store.readGlobalPassphrase() else "" }
            val res = phoneDataEngine.backupSafFolderTree(treeUri, effectivePass, prefs.foldersIncludeHidden, prefs.foldersSkipCache) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                val uploadTarget = cloudCoordinator.resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "${rec.sourcePath}$cloudNote"))
                tracker.emitMessage("Backed up ${rec.sourcePath}$cloudNote")
                onRefreshVault()
            }.onFailure { err ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "SAF folder backup failed")
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startSafPathRestore(ref: String, targetTreeUri: Uri?, password: String): String {
        val opid = "safrest-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Restore (SAF)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 10))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val res = phoneDataEngine.restoreSafFolderTree(ref, targetTreeUri, password) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                tracker.emitMessage(msg)
            }.onFailure { err ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "SAF folder restore failed")
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startAdbBackup(paths: List<String>, compression: String, encrypt: Boolean, password: String): String {
        if (!isRooted) {
            tracker.emitMessage("Backing up /data/adb requires root access.")
            return ""
        }
        val opid = "adbbk-${UUID.randomUUID().toString().take(8)}"
        val title = "/data/adb Backup (${paths.size} paths)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = 10, phase = "archiving"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val res = systemManager.backupAdbPaths(paths, encrypt, password) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "Saved ${rec.paths.size} paths (${RevVaultStore.formatBytes(rec.sizeBytes)})"))
                tracker.emitMessage("Backed up ${rec.paths.size} /data/adb paths")
            }.onFailure { err ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "/data/adb backup failed")
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startAdbRestore(ref: String, paths: List<String>, password: String): String {
        if (!isRooted) {
            tracker.emitMessage("Restoring /data/adb requires root access.")
            return ""
        }
        val opid = "adbrest-${UUID.randomUUID().toString().take(8)}"
        val title = "/data/adb Restore"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 15, phase = "restoring"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val res = systemManager.restoreAdbPaths(ref, paths, password) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                tracker.emitMessage(msg)
            }.onFailure { err ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "/data/adb restore failed")
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }
}
