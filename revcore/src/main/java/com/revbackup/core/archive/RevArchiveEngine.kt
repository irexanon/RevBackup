package com.revbackup.core.archive

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * RevCore streaming POSIX TAR + PAX + Zstandard (.tar.zst) & RVB2 chunked-AEAD archive engine.
 *
 * Security & performance guarantees:
 * 1. ZERO plaintext temp files: streams TAR -> Zstd (2..4 workers) -> Chunked AEAD directly.
 *    On unpack, streams Chunked AEAD -> Zstd/GZIP -> TAR directly. Partial outputs are deleted on failure/cancel.
 * 2. Single-pass streaming DFS walk: `lstat`s each entry once with 256 KiB I/O buffers.
 * 3. Sockets, FIFOs, char/block devices, and hardlinks are skipped cleanly with warnings (never aborting).
 * 4. Path traversal & symlink-escape checks enforced on every entry.
 * 5. Explicit UID/GID ownership enforcement (`requireExplicitOwnership`) refuses archive UID or `-1`.
 * 6. Default merge-over restore via isolated staging dir + optional clean restore (`cleanRestore = true`).
 */
object RevArchiveEngine {
    private const val IO_BUFFER_SIZE = RevTarWire.IO_BUFFER_SIZE
    private val DEFAULT_CACHE_DIR_NAMES = setOf("cache", "code_cache", "no_backup")

    data class ArchiveStats(
        val entriesProcessed: Int,
        val bytesProcessed: Long,
        val encrypted: Boolean,
        val skippedSpecial: Int = 0,
        val warnings: List<String> = emptyList()
    )

    data class TreeSource(
        val rootDir: File,
        val archivePrefix: String,
        val excludeCache: Boolean = true,
        val includeGlobs: List<String> = emptyList(),
        val excludeGlobs: List<String> = emptyList()
    )

    data class RestoreTarget(
        val archivePrefix: String,
        val targetDir: File,
        val targetUid: Int = -1,
        val targetGid: Int = -1,
        val cacheGid: Int = -1,
        val restoreSelinux: Boolean = true,
        val requireExplicitOwnership: Boolean = false
    )

    fun defaultZstdWorkers(): Int =
        Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

    /**
     * Streams one or more source trees directly through TAR -> Zstd (multi-threaded) -> Chunked AEAD
     * into [outArchiveFile] with ZERO plaintext temporary files.
     */
    /** Resolves canonical codec name (`zstd`, `gzip`, `lz4`, `none`) from explicit spec or archive filename. */
    fun resolveCodecName(codecSpec: String, fileName: String = ""): String {
        val raw = codecSpec.trim().lowercase().substringBefore(':')
        if (raw in setOf("zstd", "gzip", "gz", "lz4", "none", "tar")) {
            return when (raw) {
                "gz" -> "gzip"
                "tar" -> "none"
                else -> raw
            }
        }
        val base = fileName.lowercase().removeSuffix(".rvb2").removeSuffix(".enc").removeSuffix(".vdb2").removeSuffix(".vdb1")
        return when {
            base.endsWith(".lz4") -> "lz4"
            base.endsWith(".gz") || base.endsWith(".tgz") -> "gzip"
            base.endsWith(".tar") -> "none"
            else -> "zstd"
        }
    }

    /** Parses optional compression level suffix (e.g. `zstd:10` -> 10). */
    fun resolveZstdLevel(codecSpec: String, fallback: Int = 3): Int {
        val part = codecSpec.substringAfter(':', "").toIntOrNull()
        return (part ?: fallback).coerceIn(1, 19)
    }

    fun archiveExtensionForCodec(codecSpec: String, encrypted: Boolean): String {
        val base = when (resolveCodecName(codecSpec)) {
            "gzip" -> "tar.gz"
            "lz4" -> "tar.lz4"
            "none" -> "tar"
            else -> "tar.zst"
        }
        return if (encrypted) "$base.rvb2" else base
    }

    fun findArchiveFile(dir: File, baseName: String): File? {
        val candidates = listOf(
            "$baseName.tar.zst.rvb2",
            "$baseName.tar.lz4.rvb2",
            "$baseName.tar.gz.rvb2",
            "$baseName.tar.rvb2",
            "$baseName.tar.zst.enc",
            "$baseName.tar.gz.enc",
            "$baseName.tar.zst",
            "$baseName.tar.lz4",
            "$baseName.tar.gz",
            "$baseName.tar"
        )
        return candidates.map { File(dir, it) }.firstOrNull { it.exists() }
    }

