package com.revbackup.core.archive

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.ByteBuffer
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.UserDefinedFileAttributeView

/**
 * Direct POSIX & SELinux metadata bridge using Android's bionic-backed android.system.Os.
 * Detects regular files, directories, symlinks, sockets, FIFOs, and char/block devices cleanly,
 * with a Linux/JVM host fallback so unit tests (including mkfifo) run without an emulator.
 */
object RevPosixFs {

    enum class PosixFileKind {
        REGULAR,
        DIRECTORY,
        SYMLINK,
        SOCKET,
        FIFO,
        CHAR_DEVICE,
        BLOCK_DEVICE,
        OTHER
    }

    data class PosixStat(
        val uid: Int,
        val gid: Int,
        val mode: Int,
        val mtimeSec: Long,
        val size: Long,
        val isDir: Boolean,
        val isSymlink: Boolean,
        val symlinkTarget: String?,
        val selinuxContext: String?,
        val kind: PosixFileKind = when {
            isSymlink -> PosixFileKind.SYMLINK
            isDir -> PosixFileKind.DIRECTORY
            else -> PosixFileKind.REGULAR
        },
        val xattrs: Map<String, ByteArray> = emptyMap()
    ) {
        val isRegularFile: Boolean get() = kind == PosixFileKind.REGULAR
        val isSpecial: Boolean
            get() = kind != PosixFileKind.REGULAR &&
                kind != PosixFileKind.DIRECTORY &&
                kind != PosixFileKind.SYMLINK
    }

    fun stat(file: File): PosixStat {
        val osStat = runCatching {
            val st = Os.lstat(file.absolutePath)
            val m = st.st_mode
            val kind = when {
                OsConstants.S_ISLNK(m) -> PosixFileKind.SYMLINK
                OsConstants.S_ISDIR(m) -> PosixFileKind.DIRECTORY
                OsConstants.S_ISREG(m) -> PosixFileKind.REGULAR
                OsConstants.S_ISSOCK(m) -> PosixFileKind.SOCKET
                OsConstants.S_ISFIFO(m) -> PosixFileKind.FIFO
                OsConstants.S_ISCHR(m) -> PosixFileKind.CHAR_DEVICE
                OsConstants.S_ISBLK(m) -> PosixFileKind.BLOCK_DEVICE
                else -> PosixFileKind.OTHER
            }
            val isLink = kind == PosixFileKind.SYMLINK
            val isDir = kind == PosixFileKind.DIRECTORY
            val linkTarget = if (isLink) runCatching { Os.readlink(file.absolutePath) }.getOrNull() else null
            val selinux = if (!isLink && kind == PosixFileKind.REGULAR || isDir) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching {
                        val raw = Os.getxattr(file.absolutePath, "security.selinux")
                        String(raw, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                } else null
            } else null
            val xattrs = if (!isLink && (kind == PosixFileKind.REGULAR || isDir)) {
                readAllXattrs(file)
            } else emptyMap()
            PosixStat(
                uid = st.st_uid,
                gid = st.st_gid,
                mode = m and 0x0FFF,
                mtimeSec = st.st_mtime,
                size = if (kind == PosixFileKind.REGULAR) st.st_size else 0L,
                isDir = isDir,
                isSymlink = isLink,
                symlinkTarget = linkTarget,
                selinuxContext = selinux,
                kind = kind,
                xattrs = xattrs
            )
        }.getOrNull()
        if (osStat != null) return osStat

        // Host JVM fallback (used in :revcore unit tests on Linux/macOS)
        val path = file.toPath()
        val attrs = runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
        val kind = when {
            attrs == null -> if (file.isDirectory) PosixFileKind.DIRECTORY else PosixFileKind.REGULAR
            attrs.isSymbolicLink -> PosixFileKind.SYMLINK
            attrs.isDirectory -> PosixFileKind.DIRECTORY
            attrs.isRegularFile -> PosixFileKind.REGULAR
            attrs.isOther -> detectHostSpecialKind(file)
            else -> PosixFileKind.OTHER
        }
        val isLink = kind == PosixFileKind.SYMLINK
        val isDir = kind == PosixFileKind.DIRECTORY
        val linkTarget = if (isLink) runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() else null
        return PosixStat(
            uid = 0,
            gid = 0,
            mode = if (isDir) 0b111101101 else if (file.canExecute()) 0b111101101 else 0b110100100,
            mtimeSec = (file.lastModified() / 1000L).coerceAtLeast(0L),
            size = if (kind == PosixFileKind.REGULAR) (attrs?.size() ?: file.length()) else 0L,
            isDir = isDir,
            isSymlink = isLink,
            symlinkTarget = linkTarget,
            selinuxContext = null,
            kind = kind,
            xattrs = if (!isLink && (kind == PosixFileKind.REGULAR || isDir)) readHostUserXattrs(file) else emptyMap()
        )
    }

