package com.revbackup.core.archive

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * RevCore streaming POSIX TAR + PAX + Zstandard (.tar.zst) & RVB2 archive engine.
 * Preserves symlinks, POSIX uid/gid/mode/mtime, arbitrarily long paths via PAX headers,
 * and SELinux contexts (SCHILY.xattr.security.selinux).
 */
object RevArchiveEngine {
    private const val TAR_BLOCK = 512
    private const val PAX_SELINUX_KEY = "SCHILY.xattr.security.selinux"

    data class ArchiveStats(
        val entriesProcessed: Int,
        val bytesProcessed: Long,
        val encrypted: Boolean
    )

    data class TreeSource(
        val rootDir: File,
        val archivePrefix: String,
        val excludeCache: Boolean = true
    )

    data class RestoreTarget(
        val archivePrefix: String,
        val targetDir: File,
        val targetUid: Int = -1,
        val targetGid: Int = -1,
        val cacheGid: Int = -1,
        val restoreSelinux: Boolean = true
    )

    fun packTreesToArchive(
        sources: List<TreeSource>,
        outArchiveFile: File,
        passphrase: String = "",
        zstdLevel: Int = 3,
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        outArchiveFile.parentFile?.mkdirs()
        val encrypted = passphrase.isNotBlank()
        val rawZstFile = if (encrypted) {
            File(outArchiveFile.parentFile, ".${outArchiveFile.name}.plain.zst.tmp")
        } else {
            File(outArchiveFile.parentFile, ".${outArchiveFile.name}.tmp")
        }

        val collected = mutableListOf<Pair<String, File>>()
        var totalBytes = 0L
        for (src in sources) {
            if (!src.rootDir.exists() || !src.rootDir.isDirectory) continue
            val prefix = src.archivePrefix.trim('/')
            collectEntries(src.rootDir, src.rootDir, prefix, src.excludeCache, collected)
        }
        collected.forEach { (_, f) ->
            val st = RevPosixFs.stat(f)
            if (!st.isDir && !st.isSymlink) totalBytes += st.size
        }

        var bytesDone = 0L
        var entriesWritten = 0
        var succeeded = false
        try {
            ZstdOutputStream(BufferedOutputStream(FileOutputStream(rawZstFile), 64 * 1024), zstdLevel.coerceIn(1, 19)).use { zout ->
                val buf = ByteArray(64 * 1024)
                val totalCount = collected.size.coerceAtLeast(1)
                for ((idx, pair) in collected.withIndex()) {
                    val (relPath, file) = pair
                    val st = RevPosixFs.stat(file)
                    val entryPath = if (st.isDir && !relPath.endsWith("/")) "$relPath/" else relPath

                    writePaxAndUstarEntry(
                        out = zout,
                        entryPath = entryPath,
                        stat = st,
                        file = file,
                        buf = buf,
                        onBytesCopied = { n ->
                            bytesDone += n
                            val pct = if (totalBytes > 0L) {
                                ((bytesDone * (if (encrypted) 80 else 95)) / totalBytes).toInt().coerceIn(1, 95)
                            } else {
                                (((idx + 1) * 95) / totalCount).coerceIn(1, 95)
                            }
                            onProgress(pct, relPath, bytesDone, totalBytes)
                        }
                    )
                    entriesWritten++
                    if (st.isDir || st.isSymlink) {
                        val pct = (((idx + 1) * (if (encrypted) 80 else 95)) / totalCount).coerceIn(1, 95)
                        onProgress(pct, relPath, bytesDone, totalBytes)
                    }
                }
                zout.write(ByteArray(1024))
                zout.flush()
            }

            if (encrypted) {
                onProgress(85, "encrypting", bytesDone, totalBytes)
                RevVaultCrypto.encryptFile(
                    inputFile = rawZstFile,
                    outputFile = outArchiveFile,
                    passphrase = passphrase,
                    role = RevVaultCrypto.ROLE_ARCHIVE
                )
            } else {
                if (outArchiveFile.exists()) outArchiveFile.delete()
                if (!rawZstFile.renameTo(outArchiveFile)) {
                    rawZstFile.copyTo(outArchiveFile, overwrite = true)
                    rawZstFile.delete()
                }
            }
            onProgress(100, "complete", bytesDone, totalBytes)
            succeeded = true
            return ArchiveStats(entriesWritten, bytesDone, encrypted)
        } finally {
            if (!succeeded || encrypted) rawZstFile.delete()
        }
    }