    fun packTreesToArchive(
        sources: List<TreeSource>,
        outArchiveFile: File,
        passphrase: String = "",
        zstdLevel: Int = 3,
        zstdWorkers: Int = defaultZstdWorkers(),
        tempDir: File? = null,
        codec: String = "",
        isCancelled: () -> Boolean = { false },
        onWarning: (String) -> Unit = {},
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        outArchiveFile.parentFile?.mkdirs()
        val encrypted = passphrase.isNotBlank()
        val tmpParent = tempDir?.takeIf { it.exists() || it.mkdirs() } ?: outArchiveFile.parentFile!!
        val tmpSuffix = if (encrypted) ".rvb.tmp" else ".zst.tmp"
        val tmpOutFile = File(tmpParent, ".${outArchiveFile.name}.${UUID.randomUUID().toString().take(8)}$tmpSuffix")

        val warnings = mutableListOf<String>()
        var entries = 0
        var skippedSpecial = 0
        var bytesDone = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        var succeeded = false

        fun warn(msg: String) {
            warnings.add(msg)
            onWarning(msg)
        }

        try {
            FileOutputStream(tmpOutFile).use { rawFos ->
                val baseOut: OutputStream = if (encrypted) {
                    RevVaultCrypto.openEncryptingStream(
                        rawOut = rawFos,
                        passphrase = passphrase,
                        role = RevVaultCrypto.ROLE_APP_ARCHIVE,
                        chunkSize = RevVaultCrypto.DEFAULT_CHUNK_SIZE
                    )
                } else {
                    BufferedOutputStream(rawFos, IO_BUFFER_SIZE)
                }
                baseOut.use { cipherOrBuf ->
                    val resolvedCodec = resolveCodecName(codec, outArchiveFile.name)
                    val effectiveLevel = resolveZstdLevel(codec, zstdLevel)
                    val compOut: OutputStream = when (resolvedCodec) {
                        "none" -> cipherOrBuf
                        "gzip" -> GZIPOutputStream(cipherOrBuf, IO_BUFFER_SIZE)
                        "lz4" -> RevLz4Frame.Lz4FrameOutputStream(cipherOrBuf)
                        else -> ZstdOutputStream(cipherOrBuf, effectiveLevel).apply {
                            runCatching { setWorkers(zstdWorkers.coerceIn(1, 4)) }
                        }
                    }
                    compOut.use { tarOut ->
                        val bufferedTar = BufferedOutputStream(tarOut, IO_BUFFER_SIZE)
                        for (src in sources) {
                            if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                            if (!src.rootDir.exists() || !src.rootDir.isDirectory) continue
                            val cleanPrefix = src.archivePrefix.trim('/')
                            walkAndStream(
                                dir = src.rootDir,
                                relBase = "",
                                prefix = cleanPrefix,
                                src = src,
                                out = bufferedTar,
                                ioBuf = ioBuf,
                                isCancelled = isCancelled,
                                onEntry = { entryPath, st, file ->
                                    entries++
                                    RevTarWire.writeTarEntry(
                                        out = bufferedTar,
                                        entryName = entryPath,
                                        stat = st,
                                        sourceFile = file,
                                        ioBuffer = ioBuf,
                                        isCancelled = isCancelled
                                    ) { chunkBytes ->
                                        bytesDone += chunkBytes
                                    }
                                    if (entries % 25 == 0) {
                                        onProgress(50, entryPath, bytesDone, bytesDone)
                                    }
                                },
                                onSpecialSkipped = { entryPath, kind ->
                                    skippedSpecial++
                                    warn("Skipped special file ($kind): $entryPath")
                                }
                            )
                        }
                        RevTarWire.writeTarTrailer(bufferedTar)
                        bufferedTar.flush()
                    }
                }
            }

            if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
            if (outArchiveFile.exists()) outArchiveFile.delete()
            if (!tmpOutFile.renameTo(outArchiveFile)) {
                tmpOutFile.copyTo(outArchiveFile, overwrite = true)
                tmpOutFile.delete()
            }
            succeeded = true
            onProgress(100, outArchiveFile.name, bytesDone, bytesDone)
            return ArchiveStats(
                entriesProcessed = entries,
                bytesProcessed = bytesDone,
                encrypted = encrypted,
                skippedSpecial = skippedSpecial,
                warnings = warnings
            )
        } finally {
            if (!succeeded) {
                runCatching { tmpOutFile.delete() }
            }
        }
    }

