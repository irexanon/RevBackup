package com.revbackup.core.archive

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Native Zstandard (.zst / .tar.zst) + Gzip (.gz / .tar.gz) + pure-Kotlin USTAR/POSIX tar engine.
 * Eliminates shelling out to external zstd/tar binaries for fast, portable archiving.
 */
object ArchiveCodecEngine {

    private const val TAR_BLOCK = 512

    suspend fun extractArchiveAuto(
        archiveFile: File,
        targetDir: File,
        onEntry: (String) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val lower = archiveFile.name.lowercase()
            when {
                lower.endsWith(".tar.zst") || lower.endsWith(".tzst") ->
                    extractTarZst(archiveFile, targetDir, onEntry).getOrThrow()
                lower.endsWith(".tar.gz") || lower.endsWith(".tgz") ->
                    extractTarGz(archiveFile, targetDir, onEntry).getOrThrow()
                lower.endsWith(".tar") ->
                    BufferedInputStream(FileInputStream(archiveFile)).use {
                        extractTarStream(it, targetDir, onEntry)
                    }
                lower.endsWith(".zst") -> {
                    val outName = archiveFile.name.removeSuffix(".zst").removeSuffix(".ZST").ifBlank { "payload.bin" }
                    val outFile = com.revbackup.core.privilege.SecurityValidators.requirePathUnderTarget(targetDir, outName)
                    outFile.parentFile?.mkdirs()
                    decompressZstFile(archiveFile, outFile).getOrThrow()
                    1
                }
                lower.endsWith(".gz") -> {
                    val outName = archiveFile.name.removeSuffix(".gz").removeSuffix(".GZ").ifBlank { "payload.bin" }
                    val outFile = com.revbackup.core.privilege.SecurityValidators.requirePathUnderTarget(targetDir, outName)
                    outFile.parentFile?.mkdirs()
                    GZIPInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { input ->
                        BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                            input.copyTo(output, 64 * 1024)
                        }
                    }
                    1
                }
                else -> error("Unsupported archive format: ${archiveFile.name}")
            }
        }
    }

    suspend fun decompressZstFile(srcZst: File, destFile: File): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            destFile.parentFile?.mkdirs()
            ZstdInputStream(BufferedInputStream(FileInputStream(srcZst))).apply { setContinuous(true) }.use { zis ->
                BufferedOutputStream(FileOutputStream(destFile)).use { out ->
                    zis.copyTo(out, 64 * 1024)
                }
            }
            destFile.length()
        }
    }

    suspend fun compressFileZst(srcFile: File, destZst: File, level: Int = 6): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            destZst.parentFile?.mkdirs()
            ZstdOutputStream(BufferedOutputStream(FileOutputStream(destZst)), level.coerceIn(1, 19)).apply {
                runCatching { setChecksum(true) }
            }.use { zos ->
                BufferedInputStream(FileInputStream(srcFile)).use { input ->
                    input.copyTo(zos, 64 * 1024)
                }
            }
            destZst.length()
        }
    }

    suspend fun extractTarZst(
        archiveFile: File,
        targetDir: File,
        onEntry: (String) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            ZstdInputStream(BufferedInputStream(FileInputStream(archiveFile))).apply { setContinuous(true) }.use { zis ->
                validateTarStream(zis, targetDir)
            }
            ZstdInputStream(BufferedInputStream(FileInputStream(archiveFile))).apply { setContinuous(true) }.use { zis ->
                extractTarStream(zis, targetDir, onEntry)
            }
        }
    }

    suspend fun extractTarGz(
        archiveFile: File,
        targetDir: File,
        onEntry: (String) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            GZIPInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { gzis ->
                validateTarStream(gzis, targetDir)
            }
            GZIPInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { gzis ->
                extractTarStream(gzis, targetDir, onEntry)
            }
        }
    }

    suspend fun packDirectoryToTarZst(
        sourceDir: File,
        destArchive: File,
        level: Int = 6,
        onEntry: (String) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            destArchive.parentFile?.mkdirs()
            var count = 0
            ZstdOutputStream(BufferedOutputStream(FileOutputStream(destArchive)), level.coerceIn(1, 19)).apply {
                runCatching { setChecksum(true) }
            }.use { zos ->
                count = writeDirectoryToTarStream(sourceDir, zos, onEntry)
            }
            count
        }
    }

    suspend fun packDirectoryToTarGz(
        sourceDir: File,
        destArchive: File,
        onEntry: (String) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            destArchive.parentFile?.mkdirs()
            var count = 0
            GZIPOutputStream(BufferedOutputStream(FileOutputStream(destArchive))).use { gzos ->
                count = writeDirectoryToTarStream(sourceDir, gzos, onEntry)
            }
            count
        }
    }

    /**
     * Strict pre-extraction tar validator. Scans the full archive listing before extracting
     * anything: rejects absolute paths, `..`, device nodes/FIFOs, hard links, symlinks escaping
     * [targetDir], and empty listings so malicious or truncated archives cannot wipe live data.
     */
    fun validateTarStream(input: InputStream, targetDir: File): Int {
        val header = ByteArray(TAR_BLOCK)
        var longNameOverride: String? = null
        var longLinkOverride: String? = null
        var paxPathOverride: String? = null
        var paxLinkOverride: String? = null
        var paxSizeOverride: Long? = null
        var entryCount = 0

        while (true) {
            val read = readFully(input, header, 0, TAR_BLOCK)
            if (read <= 0 || header.all { it == 0.toByte() }) break
            if (read < TAR_BLOCK) error("ERR_UNSAFE_ARCHIVE: Truncated tar header")

            val rawName = readAscii(header, 0, 100)
            val prefix = readAscii(header, 345, 155)
            val rawLink = readAscii(header, 157, 100)
            val baseCombined = if (prefix.isNotBlank()) "$prefix/$rawName" else rawName
            val hdrSize = parseTarSize(header, 124, 12)
            if (hdrSize < 0L) error("ERR_UNSAFE_ARCHIVE: Negative tar entry size")
            val typeFlag = header[156].toInt().toChar()

            if (typeFlag == 'L') {
                val data = readExactBytes(input, hdrSize)
                skipPadding(input, hdrSize)
                longNameOverride = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                continue
            }
            if (typeFlag == 'K') {
                val data = readExactBytes(input, hdrSize)
                skipPadding(input, hdrSize)
                longLinkOverride = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                continue
            }
            if (typeFlag == 'x' || typeFlag == 'g') {
                val data = readExactBytes(input, hdrSize)
                skipPadding(input, hdrSize)
                if (typeFlag == 'x') {
                    val pax = RevTarWire.parsePaxPayloadBinary(data)
                    paxPathOverride = pax["path"]?.let { String(it, Charsets.UTF_8) }
                    paxLinkOverride = pax["linkpath"]?.let { String(it, Charsets.UTF_8) }
                    paxSizeOverride = pax["size"]?.let { String(it, Charsets.UTF_8).toLongOrNull() }
                }
                continue
            }

            val rawEntry = paxPathOverride ?: longNameOverride ?: baseCombined
            val linkName = paxLinkOverride ?: longLinkOverride ?: rawLink
            val size = paxSizeOverride ?: hdrSize
            longNameOverride = null
            longLinkOverride = null
            paxPathOverride = null
            paxLinkOverride = null
            paxSizeOverride = null

            // Reject device nodes, FIFOs, and hard links outright.
            if (typeFlag in setOf('3', '4', '6', '1')) {
                error("ERR_UNSAFE_ARCHIVE: Disallowed special entry type '$typeFlag' ($rawEntry)")
            }
            // Reject absolute paths, traversal, and escaping symlinks.
            val cleanedRaw = rawEntry.replace('\\', '/')
            if (cleanedRaw.startsWith("/") || cleanedRaw.split('/').any { it == ".." }) {
                error("ERR_UNSAFE_ARCHIVE: Unsafe path '$rawEntry'")
            }
            if (cleanedRaw != "." && cleanedRaw != "./") {
                val safeName = sanitizeRelativePath(stripLeadingDotSlash(cleanedRaw).trimStart('/'))
                    ?: error("ERR_UNSAFE_ARCHIVE: Invalid entry path '$rawEntry'")
                val targetFile = com.revbackup.core.privilege.SecurityValidators.requirePathUnderTarget(targetDir, safeName)
                if (typeFlag == '2' && !com.revbackup.core.privilege.SecurityValidators.isSafeSymlinkTarget(targetDir, targetFile, linkName)) {
                    error("ERR_UNSAFE_ARCHIVE: Symlink '$safeName' escapes target directory")
                }
                entryCount++
            }
            if (size > 0L) {
                skipExactBytes(input, size)
                skipPadding(input, size)
            }
        }
        if (entryCount == 0) {
            error("ERR_EMPTY_ARCHIVE: Archive listing is empty")
        }
        return entryCount
    }

    fun extractTarStream(
        input: InputStream,
        targetDir: File,
        onEntry: (String) -> Unit = {}
    ): Int {
        targetDir.mkdirs()
        val canonicalRoot = targetDir.canonicalPath + File.separator
        val header = ByteArray(TAR_BLOCK)
        var longNameOverride: String? = null
        var longLinkOverride: String? = null
        var paxPathOverride: String? = null
        var paxLinkOverride: String? = null
        var paxSizeOverride: Long? = null
        var extracted = 0

        while (true) {
            val read = readFully(input, header, 0, TAR_BLOCK)
            if (read <= 0 || header.all { it == 0.toByte() }) break
            if (read < TAR_BLOCK) break

            val rawName = readAscii(header, 0, 100)
            val prefix = readAscii(header, 345, 155)
            val rawLink = readAscii(header, 157, 100)
            val baseCombined = if (prefix.isNotBlank()) "$prefix/$rawName" else rawName
            val hdrSize = parseTarSize(header, 124, 12)
            if (hdrSize < 0L) error("ERR_UNSAFE_ARCHIVE: Negative tar entry size")
            val typeFlag = header[156].toInt().toChar()
            val modTimeSec = parseTarOctal(header, 136, 12)

            if (typeFlag == 'L') {
                val data = readExactBytes(input, hdrSize)
                skipPadding(input, hdrSize)
                longNameOverride = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                continue
            }
            if (typeFlag == 'K') {
                val data = readExactBytes(input, hdrSize)
                skipPadding(input, hdrSize)
                longLinkOverride = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                continue
            }
            if (typeFlag == 'x' || typeFlag == 'g') {
                val data = readExactBytes(input, hdrSize)
                skipPadding(input, hdrSize)
                if (typeFlag == 'x') {
                    val pax = RevTarWire.parsePaxPayloadBinary(data)
                    paxPathOverride = pax["path"]?.let { String(it, Charsets.UTF_8) }
                    paxLinkOverride = pax["linkpath"]?.let { String(it, Charsets.UTF_8) }
                    paxSizeOverride = pax["size"]?.let { String(it, Charsets.UTF_8).toLongOrNull() }
                }
                continue
            }

            val rawEntry = paxPathOverride ?: longNameOverride ?: baseCombined
            val linkName = paxLinkOverride ?: longLinkOverride ?: rawLink
            val size = paxSizeOverride ?: hdrSize
            longNameOverride = null
            longLinkOverride = null
            paxPathOverride = null
            paxLinkOverride = null
            paxSizeOverride = null

            // Reject device nodes, FIFOs, and hard links immediately.
            if (typeFlag in setOf('3', '4', '6', '1')) {
                error("ERR_UNSAFE_ARCHIVE: Disallowed tar entry type '$typeFlag'")
            }

            val normalized = rawEntry.replace('\\', '/')
            if (normalized.startsWith("/") || normalized.split('/').any { it == ".." }) {
                error("ERR_UNSAFE_ARCHIVE: Unsafe tar entry '$rawEntry'")
            }

            val entryName = stripLeadingDotSlash(normalized).trimStart('/')
            val isDir = typeFlag == '5' || entryName.endsWith("/")
            val safeName = sanitizeRelativePath(entryName)

            if (typeFlag == '2' && safeName != null) {
                val linkFile = com.revbackup.core.privilege.SecurityValidators.requirePathUnderTarget(targetDir, safeName)
                if (!com.revbackup.core.privilege.SecurityValidators.isSafeSymlinkTarget(targetDir, linkFile, linkName)) {
                    error("ERR_UNSAFE_ARCHIVE: Symlink '$safeName' escapes target directory")
                }
                linkFile.parentFile?.mkdirs()
                RevPosixFs.createSymlink(linkName, linkFile)
                extracted++
                onEntry(safeName)
                if (size > 0L) {
                    skipExactBytes(input, size)
                    skipPadding(input, size)
                }
                continue
            }

            if (safeName != null && (typeFlag == '0' || typeFlag == '\u0000' || typeFlag == '5')) {
                val outFile = File(targetDir, safeName)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith(canonicalRoot) && outCanonical != targetDir.canonicalPath) {
                    error("ERR_UNSAFE_ARCHIVE: Path traversal rejected for '$safeName'")
                }
                if (isDir) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                        copyExactBytes(input, out, size)
                    }
                    if (modTimeSec > 0L) {
                        runCatching { outFile.setLastModified(modTimeSec * 1000L) }
                    }
                    skipPadding(input, size)
                    extracted++
                    onEntry(safeName)
                    continue
                }
            }

            // Skip unread payload (directories, skipped metadata)
            if (size > 0L) {
                skipExactBytes(input, size)
                skipPadding(input, size)
            }
        }
        return extracted
    }

    private fun writeDirectoryToTarStream(
        sourceDir: File,
        out: OutputStream,
        onEntry: (String) -> Unit
    ): Int {
        var count = 0
        val files = sourceDir.walkTopDown()
            .filter { it != sourceDir }
            .sortedBy { it.relativeTo(sourceDir).path }
            .toList()

        files.forEach { file ->
            val relRaw = file.relativeTo(sourceDir).path.replace('\\', '/')
            val rel = if (file.isDirectory && !relRaw.endsWith("/")) "$relRaw/" else relRaw
            val nameBytes = rel.toByteArray(Charsets.UTF_8)
            if (nameBytes.size > 99) {
                writeGnuLongName(out, nameBytes)
            }
            val size = if (file.isFile) file.length() else 0L
            val mtime = (file.lastModified() / 1000L).coerceAtLeast(0L)
            val header = buildTarHeader(
                nameBytes = nameBytes.take(99).toByteArray(),
                mode = if (file.isDirectory) 493 else 420, // 0755 / 0644
                size = size,
                mtimeSec = mtime,
                typeFlag = if (file.isDirectory) '5' else '0'
            )
            out.write(header)
            if (file.isFile) {
                BufferedInputStream(FileInputStream(file)).use { bis ->
                    bis.copyTo(out, 64 * 1024)
                }
                val rem = (size % TAR_BLOCK).toInt()
                if (rem != 0) {
                    out.write(ByteArray(TAR_BLOCK - rem))
                }
                count++
                onEntry(rel)
            }
        }
        // Two 512-byte zero blocks terminate the tar archive
        out.write(ByteArray(TAR_BLOCK * 2))
        return count
    }

    private fun writeGnuLongName(out: OutputStream, nameBytes: ByteArray) {
        val nulTerminated = nameBytes + byteArrayOf(0)
        val header = buildTarHeader(
            nameBytes = "././@LongLink".toByteArray(Charsets.US_ASCII),
            mode = 420,
            size = nulTerminated.size.toLong(),
            mtimeSec = 0L,
            typeFlag = 'L'
        )
        out.write(header)
        out.write(nulTerminated)
        val rem = nulTerminated.size % TAR_BLOCK
        if (rem != 0) out.write(ByteArray(TAR_BLOCK - rem))
    }

    private fun buildTarHeader(
        nameBytes: ByteArray,
        mode: Int,
        size: Long,
        mtimeSec: Long,
        typeFlag: Char
    ): ByteArray {
        val h = ByteArray(TAR_BLOCK)
        System.arraycopy(nameBytes, 0, h, 0, nameBytes.size.coerceAtMost(100))
        writeOctal(h, 100, 8, mode.toLong())
        writeOctal(h, 108, 8, 0L)
        writeOctal(h, 116, 8, 0L)
        writeOctal(h, 124, 12, size)
        writeOctal(h, 136, 12, mtimeSec)
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        h[156] = typeFlag.code.toByte()
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(h, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(h, 263)

        var sum = 0
        for (b in h) sum += (b.toInt() and 0xFF)
        val chk = String.format("%06o\u0000 ", sum).toByteArray(Charsets.US_ASCII)
        chk.copyInto(h, 148)
        return h
    }

    private fun writeOctal(buf: ByteArray, offset: Int, length: Int, value: Long) {
        val formatted = String.format("%0${length - 1}o\u0000", value)
        formatted.toByteArray(Charsets.US_ASCII).copyInto(buf, offset, 0, length)
    }

    private fun stripLeadingDotSlash(raw: String): String {
        var s = raw
        while (s.startsWith("./")) {
            s = s.removePrefix("./")
        }
        return s
    }

    private fun sanitizeRelativePath(raw: String): String? {
        if (raw.isBlank() || raw.startsWith("/")) return null
        val cleaned = raw.split('/')
            .filter { it.isNotBlank() && it != "." }
        if (cleaned.isEmpty() || cleaned.any { it == ".." }) return null
        return cleaned.joinToString("/")
    }

    private fun parsePaxPath(paxText: String): String? {
        for (line in paxText.lines()) {
            val eq = line.indexOf(" path=")
            if (eq >= 0) return line.substring(eq + 6).trim()
        }
        return null
    }

    private fun readAscii(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = (offset + length).coerceAtMost(buf.size)
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseTarOctal(buf: ByteArray, offset: Int, length: Int): Long {
        val raw = readAscii(buf, offset, length).trim()
        if (raw.isEmpty()) return 0L
        return runCatching { raw.toLong(8) }.getOrDefault(0L)
    }

    private fun parseTarSize(buf: ByteArray, offset: Int, length: Int): Long {
        val firstByte = buf[offset].toInt() and 0xFF
        if ((firstByte and 0x80) != 0) {
            // GNU base-256 binary size
            var value = 0L
            for (i in 1 until length) {
                value = (value shl 8) or (buf[offset + i].toInt() and 0xFF).toLong()
            }
            return value
        }
        return parseTarOctal(buf, offset, length)
    }

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int): Int {
        var total = 0
        while (total < len) {
            val r = input.read(buf, off + total, len - total)
            if (r < 0) break
            total += r
        }
        return total
    }

    private fun readExactBytes(input: InputStream, size: Long): ByteArray {
        val capped = size.coerceIn(0L, 4L * 1024 * 1024).toInt()
        val out = ByteArray(capped)
        readFully(input, out, 0, capped)
        if (size > capped) skipExactBytes(input, size - capped)
        return out
    }

    private fun copyExactBytes(input: InputStream, output: OutputStream, size: Long) {
        val buf = ByteArray(32 * 1024)
        var remaining = size
        while (remaining > 0L) {
            val toRead = minOf(remaining, buf.size.toLong()).toInt()
            val r = input.read(buf, 0, toRead)
            if (r <= 0) break
            output.write(buf, 0, r)
            remaining -= r
        }
    }

    private fun skipExactBytes(input: InputStream, size: Long) {
        val buf = ByteArray(16 * 1024)
        var remaining = size
        while (remaining > 0L) {
            val r = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (r <= 0) break
            remaining -= r
        }
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val rem = (size % TAR_BLOCK).toInt()
        if (rem != 0) {
            skipExactBytes(input, (TAR_BLOCK - rem).toLong())
        }
    }
}