    fun unpackArchiveToTargets(
        archiveFile: File,
        targets: List<RestoreTarget>,
        passphrase: String = "",
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        require(archiveFile.isFile) { "ERR_IO: Archive missing: ${archiveFile.name}" }
        val isEncrypted = RevVaultCrypto.isEncryptedVaultFile(archiveFile)
        val plainArchive: File
        var tempPlain: File? = null
        if (isEncrypted) {
            onProgress(5, "decrypting", 0L, archiveFile.length())
            tempPlain = File.createTempFile("rev_dec_", ".tar.zst", archiveFile.parentFile ?: File("/tmp"))
            RevVaultCrypto.decryptFile(
                inputFile = archiveFile,
                outputFile = tempPlain,
                passphrase = passphrase,
                expectedRole = RevVaultCrypto.ROLE_ARCHIVE
            )
            plainArchive = tempPlain
        } else {
            plainArchive = archiveFile
        }

        val totalSize = plainArchive.length().coerceAtLeast(1L)
        var entriesRestored = 0
        var bytesRestored = 0L
        val deferredDirMeta = mutableListOf<Pair<File, DeferredMeta>>()

        try {
            val lower = plainArchive.name.lowercase()
            val stream: InputStream = when {
                lower.endsWith(".tar.gz") || lower.endsWith(".tgz") ->
                    GZIPInputStream(BufferedInputStream(FileInputStream(plainArchive), 64 * 1024))
                lower.endsWith(".tar") ->
                    BufferedInputStream(FileInputStream(plainArchive), 64 * 1024)
                else ->
                    ZstdInputStream(BufferedInputStream(FileInputStream(plainArchive), 64 * 1024))
            }

            stream.use { tarIn ->
                val header = ByteArray(TAR_BLOCK)
                var gnuLongName: String? = null
                var gnuLongLink: String? = null
                var paxAttrs: Map<String, String> = emptyMap()
                val copyBuf = ByteArray(64 * 1024)

                while (true) {
                    val readHdr = readFullyOrEof(tarIn, header)
                    if (readHdr == 0 || isAllZero(header)) break
                    if (readHdr < TAR_BLOCK) error("ERR_CORRUPT_ARCHIVE: Truncated tar header")

                    val typeFlag = header[156].toInt().toChar()
                    val size = parseOctal(header, 124, 12).coerceAtLeast(0L)

                    if (typeFlag == 'L' || typeFlag == 'K') {
                        val metaStr = readEntryBytes(tarIn, size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                        skipTarPadding(tarIn, size)
                        if (typeFlag == 'L') gnuLongName = metaStr else gnuLongLink = metaStr
                        continue
                    }
                    if (typeFlag == 'x') {
                        val paxBytes = readEntryBytes(tarIn, size)
                        skipTarPadding(tarIn, size)
                        paxAttrs = parsePaxRecords(paxBytes)
                        continue
                    }
                    if (typeFlag == 'g') {
                        skipBytes(tarIn, size)
                        skipTarPadding(tarIn, size)
                        continue
                    }

                    val headerName = buildHeaderName(header)
                    val rawName = paxAttrs["path"] ?: gnuLongName ?: headerName
                    val rawLink = paxAttrs["linkpath"] ?: gnuLongLink ?: parseNullTermString(header, 157, 100)
                    val mode = parseOctal(header, 100, 8).toInt()
                    val origUid = paxAttrs["uid"]?.toIntOrNull() ?: parseOctal(header, 108, 8).toInt()
                    val origGid = paxAttrs["gid"]?.toIntOrNull() ?: parseOctal(header, 116, 8).toInt()
                    val mtimeSec = paxAttrs["mtime"]?.substringBefore('.')?.toLongOrNull() ?: parseOctal(header, 136, 12)
                    val selinuxCtx = paxAttrs[PAX_SELINUX_KEY]

                    gnuLongName = null
                    gnuLongLink = null
                    paxAttrs = emptyMap()

                    when (typeFlag) {
                        '1' -> throw SecurityException("ERR_UNSAFE_ARCHIVE: Hard-link entry rejected: $rawName")
                        '3', '4', '6' -> throw SecurityException("ERR_UNSAFE_ARCHIVE: Special device/FIFO entry rejected: $rawName")
                    }

                    val cleanPath = RevSecurityGuards.sanitizeArchiveEntry(rawName)
                        ?: throw SecurityException("ERR_UNSAFE_ARCHIVE: Rejected entry '$rawName'")

                    val matched = matchTarget(cleanPath, targets)
                    if (matched == null) {
                        if (size > 0L) {
                            skipBytes(tarIn, size)
                            skipTarPadding(tarIn, size)
                        }
                        continue
                    }
                    val (target, relInTarget) = matched
                    if (relInTarget.isEmpty()) {
                        if (size > 0L) {
                            skipBytes(tarIn, size)
                            skipTarPadding(tarIn, size)
                        }
                        continue
                    }

                    val outFile = RevSecurityGuards.requirePathUnderTarget(target.targetDir, relInTarget)
                    val effectiveUid = if (target.targetUid >= 0) target.targetUid else origUid
                    val isCacheSubtree = relInTarget == "cache" || relInTarget.startsWith("cache/") ||
                        relInTarget == "code_cache" || relInTarget.startsWith("code_cache/")
                    val effectiveGid = when {
                        isCacheSubtree && target.cacheGid >= 0 -> target.cacheGid
                        target.targetGid >= 0 -> target.targetGid
                        else -> origGid
                    }
                    val effectiveSelinux = if (target.restoreSelinux) selinuxCtx else null

                    when (typeFlag) {
                        '5' -> {
                            outFile.mkdirs()
                            deferredDirMeta += outFile to DeferredMeta(effectiveUid, effectiveGid, mode, mtimeSec, effectiveSelinux)
                            entriesRestored++
                        }
                        '2' -> {
                            if (!RevSecurityGuards.isSafeSymlinkTarget(target.targetDir, outFile, rawLink)) {
                                throw SecurityException("ERR_UNSAFE_ARCHIVE: Symlink escape '$cleanPath' -> '$rawLink'")
                            }
                            RevPosixFs.createSymlink(rawLink, outFile)
                            RevPosixFs.applyOwnershipAndMode(
                                file = outFile,
                                uid = effectiveUid,
                                gid = effectiveGid,
                                mode = mode,
                                isSymlink = true,
                                mtimeSec = mtimeSec,
                                selinuxContext = null
                            )
                            entriesRestored++
                        }
                        '0', '\u0000' -> {
                            outFile.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                                var remaining = size
                                while (remaining > 0L) {
                                    val toRead = minOf(copyBuf.size.toLong(), remaining).toInt()
                                    val n = tarIn.read(copyBuf, 0, toRead)
                                    if (n <= 0) error("ERR_CORRUPT_ARCHIVE: Unexpected EOF reading $cleanPath")
                                    out.write(copyBuf, 0, n)
                                    remaining -= n
                                    bytesRestored += n
                                }
                            }
                            skipTarPadding(tarIn, size)
                            RevPosixFs.applyOwnershipAndMode(
                                file = outFile,
                                uid = effectiveUid,
                                gid = effectiveGid,
                                mode = mode,
                                isSymlink = false,
                                mtimeSec = mtimeSec,
                                selinuxContext = effectiveSelinux
                            )
                            entriesRestored++
                            val pct = ((bytesRestored * 90) / totalSize).toInt().coerceIn(5, 95)
                            onProgress(pct, cleanPath, bytesRestored, totalSize)
                        }
                        else -> {
                            if (size > 0L) {
                                skipBytes(tarIn, size)
                                skipTarPadding(tarIn, size)
                            }
                        }
                    }
                }
            }

            // Apply directory metadata deepest-first so mtimes and read-only dirs don't block children
            deferredDirMeta.sortedByDescending { it.first.absolutePath.length }.forEach { (dir, meta) ->
                RevPosixFs.applyOwnershipAndMode(
                    file = dir,
                    uid = meta.uid,
                    gid = meta.gid,
                    mode = meta.mode,
                    isSymlink = false,
                    mtimeSec = meta.mtimeSec,
                    selinuxContext = meta.selinux
                )
            }

            targets.forEach { t ->
                if (t.restoreSelinux && t.targetDir.exists()) {
                    RevPosixFs.restoreconRecursive(t.targetDir)
                }
            }
            onProgress(100, "complete", bytesRestored, totalSize)
            return ArchiveStats(entriesRestored, bytesRestored, isEncrypted)
        } finally {
            tempPlain?.delete()
        }
    }