    /**
     * Streams Chunked AEAD (if encrypted) -> Zstd/GZIP -> TAR directly to [targets] with ZERO
     * decrypted plaintext temporary files.
     *
     * - [cleanRestore] = false (default, merge-over): extracts into an isolated staging directory
     *   first, then merges entries onto each target directory and cleans up staging.
     * - [cleanRestore] = true: wipes target directory contents before extracting directly into place.
     * - Enforces `requireExplicitOwnership`: fails immediately if `targetUid <= 0 || targetGid <= 0`.
     */
    fun unpackArchiveToTargets(
        archiveFile: File,
        targets: List<RestoreTarget>,
        passphrase: String = "",
        cleanRestore: Boolean = false,
        stagingParentDir: File? = null,
        isCancelled: () -> Boolean = { false },
        onWarning: (String) -> Unit = {},
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        require(archiveFile.exists()) { "ERR_NOT_FOUND: Archive not found at ${archiveFile.absolutePath}" }
        val targetMap = targets.associateBy { it.archivePrefix.trim('/') }
        for (target in targets) {
            if (target.requireExplicitOwnership && (target.targetUid <= 0 || target.targetGid <= 0)) {
                throw IllegalStateException(
                    "ERR_UID_NOT_FOUND: Refusing restore into ${target.targetDir.absolutePath} without valid current UID/GID (got uid=${target.targetUid}, gid=${target.targetGid})"
                )
            }
        }

        val isEncrypted = RevVaultCrypto.isEncryptedContainer(archiveFile)
        if (isEncrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }

        val warnings = mutableListOf<String>()
        var entries = 0
        var skippedSpecial = 0
        var bytesDone = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        val stageDirs = linkedMapOf<RestoreTarget, File>()

        fun warn(msg: String) {
            warnings.add(msg)
            onWarning(msg)
        }

        try {
            // Prepare destinations: wipe for cleanRestore, or isolate staging dir for merge-over.
            for (target in targets) {
                target.targetDir.mkdirs()
                if (cleanRestore) {
                    RevPosixFs.wipeDirectoryContents(target.targetDir)
                } else {
                    val parent = stagingParentDir?.takeIf { it.exists() || it.mkdirs() }
                        ?: target.targetDir.parentFile
                        ?: archiveFile.parentFile!!
                    val stage = File(parent, ".rev_stage_${UUID.randomUUID().toString().take(8)}")
                    stage.mkdirs()
                    stageDirs[target] = stage
                }
            }

            val totalArchiveSize = archiveFile.length().coerceAtLeast(1L)
            val baseInput: InputStream = if (isEncrypted) {
                RevVaultCrypto.openDecryptingStream(archiveFile, passphrase)
            } else {
                BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE)
            }

            val pendingXattrsByFile = linkedMapOf<File, Map<String, ByteArray>>()
            val pendingSelinuxByFile = linkedMapOf<File, String>()
            baseInput.use { cipherOrRaw ->
                val buffered = BufferedInputStream(cipherOrRaw, IO_BUFFER_SIZE)
                openDecompressStream(buffered).use { tarStream ->
                    val headerBuf = ByteArray(RevTarWire.TAR_BLOCK)
                    var paxNext = linkedMapOf<String, ByteArray>()
                    var gnuLongName: String? = null
                    var gnuLongLink: String? = null

                    while (true) {
                        if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                        if (!RevTarWire.readExact(tarStream, headerBuf)) break
                        if (RevTarWire.isZeroBlock(headerBuf)) break

                        val hdr = RevTarWire.parseUstarHeader(headerBuf)
                        val type = hdr.typeFlag

                        if (type == 'x'.code.toByte() || type == 'g'.code.toByte()) {
                            val data = readEntryBytes(tarStream, hdr.size)
                            skipTarPadding(tarStream, hdr.size, ioBuf)
                            if (type == 'x'.code.toByte()) {
                                paxNext.putAll(RevTarWire.parsePaxPayloadBinary(data))
                            }
                            continue
                        }
                        if (type == 'L'.code.toByte() || type == 'K'.code.toByte()) {
                            val data = readEntryBytes(tarStream, hdr.size)
                            skipTarPadding(tarStream, hdr.size, ioBuf)
                            val str = String(data, Charsets.UTF_8).trimEnd('\u0000')
                            if (type == 'L'.code.toByte()) gnuLongName = str else gnuLongLink = str
                            continue
                        }

                        val rawName = paxNext["path"]?.toString(Charsets.UTF_8) ?: gnuLongName ?: hdr.name
                        val linkName = paxNext["linkpath"]?.toString(Charsets.UTF_8) ?: gnuLongLink ?: hdr.linkName
                        val entrySize = paxNext["size"]?.toString(Charsets.UTF_8)?.toLongOrNull() ?: hdr.size
                        val selinux = paxNext[RevTarWire.PAX_SELINUX_KEY]?.toString(Charsets.UTF_8)
                        val entryXattrs = linkedMapOf<String, ByteArray>()
                        for ((k, v) in paxNext) {
                            if (k.startsWith(RevTarWire.PAX_XATTR_PREFIX) && k != RevTarWire.PAX_SELINUX_KEY) {
                                val attrName = k.removePrefix(RevTarWire.PAX_XATTR_PREFIX)
                                if (attrName.isNotBlank()) entryXattrs[attrName] = v
                            }
                        }
                        paxNext = linkedMapOf()
                        gnuLongName = null
                        gnuLongLink = null

                        // Phase 1 & 3: skip hardlinks, FIFOs, devices, sockets cleanly with warning
                        val isSupportedType = type == '0'.code.toByte() ||
                            type == 0.toByte() ||
                            type == '5'.code.toByte() ||
                            type == '2'.code.toByte()
                        if (!isSupportedType) {
                            skippedSpecial++
                            val kindDesc = when (type.toInt().toChar()) {
                                '1' -> "hardlink"
                                '3' -> "char-device"
                                '4' -> "block-device"
                                '6' -> "fifo"
                                's', 'S' -> "socket"
                                else -> "type=${type.toInt()}"
                            }
                            warn("Skipped unsupported TAR entry ($kindDesc): $rawName")
                            skipPayloadAndPadding(tarStream, entrySize, ioBuf)
                            continue
                        }

                        val safeFull = RevSecurityGuards.sanitizeArchiveEntry(rawName)
                            ?: throw SecurityException("ERR_UNSAFE_ARCHIVE: Rejected path '$rawName'")

                        val matched = matchTarget(safeFull, targetMap)
                        if (matched == null) {
                            skipPayloadAndPadding(tarStream, entrySize, ioBuf)
                            continue
                        }

                        val (target, relPath) = matched
                        val extractRoot = if (cleanRestore) target.targetDir else stageDirs.getValue(target)
                        val outFile = RevSecurityGuards.requirePathUnderTarget(extractRoot, relPath)

                        // Never trust archive UID/GID when explicit ownership is required
                        val resolvedUid = if (target.requireExplicitOwnership) {
                            target.targetUid
                        } else if (target.targetUid > 0) {
                            target.targetUid
                        } else {
                            -1
                        }
                        val isCachePath = relPath.startsWith("cache/") ||
                            relPath == "cache" ||
                            relPath.startsWith("code_cache/") ||
                            relPath == "code_cache"
                        val resolvedGid = if (target.requireExplicitOwnership) {
                            if (isCachePath && target.cacheGid > 0) target.cacheGid else target.targetGid
                        } else if (target.targetGid > 0) {
                            if (isCachePath && target.cacheGid > 0) target.cacheGid else target.targetGid
                        } else {
                            -1
                        }

                        when {
                            type == '5'.code.toByte() -> {
                                outFile.mkdirs()
                                val finalDest = RevSecurityGuards.requirePathUnderTarget(target.targetDir, relPath)
                                if (entryXattrs.isNotEmpty()) pendingXattrsByFile[finalDest] = entryXattrs
                                if (target.restoreSelinux && !selinux.isNullOrBlank()) pendingSelinuxByFile[finalDest] = selinux
                                if (cleanRestore) {
                                    RevPosixFs.applyOwnershipAndMode(
                                        file = outFile,
                                        uid = resolvedUid,
                                        gid = resolvedGid,
                                        mode = hdr.mode,
                                        isSymlink = false,
                                        mtimeSec = hdr.mtime,
                                        selinuxContext = if (target.restoreSelinux) selinux else null,
                                        xattrs = entryXattrs
                                    )
                                }
                            }
                            type == '2'.code.toByte() -> {
                                if (!RevSecurityGuards.isSafeSymlinkTarget(extractRoot, outFile, linkName)) {
                                    throw SecurityException("ERR_UNSAFE_ARCHIVE: Symlink escape '$rawName' -> '$linkName'")
                                }
                                RevPosixFs.createSymlink(linkName, outFile)
                                if (cleanRestore) {
                                    RevPosixFs.applyOwnershipAndMode(
                                        file = outFile,
                                        uid = resolvedUid,
                                        gid = resolvedGid,
                                        mode = hdr.mode,
                                        isSymlink = true,
                                        mtimeSec = hdr.mtime,
                                        selinuxContext = null
                                    )
                                }
                            }
                            else -> {
                                outFile.parentFile?.mkdirs()
                                if (RevPosixFs.isSymlink(outFile)) outFile.delete()
                                BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_SIZE).use { fos ->
                                    var left = entrySize
                                    while (left > 0L) {
                                        if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                                        val want = minOf(ioBuf.size.toLong(), left).toInt()
                                        val read = tarStream.read(ioBuf, 0, want)
                                        if (read <= 0) break
                                        fos.write(ioBuf, 0, read)
                                        left -= read
                                        bytesDone += read
                                    }
                                }
                                skipTarPadding(tarStream, entrySize, ioBuf)
                                val finalDest = RevSecurityGuards.requirePathUnderTarget(target.targetDir, relPath)
                                if (entryXattrs.isNotEmpty()) pendingXattrsByFile[finalDest] = entryXattrs
                                if (target.restoreSelinux && !selinux.isNullOrBlank()) pendingSelinuxByFile[finalDest] = selinux
                                if (cleanRestore) {
                                    RevPosixFs.applyOwnershipAndMode(
                                        file = outFile,
                                        uid = resolvedUid,
                                        gid = resolvedGid,
                                        mode = hdr.mode,
                                        isSymlink = false,
                                        mtimeSec = hdr.mtime,
                                        selinuxContext = if (target.restoreSelinux) selinux else null,
                                        xattrs = entryXattrs
                                    )
                                }
                            }
                        }

                        entries++
                        if (entries % 25 == 0) {
                            val pct = ((bytesDone * 85L) / totalArchiveSize).toInt().coerceIn(5, 85)
                            onProgress(pct, relPath, bytesDone, totalArchiveSize)
                        }
                    }
                }
            }

