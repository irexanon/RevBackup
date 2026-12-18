package com.revbackup.core.archive

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Low-level streaming POSIX USTAR + PAX + GNU LongName/LongLink TAR wire codec.
 * Operates purely on streams with 256 KiB buffers — no intermediate files and no giant lists.
 */
internal object RevTarWire {
    const val TAR_BLOCK = 512
    const val IO_BUFFER_SIZE = 512 * 1024
    const val PAX_XATTR_PREFIX = "SCHILY.xattr."
    const val PAX_SELINUX_KEY = "SCHILY.xattr.security.selinux"
    const val PAX_GNU_SPARSE_MAJOR = "GNU.sparse.major"
    const val PAX_GNU_SPARSE_MINOR = "GNU.sparse.minor"
    const val PAX_GNU_SPARSE_NAME = "GNU.sparse.name"
    const val PAX_GNU_SPARSE_REALSIZE = "GNU.sparse.realsize"
    const val PAX_GNU_SPARSE_SIZE = "GNU.sparse.size"
    const val PAX_GNU_SPARSE_MAP = "GNU.sparse.map"
    private val ZERO_BLOCK_1024 = ByteArray(TAR_BLOCK * 2)

    data class SparseExtent(val offset: Long, val length: Long)

    data class SparseSpec(
        val realSize: Long,
        val extents: List<SparseExtent>,
        val formatMajor: Int = 0,
        val formatMinor: Int = 1,
        val realName: String = ""
    )

    fun encodeSparseMap(extents: List<LongRange>): String =
        extents.joinToString(",") { r -> "${r.first},${(r.last - r.first + 1L).coerceAtLeast(0L)}" }

    /**
     * Parses GNU Sparse PAX 0.1 (`GNU.sparse.map` + `GNU.sparse.size` / `GNU.sparse.realsize`)
     * or PAX 1.0 (`GNU.sparse.major=1`, `GNU.sparse.minor=0`, `GNU.sparse.realsize`).
     */
    fun parseSparsePax(pax: Map<String, ByteArray>?): SparseSpec? {
        if (pax == null) return null
        val major = pax[PAX_GNU_SPARSE_MAJOR]?.let { String(it, Charsets.UTF_8).trim().toIntOrNull() }
        val minor = pax[PAX_GNU_SPARSE_MINOR]?.let { String(it, Charsets.UTF_8).trim().toIntOrNull() }
        val realSize = pax[PAX_GNU_SPARSE_REALSIZE]?.let { String(it, Charsets.UTF_8).trim().toLongOrNull() }
            ?: pax[PAX_GNU_SPARSE_SIZE]?.let { String(it, Charsets.UTF_8).trim().toLongOrNull() }
        val realName = pax[PAX_GNU_SPARSE_NAME]?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val mapStr = pax[PAX_GNU_SPARSE_MAP]?.let { String(it, Charsets.UTF_8).trim() }

        if (mapStr != null && realSize != null && realSize >= 0L) {
            val nums = mapStr.split(',').mapNotNull { it.trim().toLongOrNull() }
            val extents = mutableListOf<SparseExtent>()
            var i = 0
            while (i + 1 < nums.size) {
                val off = nums[i]
                val len = nums[i + 1]
                if (off >= 0L && len >= 0L) extents.add(SparseExtent(off, len))
                i += 2
            }
            return SparseSpec(
                realSize = realSize,
                extents = extents,
                formatMajor = major ?: 0,
                formatMinor = minor ?: 1,
                realName = realName
            )
        }
        if (major == 1 && minor == 0 && realSize != null && realSize >= 0L) {
            return SparseSpec(
                realSize = realSize,
                extents = emptyList(),
                formatMajor = 1,
                formatMinor = 0,
                realName = realName
            )
        }
        return null
    }