    private data class DeferredMeta(
        val uid: Int,
        val gid: Int,
        val mode: Int,
        val mtimeSec: Long,
        val selinux: String?
    )

    private fun matchTarget(cleanPath: String, targets: List<RestoreTarget>): Pair<RestoreTarget, String>? {
        for (t in targets) {
            val prefix = t.archivePrefix.trim('/')
            if (prefix.isEmpty()) return t to cleanPath
            if (cleanPath == prefix) return t to ""
            if (cleanPath.startsWith("$prefix/")) {
                return t to cleanPath.removePrefix("$prefix/")
            }
        }
        return null
    }

    private fun collectEntries(
        rootDir: File,
        current: File,
        prefix: String,
        excludeCache: Boolean,
        out: MutableList<Pair<String, File>>
    ) {
        val children = current.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            val relFromRoot = child.relativeTo(rootDir).invariantSeparatorsPath
            if (excludeCache && (relFromRoot == "cache" || relFromRoot == "code_cache" || relFromRoot == "no_backup")) {
                continue
            }
            val archiveRel = if (prefix.isEmpty()) relFromRoot else "$prefix/$relFromRoot"
            out += archiveRel to child
            if (!RevPosixFs.isSymlink(child) && child.isDirectory) {
                collectEntries(rootDir, child, prefix, excludeCache, out)
            }
        }
    }

    private fun writePaxAndUstarEntry(
        out: OutputStream,
        entryPath: String,
        stat: RevPosixFs.PosixStat,
        file: File,
        buf: ByteArray,
        onBytesCopied: (Long) -> Unit
    ) {
        val paxSb = StringBuilder()
        val pathBytes = entryPath.toByteArray(Charsets.UTF_8)
        if (pathBytes.size > 100) {
            appendPaxLine(paxSb, "path", entryPath)
        }
        val linkTarget = stat.symlinkTarget.orEmpty()
        if (stat.isSymlink && linkTarget.toByteArray(Charsets.UTF_8).size > 100) {
            appendPaxLine(paxSb, "linkpath", linkTarget)
        }
        if (!stat.selinuxContext.isNullOrBlank()) {
            appendPaxLine(paxSb, PAX_SELINUX_KEY, stat.selinuxContext)
        }
        if (stat.uid > 0x1FFFFF) appendPaxLine(paxSb, "uid", stat.uid.toString())
        if (stat.gid > 0x1FFFFF) appendPaxLine(paxSb, "gid", stat.gid.toString())

        if (paxSb.isNotEmpty()) {
            val paxBytes = paxSb.toString().toByteArray(Charsets.UTF_8)
            val paxName = "PaxHeader/" + entryPath.takeLast(80)
            val paxHdr = buildUstarHeader(
                name = paxName,
                mode = 0b110100100,
                uid = 0,
                gid = 0,
                size = paxBytes.size.toLong(),
                mtime = stat.mtimeSec,
                typeFlag = 'x',
                linkTarget = ""
            )
            out.write(paxHdr)
            out.write(paxBytes)
            val rem = paxBytes.size % TAR_BLOCK
            if (rem != 0) out.write(ByteArray(TAR_BLOCK - rem))
        }

        val typeFlag = when {
            stat.isSymlink -> '2'
            stat.isDir -> '5'
            else -> '0'
        }
        val safeShortName = if (pathBytes.size <= 100) entryPath else String(pathBytes, 0, 99, Charsets.UTF_8)
        val safeShortLink = if (linkTarget.toByteArray(Charsets.UTF_8).size <= 100) linkTarget else linkTarget.take(99)
        val dataSize = if (stat.isDir || stat.isSymlink) 0L else stat.size

        val header = buildUstarHeader(
            name = safeShortName,
            mode = stat.mode,
            uid = stat.uid.coerceIn(0, 0x1FFFFF),
            gid = stat.gid.coerceIn(0, 0x1FFFFF),
            size = dataSize,
            mtime = stat.mtimeSec,
            typeFlag = typeFlag,
            linkTarget = safeShortLink
        )
        out.write(header)

        if (typeFlag == '0' && dataSize > 0L) {
            var remaining = dataSize
            BufferedInputStream(FileInputStream(file), buf.size).use { input ->
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                    onBytesCopied(n.toLong())
                }
                if (remaining > 0L) {
                    out.write(ByteArray(remaining.toInt()))
                }
            }
            val rem = (dataSize % TAR_BLOCK).toInt()
            if (rem != 0) out.write(ByteArray(TAR_BLOCK - rem))
        }
    }

    private fun appendPaxLine(sb: StringBuilder, key: String, value: String) {
        val body = " $key=$value\n"
        var totalLen = body.toByteArray(Charsets.UTF_8).size + 1
        while (true) {
            val lenStr = totalLen.toString()
            val candidate = lenStr + body
            val actualLen = candidate.toByteArray(Charsets.UTF_8).size
            if (actualLen == totalLen) {
                sb.append(candidate)
                return
            }
            totalLen = actualLen
        }
    }

    private fun parsePaxRecords(bytes: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val text = bytes.toString(Charsets.UTF_8)
        var pos = 0
        while (pos < text.length) {
            val spaceIdx = text.indexOf(' ', pos)
            if (spaceIdx <= pos) break
            val nlIdx = text.indexOf('\n', spaceIdx + 1)
            if (nlIdx < 0) break
            val record = text.substring(spaceIdx + 1, nlIdx)
            val eqIdx = record.indexOf('=')
            if (eqIdx > 0) {
                result[record.substring(0, eqIdx)] = record.substring(eqIdx + 1)
            }
            pos = nlIdx + 1
        }
        return result
    }

    private fun buildUstarHeader(
        name: String,
        mode: Int,
        uid: Int,
        gid: Int,
        size: Long,
        mtime: Long,
        typeFlag: Char,
        linkTarget: String
    ): ByteArray {
        val h = ByteArray(TAR_BLOCK)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        nameBytes.copyInto(h, 0, 0, minOf(100, nameBytes.size))
        String.format("%07o\u0000", mode and 0x0FFF).toByteArray(Charsets.US_ASCII).copyInto(h, 100)
        String.format("%07o\u0000", uid).toByteArray(Charsets.US_ASCII).copyInto(h, 108)
        String.format("%07o\u0000", gid).toByteArray(Charsets.US_ASCII).copyInto(h, 116)
        String.format("%011o\u0000", size.coerceAtLeast(0L)).toByteArray(Charsets.US_ASCII).copyInto(h, 124)
        String.format("%011o\u0000", mtime.coerceAtLeast(0L)).toByteArray(Charsets.US_ASCII).copyInto(h, 136)
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        h[156] = typeFlag.code.toByte()
        if (linkTarget.isNotEmpty()) {
            val linkBytes = linkTarget.toByteArray(Charsets.UTF_8)
            linkBytes.copyInto(h, 157, 0, minOf(100, linkBytes.size))
        }
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(h, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(h, 263)
        val sum = h.sumOf { it.toInt() and 0xFF }
        String.format("%06o\u0000 ", sum).toByteArray(Charsets.US_ASCII).copyInto(h, 148)
        return h
    }

    private fun buildHeaderName(header: ByteArray): String {
        val name = parseNullTermString(header, 0, 100)
        val prefix = parseNullTermString(header, 345, 155)
        return if (prefix.isNotEmpty()) "$prefix/$name" else name
    }

    private fun parseNullTermString(buf: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = minOf(buf.size, offset + maxLen)
        while (end < limit && buf[end].toInt() != 0) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, len: Int): Long {
        var result = 0L
        var sawDigit = false
        val limit = minOf(buf.size, offset + len)
        for (i in offset until limit) {
            val b = buf[i].toInt() and 0xFF
            if (b == 0 || b == ' '.code) {
                if (sawDigit) break else continue
            }
            if (b in '0'.code..'7'.code) {
                sawDigit = true
                result = (result shl 3) or (b - '0'.code).toLong()
            }
        }
        return result
    }

    private fun readFullyOrEof(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun readEntryBytes(input: InputStream, size: Long): ByteArray {
        val safeLen = size.coerceAtMost(4 * 1024 * 1024L).toInt()
        val baos = ByteArrayOutputStream(safeLen)
        val buf = ByteArray(4096)
        var rem = safeLen
        while (rem > 0) {
            val n = input.read(buf, 0, minOf(buf.size, rem))
            if (n <= 0) break
            baos.write(buf, 0, n)
            rem -= n
        }
        return baos.toByteArray()
    }

    private fun skipTarPadding(input: InputStream, size: Long) {
        val rem = (size % TAR_BLOCK).toInt()
        if (rem != 0) skipBytes(input, (TAR_BLOCK - rem).toLong())
    }

    private fun skipBytes(input: InputStream, count: Long) {
        var rem = count
        val scratch = ByteArray(8192)
        while (rem > 0L) {
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
            if (n <= 0) break
            rem -= n
        }
    }

    private fun isAllZero(buf: ByteArray): Boolean = buf.all { it.toInt() == 0 }
}