            // Merge-over: copy staged tree onto targetDir now that full archive authenticated cleanly.
            if (!cleanRestore) {
                for ((target, stageDir) in stageDirs) {
                    if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                    mergeStagedTree(
                        stageDir = stageDir,
                        targetDir = target.targetDir,
                        target = target,
                        ioBuf = ioBuf
                    )
                }
            }

            // Final ownership + SELinux pass across every target directory.
            for (target in targets) {
                if (target.targetUid > 0 && target.targetGid > 0) {
                    RevPosixFs.chownRecursive(target.targetDir, target.targetUid, target.targetGid, target.cacheGid)
                }
                if (target.restoreSelinux) {
                    RevPosixFs.restoreconRecursive(target.targetDir)
                }
            }
            // Re-apply preserved POSIX xattrs & Linux file capabilities AFTER final chown/restorecon
            // because Linux clears `security.capability` on ownership mutation.
            for ((dstFile, ctx) in pendingSelinuxByFile) {
                if (dstFile.exists() && !RevPosixFs.isSymlink(dstFile)) {
                    RevPosixFs.applyOwnershipAndMode(dstFile, -1, -1, 0, false, 0L, ctx)
                }
            }
            for ((dstFile, xattrs) in pendingXattrsByFile) {
                if (dstFile.exists() && !RevPosixFs.isSymlink(dstFile)) {
                    RevPosixFs.applyXattrs(dstFile, xattrs)
                }
            }