    /**
     * Reads the inline 512-byte padded GNU PAX 1.0 sparse extent map header from [input].
     * Returns Pair(extents, bytesConsumedFromPayload).
     */
    fun readPax10SparseHeader(input: InputStream): Pair<List<SparseExtent>, Long> {
        val lineBuf = ByteArrayOutputStream()
        var consumed = 0L
        fun readLine(): String? {
            lineBuf.reset()
            while (true) {
                val b = input.read()
                if (b < 0) return if (lineBuf.size() == 0) null else lineBuf.toString("UTF-8")
                consumed++
                if (b == '\n'.code) return lineBuf.toString("UTF-8")
                lineBuf.write(b)
            }
        }
        val countLine = readLine() ?: throw EOFException("ERR_TRUNCATED_ARCHIVE: Truncated PAX 1.0 sparse header")
        val count = countLine.trim().toIntOrNull()?.coerceIn(0, 1_000_000)
            ?: throw EOFException("ERR_CORRUPT_ARCHIVE: Invalid PAX 1.0 sparse extent count")
        val extents = ArrayList<SparseExtent>(count)
        repeat(count) {
            val offStr = readLine() ?: throw EOFException("ERR_TRUNCATED_ARCHIVE: Truncated PAX 1.0 sparse offset")
            val lenStr = readLine() ?: throw EOFException("ERR_TRUNCATED_ARCHIVE: Truncated PAX 1.0 sparse length")
            val off = offStr.trim().toLongOrNull() ?: 0L
            val len = lenStr.trim().toLongOrNull() ?: 0L
            if (off >= 0L && len >= 0L) extents.add(SparseExtent(off, len))
        }
        val rem = (consumed % TAR_BLOCK).toInt()
        if (rem != 0) {
            val pad = TAR_BLOCK - rem
            skipFully(input, pad.toLong(), ByteArray(TAR_BLOCK))
            consumed += pad
        }
        return extents to consumed
    }

    data class TarHeader(
        val name: String,
        val mode: Int,
        val uid: Int,
        val gid: Int,
        val size: Long,
        val mtime: Long,
        val typeFlag: Byte,
        val linkName: String
    )

    fun writeTarEntry(
        out: OutputStream,
        entryName: String,
        stat: RevPosixFs.PosixStat,
        sourceFile: File?,
        ioBuffer: ByteArray,
        isCancelled: () -> Boolean = { false },
        onBytesWritten: (Long) -> Unit = {}
    ) {
        val paxRecords = linkedMapOf<String, ByteArray>()
        if (entryName.toByteArray(Charsets.UTF_8).size > 99) {
            paxRecords["path"] = entryName.toByteArray(Charsets.UTF_8)
        }
        val linkTarget = stat.symlinkTarget.orEmpty()
        if (stat.isSymlink && linkTarget.toByteArray(Charsets.UTF_8).size > 99) {
            paxRecords["linkpath"] = linkTarget.toByteArray(Charsets.UTF_8)
        }
        if (stat.size >= 8_589_934_592L) {
            paxRecords["size"] = stat.size.toString().toByteArray(Charsets.UTF_8)
        }
        if (!stat.selinuxContext.isNullOrBlank()) {
            paxRecords[PAX_SELINUX_KEY] = stat.selinuxContext.toByteArray(Charsets.UTF_8)
        }
        for ((xName, xVal) in stat.xattrs) {
            if (xName.isNotBlank() && xName != "security.selinux") {
                paxRecords["$PAX_XATTR_PREFIX$xName"] = xVal
            }
        }
        if (paxRecords.isNotEmpty()) {
            val paxPayload = buildPaxPayloadBinary(paxRecords)
            val paxName = "PaxHeaders.0/${entryName.takeLast(60)}"
            out.write(buildUstarHeader(paxName, 0b110100100, 0, 0, paxPayload.size.toLong(), stat.mtimeSec, 'x'.code.toByte(), ""))
            out.write(paxPayload)
            writePadding(out, paxPayload.size.toLong())
        }

        val typeFlag: Byte = when {
            stat.isDir -> '5'.code.toByte()
            stat.isSymlink -> '2'.code.toByte()
            else -> '0'.code.toByte()
        }
        val dataSize = if (typeFlag == '0'.code.toByte()) stat.size else 0L
        out.write(
            buildUstarHeader(
                name = entryName.take(99),
                mode = stat.mode,
                uid = stat.uid,
                gid = stat.gid,
                size = dataSize,
                mtimeSec = stat.mtimeSec,
                typeFlag = typeFlag,
                linkName = linkTarget.take(99)
            )
        )

        if (typeFlag == '0'.code.toByte() && sourceFile != null && dataSize > 0L) {
            var remaining = dataSize
            FileInputStream(sourceFile).use { fis ->
                while (remaining > 0L) {
                    if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                    val want = minOf(ioBuffer.size.toLong(), remaining).toInt()
                    val read = fis.read(ioBuffer, 0, want)
                    if (read <= 0) break
                    out.write(ioBuffer, 0, read)
                    remaining -= read
                    onBytesWritten(read.toLong())
                }
            }
            if (remaining > 0L) {
                var padLeft = remaining
                while (padLeft > 0L) {
                    val w = minOf(padLeft, ZERO_BLOCK_1024.size.toLong()).toInt()
                    out.write(ZERO_BLOCK_1024, 0, w)
                    padLeft -= w
                }
            }
            writePadding(out, dataSize)
        }
    }