    private fun detectHostSpecialKind(file: File): PosixFileKind {
        val desc = runCatching {
            val proc = ProcessBuilder("stat", "-c", "%F", file.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim().lowercase()
            proc.waitFor()
            out
        }.getOrDefault("")
        return when {
            "fifo" in desc || "pipe" in desc -> PosixFileKind.FIFO
            "socket" in desc -> PosixFileKind.SOCKET
            "character" in desc -> PosixFileKind.CHAR_DEVICE
            "block" in desc -> PosixFileKind.BLOCK_DEVICE
            else -> PosixFileKind.OTHER
        }
    }

    fun createSymlink(target: String, linkFile: File): Boolean {
        linkFile.parentFile?.mkdirs()
        if (linkFile.exists() || isSymlink(linkFile)) {
            linkFile.delete()
        }
        return runCatching {
            Os.symlink(target, linkFile.absolutePath)
            true
        }.getOrElse {
            runCatching {
                Files.createSymbolicLink(linkFile.toPath(), Paths.get(target))
                true
            }.getOrDefault(false)
        }
    }

    fun applyOwnershipAndMode(
        file: File,
        uid: Int,
        gid: Int,
        mode: Int,
        isSymlink: Boolean,
        mtimeSec: Long,
        selinuxContext: String?,
        xattrs: Map<String, ByteArray> = emptyMap()
    ) {
        if (uid >= 0 && gid >= 0) {
            runCatching { Os.lchown(file.absolutePath, uid, gid) }
        }
        if (!isSymlink) {
            if (mode > 0) {
                runCatching { Os.chmod(file.absolutePath, mode and 0x0FFF) }
            }
            if (mtimeSec > 0L) {
                runCatching { file.setLastModified(mtimeSec * 1000L) }
            }
            if (!selinuxContext.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    val value = (selinuxContext + "\u0000").toByteArray(Charsets.UTF_8)
                    Os.setxattr(file.absolutePath, "security.selinux", value, 0)
                }
            }
            if (xattrs.isNotEmpty()) {
                applyXattrs(file, xattrs)
            }
        }
    }