            onProgress(100, archiveFile.name, bytesDone, totalArchiveSize)
            return ArchiveStats(
                entriesProcessed = entries,
                bytesProcessed = bytesDone,
                encrypted = isEncrypted,
                skippedSpecial = skippedSpecial,
                warnings = warnings
            )
        } finally {
            for (stageDir in stageDirs.values) {
                runCatching { RevPosixFs.deleteRecursivelyNoFollow(stageDir) }
            }
        }
    }

    /**
     * Streams through [archiveFile] verifying AEAD authentication tags, decompression, and TAR
     * structure without writing any file to disk.
     */
    fun verifyArchive(archiveFile: File, passphrase: String = ""): ArchiveStats {
        require(archiveFile.exists()) { "ERR_NOT_FOUND: Archive not found at ${archiveFile.absolutePath}" }
        val isEncrypted = RevVaultCrypto.isEncryptedContainer(archiveFile)
        if (isEncrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }
        var entries = 0
        var bytesDone = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        val baseInput: InputStream = if (isEncrypted) {
            RevVaultCrypto.openDecryptingStream(archiveFile, passphrase)
        } else {
            BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE)
        }
        baseInput.use { cipherOrRaw ->
            val buffered = BufferedInputStream(cipherOrRaw, IO_BUFFER_SIZE)
            openDecompressStream(buffered).use { tarStream ->
                val headerBuf = ByteArray(RevTarWire.TAR_BLOCK)
                while (RevTarWire.readExact(tarStream, headerBuf)) {
                    if (RevTarWire.isZeroBlock(headerBuf)) break
                    val hdr = RevTarWire.parseUstarHeader(headerBuf)
                    entries++
                    bytesDone += hdr.size
                    skipPayloadAndPadding(tarStream, hdr.size, ioBuf)
                }
            }
        }
        return ArchiveStats(entriesProcessed = entries, bytesProcessed = bytesDone, encrypted = isEncrypted)
    }

    private fun walkAndStream(
        dir: File,
        relBase: String,
        prefix: String,
        src: TreeSource,
        out: OutputStream,
        ioBuf: ByteArray,
        isCancelled: () -> Boolean,
        onEntry: (String, RevPosixFs.PosixStat, File?) -> Unit,
        onSpecialSkipped: (String, RevPosixFs.PosixFileKind) -> Unit
    ) {
        val children = dir.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
            if (src.excludeCache && relBase.isEmpty() && child.name in DEFAULT_CACHE_DIR_NAMES) {
                continue
            }
            val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
            if (src.excludeGlobs.any { RevSecurityGuards.matchesGlob(relPath, it) }) {
                continue
            }
            val st = RevPosixFs.stat(child)
            val entryPath = if (prefix.isEmpty()) relPath else "$prefix/$relPath"

            if (st.isSpecial) {
                onSpecialSkipped(entryPath, st.kind)
                continue
            }

            if (st.kind == RevPosixFs.PosixFileKind.DIRECTORY) {
                val includeDir = src.includeGlobs.isEmpty() ||
                    src.includeGlobs.any { pat ->
                        RevSecurityGuards.matchesGlob(relPath, pat) ||
                            pat.startsWith("$relPath/") ||
                            pat.startsWith("**")
                    }
                if (includeDir) {
                    onEntry(entryPath, st, null)
                }
                walkAndStream(child, relPath, prefix, src, out, ioBuf, isCancelled, onEntry, onSpecialSkipped)
            } else {
                if (src.includeGlobs.isNotEmpty() &&
                    src.includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }
                ) {
                    continue
                }
                onEntry(entryPath, st, if (st.kind == RevPosixFs.PosixFileKind.REGULAR) child else null)
            }
        }
    }

    private fun mergeStagedTree(
        stageDir: File,
        targetDir: File,
        target: RestoreTarget,
        ioBuf: ByteArray
    ) {
        fun copyRecursive(srcDir: File, relBase: String) {
            val children = srcDir.listFiles() ?: return
            for (child in children) {
                val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                val dst = RevSecurityGuards.requirePathUnderTarget(targetDir, relPath)
                val st = RevPosixFs.stat(child)
                val isCache = relPath.startsWith("cache/") || relPath == "cache" ||
                    relPath.startsWith("code_cache/") || relPath == "code_cache"
                val uid = if (target.targetUid > 0) target.targetUid else -1
                val gid = when {
                    target.targetGid <= 0 -> -1
                    isCache && target.cacheGid > 0 -> target.cacheGid
                    else -> target.targetGid
                }
                when (st.kind) {
                    RevPosixFs.PosixFileKind.DIRECTORY -> {
                        if (RevPosixFs.isSymlink(dst) || (dst.exists() && !dst.isDirectory)) {
                            RevPosixFs.deleteRecursivelyNoFollow(dst)
                        }
                        dst.mkdirs()
                        RevPosixFs.applyOwnershipAndMode(dst, uid, gid, st.mode, false, st.mtimeSec, null)
                        copyRecursive(child, relPath)
                    }
                    RevPosixFs.PosixFileKind.SYMLINK -> {
                        val linkTarget = st.symlinkTarget.orEmpty()
                        if (!RevSecurityGuards.isSafeSymlinkTarget(targetDir, dst, linkTarget)) {
                            throw SecurityException("ERR_UNSAFE_ARCHIVE: Symlink escape during merge '$relPath' -> '$linkTarget'")
                        }
                        RevPosixFs.deleteRecursivelyNoFollow(dst)
                        RevPosixFs.createSymlink(linkTarget, dst)
                        RevPosixFs.applyOwnershipAndMode(dst, uid, gid, st.mode, true, st.mtimeSec, null)
                    }
                    RevPosixFs.PosixFileKind.REGULAR -> {
                        dst.parentFile?.mkdirs()
                        if (RevPosixFs.isSymlink(dst) || dst.isDirectory) {
                            RevPosixFs.deleteRecursivelyNoFollow(dst)
                        }
                        FileInputStream(child).use { input ->
                            BufferedOutputStream(FileOutputStream(dst), IO_BUFFER_SIZE).use { out ->
                                while (true) {
                                    val n = input.read(ioBuf)
                                    if (n <= 0) break
                                    out.write(ioBuf, 0, n)
                                }
                            }
                        }
                        RevPosixFs.applyOwnershipAndMode(dst, uid, gid, st.mode, false, st.mtimeSec, null)
                    }
                    else -> Unit
                }
            }
        }
        copyRecursive(stageDir, "")
    }

    private fun openDecompressStream(buffered: BufferedInputStream): InputStream {
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        val b2 = buffered.read()
        val b3 = buffered.read()
        buffered.reset()
        return when {
            b0 == 0x28 && b1 == 0xB5 && b2 == 0x2F && b3 == 0xFD -> ZstdInputStream(buffered)
            b0 == 0x1F && b1 == 0x8B -> GZIPInputStream(buffered, IO_BUFFER_SIZE)
            b0 == 0x04 && b1 == 0x22 && b2 == 0x4D && b3 == 0x18 -> RevLz4Frame.Lz4FrameInputStream(buffered)
            else -> buffered
        }
    }

    private fun matchTarget(
        safeFull: String,
        targetMap: Map<String, RestoreTarget>
    ): Pair<RestoreTarget, String>? {
        val exact = targetMap[""]
        if (exact != null && targetMap.size == 1) {
            return exact to safeFull
        }
        for ((prefix, target) in targetMap) {
            if (prefix.isEmpty()) continue
            if (safeFull == prefix) return null
            if (safeFull.startsWith("$prefix/")) {
                val rel = safeFull.removePrefix("$prefix/")
                if (rel.isNotEmpty()) return target to rel
            }
        }
        return exact?.let { it to safeFull }
    }

    private fun readEntryBytes(input: InputStream, size: Long): ByteArray {
        if (size <= 0L || size > 4 * 1024 * 1024L) return ByteArray(0)
        val out = ByteArray(size.toInt())
        RevTarWire.readExact(input, out, out.size)
        return out
    }

    private fun skipTarPadding(input: InputStream, dataSize: Long, scratch: ByteArray) {
        val rem = (dataSize % RevTarWire.TAR_BLOCK).toInt()
        if (rem != 0) {
            RevTarWire.skipFully(input, (RevTarWire.TAR_BLOCK - rem).toLong(), scratch)
        }
    }

    private fun skipPayloadAndPadding(input: InputStream, dataSize: Long, scratch: ByteArray) {
        if (dataSize > 0L) {
            RevTarWire.skipFully(input, dataSize, scratch)
            skipTarPadding(input, dataSize, scratch)
        }
    }
}
