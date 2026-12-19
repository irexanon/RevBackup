package com.revbackup.core.archive

import com.revbackup.core.security.RevSecurityGuards
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

import java.io.IOException
import java.util.UUID

/**
 * Native Kotlin 1:1 incremental delta mirror engine (rsync/rclone-style).
 *
 * - Compares files by size + mtime (millisecond precision) so unchanged files are skipped without re-hashing.
 * - Treats `listFiles() == null` (EACCES) as an error and skips `deleteExtraneous` whenever any walk error occurs.
 * - Copies files through a temp sibling + fsync + atomic rename so target files are never half-written.
 * - Skips sockets/FIFOs/devices cleanly with warnings and enforces traversal & symlink guards.
 * - Supports [dryRun] = true to compute exact sync stats without touching disk.
 */
object RevMirrorEngine {
    private const val IO_BUFFER_SIZE = 256 * 1024
    private val DEFAULT_CACHE_DIRS = setOf("cache", "code_cache")

    data class MirrorStats(
        val copiedFiles: Int,
        val skippedUnchanged: Int,
        val deletedFiles: Int,
        val skippedSpecial: Int,
        val bytesCopied: Long,
        val dryRun: Boolean,
        val warnings: List<String> = emptyList(),
        val walkErrors: Int = 0
    )

    private val PROTECTED_VAULT_FILES = setOf(
        "manifest.json",
        "meta.rvb2",
        "note.json",
        "file_index.json",
        "RECOVERY.txt",
        ".protectedBackup",
        ".locked",
        ".pinned",
        ".pending_backup",
        ".nomedia"
    )

    fun syncTree(
        sourceDir: File,
        mirrorDir: File,
        excludeCache: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        deleteExtraneous: Boolean = true,
        skipExisting: Boolean = false,
        dryRun: Boolean = false,
        isAppData: Boolean = false
    ): MirrorStats {
        require(sourceDir.exists() && sourceDir.isDirectory) {
            "ERR_NOT_FOUND: Source directory not found: ${sourceDir.absolutePath}"
        }
        val rootListing = sourceDir.listFiles()
            ?: throw IOException("ERR_EACCES: Cannot list source directory: ${sourceDir.absolutePath}")
        if (!dryRun) mirrorDir.mkdirs()

        val liveRelativePaths = mutableSetOf<String>()
        val warnings = mutableListOf<String>()
        var copied = 0
        var skippedUnchanged = 0
        var skippedSpecial = 0
        var walkErrors = 0
        var bytesCopied = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)