    /**
     * Reads POSIX extended attributes (including Linux file capabilities `security.capability`
     * and `user.*` / `trusted.*` attributes), excluding `security.selinux` which is tracked separately.
     */
    fun readAllXattrs(file: File): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val cap = Os.getxattr(file.absolutePath, "security.capability")
                if (cap != null && cap.isNotEmpty()) {
                    result["security.capability"] = cap
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val names = Os.listxattr(file.absolutePath)
                    for (name in names) {
                        if (name.isBlank() || name == "security.selinux" || name in result) continue
                        if (!isPreservableXattrName(name)) continue
                        runCatching {
                            val raw = Os.getxattr(file.absolutePath, name)
                            if (raw != null) result[name] = raw
                        }
                    }
                }
            }
        }
        if (result.isEmpty()) {
            result.putAll(readHostUserXattrs(file))
        }
        return result
    }

    private fun readHostUserXattrs(file: File): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        runCatching {
            val view = Files.getFileAttributeView(file.toPath(), UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                ?: return@runCatching
            for (name in view.list()) {
                val size = view.size(name)
                if (size in 0..(64 * 1024)) {
                    val buf = ByteBuffer.allocate(size)
                    view.read(name, buf)
                    val fullName = if (name.startsWith("user.")) name else "user.$name"
                    out[fullName] = buf.array()
                }
            }
        }
        return out
    }

    /**
     * Applies preserved POSIX extended attributes & `security.capability` to [file].
     * Always runs AFTER `chown` and `chmod` because Linux clears `security.capability` on ownership change.
     */
    fun applyXattrs(file: File, xattrs: Map<String, ByteArray>) {
        if (xattrs.isEmpty() || isSymlink(file)) return
        for ((name, value) in xattrs) {
            if (!isPreservableXattrName(name)) continue
            val appliedOnAndroid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    Os.setxattr(file.absolutePath, name, value, 0)
                    true
                }.getOrDefault(false)
            } else false
            if (!appliedOnAndroid && name.startsWith("user.")) {
                runCatching {
                    val view = Files.getFileAttributeView(file.toPath(), UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                    view?.write(name.removePrefix("user."), ByteBuffer.wrap(value))
                }
            }
        }
    }

    private fun isPreservableXattrName(name: String): Boolean {
        if (name == "security.selinux" || name.length > 255 || name.indexOf('\u0000') >= 0) return false
        return name == "security.capability" ||
            name.startsWith("user.") ||
            name.startsWith("trusted.") ||
            name.startsWith("security.ima")
    }

    /**
     * Recursively applies [uid]/[gid] ownership (with optional [cacheGid] for cache/code_cache subtrees)
     * without following symlinks.
     */
    fun chownRecursive(rootDir: File, uid: Int, gid: Int, cacheGid: Int = -1) {
        if (uid <= 0 || gid <= 0 || !isReadableLinkOrFile(rootDir)) return
        fun walk(f: File, inCache: Boolean) {
            val st = stat(f)
            val effGid = if (inCache && cacheGid > 0) cacheGid else gid
            runCatching { Os.lchown(f.absolutePath, uid, effGid) }
            if (st.kind == PosixFileKind.DIRECTORY) {
                f.listFiles()?.forEach { child ->
                    val childCache = inCache || child.name == "cache" || child.name == "code_cache"
                    walk(child, childCache)
                }
            }
        }
        walk(rootDir, false)
    }

    /**
     * Deletes all children inside [dir] without deleting [dir] itself (for clean restore).
     * Never follows symlinks outside [dir].
     */
    fun wipeDirectoryContents(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child -> deleteRecursivelyNoFollow(child) }
    }

    fun deleteRecursivelyNoFollow(file: File): Boolean {
        if (!isReadableLinkOrFile(file)) return true
        val st = stat(file)
        if (st.kind == PosixFileKind.DIRECTORY) {
            file.listFiles()?.forEach { child -> deleteRecursivelyNoFollow(child) }
        }
        return runCatching { Files.deleteIfExists(file.toPath()) }.getOrElse { file.delete() }
    }

    fun restoreconRecursive(targetDir: File): Boolean =
        restoreconBatch(listOf(targetDir))

    /**
     * Runs `restorecon -RF` across multiple target directories in a SINGLE process invocation
     * rather than spawning a process per directory.
     */
    fun restoreconBatch(targetDirs: List<File>): Boolean {
        val validPaths = targetDirs.filter { it.exists() }.map { it.absolutePath }.distinct()
        if (validPaths.isEmpty()) return true
        return runCatching {
            val cmd = mutableListOf("restorecon", "-RF").apply { addAll(validPaths) }
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    /**
     * Detects non-hole data extents `[start, end)` via Linux `SEEK_DATA` / `SEEK_HOLE`
     * when supported by the filesystem/kernel. Returns `null` if sparse probing is unavailable
     * or if the file has no sparse holes.
     */
    fun detectSparseDataExtents(file: File): List<LongRange>? {
        if (!file.isFile || file.length() < 64L * 1024L) return null
        val seekData = runCatching { OsConstants::class.java.getField("SEEK_DATA").getInt(null) }.getOrNull() ?: 3
        val seekHole = runCatching { OsConstants::class.java.getField("SEEK_HOLE").getInt(null) }.getOrNull() ?: 4
        return runCatching {
            val fd = Os.open(file.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                val totalLen = file.length()
                val firstHole = Os.lseek(fd, 0L, seekHole)
                if (firstHole >= totalLen && firstHole >= 0L) {
                    // Wait: if offset 0 is already a hole, firstHole == 0.
                    return@runCatching null
                }
                val extents = ArrayList<LongRange>()
                var pos = 0L
                while (pos < totalLen) {
                    val dataStart = try {
                        Os.lseek(fd, pos, seekData)
                    } catch (_: Throwable) {
                        break
                    }
                    if (dataStart >= totalLen) break
                    val holeStart = try {
                        Os.lseek(fd, dataStart, seekHole)
                    } catch (_: Throwable) {
                        totalLen
                    }.coerceAtMost(totalLen)
                    if (holeStart > dataStart) {
                        extents.add(dataStart until holeStart)
                    }
                    pos = holeStart
                }
                if (extents.size == 1 && extents[0].first == 0L && extents[0].last == totalLen - 1) {
                    null
                } else {
                    extents
                }
            } finally {
                runCatching { Os.close(fd) }
            }
        }.getOrNull()
    }

    fun isSymlink(file: File): Boolean {
        return runCatching {
            val st = Os.lstat(file.absolutePath)
            OsConstants.S_ISLNK(st.st_mode)
        }.getOrElse {
            runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
        }
    }

    fun readFileAttributesJson(file: File): String {
        val st = stat(file)
        val escapedTarget = st.symlinkTarget?.replace("\\", "\\\\")?.replace("\"", "\\\"") ?: ""
        val escapedCtx = st.selinuxContext?.replace("\\", "\\\\")?.replace("\"", "\\\"") ?: ""
        return buildString {
            append('{')
            append("\"exists\":true,")
            append("\"kind\":\"${st.kind.name}\",")
            append("\"isDir\":${st.isDir},")
            append("\"isSymlink\":${st.isSymlink},")
            append("\"size\":${st.size},")
            append("\"uid\":${st.uid},")
            append("\"gid\":${st.gid},")
            append("\"mode\":${st.mode},")
            append("\"mtime\":${st.mtimeSec},")
            append("\"symlinkTarget\":\"$escapedTarget\",")
            append("\"selinux\":\"$escapedCtx\"")
            append('}')
        }
    }

    fun isReadableLinkOrFile(file: File): Boolean =
        runCatching { Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }.getOrDefault(file.exists())
}
