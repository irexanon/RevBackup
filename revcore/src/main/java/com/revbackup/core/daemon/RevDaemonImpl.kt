package com.revbackup.core.daemon

import android.os.Process
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.ipc.IRevDaemon
import com.revbackup.core.ipc.IRevProgressCallback
import com.revbackup.core.security.RevSecurityGuards
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shared RevCore privileged engine implementation running inside either:
 *   - RevRootService (libsu uid 0)
 *   - RevShizukuService (Shizuku uid 2000 or uid 0)
 */
class RevDaemonImpl(
    private val modeLabel: String
) : IRevDaemon.Stub() {

    override fun ping(): String {
        return JSONObject()
            .put("ok", true)
            .put("mode", modeLabel)
            .put("uid", Process.myUid())
            .put("pid", Process.myPid())
            .toString()
    }

    override fun forceStop(packageName: String): Int {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return -1
        return runArgs(listOf("am", "force-stop", packageName), timeoutSec = 10).first
    }

    override fun statPath(path: String): String {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(path)) {
            return JSONObject().put("exists", false).put("error", "ERR_PATH_DENIED").toString()
        }
        val f = File(path)
        if (!RevPosixFs.isReadableLinkOrFile(f)) {
            return JSONObject().put("exists", false).toString()
        }
        return RevPosixFs.readFileAttributesJson(f)
    }

    override fun listDir(path: String): String {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(path)) {
            return JSONObject().put("ok", false).put("error", "ERR_PATH_DENIED").toString()
        }
        val dir = File(path)
        if (!dir.exists() || !dir.isDirectory) {
            return JSONObject().put("ok", false).put("error", "ERR_NOT_DIR").toString()
        }
        val arr = JSONArray()
        dir.listFiles()?.sortedBy { it.name }?.forEach { child ->
            val st = RevPosixFs.stat(child)
            arr.put(
                JSONObject()
                    .put("name", child.name)
                    .put("isDir", st.isDir)
                    .put("isSymlink", st.isSymlink)
                    .put("size", st.size)
                    .put("uid", st.uid)
                    .put("gid", st.gid)
                    .put("mode", st.mode)
            )
        }
        return JSONObject().put("ok", true).put("entries", arr).toString()
    }

    override fun measurePathBytes(path: String): Long {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(path)) return 0L
        val root = File(path)
        if (!root.exists()) return 0L
        return measureRecursive(root)
    }

    override fun readTextFile(path: String): String {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(path)) return ""
        val f = File(path)
        if (!f.exists() || !f.isFile) return ""
        return runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    override fun writeTextFile(path: String, content: String): Boolean {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(path)) return false
        return runCatching {
            val f = File(path)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".${f.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    override fun mkdirs(path: String): Boolean {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(path)) return false
        return runCatching {
            val d = File(path)
            d.exists() || d.mkdirs()
        }.getOrDefault(false)
    }

    override fun deletePath(path: String): Boolean {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(path)) return false
        return runCatching {
            val target = File(path)
            if (!target.exists() && !RevPosixFs.isSymlink(target)) true
            else target.deleteRecursively()
        }.getOrDefault(false)
    }

    override fun packDirectory(
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(sourceDir) ||
            !RevSecurityGuards.isPathUnderAllowedRoot(outArchivePath)
        ) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_DENIED").toString()
        }
        val src = File(sourceDir)
        if (!src.exists() || !src.isDirectory) {
            return JSONObject().put("ok", false).put("code", "ERR_NOT_DIR").toString()
        }
        return runCatching {
            val outFile = File(outArchivePath)
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(src, "", excludeCache)),
                outArchiveFile = outFile,
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "archiving", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("encrypted", stats.encrypted)
                .put("archiveSize", outFile.length())
                .toString()
        }.getOrElse { err ->
            JSONObject()
                .put("ok", false)
                .put("code", "ERR_PACK")
                .put("message", err.message ?: "Directory pack failed")
                .toString()
        }
    }

    override fun unpackDirectory(
        archivePath: String,
        targetDir: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        if (!RevSecurityGuards.isPathUnderAllowedRoot(archivePath) ||
            !RevSecurityGuards.isPathUnderAllowedRoot(targetDir)
        ) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_DENIED").toString()
        }
        return runCatching {
            val target = File(targetDir).apply { mkdirs() }
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(archivePath),
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "",
                        targetDir = target,
                        restoreSelinux = true
                    )
                ),
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "restoring", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .toString()
        }.getOrElse { err ->
            JSONObject()
                .put("ok", false)
                .put("code", "ERR_UNPACK")
                .put("message", err.message ?: "Directory unpack failed")
                .toString()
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
    ): String {
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return JSONObject().put("ok", false).put("code", "ERR_INVALID_PACKAGE").toString()
        }
        val sources = buildList {
            if (sourceDataDir.isNotBlank() && RevSecurityGuards.isPathUnderAllowedRoot(sourceDataDir)) {
                val f = File(sourceDataDir)
                if (f.exists() && f.isDirectory) {
                    add(RevArchiveEngine.TreeSource(f, "ce", excludeCache))
                }
            }
            if (sourceDeDataDir.isNotBlank() && RevSecurityGuards.isPathUnderAllowedRoot(sourceDeDataDir)) {
                val f = File(sourceDeDataDir)
                if (f.exists() && f.isDirectory) {
                    add(RevArchiveEngine.TreeSource(f, "de", excludeCache))
                }
            }
        }
        if (sources.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("code", "ERR_NO_DATA_DIR")
                .put("message", "No readable data directories found for $packageName")
                .toString()
        }
        return runCatching {
            val outFile = File(outArchivePath)
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = sources,
                outArchiveFile = outFile,
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "archiving-data", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("encrypted", stats.encrypted)
                .put("archiveSize", outFile.length())
                .toString()
        }.getOrElse { err ->
            JSONObject()
                .put("ok", false)
                .put("code", "ERR_BACKUP_DATA")
                .put("message", err.message ?: "Data archive failed")
                .toString()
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
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return JSONObject().put("ok", false).put("code", "ERR_INVALID_PACKAGE").toString()
        }
        val targets = buildList {
            if (targetDataDir.isNotBlank() && RevSecurityGuards.isPathUnderAllowedRoot(targetDataDir)) {
                add(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "ce",
                        targetDir = File(targetDataDir),
                        targetUid = targetUid,
                        targetGid = targetGid,
                        cacheGid = cacheGid,
                        restoreSelinux = restoreSelinux
                    )
                )
            }
            if (targetDeDataDir.isNotBlank() && RevSecurityGuards.isPathUnderAllowedRoot(targetDeDataDir)) {
                add(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "de",
                        targetDir = File(targetDeDataDir),
                        targetUid = targetUid,
                        targetGid = targetGid,
                        cacheGid = cacheGid,
                        restoreSelinux = restoreSelinux
                    )
                )
            }
        }
        if (targets.isEmpty()) {
            return JSONObject().put("ok", false).put("code", "ERR_INVALID_TARGET").toString()
        }
        return runCatching {
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(archivePath),
                targets = targets,
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "restoring-data", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .toString()
        }.getOrElse { err ->
            JSONObject()
                .put("ok", false)
                .put("code", "ERR_RESTORE_DATA")
                .put("message", err.message ?: "Data restore failed")
                .toString()
        }
    }

    override fun installApks(packageName: String, apkPaths: Array<out String>?, installerPackage: String): String {
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return JSONObject().put("ok", false).put("message", "Invalid package name").toString()
        }
        val files = apkPaths.orEmpty().map { File(it) }.filter { it.exists() && it.isFile }
        if (files.isEmpty()) {
            return JSONObject().put("ok", false).put("message", "No APK files staged").toString()
        }
        val totalSize = files.sumOf { it.length() }.coerceAtLeast(1L)
        val createArgs = mutableListOf("pm", "install-create", "-r", "-S", totalSize.toString())
        if (installerPackage.isNotBlank() && RevSecurityGuards.isValidPackageName(installerPackage)) {
            createArgs.add("-i")
            createArgs.add(installerPackage)
        }
        val (createCode, createOut) = runArgs(createArgs, timeoutSec = 20)
        val sessionId = Regex("\\[(\\d+)\\]").find(createOut)?.groupValues?.get(1)
        if (createCode != 0 || sessionId == null) {
            return JSONObject().put("ok", false).put("message", createOut.ifBlank { "pm install-create failed" }).toString()
        }
        files.forEachIndexed { idx, apk ->
            val writeArgs = listOf(
                "pm", "install-write",
                "-S", apk.length().toString(),
                sessionId,
                "${idx}_${apk.name}",
                apk.absolutePath
            )
            val (wCode, wOut) = runArgs(writeArgs, timeoutSec = 120)
            if (wCode != 0) {
                runArgs(listOf("pm", "install-abandon", sessionId), timeoutSec = 10)
                return JSONObject().put("ok", false).put("message", wOut.ifBlank { "pm install-write failed" }).toString()
            }
        }
        val (commitCode, commitOut) = runArgs(listOf("pm", "install-commit", sessionId), timeoutSec = 120)
        return JSONObject()
            .put("ok", commitCode == 0)
            .put("message", commitOut.trim().ifBlank { if (commitCode == 0) "Installed $packageName" else "Install failed" })
            .toString()
    }

    override fun grantPermissions(packageName: String, permissions: Array<out String>?): Int {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return -1
        var failures = 0
        permissions.orEmpty().forEach { perm ->
            if (perm.isNotBlank() && perm.matches(Regex("^[A-Za-z0-9_.]+$"))) {
                val (code, _) = runArgs(listOf("pm", "grant", packageName, perm), timeoutSec = 8)
                if (code != 0) failures++
            }
        }
        return failures
    }

    override fun setAppOp(packageName: String, op: String, mode: String): Int {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return -1
        if (!op.matches(Regex("^[A-Za-z0-9_:]+$")) || !mode.matches(Regex("^[A-Za-z0-9_]+$"))) return -1
        return runArgs(listOf("appops", "set", packageName, op, mode), timeoutSec = 8).first
    }

    override fun execArgs(argv: Array<out String>?, timeoutSec: Int): String {
        val list = argv?.toList().orEmpty()
        if (list.isEmpty()) {
            return JSONObject().put("exitCode", -1).put("output", "Empty argv").toString()
        }
        val (code, out) = runArgs(list, timeoutSec.coerceIn(1, 300))
        return JSONObject()
            .put("exitCode", code)
            .put("output", out)
            .toString()
    }

    private fun measureRecursive(file: File): Long {
        if (RevPosixFs.isSymlink(file)) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        file.listFiles()?.forEach { sum += measureRecursive(it) }
        return sum
    }

    private fun runArgs(argv: List<String>, timeoutSec: Int): Pair<Int, String> {
        return runCatching {
            val proc = ProcessBuilder(argv)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return -1 to "Timed out after ${timeoutSec}s"
            }
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            proc.exitValue() to output
        }.getOrElse { err ->
            -1 to (err.message ?: "Process execution failed")
        }
    }
}