    fun writeTarTrailer(out: OutputStream) {
        out.write(ZERO_BLOCK_1024, 0, TAR_BLOCK * 2)
    }

    fun buildPaxPayload(records: Map<String, String>): ByteArray =
        buildPaxPayloadBinary(records.mapValues { it.value.toByteArray(Charsets.UTF_8) })

    /** Binary-safe POSIX PAX payload encoder (supports raw bytes in `SCHILY.xattr.security.capability`). */
    fun buildPaxPayloadBinary(records: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        for ((k, v) in records) {
            val prefixBytes = " $k=".toByteArray(Charsets.UTF_8)
            val bodyLen = prefixBytes.size + v.size + 1
            var len = bodyLen + 1
            while (true) {
                val total = len.toString().length + bodyLen
                if (total == len) break
                len = total
            }
            baos.write(len.toString().toByteArray(Charsets.UTF_8))
            baos.write(prefixBytes)
            baos.write(v)
            baos.write('\n'.code)
        }
        return baos.toByteArray()
    }

    fun parsePaxPayload(data: ByteArray): Map<String, String> =
        parsePaxPayloadBinary(data).mapValues { String(it.value, Charsets.UTF_8) }

    /** Binary-safe POSIX PAX payload decoder preserving exact byte arrays for xattrs. */
    fun parsePaxPayloadBinary(data: ByteArray): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        var idx = 0
        while (idx < data.size) {
            val sp = indexOfByte(data, ' '.code.toByte(), idx)
            if (sp <= idx) break
            val recLen = String(data, idx, sp - idx, Charsets.UTF_8).toIntOrNull() ?: break
            if (recLen <= 0 || idx + recLen > data.size) break
            val bodyEnd = (idx + recLen - 1).coerceAtLeast(sp + 1)
            val eq = indexOfByte(data, '='.code.toByte(), sp + 1)
            if (eq > sp + 1 && eq <= bodyEnd) {
                val key = String(data, sp + 1, eq - (sp + 1), Charsets.UTF_8)
                val value = data.copyOfRange(eq + 1, bodyEnd)
                result[key] = value
            }
            idx += recLen
        }
        return result
    }

    fun buildUstarHeader(
        name: String,
        mode: Int,
        uid: Int,
        gid: Int,
        size: Long,
        mtimeSec: Long,
        typeFlag: Byte,
        linkName: String
    ): ByteArray {
        val header = ByteArray(TAR_BLOCK)
        putAscii(header, 0, 100, name)
        putOctal(header, 100, 8, (mode and 0x0FFF).toLong())
        putOctal(header, 108, 8, uid.toLong().coerceAtLeast(0L))
        putOctal(header, 116, 8, gid.toLong().coerceAtLeast(0L))
        putOctal(header, 124, 12, size.coerceAtLeast(0L).coerceAtMost(8_589_934_591L))
        putOctal(header, 136, 12, mtimeSec.coerceAtLeast(0L))
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag
        putAscii(header, 157, 100, linkName)
        putAscii(header, 257, 6, "ustar")
        header[263] = '0'.code.toByte()
        header[264] = '0'.code.toByte()

        var sum = 0L
        for (i in 0 until TAR_BLOCK) sum += (header[i].toInt() and 0xFF)
        putOctalRaw(header, 148, 6, sum)
        header[154] = 0
        header[155] = ' '.code.toByte()
        return header
    }

    fun verifyUstarHeaderChecksum(buf: ByteArray): Boolean {
        if (buf.size < TAR_BLOCK) return false
        val storedRaw = readCString(buf, 148, 8).trim()
        if (storedRaw.isEmpty()) return false
        val stored = storedRaw.toLongOrNull(8) ?: return false
        var unsignedSum = 0L
        var signedSum = 0L
        for (i in 0 until TAR_BLOCK) {
            if (i in 148 until 156) {
                unsignedSum += 32L
                signedSum += 32L
            } else {
                unsignedSum += (buf[i].toInt() and 0xFF).toLong()
                signedSum += buf[i].toLong()
            }
        }
        return stored == unsignedSum || stored == signedSum
    }

    fun parseUstarHeader(buf: ByteArray): TarHeader {
        val rawName = readCString(buf, 0, 100)
        val prefix = readCString(buf, 345, 155)
        val fullName = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
        return TarHeader(
            name = fullName,
            mode = parseOctal(buf, 100, 8).toInt(),
            uid = parseOctal(buf, 108, 8).toInt(),
            gid = parseOctal(buf, 116, 8).toInt(),
            size = parseOctal(buf, 124, 12),
            mtime = parseOctal(buf, 136, 12),
            typeFlag = buf[156],
            linkName = readCString(buf, 157, 100)
        )
    }

    fun isZeroBlock(buf: ByteArray): Boolean = buf.all { it == 0.toByte() }

    /**
     * Reads exactly [length] bytes into [buf].
     * Returns `false` ONLY on a clean EOF before any byte is read (`off == 0`).
     * Throws [EOFException] if EOF occurs mid-block (`0 < off < length`).
     */
    fun readExact(input: InputStream, buf: ByteArray, length: Int = buf.size): Boolean {
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) {
                if (off == 0) return false
                throw EOFException("ERR_TRUNCATED_ARCHIVE: Truncated TAR block ($off/$length bytes)")
            }
            off += n
        }
        return true
    }

    fun skipFully(input: InputStream, bytes: Long, scratch: ByteArray) {
        var remaining = bytes
        while (remaining > 0L) {
            val want = minOf(remaining, scratch.size.toLong()).toInt()
            val n = input.read(scratch, 0, want)
            if (n <= 0) {
                throw EOFException("ERR_TRUNCATED_ARCHIVE: Unexpected EOF while skipping $bytes bytes ($remaining remaining)")
            }
            remaining -= n
        }
    }

    private fun writePadding(out: OutputStream, byteCount: Long) {
        val rem = (byteCount % TAR_BLOCK).toInt()
        if (rem != 0) {
            out.write(ZERO_BLOCK_1024, 0, TAR_BLOCK - rem)
        }
    }

    private fun indexOfByte(arr: ByteArray, target: Byte, start: Int): Int {
        for (i in start until arr.size) if (arr[i] == target) return i
        return -1
    }

    private fun putAscii(buf: ByteArray, offset: Int, maxLen: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val count = minOf(bytes.size, maxLen)
        System.arraycopy(bytes, 0, buf, offset, count)
    }

    private fun putOctalRaw(buf: ByteArray, offset: Int, digits: Int, value: Long) {
        var v = value
        for (i in digits - 1 downTo 0) {
            buf[offset + i] = ('0'.code + (v and 7L).toInt()).toByte()
            v = v ushr 3
        }
    }

    private fun putOctal(buf: ByteArray, offset: Int, width: Int, value: Long) {
        putOctalRaw(buf, offset, width - 1, value)
        buf[offset + width - 1] = 0
    }

    private fun readCString(buf: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = offset + maxLen
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, len: Int): Long {
        val raw = readCString(buf, offset, len).trim()
        if (raw.isEmpty()) return 0L
        return raw.toLongOrNull(8) ?: 0L
    }
}
