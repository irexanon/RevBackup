package com.revbackup.core.daemon

import android.os.Binder
import android.os.ParcelFileDescriptor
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

    private fun isActualRootUid(): Boolean = Process.myUid() == 0

    private fun resolveBypassPath(rawPath: String): String {
        // Only actual uid 0 (Root daemon or root-backed Shizuku) can access /data/media/<userId> directly;
        // ADB Shizuku (uid 2000 / shell) must remain on /storage/emulated/<userId> due to SELinux media_rw isolation.
        return RevPathResolver.resolvePrivilegedPath(rawPath, userId = 0, isRooted = isActualRootUid())
    }

    private fun rejectIfRootRequiredForPath(rawOrResolvedPath: String): String? {
        if (!isActualRootUid() && RevSecurityGuards.isRootOnlyPath(rawOrResolvedPath)) {
            return errorJson(
                "ERR_ROOT_REQUIRED",
                "Root access (uid 0) is required to access $rawOrResolvedPath; Shizuku (ADB) cannot access private app or system directories"
            )
        }
        return null
    }

    // Serializes PackageInstaller sessions so concurrent batch restore workers can overlap
    // decrypt/unpack/permissions work with APK installation without PMS lock contention.
    private val apkInstallLock = Any()

    private fun enforceCallerAuthorized() {
        val callingUid = Binder.getCallingUid()
        val myUid = Process.myUid()
        // Only bypass appId check for genuine in-process calls (same UID AND same PID).
        // Under Shizuku (uid 2000), external shell/ADB processes also have uid 2000 with a different PID
        // and MUST NOT be allowed to invoke RevDaemon!
        if (callingUid == myUid && Binder.getCallingPid() == Process.myPid()) return
        var expectedAppId = cachedExpectedAppId
        if (expectedAppId < Process.FIRST_APPLICATION_UID) {
            val resolved = resolveRevBackupUidFromPackagesList()
            if (resolved >= Process.FIRST_APPLICATION_UID) {
                expectedAppId = resolved % 100_000
                cachedExpectedAppId = expectedAppId
            }
        }
        val callingAppId = callingUid % 100_000
        if (expectedAppId < Process.FIRST_APPLICATION_UID ||
            callingAppId < Process.FIRST_APPLICATION_UID ||
            callingAppId != expectedAppId
        ) {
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

    override fun forceStop(packageName: String): Int = forceStopUser(packageName, 0)

    override fun forceStopUser(packageName: String, userId: Int): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return -1
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) return -1
        if (RevDaemonBinderFastOps.forceStopPackageFast(packageName, userId)) return 0
        val cmd = if (userId > 0) {
            listOf("am", "force-stop", "--user", userId.toString(), packageName)
        } else {
            listOf("am", "force-stop", packageName)
        }
        return RevDaemonSystemOps.runFixedProcess(cmd, 10).first
    }

    override fun queryPackageState(packageName: String, userId: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.queryPackageState(packageName, userId).toString()
    }

    override fun statPath(path: String): String {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        rejectIfRootRequiredForPath(resolved)?.let { return JSONObject().put("exists", false).put("code", "ERR_ROOT_REQUIRED").put("error", "ERR_ROOT_REQUIRED").toString() }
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
        rejectIfRootRequiredForPath(resolved)?.let { return it }
        if (!RevSecurityGuards.isAllowedReadPath(resolved)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("error", "ERR_PATH_REJECTED").toString()
        }
        val dir = File(resolved)
        if (!dir.exists() || !dir.isDirectory) {
            return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("entries", JSONArray()).toString()
        }
        val allChildren = dir.listFiles()?.sortedBy { it.name }.orEmpty()
        val truncated = allChildren.size > MAX_INLINE_LIST_DIR_ENTRIES
        val arr = JSONArray()
        for (child in allChildren.take(MAX_INLINE_LIST_DIR_ENTRIES)) {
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
        return JSONObject()
            .put("ok", true)
            .put("totalCount", allChildren.size)
            .put("truncated", truncated)
            .put("entries", arr)
            .toString()
    }

    override fun measurePathBytes(path: String): Long {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        if (rejectIfRootRequiredForPath(resolved) != null) return 0L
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
        val resolved = resolveBypassPath(path)
        if (rejectIfRootRequiredForPath(resolved) != null) return ""
        if (!RevSecurityGuards.isAllowedReadPath(resolved)) return ""
        val f = File(resolved)
        // Cap direct Binder String parcel at 256 KiB; larger files stream via openFileDescriptor in RevDaemonClient.
        if (!f.exists() || !f.isFile || f.length() > MAX_INLINE_TEXT_BYTES) return ""
        return runCatching { f.readText() }.getOrDefault("")
    }

    override fun writeTextFile(path: String, content: String): Boolean {
        enforceCallerAuthorized()
        if (content.length > MAX_INLINE_TEXT_BYTES) return false
        val resolved = resolveBypassPath(path)
        if (rejectIfRootRequiredForPath(resolved) != null) return false
        if (!RevSecurityGuards.isAllowedWritePath(resolved)) return false
        return runCatching {
            val f = File(resolved)
            val parent = f.parentFile?.apply { mkdirs() } ?: return false
            val tmp = File(parent, ".${f.name}.${System.nanoTime()}.tmp")
            try {
                java.io.FileOutputStream(tmp).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                RevPosixFs.atomicReplaceFile(tmp, f)
                RevPosixFs.alignMediaOwnership(f)
                true
            } finally {
                runCatching { if (tmp.exists()) tmp.delete() }
            }
        }.getOrDefault(false)
    }

    override fun mkdirs(path: String): Boolean {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        if (rejectIfRootRequiredForPath(resolved) != null) return false
        if (!RevSecurityGuards.isAllowedWritePath(resolved)) return false
        val f = File(resolved)
        return f.exists() || f.mkdirs()
    }

    override fun deletePath(path: String): Boolean {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        if (rejectIfRootRequiredForPath(resolved) != null) return false
        if (!RevSecurityGuards.isAllowedWritePath(resolved)) return false
        val canonical = runCatching { File(resolved).canonicalPath }.getOrNull() ?: return false
        if (RevSecurityGuards.ALLOWED_WRITE_ROOTS.any { it.trimEnd('/') == canonical }) return false
        return RevPosixFs.deleteRecursivelyNoFollow(File(resolved))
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
    ): String = packDirectoryWithCodec(
        sourceDir, outArchivePath, excludeCache, includeGlobs, excludeGlobs, passphrase, "", callback
    )

    override fun packDirectoryWithCodec(
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        codecSpec: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        val resolvedSrc = resolveBypassPath(sourceDir)
        val resolvedOut = resolveBypassPath(outArchivePath)
        rejectIfRootRequiredForPath(resolvedSrc)?.let { return it }
        rejectIfRootRequiredForPath(resolvedOut)?.let { return it }
        if (!RevSecurityGuards.isAllowedReadPath(resolvedSrc) || !RevSecurityGuards.isAllowedWritePath(resolvedOut)) {
            return errorJson("ERR_PATH_REJECTED", "Source or output path is outside allowed boundaries")
        }
        val src = File(resolvedSrc)
        if (!src.exists() || !src.isDirectory) {
            return errorJson("ERR_NOT_FOUND", "Directory does not exist: $sourceDir")
        }
        return runCatching {
            val outFile = File(resolvedOut)
            val packStartNs = System.nanoTime()
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(src, "", excludeCache, includeGlobs?.toList().orEmpty(), excludeGlobs?.toList().orEmpty())),
                outArchiveFile = outFile,
                passphrase = passphrase,
                zstdLevel = RevArchiveEngine.resolveZstdLevel(codecSpec, 1),
                codec = codecSpec,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "packing", item, done, total) }
                }
            )
            val packMs = (System.nanoTime() - packStartNs) / 1_000_000L
            RevPosixFs.alignMediaOwnership(outFile)
            val timings = JSONObject()
                .put("pack_total", packMs)
                .put("bytes", stats.bytesProcessed)
            if (packMs > 0L && stats.bytesProcessed > 0L) {
                timings.put("mb_s", Math.round(((stats.bytesProcessed.toDouble() / 1_048_576.0) / (packMs.toDouble() / 1000.0)) * 10.0) / 10.0)
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("archiveSize", outFile.length())
                .put("encrypted", stats.encrypted)
                .put("sha256", stats.archiveSha256)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .put("timings", timings)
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
        rejectIfRootRequiredForPath(resolvedArchive)?.let { return it }
        rejectIfRootRequiredForPath(resolvedTarget)?.let { return it }
        if (!RevSecurityGuards.isAllowedReadPath(resolvedArchive) || !RevSecurityGuards.isAllowedWritePath(resolvedTarget)) {
            return errorJson("ERR_PATH_REJECTED", "Archive or target path is outside allowed boundaries")
        }
        return runCatching {
            val unpackStartNs = System.nanoTime()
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
            val unpackMs = (System.nanoTime() - unpackStartNs) / 1_000_000L
            val timings = JSONObject()
                .put("unpack_total", unpackMs)
                .put("bytes", stats.bytesProcessed)
            if (unpackMs > 0L && stats.bytesProcessed > 0L) {
                timings.put("mb_s", Math.round(((stats.bytesProcessed.toDouble() / 1_048_576.0) / (unpackMs.toDouble() / 1000.0)) * 10.0) / 10.0)
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .put("timings", timings)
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
    ): String = backupAppDataTreeWithCodec(
        packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache,
        includeGlobs, excludeGlobs, passphrase, "", callback
    )

    override fun backupAppDataTreeWithCodec(
        packageName: String,
        sourceDataDir: String,
        sourceDeDataDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        codecSpec: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return errorJson("ERR_INVALID_PACKAGE", "Invalid package name: $packageName")
        }
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) {
            return errorJson("ERR_SKIPPED_PACKAGE", "Protected package cannot be archived via daemon: $packageName")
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
            rejectIfRootRequiredForPath(resolvedCe)?.let { return it }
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
            val resolvedDe = resolveBypassPath(sourceDeDataDir)
            rejectIfRootRequiredForPath(resolvedDe)?.let { return it }
            if (!RevSecurityGuards.isAllowedReadPath(resolvedDe)) {
                return errorJson("ERR_PATH_REJECTED", "Disallowed source DE path")
            }
            resolveExistingDir(resolvedDe)?.let { deDir ->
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
            val packStartNs = System.nanoTime()
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = sources,
                outArchiveFile = outFile,
                passphrase = passphrase,
                zstdLevel = RevArchiveEngine.resolveZstdLevel(codecSpec, 1),
                codec = codecSpec,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "packing-data", item, done, total) }
                }
            )
            val packMs = (System.nanoTime() - packStartNs) / 1_000_000L
            RevPosixFs.alignMediaOwnership(outFile)
            val timings = JSONObject()
                .put("pack_total", packMs)
                .put("bytes", stats.bytesProcessed)
            if (packMs > 0L && stats.bytesProcessed > 0L) {
                timings.put("mb_s", Math.round(((stats.bytesProcessed.toDouble() / 1_048_576.0) / (packMs.toDouble() / 1000.0)) * 10.0) / 10.0)
            }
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
                .put("timings", timings)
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
    ): String = restoreAppDataTreeWithChecksum(
        packageName = packageName,
        archivePath = archivePath,
        expectedSha256 = "",
        targetDataDir = targetDataDir,
        targetDeDataDir = targetDeDataDir,
        targetUid = targetUid,
        targetGid = targetGid,
        cacheGid = cacheGid,
        restoreSelinux = restoreSelinux,
        cleanRestore = cleanRestore,
        passphrase = passphrase,
        callback = callback
    )

    override fun restoreAppDataTreeWithChecksum(
        packageName: String,
        archivePath: String,
        expectedSha256: String,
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
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) {
            return errorJson("ERR_SKIPPED_PACKAGE", "Protected package cannot be restored via daemon: $packageName")
        }
        val resolvedArchivePath = resolveBypassPath(archivePath)
        if (!RevSecurityGuards.isAllowedReadPath(resolvedArchivePath)) {
            return errorJson("ERR_PATH_REJECTED", "Disallowed archive path")
        }
        val targets = mutableListOf<RevArchiveEngine.RestoreTarget>()
        if (targetDataDir.isNotBlank()) {
            val resolvedTarget = resolveBypassPath(targetDataDir)
            rejectIfRootRequiredForPath(resolvedTarget)?.let { return it }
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
            val resolvedDeTarget = resolveBypassPath(targetDeDataDir)
            rejectIfRootRequiredForPath(resolvedDeTarget)?.let { return it }
            if (!RevSecurityGuards.isAllowedWritePath(resolvedDeTarget)) {
                return errorJson("ERR_PATH_REJECTED", "Disallowed target DE data path")
            }
            targets.add(
                RevArchiveEngine.RestoreTarget(
                    archivePrefix = "de",
                    targetDir = File(resolvedDeTarget),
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
            val unpackStartNs = System.nanoTime()
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(resolvedArchivePath),
                targets = targets,
                passphrase = passphrase,
                cleanRestore = cleanRestore,
                expectedSha256 = expectedSha256,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "restoring-data", item, done, total) }
                }
            )
            val unpackMs = (System.nanoTime() - unpackStartNs) / 1_000_000L
            val timings = JSONObject()
                .put("unpack_total", unpackMs)
                .put("bytes", stats.bytesProcessed)
            if (unpackMs > 0L && stats.bytesProcessed > 0L) {
                timings.put("mb_s", Math.round(((stats.bytesProcessed.toDouble() / 1_048_576.0) / (unpackMs.toDouble() / 1000.0)) * 10.0) / 10.0)
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("sha256", stats.archiveSha256)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .put("timings", timings)
                .toString()
        }.getOrElse { err ->
            val msg = err.message ?: "App data restore failed"
            val code = when {
                msg.contains("ERR_UID_NOT_FOUND") -> "ERR_UID_NOT_FOUND"
                msg.contains("ERR_VERIFY") || msg.contains("ERR_CHECKSUM_MISMATCH") -> "ERR_VERIFY"
                com.revbackup.core.crypto.RevPasswordKeyring.isWrongPasswordError(err) -> "ERR_WRONG_PASSWORD"
                else -> "ERR_UNPACK"
            }
            errorJson(code, msg)
        }
    }

    override fun installApks(
        packageName: String,
        apkPaths: Array<out String>?,
        installerPackage: String
    ): String = installApksWithOptions(
        packageName = packageName,
        apkPaths = apkPaths,
        installerPackage = installerPackage,
        userId = 0,
        allowDowngrade = false,
        grantRuntimePermissions = false
    )

    override fun installApksWithOptions(
        packageName: String,
        apkPaths: Array<out String>?,
        installerPackage: String,
        userId: Int,
        allowDowngrade: Boolean,
        grantRuntimePermissions: Boolean
    ): String {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return errorJson("ERR_INVALID_PACKAGE", "Invalid package or user: $packageName ($userId)")
        }
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) {
            return errorJson("ERR_SKIPPED_PACKAGE", "Refusing to overwrite protected package $packageName")
        }
        if (apkPaths.isNullOrEmpty()) return errorJson("ERR_NO_APKS", "No APK files supplied")
        val files = apkPaths
            .map { File(resolveBypassPath(it)) }
            .sortedWith(
                compareBy<File> {
                    val n = it.name.lowercase()
                    if (n == "base.apk" || n == "base-master.apk" || n.startsWith("base_")) 0 else 1
                }.thenBy { it.name }
            )
        for (f in files) {
            if (!RevSecurityGuards.isAllowedReadPath(f.absolutePath) || !f.exists() || !f.isFile) {
                return errorJson("ERR_NOT_FOUND", "APK missing or unreadable: ${f.name}")
            }
        }
        return synchronized(apkInstallLock) {
            runCatching {
            // Fast path (Swift Backup v5.1.1 parity): direct in-process IPackageInstaller Binder session
            // with ZERO `pm` subprocess spawns and ZERO subprocess stdin pipes!
            val binderTimings = linkedMapOf<String, Long>()
            val binderRes = RevDaemonSystemOps.withInstallVerifierGuard {
                RevDaemonBinderFastOps.installApksViaBinderFast(
                    packageName = packageName,
                    apkFiles = files,
                    installerPackage = installerPackage,
                    userId = userId,
                    allowDowngrade = allowDowngrade,
                    grantRuntimePermissions = grantRuntimePermissions,
                    timingsOut = binderTimings
                )
            }
            if (binderRes != null) {
                val (ok, msg) = binderRes
                if (ok) {
                    val tJson = JSONObject()
                    binderTimings.forEach { (k, v) -> tJson.put(k, v) }
                    val wb = binderTimings["bytes"] ?: 0L
                    val wm = binderTimings["session_write"] ?: 0L
                    if (wb > 0L && wm > 0L) {
                        tJson.put("mb_s", Math.round(((wb.toDouble() / 1_048_576.0) / (wm.toDouble() / 1000.0)) * 10.0) / 10.0)
                    }
                    return JSONObject()
                        .put("ok", true)
                        .put("message", "Installed $packageName silently ($modeLabel-binder, user $userId)")
                        .put("timings", tJson)
                        .toString()
                }
                val pkgState = RevDaemonSystemOps.queryPackageState(packageName, userId)
                if (pkgState.optBoolean("hidden", false) && !pkgState.optBoolean("installed", false)) {
                    val existRes = RevDaemonSystemOps.installExistingForUser(packageName, userId)
                    if (existRes.optBoolean("ok", false)) {
                        return JSONObject()
                            .put("ok", true)
                            .put("message", "Restored existing package $packageName for user $userId ($modeLabel)")
                            .toString()
                    }
                }
                return errorJson("ERR_INSTALL_COMMIT", msg.ifBlank { "PackageInstaller commit failed" })
            }

            // Fallback path: prefer native C++ `cmd package` (~15ms) over shell-script `pm` (~350ms)
            val totalSize = files.sumOf { it.length() }
            fun buildCreateCmd(useNativeCmd: Boolean, includeModernFlags: Boolean): List<String> = buildList {
                if (useNativeCmd) {
                    add("cmd")
                    add("package")
                } else {
                    add("pm")
                }
                add("install-create")
                add("-r")
                add("-t")
                if (allowDowngrade) add("-d")
                if (grantRuntimePermissions) add("-g")
                if (includeModernFlags && android.os.Build.VERSION.SDK_INT >= 34) {
                    add("--bypass-low-target-sdk-block")
                }
                add("--user")
                add(userId.toString())
                add("-S")
                add(totalSize.toString())
                if (installerPackage.isNotBlank() && RevSecurityGuards.isValidPackageName(installerPackage)) {
                    add("-i")
                    add(installerPackage)
                    if (includeModernFlags && installerPackage == "com.android.vending") {
                        if (android.os.Build.VERSION.SDK_INT >= 31) {
                            add("--install-reason")
                            add("4") // INSTALL_REASON_USER (matching Swift InstallerSourceProxy)
                        }
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            add("--package-source")
                            add("2") // PACKAGE_SOURCE_STORE
                        }
                    }
                }
            }

            val shellCreateStartNs = System.nanoTime()
            var useNativeCmd = true
            var (createCode, createOut) = RevDaemonSystemOps.runFixedProcess(buildCreateCmd(true, true), 30)
            var sessionId = Regex("\\[(\\d+)]").find(createOut)?.groupValues?.get(1)
            if (sessionId == null && android.os.Build.VERSION.SDK_INT >= 31) {
                val retry = RevDaemonSystemOps.runFixedProcess(buildCreateCmd(true, false), 30)
                createCode = retry.first
                createOut = retry.second
                sessionId = Regex("\\[(\\d+)]").find(createOut)?.groupValues?.get(1)
            }
            if (sessionId == null) {
                useNativeCmd = false
                val retryPm = RevDaemonSystemOps.runFixedProcess(buildCreateCmd(false, false), 30)
                createCode = retryPm.first
                createOut = retryPm.second
                sessionId = Regex("\\[(\\d+)]").find(createOut)?.groupValues?.get(1)
            }
            if (sessionId == null) {
                return errorJson("ERR_INSTALL_CREATE", "install-create failed ($createCode): $createOut")
            }
            val shellCreateMs = (System.nanoTime() - shellCreateStartNs) / 1_000_000L
            val shellWriteStartNs = System.nanoTime()

            val toolPrefix = if (useNativeCmd) listOf("cmd", "package") else listOf("pm")
            for ((idx, apk) in files.withIndex()) {
                val writeCmd = toolPrefix + listOf(
                    "install-write", "-S", apk.length().toString(),
                    sessionId, "${idx}_${apk.name}", "-"
                )
                val writeProc = ProcessBuilder(writeCmd).redirectErrorStream(true).start()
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
                    RevDaemonSystemOps.runFixedProcess(toolPrefix + listOf("install-abandon", sessionId), 10)
                    val detail = when {
                        !finished -> "Timed out after 120s"
                        streamErr != null -> streamErr.message ?: "Stream write error"
                        else -> writeOut
                    }
                    return errorJson("ERR_INSTALL_WRITE", "install-write failed for ${apk.name}: $detail")
                }
            }
            val shellWriteMs = (System.nanoTime() - shellWriteStartNs) / 1_000_000L
            val shellCommitStartNs = System.nanoTime()

            val (commitCode, commitOut) = RevDaemonSystemOps.withInstallVerifierGuard {
                RevDaemonSystemOps.runFixedProcess(toolPrefix + listOf("install-commit", sessionId), 180)
            }
            val shellCommitMs = (System.nanoTime() - shellCommitStartNs) / 1_000_000L
            val shellTimings = JSONObject()
                .put("session_create", shellCreateMs)
                .put("session_write", shellWriteMs)
                .put("session_commit", shellCommitMs)
                .put("bytes", totalSize)
            if (commitCode == 0 && commitOut.contains("Success", ignoreCase = true)) {
                JSONObject()
                    .put("ok", true)
                    .put("message", "Installed $packageName silently ($modeLabel, user $userId)")
                    .put("timings", shellTimings)
                    .toString()
            } else {
                val pkgState = RevDaemonSystemOps.queryPackageState(packageName, userId)
                if (pkgState.optBoolean("hidden", false) && !pkgState.optBoolean("installed", false)) {
                    val existRes = RevDaemonSystemOps.installExistingForUser(packageName, userId)
                    if (existRes.optBoolean("ok", false)) {
                        return JSONObject()
                            .put("ok", true)
                            .put("message", "Restored existing package $packageName for user $userId ($modeLabel)")
                            .toString()
                    }
                }
                errorJson("ERR_INSTALL_COMMIT", commitOut.ifBlank { "install-commit failed (code $commitCode)" })
            }
        }.getOrElse { err ->
            errorJson("ERR_INSTALL", err.message ?: "Silent install failed")
        }
        }
    }

    override fun uninstallPackageKeepData(packageName: String, userId: Int): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return -1
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) return -1
        val (code, out) = RevDaemonSystemOps.runFixedProcess(
            listOf("pm", "uninstall", "-k", "--user", userId.toString(), packageName),
            45
        )
        return if (code == 0 && out.contains("Success", ignoreCase = true)) 0 else (if (code != 0) code else -1)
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

    override fun grantPermission(packageName: String, permission: String): Int =
        grantPermissionForUser(packageName, permission, 0)

    override fun grantPermissionForUser(packageName: String, permission: String, userId: Int): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return -1
        if (!permission.matches(Regex("^[A-Za-z0-9_.]+$"))) return -1
        if (RevDaemonBinderFastOps.grantRuntimePermissionFast(packageName, permission, userId)) return 0
        val cmd = if (userId > 0) {
            listOf("pm", "grant", "--user", userId.toString(), packageName, permission)
        } else {
            listOf("pm", "grant", packageName, permission)
        }
        return RevDaemonSystemOps.runFixedProcess(cmd, 8).first
    }

    override fun revokePermission(packageName: String, permission: String): Int =
        revokePermissionForUser(packageName, permission, 0)

    override fun revokePermissionForUser(packageName: String, permission: String, userId: Int): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return -1
        if (!permission.matches(Regex("^[A-Za-z0-9_.]+$"))) return -1
        if (RevDaemonBinderFastOps.revokeRuntimePermissionFast(packageName, permission, userId)) return 0
        val cmd = if (userId > 0) {
            listOf("pm", "revoke", "--user", userId.toString(), packageName, permission)
        } else {
            listOf("pm", "revoke", packageName, permission)
        }
        return RevDaemonSystemOps.runFixedProcess(cmd, 8).first
    }

    override fun setAppOp(packageName: String, op: String, mode: String): Int =
        setAppOpForUser(packageName, op, mode, 0, false)

    override fun setAppOpForUser(packageName: String, op: String, mode: String, userId: Int, uidMode: Boolean): Int {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return -1
        if (!op.matches(Regex("^[A-Za-z0-9_:]+$"))) return -1
        if (mode !in setOf("allow", "ignore", "deny", "default", "foreground")) return -1
        if (RevDaemonBinderFastOps.setAppOpModeFast(packageName, op, mode, userId, uidModeOnly = uidMode)) return 0
        val cmd = buildList {
            add("appops")
            add("set")
            add("--user")
            add(userId.toString())
            if (uidMode) add("--uid")
            add(packageName)
            add(op)
            add(mode)
        }
        return RevDaemonSystemOps.runFixedProcess(cmd, 8).first
    }

    override fun getAppOps(packageName: String): String = getAppOpsForUser(packageName, 0)

    override fun getAppOpsForUser(packageName: String, userId: Int): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.getAppOpsForUser(packageName, userId).toString()
    }

    override fun listUsers(): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.listUsers().toString()
    }

    override fun readPackageSsaid(packageName: String, userId: Int): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "Reading SSAID requires root access (uid 0)")
        return RevDaemonSystemOps.readPackageSsaid(packageName, userId).toString()
    }

    override fun writePackageSsaid(packageName: String, userId: Int, ssaidHex: String): Boolean {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return false
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) return false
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

    override fun setUidNetpolicyMask(uid: Int, policyMask: Int): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setUidNetpolicyMask(uid, policyMask)
    }

    override fun setPackageEnabledState(packageName: String, userId: Int, enabledState: Int): Boolean {
        enforceCallerAuthorized()
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) return false
        return RevDaemonSystemOps.setPackageEnabledState(packageName, userId, enabledState)
    }

    override fun restoreVerifierGuardIfNeeded(): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.restoreVerifierGuardIfNeeded()
    }

    override fun beginBatchVerifierGuard(): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.beginBatchVerifierGuard()
    }

    override fun endBatchVerifierGuard(): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.endBatchVerifierGuard()
    }

    override fun applyPermissionsAndAppOpsBatch(
        packageName: String,
        userId: Int,
        grantPerms: Array<out String>?,
        revokePerms: Array<out String>?,
        pkgOps: Array<out String>?,
        uidOps: Array<out String>?
    ): String {
        enforceCallerAuthorized()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return errorJson("ERR_INVALID_PACKAGE", "Invalid package or user: $packageName ($userId)")
        }
        val permRegex = Regex("^[A-Za-z0-9_.]+$")
        val opRegex = Regex("^[A-Za-z0-9_:]+$")
        val allowedModes = setOf("allow", "ignore", "deny", "default", "foreground")

        var grantedCount = 0
        var revokedCount = 0
        var opsApplied = 0
        val failures = JSONArray()

        // Android 13+ Enhanced Confirmation Mode parity (Swift it7.java):
        // Lift ACCESS_RESTRICTED_SETTINGS before granting SMS/CallLog runtime permissions.
        val restrictedPerms = setOf(
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.RECEIVE_SMS",
            "android.permission.RECEIVE_MMS",
            "android.permission.RECEIVE_WAP_PUSH",
            "android.permission.READ_CALL_LOG",
            "android.permission.WRITE_CALL_LOG",
            "android.permission.PROCESS_OUTGOING_CALLS"
        )
        if (android.os.Build.VERSION.SDK_INT >= 33 && grantPerms.orEmpty().any { it in restrictedPerms }) {
            val ecmOk = RevDaemonBinderFastOps.setAppOpModeFast(packageName, "ACCESS_RESTRICTED_SETTINGS", "allow", userId)
            if (!ecmOk) {
                RevDaemonSystemOps.runFixedProcess(
                    listOf("appops", "set", "--user", userId.toString(), packageName, "ACCESS_RESTRICTED_SETTINGS", "allow"),
                    6
                )
            }
        }

        for (perm in grantPerms.orEmpty()) {
            if (!permRegex.matches(perm)) {
                failures.put("grant $perm")
                continue
            }
            val ok = RevDaemonBinderFastOps.grantRuntimePermissionFast(packageName, perm, userId) || run {
                val cmd = if (userId > 0) listOf("pm", "grant", "--user", userId.toString(), packageName, perm)
                else listOf("pm", "grant", packageName, perm)
                RevDaemonSystemOps.runFixedProcess(cmd, 8).first == 0
            }
            if (ok) grantedCount++ else failures.put("grant $perm")
        }

        for (perm in revokePerms.orEmpty()) {
            if (!permRegex.matches(perm)) {
                failures.put("revoke $perm")
                continue
            }
            val ok = RevDaemonBinderFastOps.revokeRuntimePermissionFast(packageName, perm, userId) || run {
                val cmd = if (userId > 0) listOf("pm", "revoke", "--user", userId.toString(), packageName, perm)
                else listOf("pm", "revoke", packageName, perm)
                RevDaemonSystemOps.runFixedProcess(cmd, 8).first == 0
            }
            if (ok) revokedCount++ else failures.put("revoke $perm")
        }

        val hasAnyOps = !pkgOps.isNullOrEmpty() || !uidOps.isNullOrEmpty()
        val cachedUid = if (hasAnyOps) RevDaemonBinderFastOps.resolvePackageUidFast(packageName, userId) else -1

        fun applyEncodedOp(encoded: String, uidMode: Boolean) {
            val eq = encoded.indexOf('=')
            if (eq <= 0 || eq >= encoded.length - 1) return
            val op = encoded.substring(0, eq).trim()
            val mode = encoded.substring(eq + 1).trim()
            if (!opRegex.matches(op) || mode !in allowedModes) {
                if (!uidMode) failures.put("appop $op=$mode")
                return
            }
            val fastOk = if (cachedUid > 0) {
                RevDaemonBinderFastOps.setAppOpModeWithUidFast(packageName, cachedUid, op, mode, uidModeOnly = uidMode)
            } else {
                RevDaemonBinderFastOps.setAppOpModeFast(packageName, op, mode, userId, uidModeOnly = uidMode)
            }
            val ok = fastOk || run {
                val cmd = buildList {
                    add("appops")
                    add("set")
                    add("--user")
                    add(userId.toString())
                    if (uidMode) add("--uid")
                    add(packageName)
                    add(op)
                    add(mode)
                }
                RevDaemonSystemOps.runFixedProcess(cmd, 8).first == 0
            }
            if (ok) {
                opsApplied++
            } else if (!uidMode) {
                failures.put("appop $op=$mode")
            }
        }

        for (enc in pkgOps.orEmpty()) applyEncodedOp(enc, uidMode = false)
        for (enc in uidOps.orEmpty()) applyEncodedOp(enc, uidMode = true)

        return JSONObject()
            .put("ok", true)
            .put("granted", grantedCount)
            .put("revoked", revokedCount)
            .put("opsApplied", opsApplied)
            .put("failures", failures)
            .toString()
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
        val res = RevDaemonSystemOps.listSystemSettings(namespace)
        val out = res.optString("output", "")
        if (out.length > MAX_INLINE_BINDER_JSON_CHARS) {
            res.put("output", out.substring(0, MAX_INLINE_BINDER_JSON_CHARS))
            res.put("truncated", true)
        }
        return res.toString()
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
        if (!isActualRootUid() && category != "wifi") {
            return errorJson("ERR_ROOT_REQUIRED", "Backing up $category system data requires root access (uid 0)")
        }
        val resolvedOut = resolveBypassPath(outArchivePath)
        val res = RevDaemonSystemOps.backupSystemPhoneData(category, resolvedOut, passphrase, callback)
        if (isActualRootUid()) {
            RevPosixFs.alignMediaOwnership(File(resolvedOut))
        }
        return res.toString()
    }

    override fun restoreSystemPhoneData(
        category: String,
        archivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        if (!isActualRootUid() && category != "wifi") {
            return errorJson("ERR_ROOT_REQUIRED", "Restoring $category system data requires root access (uid 0)")
        }
        val resolvedIn = resolveBypassPath(archivePath)
        return RevDaemonSystemOps.restoreSystemPhoneData(category, resolvedIn, passphrase, callback).toString()
    }

    override fun listSysMountEntries(): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "SysMount requires root access (uid 0)")
        return RevDaemonSystemOps.listSysMountEntries().toString()
    }

    override fun mountSystemApp(
        packageName: String,
        apkPath: String,
        splitPaths: Array<out String>?,
        privApp: Boolean
    ): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "SysMount requires root access (uid 0)")
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) {
            return errorJson("ERR_SKIPPED_PACKAGE", "Refusing to system-mount protected package $packageName")
        }
        return RevDaemonSystemOps.mountSystemApp(
            packageName, apkPath, splitPaths?.toList().orEmpty(), privApp
        ).toString()
    }

    override fun unmountSystemApp(packageName: String): Boolean {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return false
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName, modeLabel)) return false
        return RevDaemonSystemOps.unmountSystemApp(packageName)
    }

    override fun runSysMountMaintenance(): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "SysMount requires root access (uid 0)")
        return RevDaemonSystemOps.runSysMountMaintenance().toString()
    }

    override fun runRclone(configPath: String, args: Array<out String>?, timeoutSec: Int): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return JSONObject().put("exitCode", -1).put("output", "ERR_ROOT_REQUIRED: rclone daemon execution requires root").toString()
        return RevDaemonSystemOps.runRclone(configPath, args?.toList().orEmpty(), timeoutSec).toString()
    }


    override fun backupAdbSubtree(
        adbSourcePath: String,
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "/data/adb backup requires root access (uid 0)")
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
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "/data/adb restore requires root access (uid 0)")
        val resolvedIn = resolveBypassPath(archivePath)
        return RevDaemonSystemOps.restoreAdbSubtree(resolvedIn, adbTargetPath, passphrase, callback).toString()
    }

    override fun readNotificationPolicyXml(): String {
        enforceCallerAuthorized()
        val xml = RevDaemonSystemOps.readNotificationPolicyXml()
        // Guard against Binder 1 MiB transaction limit; per-package callers should use readNotificationPolicyPackage.
        return if (xml.length <= MAX_INLINE_BINDER_JSON_CHARS) xml else ""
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

    override fun openFileDescriptor(path: String, mode: String): ParcelFileDescriptor? {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(path)
        if (rejectIfRootRequiredForPath(resolved) != null) return null
        val cleanMode = mode.trim().lowercase()
        val pfdMode = when (cleanMode) {
            "r" -> {
                if (!RevSecurityGuards.isAllowedReadPath(resolved)) return null
                ParcelFileDescriptor.MODE_READ_ONLY
            }
            "w", "wt" -> {
                if (!RevSecurityGuards.isAllowedWritePath(resolved)) return null
                File(resolved).parentFile?.mkdirs()
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE
            }
            "wa" -> {
                if (!RevSecurityGuards.isAllowedWritePath(resolved)) return null
                File(resolved).parentFile?.mkdirs()
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_APPEND
            }
            "rw" -> {
                if (!RevSecurityGuards.isAllowedReadPath(resolved) || !RevSecurityGuards.isAllowedWritePath(resolved)) {
                    return null
                }
                File(resolved).parentFile?.mkdirs()
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
            }
            else -> return null
        }
        return runCatching { ParcelFileDescriptor.open(File(resolved), pfdMode) }.getOrNull()
    }

    override fun packArchiveToFd(
        requestJson: String,
        outFd: ParcelFileDescriptor?,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        if (outFd == null) return errorJson("ERR_INVALID_FD", "Missing output ParcelFileDescriptor")
        return try {
            val req = JSONObject(requestJson)
            if (req.optString("format") == "sba1" && com.revbackup.core.sba.RevNativeBridge.isAvailable) {
                val rootsArr = req.optJSONArray("roots") ?: JSONArray()
                val dirs = ArrayList<String>(rootsArr.length())
                val names = ArrayList<String>(rootsArr.length())
                for (i in 0 until rootsArr.length()) {
                    val o = rootsArr.getJSONObject(i)
                    val resolved = resolveBypassPath(o.getString("dir"))
                    rejectIfRootRequiredForPath(resolved)?.let { return it }
                    if (!RevSecurityGuards.isAllowedReadPath(resolved)) {
                        return errorJson("ERR_PATH_REJECTED", "Source path outside allowed read boundaries")
                    }
                    dirs.add(resolved)
                    names.add(o.getString("entry"))
                }
                val handle = com.revbackup.core.sba.RevNativeBridge.nativeCreateProgressHandle()
                val startNs = System.nanoTime()
                try {
                    val worker = Thread {
                        com.revbackup.core.sba.RevNativeBridge.nativePackTreeToFd(
                            outFd = outFd.fd,
                            sourceDirs = dirs.toTypedArray(),
                            entryNames = names.toTypedArray(),
                            excludeCache = req.optBoolean("excludeCache", true),
                            zstdLevel = req.optInt("zstdLevel", 1),
                            encMethod = req.optInt("encMethod", 0),
                            passphrase = req.optString("passphrase", "").ifEmpty { null },
                            argon2Iters = req.optInt("argon2Iters", 3),
                            argon2MemKib = req.optInt("argon2MemKib", 16384),
                            argon2Par = req.optInt("argon2Par", 1),
                            chunkSize = req.optInt("chunkSize", 1024 * 1024),
                            archiveMetaJson = req.optString("archiveMetaJson", "{}"),
                            progressHandle = handle
                        )
                    }.apply { start() }
                    var sleepMs = 20L
                    while (true) {
                        val snap = com.revbackup.core.sba.RevNativeBridge.readProgress(handle)
                        try {
                            callback?.onProgress(50, "packing-sba-native", "", snap.bytesProcessed, snap.entriesProcessed)
                        } catch (_: android.os.DeadObjectException) {
                            com.revbackup.core.sba.RevNativeBridge.nativeCancelProgress(handle)
                        } catch (_: Throwable) {
                        }
                        if (snap.done) break
                        Thread.sleep(sleepMs)
                        sleepMs = (sleepMs * 2L).coerceAtMost(250L)
                    }
                    worker.join()
                    val snap = com.revbackup.core.sba.RevNativeBridge.readProgress(handle)
                    val errMsg = com.revbackup.core.sba.RevNativeBridge.nativeReadProgressError(handle)
                    if (snap.errorCode != 0) {
                        val code = if (snap.errorCode == -125) "ERR_CANCELLED" else "ERR_SBA_PACK"
                        return errorJson(code, errMsg.ifBlank { "Native SBA pack failed: ${snap.errorCode}" })
                    }
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    return JSONObject()
                        .put("ok", true)
                        .put("native", true)
                        .put("entries", snap.entriesProcessed)
                        .put("bytes", snap.bytesProcessed)
                        .put("empty", snap.entriesProcessed == 0L)
                        .put("warnings", snap.warnings)
                        .put("durationMs", elapsedMs)
                        .toString()
                } finally {
                    com.revbackup.core.sba.RevNativeBridge.nativeDestroyProgressHandle(handle)
                }
            }
            val passphrase = req.optString("passphrase", "")
            val codecSpec = req.optString("codec", "")
            val zstdLevel = req.optInt("zstdLevel", RevArchiveEngine.resolveZstdLevel(codecSpec, 1))
            val fileHint = req.optString("archiveFileNameHint", "data.tar.zst")
            val srcArray = req.optJSONArray("sources") ?: JSONArray()
            val sources = mutableListOf<RevArchiveEngine.TreeSource>()
            for (i in 0 until srcArray.length()) {
                val item = srcArray.getJSONObject(i)
                val resolvedRoot = resolveBypassPath(item.getString("rootDir"))
                rejectIfRootRequiredForPath(resolvedRoot)?.let { return it }
                if (!RevSecurityGuards.isAllowedReadPath(resolvedRoot)) {
                    return errorJson("ERR_PATH_REJECTED", "Source path outside allowed read boundaries")
                }
                val dir = File(resolvedRoot)
                if (!dir.exists() || !dir.isDirectory) continue
                val incArr = item.optJSONArray("includeGlobs")
                val excArr = item.optJSONArray("excludeGlobs")
                val inc = buildList {
                    if (incArr != null) for (j in 0 until incArr.length()) add(incArr.getString(j))
                }
                val exc = buildList {
                    if (excArr != null) for (j in 0 until excArr.length()) add(excArr.getString(j))
                }
                val isAppData = item.optBoolean(
                    "isAppData",
                    resolvedRoot.startsWith("/data/user/") ||
                        resolvedRoot.startsWith("/data/user_de/") ||
                        resolvedRoot.startsWith("/data/data/")
                )
                sources.add(
                    RevArchiveEngine.TreeSource(
                        rootDir = dir,
                        archivePrefix = item.optString("archivePrefix", ""),
                        excludeCache = item.optBoolean("excludeCache", true),
                        includeGlobs = inc,
                        excludeGlobs = exc,
                        isAppData = isAppData
                    )
                )
            }
            if (sources.isEmpty()) {
                return JSONObject().put("ok", false).put("empty", true).put("code", "ERR_NOT_FOUND").toString()
            }
            val stats = ParcelFileDescriptor.AutoCloseOutputStream(outFd).use { rawOut ->
                RevArchiveEngine.packTreesToStream(
                    sources = sources,
                    rawOutputStream = rawOut,
                    archiveFileNameHint = fileHint,
                    passphrase = passphrase,
                    zstdLevel = zstdLevel,
                    codec = codecSpec,
                    onProgress = { pct, item, done, total ->
                        runCatching { callback?.onProgress(pct, "packing-fd", item, done, total) }
                    }
                )
            }
            JSONObject()
                .put("ok", true)
                .put("empty", stats.entriesProcessed == 0)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("encrypted", stats.encrypted)
                .put("sha256", stats.archiveSha256)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .toString()
        } catch (err: Throwable) {
            errorJson("ERR_PACK_FD", err.message ?: "FD archive pack failed")
        } finally {
            runCatching { outFd.close() }
        }
    }

    override fun unpackArchiveFromFd(
        inFd: ParcelFileDescriptor?,
        requestJson: String,
        callback: IRevProgressCallback?
    ): String {
        enforceCallerAuthorized()
        if (inFd == null) return errorJson("ERR_INVALID_FD", "Missing input ParcelFileDescriptor")
        return try {
            val req = JSONObject(requestJson)
            if (req.optString("format") == "sba1" && com.revbackup.core.sba.RevNativeBridge.isAvailable) {
                val rootsArr = req.optJSONArray("roots") ?: JSONArray()
                val names = ArrayList<String>(rootsArr.length())
                val dirs = ArrayList<String>(rootsArr.length())
                for (i in 0 until rootsArr.length()) {
                    val o = rootsArr.getJSONObject(i)
                    val resolved = resolveBypassPath(o.getString("dir"))
                    rejectIfRootRequiredForPath(resolved)?.let { return it }
                    if (!RevSecurityGuards.isAllowedWritePath(resolved)) {
                        return errorJson("ERR_PATH_REJECTED", "Target path outside allowed write boundaries")
                    }
                    names.add(o.getString("entry"))
                    dirs.add(resolved)
                }
                val handle = com.revbackup.core.sba.RevNativeBridge.nativeCreateProgressHandle()
                val startNs = System.nanoTime()
                try {
                    val worker = Thread {
                        com.revbackup.core.sba.RevNativeBridge.nativeUnpackFdToTree(
                            inFd = inFd.fd,
                            entryNames = names.toTypedArray(),
                            targetDirs = dirs.toTypedArray(),
                            passphrase = req.optString("passphrase", "").ifEmpty { null },
                            targetUid = req.optInt("targetUid", -1),
                            targetGid = req.optInt("targetGid", -1),
                            cacheGid = req.optInt("cacheGid", -1),
                            restoreSelinux = req.optBoolean("restoreSelinux", true),
                            progressHandle = handle
                        )
                    }.apply { start() }
                    var sleepMs = 20L
                    while (true) {
                        val snap = com.revbackup.core.sba.RevNativeBridge.readProgress(handle)
                        try {
                            callback?.onProgress(50, "unpacking-sba-native", "", snap.bytesProcessed, snap.entriesProcessed)
                        } catch (_: android.os.DeadObjectException) {
                            com.revbackup.core.sba.RevNativeBridge.nativeCancelProgress(handle)
                        } catch (_: Throwable) {
                        }
                        if (snap.done) break
                        Thread.sleep(sleepMs)
                        sleepMs = (sleepMs * 2L).coerceAtMost(250L)
                    }
                    worker.join()
                    val snap = com.revbackup.core.sba.RevNativeBridge.readProgress(handle)
                    val errMsg = com.revbackup.core.sba.RevNativeBridge.nativeReadProgressError(handle)
                    if (snap.errorCode != 0) {
                        val isWrongPwd = snap.errorCode == -13 ||
                            errMsg.contains("Wrong password", ignoreCase = true) ||
                            errMsg.contains("authentication failed", ignoreCase = true)
                        val code = when {
                            isWrongPwd -> "ERR_WRONG_PASSWORD"
                            snap.errorCode == -125 -> "ERR_CANCELLED"
                            else -> "ERR_SBA_UNPACK"
                        }
                        val msgOut = if (isWrongPwd && !errMsg.contains("ERR_WRONG_PASSWORD")) {
                            "ERR_WRONG_PASSWORD: ${errMsg.ifBlank { "Wrong password" }}"
                        } else {
                            errMsg.ifBlank { "Native SBA unpack failed: ${snap.errorCode}" }
                        }
                        return errorJson(code, msgOut)
                    }
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    return JSONObject()
                        .put("ok", true)
                        .put("native", true)
                        .put("entries", snap.entriesProcessed)
                        .put("bytes", snap.bytesProcessed)
                        .put("warnings", snap.warnings)
                        .put("durationMs", elapsedMs)
                        .toString()
                } finally {
                    com.revbackup.core.sba.RevNativeBridge.nativeDestroyProgressHandle(handle)
                }
            }
            val passphrase = req.optString("passphrase", "")
            val cleanRestore = req.optBoolean("cleanRestore", false)
            val skipExisting = req.optBoolean("skipExisting", false)
            val dstArray = req.optJSONArray("targets") ?: JSONArray()
            val targets = mutableListOf<RevArchiveEngine.RestoreTarget>()
            for (i in 0 until dstArray.length()) {
                val item = dstArray.getJSONObject(i)
                val resolvedTarget = resolveBypassPath(item.getString("targetDir"))
                rejectIfRootRequiredForPath(resolvedTarget)?.let { return it }
                if (!RevSecurityGuards.isAllowedWritePath(resolvedTarget)) {
                    return errorJson("ERR_PATH_REJECTED", "Target path outside allowed write boundaries")
                }
                val isPrivate = resolvedTarget.startsWith("/data/user/") ||
                    resolvedTarget.startsWith("/data/user_de/") ||
                    resolvedTarget.startsWith("/data/data/")
                targets.add(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = item.optString("archivePrefix", ""),
                        targetDir = File(resolvedTarget),
                        targetUid = item.optInt("targetUid", -1),
                        targetGid = item.optInt("targetGid", -1),
                        cacheGid = item.optInt("cacheGid", -1),
                        restoreSelinux = item.optBoolean("restoreSelinux", isPrivate),
                        requireExplicitOwnership = item.optBoolean("requireExplicitOwnership", isPrivate)
                    )
                )
            }
            if (targets.isEmpty()) {
                return errorJson("ERR_INVALID_TARGET", "No restore targets specified")
            }
            val stats = ParcelFileDescriptor.AutoCloseInputStream(inFd).use { rawIn ->
                RevArchiveEngine.unpackStreamToTargets(
                    rawInputStream = rawIn,
                    targets = targets,
                    passphrase = passphrase,
                    cleanRestore = cleanRestore,
                    skipExisting = skipExisting,
                    onProgress = { pct, item, done, total ->
                        runCatching { callback?.onProgress(pct, "unpacking-fd", item, done, total) }
                    }
                )
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
                .toString()
        } catch (err: Throwable) {
            val msg = err.message ?: "FD archive unpack failed"
            val code = when {
                msg.contains("ERR_UID_NOT_FOUND") -> "ERR_UID_NOT_FOUND"
                msg.contains("ERR_WRONG_PASSWORD") -> "ERR_WRONG_PASSWORD"
                else -> "ERR_UNPACK_FD"
            }
            errorJson(code, msg)
        } finally {
            runCatching { inFd.close() }
        }
    }

    override fun listArchiveEntriesPage(
        archivePath: String,
        passphrase: String,
        offset: Int,
        limit: Int
    ): String {
        enforceCallerAuthorized()
        val resolved = resolveBypassPath(archivePath)
        if (!RevSecurityGuards.isAllowedReadPath(resolved)) {
            return errorJson("ERR_PATH_REJECTED", "Archive path outside allowed read boundaries")
        }
        val file = File(resolved)
        if (!file.exists() || !file.isFile) {
            return errorJson("ERR_NOT_FOUND", "Archive not found: $archivePath")
        }
        return runCatching {
            val page = RevArchiveEngine.listArchiveEntriesPage(
                archiveFile = file,
                passphrase = passphrase,
                offset = offset,
                limit = limit.coerceIn(1, 1000)
            )
            val arr = JSONArray()
            for (e in page.entries) {
                arr.put(
                    JSONObject()
                        .put("path", e.path)
                        .put("size", e.sizeBytes)
                        .put("isDir", e.isDir)
                        .put("isSymlink", e.isSymlink)
                )
            }
            JSONObject()
                .put("ok", true)
                .put("totalCount", page.totalCount)
                .put("offset", page.offset)
                .put("limit", page.limit)
                .put("hasMore", page.hasMore)
                .put("entries", arr)
                .toString()
        }.getOrElse { err ->
            val msg = err.message ?: "Archive listing failed"
            val code = if (msg.contains("ERR_WRONG_PASSWORD") || err is javax.crypto.AEADBadTagException) {
                "ERR_WRONG_PASSWORD"
            } else {
                "ERR_LIST_ARCHIVE"
            }
            errorJson(code, msg)
        }
    }

    override fun ensureSmsPermissionAllowlisted(packageName: String, userId: Int): Boolean {
        enforceCallerAuthorized()
        return RevDaemonBinderFastOps.ensureSmsPermissionAllowlisted(packageName, userId)
    }

    override fun inspectInstallVerifierState(): String {
        enforceCallerAuthorized()
        return RevDaemonBinderFastOps.inspectInstallVerifierState().toString()
    }

    override fun readNotificationPolicyPackage(packageName: String): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.readNotificationPolicyPackage(packageName)
    }

    override fun backupArtProfiles(
        packageName: String,
        userId: Int,
        outArchivePath: String,
        passphrase: String
    ): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "ART profile backup requires root access (uid 0)")
        val resolvedOut = resolveBypassPath(outArchivePath)
        val res = RevDaemonSystemOps.backupArtProfiles(packageName, userId, resolvedOut, passphrase)
        RevPosixFs.alignMediaOwnership(File(resolvedOut))
        return res.toString()
    }

    override fun restoreArtProfiles(
        packageName: String,
        userId: Int,
        targetUid: Int,
        archivePath: String,
        passphrase: String
    ): String = restoreArtProfilesWithChecksum(
        packageName = packageName,
        userId = userId,
        targetUid = targetUid,
        archivePath = archivePath,
        expectedSha256 = "",
        passphrase = passphrase
    )

    override fun restoreArtProfilesWithChecksum(
        packageName: String,
        userId: Int,
        targetUid: Int,
        archivePath: String,
        expectedSha256: String,
        passphrase: String
    ): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) return errorJson("ERR_ROOT_REQUIRED", "ART profile restore requires root access (uid 0)")
        val resolvedIn = resolveBypassPath(archivePath)
        return RevDaemonSystemOps.restoreArtProfiles(
            packageName = packageName,
            userId = userId,
            targetUid = targetUid,
            archivePath = resolvedIn,
            passphrase = passphrase,
            expectedSha256 = expectedSha256
        ).toString()
    }

    override fun setDefaultSmsRoleHolder(packageName: String, userId: Int): Boolean {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.setDefaultSmsRoleHolder(packageName, userId)
    }

    override fun readPrivilegedWifiNetworks(): String {
        enforceCallerAuthorized()
        return RevDaemonSystemOps.readPrivilegedWifiNetworks().toString()
    }

    override fun exportSystemWallpapersToDir(userId: Int, destDir: String): String {
        enforceCallerAuthorized()
        if (!isActualRootUid()) {
            return errorJson("ERR_ROOT_REQUIRED", "Reading /data/system/users wallpapers requires root access (uid 0)")
        }
        val resolvedDest = resolveBypassPath(destDir)
        if (!RevSecurityGuards.isAllowedWritePath(resolvedDest)) {
            return errorJson("ERR_PATH_REJECTED", "Invalid wallpaper export directory")
        }
        val callerAppUid = resolveRevBackupUidFromPackagesList().let { base ->
            if (base > 0) userId.coerceAtLeast(0) * 100_000 + base else -1
        }
        return RevDaemonSystemOps.exportSystemWallpapersToDir(userId, resolvedDest, callerAppUid).toString()
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    companion object {
        private const val MAX_INLINE_TEXT_BYTES = 256 * 1024L
        private const val MAX_INLINE_LIST_DIR_ENTRIES = 2_500
        private const val MAX_INLINE_BINDER_JSON_CHARS = 384 * 1024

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
