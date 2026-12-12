package com.revbackup.core.archive

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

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
        }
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
                kind = kind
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
            kind = kind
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
        selinuxContext: String?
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
        }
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

    fun restoreconRecursive(targetDir: File): Boolean {
        return runCatching {
            val proc = ProcessBuilder("restorecon", "-RF", targetDir.absolutePath)
                .redirectErrorStream(true)
                .start()
            proc.waitFor() == 0
        }.getOrDefault(false)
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
