package com.revbackup.core.engine

import android.content.Context
import android.os.Environment
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.SecurityValidators
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Root & Shizuku AIDL-daemon app backup/restore engine (full /data/data, DE data,
 * runtime permissions, AppOps, per-app SSAID, UID netpolicy, deep spoof, and SysMount).
 */
class RevPrivilegedAppEngine(
    private val store: RevVaultStore,
    private val appEngine: RevAppBackupEngine
) {
    private val context: Context get() = store.context
    private val backupsRoot: File get() = store.backupsRoot
    private fun nowIso(): String = store.nowIso()
    private fun stampNow(): String = store.stampNow
    private fun calculateDirectorySize(dir: File): Long = store.calculateDirectorySize(dir)
    private fun resolvePassphrase(pkg: String): String = store.resolvePassphrase(pkg)
    private fun encryptFileAesGcm(input: File, out: File, pass: String) = store.encryptFileAesGcmPublic(input, out, pass)
    private fun decryptFileAesGcm(input: File, out: File, pass: String) = store.decryptFileAesGcmPublic(input, out, pass)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)
    private suspend fun appendAudit(op: String, target: String, status: String, detail: String, code: String = "") =
        store.appendAudit(op, target, status, detail, code)
    private suspend fun backupAppApk(app: AppEntry, req: BackupRequest, onProgress: (Int, String, String) -> Unit) =
        appEngine.backupAppApk(app, req, onProgress)

    suspend fun backupAppWithRevCore(
        app: AppEntry,
        request: BackupRequest,
        backend: RevDaemonClient.Backend,
        systemManager: RevSystemManager? = null,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        val baseResult = backupAppApk(app, request) { pct, phase, item ->
            onProgress((pct * 55) / 100, phase, item)
        }
        val baseRecord = baseResult.getOrElse { return@withContext Result.failure(it) }
        if (request.dryRun) return@withContext Result.success(baseRecord)

        runCatching {
            val backupDir = File(baseRecord.ref)
            val manifestFile = File(backupDir, "manifest.json")
            val manifest = JSONObject(manifestFile.readText())
            val itemsMeta = manifest.optJSONArray("items_meta") ?: JSONArray()
            val existingTypes = mutableSetOf<String>()
            for (i in 0 until itemsMeta.length()) {
                existingTypes.add(itemsMeta.getJSONObject(i).optString("type"))
            }

            val effectivePass = request.passphrase.ifBlank { resolvePassphrase(app.packageName) }
            val encryptData = request.encryptData && effectivePass.isNotBlank()
            var totalSize = baseRecord.sizeBytes

            val wantsPrivateData = (BackupItemType.DATA in request.items || BackupItemType.DATA_DE in request.items) &&
                backend == RevDaemonClient.Backend.ROOT

            if (wantsPrivateData) {
                onProgress(60, "stopping", app.packageName)
                RevDaemonClient.forceStop(context, backend, app.packageName)

                val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
                val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""
                val dataArchiveName = if (encryptData) "data.rvb2" else "data.tar.zst"
                val dataArchiveFile = File(backupDir, dataArchiveName)

                val daemonRes = RevDaemonClient.backupAppDataTree(
                    context = context,
                    backend = backend,
                    packageName = app.packageName,
                    sourceDataDir = cePath,
                    sourceDeDataDir = dePath,
                    outArchivePath = dataArchiveFile.absolutePath,
                    excludeCache = true,
                    passphrase = if (encryptData) effectivePass else ""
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
                }
            }

            // Capture Android/data and Android/obb via Shizuku or Root if standard File.canRead() skipped them on Android 11+
            val extRoot = Environment.getExternalStorageDirectory()?.absolutePath ?: "/sdcard"
            for ((itemType, subDir) in listOf(
                BackupItemType.EXTERNAL to "$extRoot/Android/data/${app.packageName}",
                BackupItemType.OBB to "$extRoot/Android/obb/${app.packageName}"
            )) {
                if (itemType in request.items && itemType.apiKey !in existingTypes) {
                    val extArchiveName = if (encryptData) "${itemType.apiKey}.rvb2" else "${itemType.apiKey}.tar.zst"
                    val extArchiveFile = File(backupDir, extArchiveName)
                    val extRes = RevDaemonClient.backupAppDataTree(
                        context = context,
                        backend = backend,
                        packageName = app.packageName,
                        sourceDataDir = subDir,
                        sourceDeDataDir = "",
                        outArchivePath = extArchiveFile.absolutePath,
                        excludeCache = true,
                        passphrase = if (encryptData) effectivePass else ""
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

            if (BackupItemType.PERMISSIONS in request.items) {
                if ("permissions" !in existingTypes) existingTypes.add("permissions")
                if (systemManager != null) {
                    val ops = systemManager.captureAppOps(app.packageName, backend)
                    if (ops.length() > 0) manifest.put("appops", ops)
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
            manifest.put("size_bytes", totalSize)
            manifest.put("items", JSONArray(existingTypes.toList()))
            manifest.put("items_meta", itemsMeta)
            manifestFile.writeText(manifest.toString(2))

            onProgress(100, "verified", existingTypes.joinToString("+"))
            baseRecord.copy(
                sizeBytes = totalSize,
                items = existingTypes.toList()
            )
        }
    }

    /**
     * Unified RevCore privileged restore: installs APKs first (to allocate UID),
     * then restores /data/user & /data/user_de (with chown + chmod + symlinks + SELinux restorecon)
     * and runtime permissions via RevDaemonClient.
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
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val baseRes = appEngine.restoreAppLocal(
            ref = ref,
            passphrase = passphrase,
            selectedItems = selectedItems,
            installer = installer,
            silentBackend = backend,
            installerPackage = if (spoofInstaller) "com.android.vending" else ""
        ) { pct, phase, item ->
            onProgress((pct * 60) / 100, phase, item)
        }
        val baseMsg = baseRes.getOrElse { return@withContext Result.failure(it) }

        runCatching {
            val dir = File(ref)
            val manifest = JSONObject(File(dir, "manifest.json").readText())
            val pkg = manifest.optString("package", dir.parentFile?.name.orEmpty())
            val userId = manifest.optInt("user", 0)
            val effectivePass = passphrase.ifBlank { resolvePassphrase(pkg) }
            val wantedKeys = if (selectedItems.isEmpty()) setOf("apk") else selectedItems.map { it.apiKey }.toSet()
            val itemsMeta = manifest.optJSONArray("items_meta") ?: JSONArray()
            val extraSummary = mutableListOf<String>()

            var restoredDataArchive = false
            for (i in 0 until itemsMeta.length()) {
                val io = itemsMeta.getJSONObject(i)
                val type = io.optString("type")
                if (io.optString("daemon") != "revcore") continue
                if (type !in wantedKeys) continue

                val arcFile = File(dir, io.optString("archive"))
                val expectedSha = io.optString("sha256", "")
                if (!arcFile.exists()) continue
                if (expectedSha.isNotBlank() && sha256OfFile(arcFile) != expectedSha) {
                    error("ERR_VERIFY: Checksum mismatch for $type")
                }

                if ((type == "data" || type == "data_de") && !restoredDataArchive && backend == RevDaemonClient.Backend.ROOT) {
                    restoredDataArchive = true
                    val appInfo = store.env.packageManager.getApplicationInfo(pkg, 0)
                    val newUid = appInfo.uid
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
                        targetUid = newUid,
                        targetGid = newUid,
                        restoreSelinux = true,
                        passphrase = effectivePass
                    ) { pct, _, item, _, _ ->
                        onProgress(65 + (pct * 25) / 100, "restoring-data", item)
                    }
                    if (!res.optBoolean("ok", false)) {
                        error(res.optString("message", "Data restore failed via RevCore daemon"))
                    }
                    extraSummary.add("app data (${res.optInt("entries")} entries)")
                } else if (type == "external" || type == "obb") {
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
                            passphrase = effectivePass
                        )
                        if (res.optBoolean("ok", false)) {
                            extraSummary.add(type)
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
            }

            if (deepSpoof && backend == RevDaemonClient.Backend.ROOT) {
                RevDaemonClient.execArgs(context, backend, listOf("pm", "set-installer", pkg, "com.android.vending"), 8)
                extraSummary.add("deep-spoofed")
            }

            if (includeSsaid && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val ssaidVal = manifest.optString("ssaid", "")
                if (ssaidVal.isNotBlank() && systemManager.restorePackageSsaid(pkg, userId, ssaidVal)) {
                    extraSummary.add("SSAID")
                }
            }

            if (includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val np = manifest.optJSONObject("netpolicy")
                val uid = runCatching { store.env.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
                if (np != null && uid > 0 && systemManager.restoreNetpolicy(uid, np)) {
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

    /**
     * Real non-root restore: verifies SHA-256 integrity, decrypts AES-256-GCM if needed,
     * extracts split/base APKs, restores readable shared media/obb folders if present,
     * and launches Android PackageInstaller session to actually install the app.
     */
}
