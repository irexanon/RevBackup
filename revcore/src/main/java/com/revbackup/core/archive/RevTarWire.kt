package com.revbackup.core.archive

import java.io.ByteArrayOutputStream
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
                val zeros = ByteArray(minOf(remaining, ioBuffer.size.toLong()).toInt())
                var padLeft = remaining
                while (padLeft > 0L) {
                    val w = minOf(padLeft, zeros.size.toLong()).toInt()
                    out.write(zeros, 0, w)
                    padLeft -= w
                }
            }
            writePadding(out, dataSize)
        }
    }

    fun writeTarTrailer(out: OutputStream) {
        out.write(ByteArray(TAR_BLOCK * 2))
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
        for (b in header) sum += (b.toInt() and 0xFF)
        val chk = sum.toString(8).padStart(6, '0')
        putAscii(header, 148, 6, chk)
        header[154] = 0
        header[155] = ' '.code.toByte()
        return header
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

    fun readExact(input: InputStream, buf: ByteArray, length: Int = buf.size): Boolean {
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    fun skipFully(input: InputStream, bytes: Long, scratch: ByteArray) {
        var remaining = bytes
        while (remaining > 0L) {
            val want = minOf(remaining, scratch.size.toLong()).toInt()
            val n = input.read(scratch, 0, want)
            if (n <= 0) break
            remaining -= n
        }
    }

    private fun writePadding(out: OutputStream, byteCount: Long) {
        val rem = (byteCount % TAR_BLOCK).toInt()
        if (rem != 0) {
            out.write(ByteArray(TAR_BLOCK - rem))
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

    private fun putOctal(buf: ByteArray, offset: Int, width: Int, value: Long) {
        val digits = value.toString(8).padStart(width - 1, '0').takeLast(width - 1)
        putAscii(buf, offset, width - 1, digits)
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