        fun walk(dir: File, relBase: String, preloadedChildren: Array<File>? = null) {
            val rawChildren = preloadedChildren ?: dir.listFiles()
            if (rawChildren == null) {
                walkErrors++
                warnings.add("ERR_EACCES: Cannot list source directory '$relBase' (${dir.absolutePath}); skipping extraneous prune")
                return
            }
            val children = rawChildren.sortedBy { it.name }
            for (child in children) {
                if (relBase.isEmpty()) {
                    if (isAppData && (child.name == "code_cache" || child.name == "lib")) continue
                    if (excludeCache && child.name in DEFAULT_CACHE_DIRS) continue
                }
                val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                if (isAppData && relPath.startsWith("shared_prefs/com.google.android.gms.")) continue
                if (excludeGlobs.any { RevSecurityGuards.matchesGlob(relPath, it) }) continue

                val st = RevPosixFs.stat(child)
                if (st.isSpecial) {
                    skippedSpecial++
                    warnings.add("Skipped special file (${st.kind}): $relPath")
                    continue
                }

                when (st.kind) {
                    RevPosixFs.PosixFileKind.DIRECTORY -> {
                        val includeDir = includeGlobs.isEmpty() ||
                            includeGlobs.any { pat ->
                                RevSecurityGuards.matchesGlob(relPath, pat) || pat.startsWith("$relPath/") || pat.startsWith("**")
                            }
                        if (includeDir) {
                            liveRelativePaths.add(relPath)
                            if (!dryRun) {
                                val dstDir = RevSecurityGuards.requirePathUnderTarget(mirrorDir, relPath)
                                dstDir.mkdirs()
                                RevPosixFs.applyOwnershipAndMode(dstDir, -1, -1, st.mode, false, st.mtimeSec, null)
                            }
                        }
                        walk(child, relPath)
                    }
                    RevPosixFs.PosixFileKind.SYMLINK -> {
                        if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) {
                            continue
                        }
                        val dst = RevSecurityGuards.requirePathUnderTarget(mirrorDir, relPath)
                        val target = st.symlinkTarget.orEmpty()
                        if (!RevSecurityGuards.isSafeSymlinkTarget(mirrorDir, dst, target)) {
                            warnings.add("Skipped unsafe symlink: $relPath -> $target")
                            continue
                        }
                        liveRelativePaths.add(relPath)
                        val dstStat = if (RevPosixFs.isReadableLinkOrFile(dst)) RevPosixFs.stat(dst) else null
                        if ((skipExisting && dstStat != null) || (dstStat != null && dstStat.isSymlink && dstStat.symlinkTarget == target)) {
                            skippedUnchanged++
                        } else {
                            if (!dryRun) RevPosixFs.createSymlink(target, dst)
                            copied++
                        }
                    }
                    RevPosixFs.PosixFileKind.REGULAR -> {
                        if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) {
                            continue
                        }
                        val dst = RevSecurityGuards.requirePathUnderTarget(mirrorDir, relPath)
                        liveRelativePaths.add(relPath)
                        if (skipExisting && RevPosixFs.isReadableLinkOrFile(dst)) {
                            skippedUnchanged++
                            continue
                        }
                        val sameSize = dst.exists() && dst.isFile && !RevPosixFs.isSymlink(dst) && dst.length() == child.length()
                        val srcMtimeMs = child.lastModified()
                        val dstMtimeMs = if (sameSize) dst.lastModified() else -1L
                        val unchanged = sameSize && srcMtimeMs > 0L && srcMtimeMs == dstMtimeMs
                        if (unchanged) {
                            skippedUnchanged++
                        } else {
                            if (!dryRun) {
                                dst.parentFile?.mkdirs()
                                if (RevPosixFs.isSymlink(dst) || dst.isDirectory) {
                                    RevPosixFs.deleteRecursivelyNoFollow(dst)
                                }
                                val tmpFile = File(dst.parentFile, ".${dst.name}.${UUID.randomUUID().toString().take(8)}.tmp")
                                var copiedOk = false
                                try {
                                    BufferedInputStream(FileInputStream(child), IO_BUFFER_SIZE).use { inp ->
                                        FileOutputStream(tmpFile).use { rawOut ->
                                            BufferedOutputStream(rawOut, IO_BUFFER_SIZE).use { out ->
                                                while (true) {
                                                    val n = inp.read(ioBuf)
                                                    if (n <= 0) break
                                                    out.write(ioBuf, 0, n)
                                                }
                                                out.flush()
                                                runCatching { rawOut.fd.sync() }
                                            }
                                        }
                                    }
                                    RevPosixFs.applyOwnershipAndMode(tmpFile, -1, -1, st.mode, false, st.mtimeSec, null)
                                    tmpFile.setLastModified(srcMtimeMs)
                                    RevPosixFs.atomicReplaceFile(tmpFile, dst, fsyncFile = false)
                                    copiedOk = true
                                } catch (e: IOException) {
                                    walkErrors++
                                    warnings.add("ERR_IO: Failed to mirror '$relPath': ${e.message}")
                                    continue
                                } finally {
                                    if (!copiedOk && tmpFile.exists()) runCatching { tmpFile.delete() }
                                }
                            }
                            copied++
                            bytesCopied += child.length()
                        }
                    }
                    else -> Unit
                }
            }
        }

        walk(sourceDir, "", preloadedChildren = rootListing)

        var deleted = 0
        if (deleteExtraneous && !skipExisting && walkErrors == 0 && mirrorDir.exists()) {
            val isPrivateAppTarget = RevPosixFs.isPrivateAppDataRoot(mirrorDir)
            fun pruneMirror(dir: File, relBase: String) {
                val children = dir.listFiles() ?: return
                for (child in children) {
                    if (relBase.isEmpty() && child.name in PROTECTED_VAULT_FILES) continue
                    if (relBase.isEmpty() && isPrivateAppTarget && (child.name == "lib" || child.name == "code_cache")) continue
                    val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                    val st = RevPosixFs.fastStat(child)
                    if (st.kind == RevPosixFs.PosixFileKind.DIRECTORY) {
                        pruneMirror(child, relPath)
                        if (relPath !in liveRelativePaths && (child.listFiles()?.isEmpty() == true)) {
                            if (!dryRun) child.delete()
                            deleted++
                        }
                    } else if (relPath !in liveRelativePaths) {
                        if (!dryRun) RevPosixFs.deleteRecursivelyNoFollow(child)
                        deleted++
                    }
                }
            }
            pruneMirror(mirrorDir, "")
        }

        return MirrorStats(
            copiedFiles = copied,
            skippedUnchanged = skippedUnchanged,
            deletedFiles = deleted,
            skippedSpecial = skippedSpecial,
            bytesCopied = bytesCopied,
            dryRun = dryRun,
            warnings = warnings,
            walkErrors = walkErrors
        )
    }
}
