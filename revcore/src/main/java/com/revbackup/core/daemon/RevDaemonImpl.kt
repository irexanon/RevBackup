package com.revbackup.core.daemon

import android.os.Binder
import android.os.Process
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.ipc.IRevDaemon
import com.revbackup.core.ipc.IRevProgressCallback
import com.revbackup.core.privilege.RevPathResolver
import com.revbackup.core.security.RevSecurityGuards
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Locked-down implementation of [IRevDaemon] hosted in either:
 * - [RevRootService] (libsu RootService, uid 0)
 * - [RevShizukuService] (Shizuku UserService, uid 2000 or uid 0)
 *
 * Security invariants:
 * - NO generic execArgs / shell method. Every Binder entry point is a fixed, validated operation.
 * - Every Binder entry point enforces [enforceCallerAuthorized] comparing `Binder.getCallingUid()`
 *   against the host RevBackup app UID.
 * - Generic file write/delete paths are restricted to [RevSecurityGuards.ALLOWED_WRITE_ROOTS]
 *   (excluding /data/adb, /data/system, /data/misc).
 */
class RevDaemonImpl(
    private val modeLabel: String,
    expectedCallerUid: Int = resolveRevBackupUidFromPackagesList()
) : IRevDaemon.Stub() {

    @Volatile
    private var cachedExpectedAppId: Int = if (expectedCallerUid > 0) expectedCallerUid % 100_000 else -1

    private fun resolveBypassPath(rawPath: String): String {
        val myUid = Process.myUid()
        val isDaemonPrivileged = myUid == 0 || myUid == 2000 ||
            modeLabel.equals("root", ignoreCase = true) || modeLabel.equals("shizuku", ignoreCase = true)
        return RevPathResolver.resolvePrivilegedPath(rawPath, userId = 0, isRooted = isDaemonPrivileged)
    }

    private fun enforceCallerAuthorized() {
        val callingUid = Binder.getCallingUid()
        val myUid = Process.myUid()
        if (callingUid == myUid) return
        var expectedAppId = cachedExpectedAppId
        if (expectedAppId <= 0) {
            val resolved = resolveRevBackupUidFromPackagesList()
            if (resolved > 0) {
                expectedAppId = resolved % 100_000
                cachedExpectedAppId = expectedAppId
            }
        }
        val callingAppId = callingUid % 100_000
        if (expectedAppId <= 0 || callingAppId != expectedAppId) {
            throw SecurityException(
                "ERR_UNAUTHORIZED_CALLER: UID $callingUid (appId $callingAppId) is not authorized to invoke RevDaemon (expected appId $expectedAppId)"
            )
        }
    }

    override fun ping(): String {
        enforceCallerAuthorized()
        return JSONObject()
            .put("ok", true)
            .put("mode", modeLabel)
            .put("uid", Process.myUid())
            .put("pid", Process.myPid())
            .put("protocol", 2)
            .toString()
    }

    override fun forceStop(packageName: String): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName)) return -1
        return RevDaemonSystemOps.runFixedProcess(listOf("am", "force-stop", packageName), 10).first
    }

    override fun queryPackageState(packageName: String, userId: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.queryPackageState(packageName, userId).toString()
    }

    override fun statPath(path: String): String {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        if (!RevSecurityGuards.isAllowedReadPath(resolved)) {
            return JSONObject().put("exists", false).put("error", "ERR_PATH_REJECTED").toString()
        }
        val file = File(resolved)
        if (!RevPosixFs.isReadableLinkOrFile(file)) {
            return JSONObject().put("exists", false).toString()
        }
        return RevPosixFs.readFileAttributesJson(file)
    }

    override fun listDir(path: String): String {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        if (!RevSecurityGuards.isAllowedReadPath(resolved)) {
            return JSONObject().put("ok", false).put("error", "ERR_PATH_REJECTED").toString()
        }
        val dir = File(resolved)
        if (!dir.exists() || !dir.isDirectory) {
            return JSONObject().put("ok", false).put("entries", JSONArray()).toString()
        }
        val arr = JSONArray()
        dir.listFiles()?.sortedBy { it.name }?.forEach { child ->
            val st = RevPosixFs.fastStat(child)
            arr.put(
                JSONObject()
                    .put("name", child.name)
                    .put("path", child.absolutePath)
                    .put("kind", st.kind.name)
                    .put("isDir", st.isDir)
                    .put("isSymlink", st.isSymlink)
                    .put("size", st.size)
                    .put("mtime", st.mtimeSec)
            )
        }
        return JSONObject().put("ok", true).put("entries", arr).toString()
    }

    override fun measurePathBytes(path: String): Long {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        if (!RevSecurityGuards.isAllowedReadPath(resolved)) return 0L
        val root = File(resolved)
        if (!RevPosixFs.isReadableLinkOrFile(root)) return 0L
        var total = 0L
        fun walk(f: File, depth: Int) {
            if (depth > 32) return
            val st = RevPosixFs.fastStat(f)
            if (st.isSymlink || st.isSpecial) return
            if (st.isDir) {
                f.listFiles()?.forEach { walk(it, depth + 1) }
            } else {
                total += st.size
            }
        }
        walk(root, 0)
        return total
    }

    override fun readTextFile(path: String): String {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isAllowedReadPath(path)) return ""
        val f = File(path)
        if (!f.exists() || !f.isFile || f.length() > 4 * 1024 * 1024L) return ""
        return runCatching { f.readText() }.getOrDefault("")
    }

    override fun writeTextFile(path: String, content: String): Boolean {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isAllowedWritePath(path)) return false
        return runCatching {
            val f = File(path)
            f.parentFile?.mkdirs()
            f.writeText(content)
            true
        }.getOrDefault(false)
    }

    override fun mkdirs(path: String): Boolean {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isAllowedWritePath(path)) return false
        val f = File(path)
        return f.exists() || f.mkdirs()
    }

    override fun deletePath(path: String): Boolean {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isAllowedWritePath(path)) return false
        val canonical = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        if (RevSecurityGuards.ALLOWED_WRITE_ROOTS.any { it.trimEnd('/') == canonical }) return false
        return RevPosixFs.deleteRecursivelyNoFollow(File(path))
    }

    override fun packDirectory(
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = packDirectoryFiltered(sourceDir, outArchivePath, excludeCache, emptyArray(), emptyArray(), passphrase, callback)

    override fun packDirectoryFiltered(
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        val resolvedSrc = resolveBypassPath(sourceDir)
        val resolvedOut = resolveBypassPath(outArchivePath)
        if (!RevSecurityGuards.isAllowedReadPath(resolvedSrc) || !RevSecurityGuards.isAllowedWritePath(resolvedOut)) {
            return errorJson("ERR_PATH_REJECTED", "Source or output path is outside allowed boundaries")
        }
        val src = File(resolvedSrc)
        if (!src.exists() || !src.isDirectory) {
            return errorJson("ERR_NOT_FOUND", "Directory does not exist: $sourceDir")
        }
        return runCatching {
            val outFile = File(resolvedOut)
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(src, "", excludeCache, includeGlobs?.toList().orEmpty(), excludeGlobs?.toList().orEmpty())),
                outArchiveFile = outFile,
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "packing", item, done, total) }
                }
            )
            RevPosixFs.alignMediaOwnership(outFile)
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("archiveSize", outFile.length())
                .put("encrypted", stats.encrypted)
                .put("sha256", stats.archiveSha256)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .toString()
        }.getOrElse { err ->
            errorJson("ERR_PACK", err.message ?: "Pack directory failed")
        }
    }

    override fun unpackDirectory(
        archivePath: String,
        targetDir: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        val resolvedArchive = resolveBypassPath(archivePath)
        val resolvedTarget = resolveBypassPath(targetDir)
        if (!RevSecurityGuards.isAllowedReadPath(resolvedArchive) || !RevSecurityGuards.isAllowedWritePath(resolvedTarget)) {
            return errorJson("ERR_PATH_REJECTED", "Archive or target path is outside allowed boundaries")
        }
        return runCatching {
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(resolvedArchive),
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "",
                        targetDir = File(resolvedTarget),
                        restoreSelinux = false,
                        requireExplicitOwnership = false
                    )
                ),
                passphrase = passphrase,
                cleanRestore = false,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "unpacking", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .toString()
        }.getOrElse { err ->
            errorJson("ERR_UNPACK", err.message ?: "Unpack directory failed")
        }
    }

    override fun backupAppDataTree(
        packageName: String,
        sourceDataDir: String,
        sourceDeDataDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = backupAppDataTreeFiltered(
        packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache, emptyArray(), emptyArray(), passphrase, callback
    )

    override fun backupAppDataTreeFiltered(
        packageName: String,
        sourceDataDir: String,
        sourceDeDataDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return errorJson("ERR_INVALID_PACKAGE", "Invalid package name: $packageName")
        }
        val resolvedOutArchive = resolveBypassPath(outArchivePath)
        if (!RevSecurityGuards.isAllowedWritePath(resolvedOutArchive)) {
            return errorJson("ERR_PATH_REJECTED", "Invalid archive output path")
        }
        val sources = mutableListOf<RevArchiveEngine.TreeSource>()
        fun resolveExistingDir(rawPath: String, altLegacyPath: String? = null): File? {
            val candidates = buildList {
                add(resolveBypassPath(rawPath))
                if (altLegacyPath != null) add(altLegacyPath)
            }.distinct()
            for (cand in candidates) {
                if (!RevSecurityGuards.isAllowedReadPath(cand)) continue
                val f = File(cand)
                val statOk = runCatching { android.system.OsConstants.S_ISDIR(android.system.Os.stat(cand).st_mode) }.getOrDefault(false)
                if (statOk || (f.exists() && f.isDirectory)) return f
            }
            return null
        }
        if (sourceDataDir.isNotBlank()) {
            val resolvedCe = resolveBypassPath(sourceDataDir)
            if (!RevSecurityGuards.isAllowedReadPath(resolvedCe)) {
                return errorJson("ERR_PATH_REJECTED", "Disallowed source data path")
            }
            val legacyAlt = if (resolvedCe.startsWith("/data/user/0/")) "/data/data/$packageName" else null
            val isPrivateCe = resolvedCe.startsWith("/data/user/") || resolvedCe.startsWith("/data/data/")
            resolveExistingDir(resolvedCe, legacyAlt)?.let { ceDir ->
                sources.add(
                    RevArchiveEngine.TreeSource(
                        rootDir = ceDir,
                        archivePrefix = "ce",
                        excludeCache = excludeCache,
                        includeGlobs = includeGlobs?.toList().orEmpty(),
                        excludeGlobs = excludeGlobs?.toList().orEmpty(),
                        isAppData = isPrivateCe
                    )
                )
            }
        }
        if (sourceDeDataDir.isNotBlank()) {
            if (!RevSecurityGuards.isAllowedReadPath(sourceDeDataDir)) {
                return errorJson("ERR_PATH_REJECTED", "Disallowed source DE path")
            }
            resolveExistingDir(sourceDeDataDir)?.let { deDir ->
                sources.add(
                    RevArchiveEngine.TreeSource(
                        rootDir = deDir,
                        archivePrefix = "de",
                        excludeCache = excludeCache,
                        includeGlobs = includeGlobs?.toList().orEmpty(),
                        excludeGlobs = excludeGlobs?.toList().orEmpty(),
                        isAppData = true
                    )
                )
            }
        }
        if (sources.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("empty", true)
                .put("code", "ERR_NOT_FOUND")
                .put("message", "No app data directory found for $packageName")
                .toString()
        }
        return runCatching {
            val outFile = File(resolvedOutArchive)
            outFile.parentFile?.let { parent ->
                if (!parent.exists()) {
                    parent.mkdirs()
                    RevPosixFs.alignMediaOwnership(parent)
                }
            }
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = sources,
                outArchiveFile = outFile,
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "packing-data", item, done, total) }
                }
            )
            RevPosixFs.alignMediaOwnership(outFile)
            JSONObject()
                .put("ok", true)
                .put("empty", stats.entriesProcessed == 0)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("archiveSize", outFile.length())
                .put("encrypted", stats.encrypted)
                .put("sha256", stats.archiveSha256)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .toString()
        }.getOrElse { err ->
            errorJson("ERR_PACK", err.message ?: "App data backup failed")
        }
    }

    override fun restoreAppDataTree(
        packageName: String,
        archivePath: String,
        targetDataDir: String,
        targetDeDataDir: String,
        targetUid: Int,
        targetGid: Int,
        cacheGid: Int,
        restoreSelinux: Boolean,
        cleanRestore: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return errorJson("ERR_INVALID_PACKAGE", "Invalid package name: $packageName")
        }
        val resolvedArchivePath = resolveBypassPath(archivePath)
        if (!RevSecurityGuards.isAllowedReadPath(resolvedArchivePath)) {
            return errorJson("ERR_PATH_REJECTED", "Disallowed archive path")
        }
        val targets = mutableListOf<RevArchiveEngine.RestoreTarget>()
        if (targetDataDir.isNotBlank()) {
            val resolvedTarget = resolveBypassPath(targetDataDir)
            if (!RevSecurityGuards.isAllowedWritePath(resolvedTarget)) {
                return errorJson("ERR_PATH_REJECTED", "Disallowed target data path")
            }
            val isPrivateAppData = resolvedTarget.startsWith("/data/user/") || resolvedTarget.startsWith("/data/data/")
            val existingStat = if (!isPrivateAppData) {
                runCatching { android.system.Os.stat(resolvedTarget) }.getOrNull()
            } else null
            val effUid = if (targetUid > 0) targetUid else (existingStat?.st_uid ?: -1)
            val effGid = if (!isPrivateAppData && existingStat != null && existingStat.st_gid > 0) {
                existingStat.st_gid
            } else {
                targetGid
            }
            targets.add(
                RevArchiveEngine.RestoreTarget(
                    archivePrefix = "ce",
                    targetDir = File(resolvedTarget),
                    targetUid = effUid,
                    targetGid = effGid,
                    cacheGid = cacheGid,
                    restoreSelinux = restoreSelinux,
                    requireExplicitOwnership = isPrivateAppData
                )
            )
        }
        if (targetDeDataDir.isNotBlank()) {
            if (!RevSecurityGuards.isAllowedWritePath(targetDeDataDir)) {
                return errorJson("ERR_PATH_REJECTED", "Disallowed target DE data path")
            }
            targets.add(
                RevArchiveEngine.RestoreTarget(
                    archivePrefix = "de",
                    targetDir = File(targetDeDataDir),
                    targetUid = targetUid,
                    targetGid = targetGid,
                    cacheGid = cacheGid,
                    restoreSelinux = restoreSelinux,
                    requireExplicitOwnership = true
                )
            )
        }
        if (targets.isEmpty()) {
            return errorJson("ERR_INVALID_TARGET", "No restore targets specified")
        }
        return runCatching {
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(resolvedArchivePath),
                targets = targets,
                passphrase = passphrase,
                cleanRestore = cleanRestore,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "restoring-data", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .toString()
        }.getOrElse { err ->
            val msg = err.message ?: "App data restore failed"
            val code = when {
                msg.contains("ERR_UID_NOT_FOUND") -> "ERR_UID_NOT_FOUND"
                msg.contains("ERR_WRONG_PASSWORD") -> "ERR_WRONG_PASSWORD"
                else -> "ERR_UNPACK"
            }
            errorJson(code, msg)
        }
    }

    override fun installApks(
        packageName: String,
        apkPaths: Array<out String>?,
        installerPackage: String
    ): String {
        enforceCallerAuthorized()
        if (apkPaths.isNullOrEmpty()) return errorJson("ERR_NO_APKS", "No APK files supplied")
        val files = apkPaths.map { File(it) }
        for (f in files) {
            if (!RevSecurityGuards.isAllowedReadPath(f.absolutePath) || !f.exists() || !f.isFile) {
                return errorJson("ERR_NOT_FOUND", "APK missing or unreadable: ${f.name}")
            }
        }
        return runCatching {
            val totalSize = files.sumOf { it.length() }
            val createCmd = mutableListOf("pm", "install-create", "-r", "-S", totalSize.toString())
            if (installerPackage.isNotBlank() && RevSecurityGuards.isValidPackageName(installerPackage)) {
                createCmd.add("-i")
                createCmd.add(installerPackage)
            }
            val (createCode, createOut) = RevDaemonSystemOps.runFixedProcess(createCmd, 30)
            val sessionId = Regex("\\[(\\d+)]").find(createOut)?.groupValues?.get(1)
                ?: return errorJson("ERR_INSTALL_CREATE", "pm install-create failed ($createCode): $createOut")

            for ((idx, apk) in files.withIndex()) {
                val writeProc = ProcessBuilder(
                    "pm", "install-write", "-S", apk.length().toString(),
                    sessionId, "${idx}_${apk.name}", "-"
                ).redirectErrorStream(true).start()
                val writeOutHolder = java.util.concurrent.atomic.AtomicReference("")
                val readerThread = Thread({
                    val txt = runCatching { writeProc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
                    writeOutHolder.set(txt.trim())
                }, "RevDaemonPmWriteReader").apply {
                    isDaemon = true
                    start()
                }
                val streamErr = runCatching {
                    apk.inputStream().use { inp ->
                        writeProc.outputStream.use { out -> inp.copyTo(out, 256 * 1024) }
                    }
                }.exceptionOrNull()
                val finished = writeProc.waitFor(120, TimeUnit.SECONDS)
                if (!finished) {
                    writeProc.destroyForcibly()
                    runCatching { writeProc.inputStream.close() }
                }
                runCatching { readerThread.join(1_500L) }
                val writeOut = writeOutHolder.get()
                val ok = streamErr == null && finished && writeProc.exitValue() == 0
                if (!ok) {
                    RevDaemonSystemOps.runFixedProcess(listOf("pm", "install-abandon", sessionId), 10)
                    val detail = when {
                        !finished -> "Timed out after 120s"
                        streamErr != null -> streamErr.message ?: "Stream write error"
                        else -> writeOut
                    }
                    return errorJson("ERR_INSTALL_WRITE", "pm install-write failed for ${apk.name}: $detail")
                }
            }

            val (commitCode, commitOut) = RevDaemonSystemOps.runFixedProcess(listOf("pm", "install-commit", sessionId), 180)
            if (commitCode == 0 && commitOut.contains("Success", ignoreCase = true)) {
                JSONObject().put("ok", true).put("message", "Installed $packageName silently ($modeLabel)").toString()
            } else {
                errorJson("ERR_INSTALL_COMMIT", commitOut.ifBlank { "pm install-commit failed (code $commitCode)" })
            }
        }.getOrElse { err ->
            errorJson("ERR_INSTALL", err.message ?: "Silent install failed")
        }
    }

    override fun setInstallSource(packageName: String, installerPackage: String): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setInstallSource(packageName, installerPackage).toString()
    }

    override fun grantPermissions(packageName: String, permissions: Array<out String>?): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || permissions.isNullOrEmpty()) return 0
        var granted = 0
        for (perm in permissions) {
            if (grantPermission(packageName, perm) == 0) granted++
        }
        return granted
    }

    override fun grantPermission(packageName: String, permission: String): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName)) return -1
        if (!permission.matches(Regex("^[A-Za-z0-9_.]+$"))) return -1
        return RevDaemonSystemOps.runFixedProcess(listOf("pm", "grant", packageName, permission), 8).first
    }

    override fun revokePermission(packageName: String, permission: String): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName)) return -1
        if (!permission.matches(Regex("^[A-Za-z0-9_.]+$"))) return -1
        return RevDaemonSystemOps.runFixedProcess(listOf("pm", "revoke", packageName, permission), 8).first
    }

    override fun setAppOp(packageName: String, op: String, mode: String): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName)) return -1
        if (!op.matches(Regex("^[A-Za-z0-9_:]+$"))) return -1
        if (mode !in setOf("allow", "ignore", "deny", "default", "foreground")) return -1
        return RevDaemonSystemOps.runFixedProcess(listOf("appops", "set", packageName, op, mode), 8).first
    }

    override fun getAppOps(packageName: String): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getAppOps(packageName).toString()
    }

    override fun listUsers(): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.listUsers().toString()
    }

    override fun readPackageSsaid(packageName: String, userId: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.readPackageSsaid(packageName, userId).toString()
    }

    override fun writePackageSsaid(packageName: String, userId: Int, ssaidHex: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.writePackageSsaid(packageName, userId, ssaidHex)
    }

    override fun getNetpolicy(uid: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getNetpolicy(uid).toString()
    }

    override fun setNetpolicy(uid: Int, restrictBackground: Boolean, whitelist: Boolean): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setNetpolicy(uid, restrictBackground, whitelist)
    }

    override fun getBatteryWhitelist(packageName: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getBatteryWhitelist(packageName)
    }

    override fun setBatteryWhitelist(packageName: String, whitelisted: Boolean): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setBatteryWhitelist(packageName, whitelisted)
    }

    override fun getNotificationPolicy(packageName: String): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getNotificationPolicy(packageName).toString()
    }

    override fun setNotificationPolicy(packageName: String, allowed: Boolean): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setNotificationPolicy(packageName, allowed)
    }

    override fun getSystemSetting(namespace: String, key: String): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getSystemSetting(namespace, key).toString()
    }

    override fun listSystemSettings(namespace: String): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.listSystemSettings(namespace).toString()
    }

    override fun putSystemSetting(namespace: String, key: String, value: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.putSystemSetting(namespace, key, value)
    }

    override fun deleteSystemSetting(namespace: String, key: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.deleteSystemSetting(namespace, key)
    }

    override fun getDeviceConfig(namespace: String, key: String): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getDeviceConfig(namespace, key).toString()
    }

    override fun putDeviceConfig(namespace: String, key: String, value: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.putDeviceConfig(namespace, key, value)
    }

    override fun deleteDeviceConfig(namespace: String, key: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.deleteDeviceConfig(namespace, key)
    }

    override fun backupSystemPhoneData(
        category: String,
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        val resolvedOut = resolveBypassPath(outArchivePath)
        val res = RevDaemonSystemOps.backupSystemPhoneData(category, resolvedOut, passphrase, callback)
        RevPosixFs.alignMediaOwnership(File(resolvedOut))
        return res.toString()
    }

    override fun restoreSystemPhoneData(
        category: String,
        archivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        val resolvedIn = resolveBypassPath(archivePath)
        return RevDaemonSystemOps.restoreSystemPhoneData(category, resolvedIn, passphrase, callback).toString()
    }

    override fun listSysMountEntries(): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.listSysMountEntries().toString()
    }

    override fun mountSystemApp(
        packageName: String,
        apkPath: String,
        splitPaths: Array<out String>?,
        privApp: Boolean
    ): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.mountSystemApp(
            packageName, apkPath, splitPaths?.toList().orEmpty(), privApp
        ).toString()
    }

    override fun unmountSystemApp(packageName: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.unmountSystemApp(packageName)
    }

    override fun runSysMountMaintenance(): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.runSysMountMaintenance().toString()
    }

    override fun runRclone(configPath: String, args: Array<out String>?, timeoutSec: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.runRclone(configPath, args?.toList().orEmpty(), timeoutSec).toString()
    }


    override fun backupAdbSubtree(
        adbSourcePath: String,
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        val resolvedOut = resolveBypassPath(outArchivePath)
        val res = RevDaemonSystemOps.backupAdbSubtree(adbSourcePath, resolvedOut, passphrase, callback)
        RevPosixFs.alignMediaOwnership(File(resolvedOut))
        return res.toString()
    }

    override fun restoreAdbSubtree(
        archivePath: String,
        adbTargetPath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        val resolvedIn = resolveBypassPath(archivePath)
        return RevDaemonSystemOps.restoreAdbSubtree(resolvedIn, adbTargetPath, passphrase, callback).toString()
    }

    override fun readNotificationPolicyXml(): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.readNotificationPolicyXml()
    }

    override fun writeNotificationPolicyPackage(packageName: String, packageBlockXml: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.writeNotificationPolicyPackage(packageName, packageBlockXml)
    }

    override fun createDaemonSnapshot(
        sourceDir: String,
        repoDir: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        dryRun: Boolean,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.createDaemonSnapshot(
            resolveBypassPath(sourceDir), resolveBypassPath(repoDir), excludeCache,
            includeGlobs?.toList().orEmpty(),
            excludeGlobs?.toList().orEmpty(),
            passphrase, dryRun, callback
        ).toString()
    }

    override fun restoreDaemonSnapshot(
        repoDir: String,
        snapshotId: String,
        targetDir: String,
        targetUid: Int,
        targetGid: Int,
        restoreSelinux: Boolean,
        cleanRestore: Boolean,
        passphrase: String
    ): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.restoreDaemonSnapshot(
            resolveBypassPath(repoDir), snapshotId, resolveBypassPath(targetDir), targetUid, targetGid, restoreSelinux, cleanRestore, passphrase
        ).toString()
    }

    override fun syncDaemonMirror(
        sourceDir: String,
        mirrorDir: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        deleteExtraneous: Boolean,
        dryRun: Boolean,
        targetUid: Int,
        targetGid: Int,
        restoreSelinux: Boolean
    ): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.syncDaemonMirror(
            resolveBypassPath(sourceDir), resolveBypassPath(mirrorDir), excludeCache,
            includeGlobs?.toList().orEmpty(),
            excludeGlobs?.toList().orEmpty(),
            deleteExtraneous, dryRun, targetUid, targetGid, restoreSelinux
        ).toString()
    }

    override fun getAppLocales(packageName: String, userId: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getAppLocales(packageName, userId).toString()
    }

    override fun setAppLocales(packageName: String, userId: Int, localesCsv: String): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setAppLocales(packageName, userId, localesCsv)
    }

    override fun getNotificationChannelState(packageName: String, userId: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getNotificationChannelState(packageName, userId).toString()
    }

    override fun setNotificationBubblePreference(packageName: String, userId: Int, bubblePref: Int): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setNotificationBubblePreference(packageName, userId, bubblePref)
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    companion object {
        internal fun resolveRevBackupUidFromPackagesList(pkg: String = RevSecurityGuards.SELF_PACKAGE): Int {
            val fromFile = runCatching {
                File("/data/system/packages.list").useLines { lines ->
                    lines.firstNotNullOfOrNull { line ->
                        val parts = line.split(' ')
                        if (parts.size >= 2 && parts[0] == pkg) parts[1].toIntOrNull() else null
                    }
                }
            }.getOrNull()
            if (fromFile != null && fromFile > 0) return fromFile % 100_000

            for (statPath in listOf("/data/data/$pkg", "/data/user_de/0/$pkg")) {
                val stUid = runCatching { android.system.Os.stat(statPath).st_uid }.getOrNull()
                if (stUid != null && stUid > 0) return stUid % 100_000
            }

            val res = RevDaemonSystemOps.runFixedProcess(listOf("pm", "list", "packages", "-U", pkg), 6)
            val parsed = RevDaemonSystemOps.parsePmPackageUid(res.second, pkg)
            if (parsed > 0) return parsed % 100_000

            val allUsersRes = RevDaemonSystemOps.runFixedProcess(listOf("pm", "list", "packages", "-U", "--user", "all", pkg), 6)
            val allParsed = RevDaemonSystemOps.parsePmPackageUid(allUsersRes.second, pkg)
            return if (allParsed > 0) allParsed % 100_000 else -1
        }
    }
}
