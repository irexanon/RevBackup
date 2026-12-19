package com.revbackup.core.archive

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.concurrent.TimeUnit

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
        val xattrs: Map<String, ByteArray> = emptyMap(),
        val stBlocks: Long = -1L
    ) {
        val isRegularFile: Boolean get() = kind == PosixFileKind.REGULAR
        val isSpecial: Boolean
            get() = kind != PosixFileKind.REGULAR &&
                kind != PosixFileKind.DIRECTORY &&
                kind != PosixFileKind.SYMLINK
    }

    /** Fast single-syscall lstat without xattr/SELinux/NIO overhead (ideal for tree walks, listing, and sizing). */
    fun fastStat(file: File): PosixStat = stat(file, includeSelinux = false, includeXattrs = false)

    fun stat(
        file: File,
        includeSelinux: Boolean = false,
        includeXattrs: Boolean = false
    ): PosixStat {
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
            val selinux = if (includeSelinux && !isLink && (kind == PosixFileKind.REGULAR || isDir)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching {
                        val raw = Os.getxattr(file.absolutePath, "security.selinux")
                        String(raw, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                } else null
            } else null
            val xattrs = if (includeXattrs && !isLink && (kind == PosixFileKind.REGULAR || isDir)) {
                readAllXattrs(file, tryHostFallback = false)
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
                xattrs = xattrs,
                stBlocks = st.st_blocks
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
            xattrs = if (includeXattrs && !isLink && (kind == PosixFileKind.REGULAR || isDir)) readHostUserXattrs(file) else emptyMap()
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
                val masked = mode and 0x0FFF
                val osChmodOk = runCatching {
                    Os.chmod(file.absolutePath, masked)
                    true
                }.getOrDefault(false)
                if (!osChmodOk) {
                    applyHostPosixMode(file, masked)
                }
            }
            if (mtimeSec > 0L) {
                runCatching { file.setLastModified(mtimeSec * 1000L) }
            }
            if (!selinuxContext.isNullOrBlank()) {
                trySetSelinuxContext(file, selinuxContext)
            }
            if (xattrs.isNotEmpty()) {
                applyXattrs(file, xattrs)
            }
        }
    }

    /**
     * Ultra-fast single-pass ownership & mode application directly on an open [java.io.FileDescriptor]
     * (`fchown` + `fchmod`), eliminating extra kernel path lookups during extraction.
     */
    fun applyOwnershipAndModeFd(
        fd: java.io.FileDescriptor,
        file: File,
        uid: Int,
        gid: Int,
        mode: Int
    ) {
        if (uid >= 0 && gid >= 0) {
            val fchownOk = runCatching {
                Os.fchown(fd, uid, gid)
                true
            }.getOrDefault(false)
            if (!fchownOk) {
                runCatching { Os.lchown(file.absolutePath, uid, gid) }
            }
        }
        if (mode > 0) {
            val masked = mode and 0x0FFF
            val fchmodOk = runCatching {
                Os.fchmod(fd, masked)
                true
            }.getOrDefault(false)
            if (!fchmodOk) {
                val osChmodOk = runCatching {
                    Os.chmod(file.absolutePath, masked)
                    true
                }.getOrDefault(false)
                if (!osChmodOk) {
                    applyHostPosixMode(file, masked)
                }
            }
        }
    }

    private fun applyHostPosixMode(file: File, mode: Int) {
        val nioOk = runCatching {
            val perms = HashSet<PosixFilePermission>()
            if ((mode and 0x100) != 0) perms.add(PosixFilePermission.OWNER_READ)
            if ((mode and 0x080) != 0) perms.add(PosixFilePermission.OWNER_WRITE)
            if ((mode and 0x040) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE)
            if ((mode and 0x020) != 0) perms.add(PosixFilePermission.GROUP_READ)
            if ((mode and 0x010) != 0) perms.add(PosixFilePermission.GROUP_WRITE)
            if ((mode and 0x008) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE)
            if ((mode and 0x004) != 0) perms.add(PosixFilePermission.OTHERS_READ)
            if ((mode and 0x002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE)
            if ((mode and 0x001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE)
            Files.setPosixFilePermissions(file.toPath(), perms)
            true
        }.getOrDefault(false)
        if (!nioOk) {
            runCatching {
                file.setReadable((mode and 0x100) != 0, (mode and 0x024) == 0)
                file.setWritable((mode and 0x080) != 0, (mode and 0x012) == 0)
                file.setExecutable((mode and 0x040) != 0, (mode and 0x009) == 0)
            }
        }
    }

    /**
     * Reads `security.selinux` extended attribute for [file], or null if unavailable.
     */
    fun readSelinuxContext(file: File): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || isSymlink(file)) return null
        return runCatching {
            val raw = Os.getxattr(file.absolutePath, "security.selinux")
            String(raw, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Extracts the MLS/MCS level+categories field (4th colon-separated component onwards, e.g. `s0:c123,c256`)
     * from an SELinux context string (`user:role:type:level`), or null if malformed.
     */
    fun extractSelinuxLevel(context: String?): String? {
        if (context.isNullOrBlank()) return null
        val parts = context.trim().split(':', limit = 4)
        if (parts.size < 4) return null
        return parts[3].trim().takeIf { it.isNotEmpty() }
    }

    /**
     * Returns true ONLY when [archivedCtx] has the exact same MLS/MCS categories as the target app's
     * current directory context [currentTargetDirCtx]. After an app reinstall, Android assigns a new
     * UID and MCS category pair (e.g. `c12,c256` -> `c44,c256`); blindly restoring the old context
     * would prevent the reinstalled app from reading its own files.
     */
    fun isSelinuxMcsCompatible(archivedCtx: String?, currentTargetDirCtx: String?): Boolean {
        val archivedLevel = extractSelinuxLevel(archivedCtx) ?: return false
        val currentLevel = extractSelinuxLevel(currentTargetDirCtx) ?: return false
        return archivedLevel == currentLevel
    }

    /**
     * Attempts to write `security.selinux` directly via `Os.setxattr` without spawning `restorecon`.
     * Returns `true` when the SELinux security context was accepted by the kernel.
     */
    fun trySetSelinuxContext(file: File, selinuxContext: String?): Boolean {
        if (selinuxContext.isNullOrBlank() || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching {
            val value = (selinuxContext + "\u0000").toByteArray(Charsets.UTF_8)
            Os.setxattr(file.absolutePath, "security.selinux", value, 0)
            true
        }.getOrDefault(false)
    }

    /**
     * Reads POSIX extended attributes (including Linux file capabilities `security.capability`
     * and `user.*` / `trusted.*` attributes), excluding `security.selinux` which is tracked separately.
     */
    fun readAllXattrs(file: File, tryHostFallback: Boolean = true): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Query listxattr first so we NEVER throw ErrnoException(ENODATA) on 99.99% of regular files
            runCatching {
                val names = Os.listxattr(file.absolutePath)
                for (name in names) {
                    if (name.isBlank() || name == "security.selinux" || name in result) continue
                    if (!isPreservableXattrName(name)) continue
                    runCatching {
                        val raw = Os.getxattr(file.absolutePath, name)
                        if (raw != null && raw.isNotEmpty()) result[name] = raw
                    }
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val cap = Os.getxattr(file.absolutePath, "security.capability")
                if (cap != null && cap.isNotEmpty()) {
                    result["security.capability"] = cap
                }
            }
        }
        if (tryHostFallback && result.isEmpty()) {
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
     * Recursively applies [uid]/[gid] ownership (with optional [cacheGid] ONLY for top-level
     * `cache` and `code_cache` subtrees under [rootDir]) without following symlinks.
     */
    fun chownRecursive(rootDir: File, uid: Int, gid: Int, cacheGid: Int = -1) {
        if (uid <= 0 || gid <= 0 || !isReadableLinkOrFile(rootDir)) return
        fun walk(f: File, inCache: Boolean, depth: Int) {
            val st = fastStat(f)
            val effGid = if (inCache && cacheGid > 0) cacheGid else gid
            runCatching { Os.lchown(f.absolutePath, uid, effGid) }
            if (st.kind == PosixFileKind.DIRECTORY) {
                f.listFiles()?.forEach { child ->
                    val childCache = inCache || (depth == 0 && (child.name == "cache" || child.name == "code_cache"))
                    walk(child, childCache, depth + 1)
                }
            }
        }
        walk(rootDir, false, 0)
    }

    fun isPrivateAppDataRoot(dir: File): Boolean {
        val norm = dir.absolutePath.trimEnd('/')
        return Regex("^/data/(?:user/\\d+|user_de/\\d+|data)/[^/]+$").matches(norm)
    }

    fun isDirectMediaBackingPath(dir: File): Boolean {
        val p = dir.absolutePath
        return p.startsWith("/data/media/") || p.startsWith("/mnt/expand/")
    }

    fun computeCacheGidForUid(uid: Int): Int =
        if (uid >= 10_000 && (uid % 100_000) in 10_000..19_999) uid + 10_000 else -1

    /**
     * Applies [uid]/[gid] to [rootDir] itself and top-level `cache` / `code_cache` directories
     * without re-walking every restored child entry that was already chowned during staging merge.
     * On private app data roots (`/data/user/<uId>/<pkg>`, `/data/user_de/<uId>/<pkg>`), also
     * recreates missing `cache` / `code_cache` directories with Android `installd`'s `0771` mode
     * and `cacheGid` ownership when caches were excluded from the backup archive.
     */
    fun chownTargetRootAndTopCacheDirs(
        rootDir: File,
        uid: Int,
        gid: Int,
        cacheGid: Int = -1,
        recreateMissingCacheDirs: Boolean = isPrivateAppDataRoot(rootDir)
    ) {
        if (uid <= 0 || gid <= 0 || !isReadableLinkOrFile(rootDir)) return
        runCatching { Os.lchown(rootDir.absolutePath, uid, gid) }
        val resolvedCacheGid = if (cacheGid > 0) cacheGid else computeCacheGidForUid(uid)
        val effCacheGid = if (resolvedCacheGid > 0) resolvedCacheGid else gid
        for (cacheName in listOf("cache", "code_cache")) {
            val sub = File(rootDir, cacheName)
            var createdNow = false
            if (!isReadableLinkOrFile(sub) && recreateMissingCacheDirs) {
                createdNow = sub.mkdirs()
            }
            if (isReadableLinkOrFile(sub)) {
                runCatching { Os.lchown(sub.absolutePath, uid, effCacheGid) }
                if (createdNow && !isSymlink(sub)) {
                    runCatching { Os.chmod(sub.absolutePath, 0b111_111_001) } // 0771 (installd default)
                }
            }
        }
    }

    /**
     * Crash-safe atomic replacement: fsyncs [tmpFile] (when [fsyncFile] is true) and atomically
     * moves it over [targetFile] without deleting [targetFile] beforehand.
     */
    fun atomicReplaceFile(tmpFile: File, targetFile: File, fsyncFile: Boolean = true) {
        targetFile.parentFile?.mkdirs()
        if (fsyncFile) {
            runCatching {
                RandomAccessFile(tmpFile, "rw").use { it.fd.sync() }
            }
        }
        val moved = runCatching {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            true
        }.getOrElse {
            runCatching {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                true
            }.getOrDefault(false)
        }
        if (!moved) {
            if (!tmpFile.renameTo(targetFile)) {
                // Cross-filesystem fallback: stage a sibling on the destination filesystem and atomic-rename
                val sibling = File(targetFile.parentFile, ".${targetFile.name}.root-${System.nanoTime()}")
                try {
                    tmpFile.copyTo(sibling, overwrite = true)
                    runCatching { RandomAccessFile(sibling, "rw").use { it.fd.sync() } }
                    val siblingMoved = runCatching {
                        Files.move(
                            sibling.toPath(),
                            targetFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE
                        )
                        true
                    }.getOrElse {
                        runCatching {
                            Files.move(sibling.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            true
                        }.getOrElse { sibling.renameTo(targetFile) }
                    }
                    if (!siblingMoved) {
                        throw java.io.IOException("ERR_IO: Failed to replace ${targetFile.absolutePath}")
                    }
                } finally {
                    if (sibling.exists()) sibling.delete()
                    runCatching { tmpFile.delete() }
                }
            }
        }
    }

    /**
     * Atomically writes UTF-8 (or specified charset) text to [targetFile] using a sibling temp file,
     * fsync, and atomic replace, deleting the temp file on failure.
     */
    fun writeTextAtomic(
        targetFile: File,
        text: String,
        charset: java.nio.charset.Charset = Charsets.UTF_8
    ) {
        val parent = targetFile.parentFile
        parent?.mkdirs()
        val tmp = File(parent, ".${targetFile.name}.${System.nanoTime()}.tmp")
        try {
            tmp.writeText(text, charset)
            atomicReplaceFile(tmp, targetFile, fsyncFile = true)
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    /**
     * Deletes all children inside [dir] without deleting [dir] itself (for clean restore),
     * optionally preserving top-level system entries such as `lib` (installd JNI symlink).
     * Never follows symlinks outside [dir].
     */
    fun wipeDirectoryContents(dir: File, preserveTopLevelNames: Set<String> = emptySet()) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            if (child.name in preserveTopLevelNames) return@forEach
            deleteRecursivelyNoFollow(child)
        }
    }

    fun deleteRecursivelyNoFollow(file: File): Boolean {
        if (!isReadableLinkOrFile(file)) return true
        val st = fastStat(file)
        if (st.kind == PosixFileKind.DIRECTORY) {
            file.listFiles()?.forEach { child -> deleteRecursivelyNoFollow(child) }
        }
        return runCatching { Files.deleteIfExists(file.toPath()) }.getOrElse { file.delete() }
    }

    fun restoreconRecursive(targetDir: File, timeoutSec: Long = 60L): Boolean =
        restoreconBatch(listOf(targetDir), timeoutSec)

    /**
     * Runs `restorecon -RF` across multiple target directories in a SINGLE process invocation
     * rather than spawning a process per directory. Drains combined stdout/stderr on a dedicated
     * thread and enforces [timeoutSec] so large trees can never deadlock on a full pipe buffer.
     */
    fun restoreconBatch(targetDirs: List<File>, timeoutSec: Long = 60L): Boolean {
        val validPaths = targetDirs.filter { it.exists() }.map { it.absolutePath }.distinct()
        if (validPaths.isEmpty()) return true
        return runCatching {
            val cmd = mutableListOf("restorecon", "-RF").apply { addAll(validPaths) }
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val drainThread = Thread({
                runCatching {
                    val buf = ByteArray(8192)
                    proc.inputStream.use { ins ->
                        while (ins.read(buf) >= 0) {
                            // Drain output to prevent pipe deadlock
                        }
                    }
                }
            }, "rev-restorecon-drain").apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(timeoutSec.coerceAtLeast(1L), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { drainThread.join(1000L) }
                return@runCatching false
            }
            runCatching { drainThread.join(1000L) }
            proc.exitValue() == 0
        }.getOrDefault(false)
    }

    /**
     * Detects non-hole data extents `[start, end)` via Linux `SEEK_DATA` / `SEEK_HOLE`
     * when supported by the filesystem/kernel. Returns `null` if sparse probing is unavailable
     * or if the file has no sparse holes.
     */
    private val cachedSeekData: Int by lazy {
        runCatching { OsConstants::class.java.getField("SEEK_DATA").getInt(null) }.getOrNull() ?: 3
    }
    private val cachedSeekHole: Int by lazy {
        runCatching { OsConstants::class.java.getField("SEEK_HOLE").getInt(null) }.getOrNull() ?: 4
    }

    fun detectSparseDataExtents(file: File): List<LongRange>? {
        val totalLen = file.length()
        if (totalLen < 64L * 1024L || !file.isFile) return null
        val seekData = cachedSeekData
        val seekHole = cachedSeekHole
        return runCatching {
            val fd = Os.open(file.absolutePath, OsConstants.O_RDONLY, 0)
            try {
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

    /**
     * When running as root (uid 0) and writing directly to `/data/media/<uid>/...` or
     * `/mnt/expand/<vol>/media/<uid>/...` to bypass FUSE, new files get `root:root` ownership,
     * which Android 11+ FUSE (`MediaProvider`) hides or denies (`EACCES`) to the non-root app process.
     * Aligns the created file/directory ownership to match the parent media directory (`media_rw`)
     * and sets group-readable permissions (`0664` for files, `0775` for dirs).
     */
    /**
     * Recursively aligns ownership and group-writable permissions on a restored tree under
     * `/data/media/...` or `/mnt/expand/...` when written by root (`uid == 0`), so Android 11+
     * FUSE (`MediaProvider`) and the owning app can immediately read/write restored files.
     */
    fun alignMediaOwnershipRecursive(rootDir: File, preferredGid: Int = -1) {
        if (!rootDir.exists()) return
        val path = rootDir.absolutePath
        if (!path.startsWith("/data/media/") && !path.startsWith("/mnt/expand/")) return
        var uid = 1023
        var gid = 1023
        runCatching {
            var p = rootDir.parentFile
            while (p != null && p.absolutePath.length >= "/data/media".length) {
                val st = fastStat(p)
                if (st.uid > 0 && st.gid > 0) {
                    uid = st.uid
                    gid = st.gid
                    break
                }
                p = p.parentFile
            }
        }
        if (preferredGid in setOf(1023, 1078, 1079)) {
            gid = preferredGid
        }
        val stack = ArrayDeque<File>()
        stack.addLast(rootDir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val sym = isSymlink(cur)
            runCatching {
                if (sym) {
                    Os.lchown(cur.absolutePath, uid, gid)
                } else {
                    Os.chown(cur.absolutePath, uid, gid)
                    Os.chmod(cur.absolutePath, if (cur.isDirectory) 0b111_111_101 else 0b110_110_100)
                }
            }
            if (!sym && cur.isDirectory) {
                cur.listFiles()?.forEach { stack.addLast(it) }
            }
        }
    }

    fun alignMediaOwnership(file: File) {
        val path = file.absolutePath
        if (!path.startsWith("/data/media/") && !path.startsWith("/mnt/expand/")) return
        runCatching {
            var refDir = file.parentFile
            var targetUid = -1
            var targetGid = -1
            while (refDir != null && (refDir.absolutePath.startsWith("/data/media") || refDir.absolutePath.startsWith("/mnt/expand"))) {
                val st = runCatching { Os.stat(refDir.absolutePath) }.getOrNull()
                if (st != null && st.st_uid > 0) {
                    targetUid = st.st_uid
                    targetGid = st.st_gid
                    break
                }
                refDir = refDir.parentFile
            }
            if (targetUid <= 0) {
                targetUid = 1023 // AID_MEDIA_RW
                targetGid = 1023
            }
            runCatching { Os.lchown(path, targetUid, targetGid) }
            val mode = if (file.isDirectory) 0b111111101 else 0b110110100 // 0775 or 0664
            runCatching { Os.chmod(path, mode) }
        }
    }

    fun isReadableLinkOrFile(file: File): Boolean =
        runCatching { Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }.getOrDefault(file.exists())
}
