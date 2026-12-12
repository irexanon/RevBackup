package com.revbackup.core.archive

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Direct POSIX & SELinux metadata bridge using Android's bionic-backed android.system.Os.
 * Falls back cleanly to standard JVM NIO on non-Android host test environments.
 */
object RevPosixFs {

    data class PosixStat(
        val uid: Int,
        val gid: Int,
        val mode: Int,
        val mtimeSec: Long,
        val size: Long,
        val isDir: Boolean,
        val isSymlink: Boolean,
        val symlinkTarget: String?,
        val selinuxContext: String?
    )

    fun stat(file: File): PosixStat {
        val osStat = runCatching {
            val st = Os.lstat(file.absolutePath)
            val isLink = OsConstants.S_ISLNK(st.st_mode)
            val isDir = !isLink && OsConstants.S_ISDIR(st.st_mode)
            val linkTarget = if (isLink) runCatching { Os.readlink(file.absolutePath) }.getOrNull() else null
            val selinux = if (!isLink && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    val raw = Os.getxattr(file.absolutePath, "security.selinux")
                    String(raw, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                }.getOrNull()?.takeIf { it.isNotBlank() }
            } else null

            PosixStat(
                uid = st.st_uid,
                gid = st.st_gid,
                mode = st.st_mode and 0x0FFF,
                mtimeSec = st.st_mtime,
                size = if (isDir || isLink) 0L else st.st_size,
                isDir = isDir,
                isSymlink = isLink,
                symlinkTarget = linkTarget,
                selinuxContext = selinux
            )
        }.getOrNull()

        if (osStat != null) return osStat

        // Host JVM fallback (unit tests)
        val path = file.toPath()
        val isLink = runCatching { Files.isSymbolicLink(path) }.getOrDefault(false)
        val isDir = !isLink && file.isDirectory
        val linkTarget = if (isLink) runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() else null
        return PosixStat(
            uid = 0,
            gid = 0,
            mode = if (isDir) 0b111101101 else if (file.canExecute()) 0b111101101 else 0b110100100,
            mtimeSec = (file.lastModified() / 1000L).coerceAtLeast(0L),
            size = if (isDir || isLink) 0L else file.length(),
            isDir = isDir,
            isSymlink = isLink,
            symlinkTarget = linkTarget,
            selinuxContext = null
        )
    }

    fun createSymlink(target: String, linkFile: File): Boolean {
        linkFile.parentFile?.mkdirs()
        if (linkFile.exists() || isSymlink(linkFile)) {
            linkFile.delete()
        }
        val ok = runCatching {
            Os.symlink(target, linkFile.absolutePath)
            true
        }.getOrElse {
            runCatching {
                Files.createSymbolicLink(linkFile.toPath(), java.nio.file.Paths.get(target))
                true
            }.getOrDefault(false)
        }
        return ok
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
