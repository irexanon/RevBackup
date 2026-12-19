package com.revbackup.core.sba

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.ceil

/**
 * Real POSIX ustar / PAX / GNU tar stream codec matching the Swift Backup v5.1.1 spec.
 *
 * Writer emits:
 * - Standard 512-byte ustar headers with POSIX checksum and two trailing zero blocks.
 * - PAX extended headers (`typeflag = 'x'`) for long/non-ASCII `path`/`linkpath`,
 *   large `uid`/`gid`/`size`, sub-second `mtime`, binary-safe `SCHILY.xattr.*`,
 *   and GNU sparse 1.0 (`GNU.sparse.major=1`, `GNU.sparse.minor=0`, `GNU.sparse.name`,
 *   `GNU.sparse.realsize`) with a 512-byte-aligned sparse map block.
 *
 * Reader accepts:
 * - Standard ustar regular files (`'0'`, `'\0'`), directories (`'5'`), symlinks (`'2'`).
 * - PAX extended headers (`'x'`): `path`, `linkpath`, `uid`, `gid`, `size`, `mtime`,
 *   `SCHILY.xattr.*`, `GNU.sparse.major`/`minor`/`name`/`realsize`/`map`/`size`/`offset`/`numbytes`.
 * - GNU long name (`'L'`) and long link (`'K'`).
 * - GNU oldgnu sparse (`'S'`) including `isextended` continuation blocks.
 * - Rejects unsafe paths (leading `/`, `..` traversal, NUL bytes).
 */
object SbaTarStream {
    const val BLOCK_SIZE = 512
    const val TYPE_FILE: Byte = '0'.code.toByte()
    const val TYPE_FILE_OLD: Byte = 0
    const val TYPE_SYMLINK: Byte = '2'.code.toByte()
    const val TYPE_DIR: Byte = '5'.code.toByte()
    const val TYPE_PAX: Byte = 'x'.code.toByte()
    const val TYPE_GNU_LONGNAME: Byte = 'L'.code.toByte()
    const val TYPE_GNU_LONGLINK: Byte = 'K'.code.toByte()
    const val TYPE_GNU_SPARSE: Byte = 'S'.code.toByte()

    data class SparseExtent(val offset: Long, val length: Long)

    enum class EntryType { FILE, DIR, SYMLINK }

    data class TarEntryMeta(
        val path: String,
        val type: EntryType,
        val mode: Int = if (type == EntryType.DIR) 0b111_101_101 else 0b110_100_100, // 0755 / 0644
        val uid: Long = 0L,
        val gid: Long = 0L,
        val mtimeSec: Long = 0L,
        val mtimeNsec: Int = 0,
        val realSize: Long = 0L,
        val linkTarget: String = "",
        val xattrs: Map<String, ByteArray> = emptyMap(),
        val sparseExtents: List<SparseExtent> = emptyList()
    ) {
        val isSparse: Boolean
            get() = type == EntryType.FILE &&
                realSize > 0L &&
                !(sparseExtents.isEmpty() || (sparseExtents.size == 1 && sparseExtents[0].offset == 0L && sparseExtents[0].length == realSize))
    }

    data class TarEntryData(
        val meta: TarEntryMeta,
        val data: ByteArray
    )

    fun isSafeRelativePath(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/") || path.indexOf('\u0000') >= 0) return false
        var start = 0
        while (start <= path.length) {
            val slash = path.indexOf('/', start)
            val end = if (slash < 0) path.length else slash
            val seg = path.substring(start, end)
            if (seg == "..") return false
            if (slash < 0) break
            start = slash + 1
        }
        return true
    }

    fun writeAll(out: OutputStream, entries: List<TarEntryData>) {
        val writer = TarWriter(out)
        for (entry in entries) {
            writer.writeEntry(entry.meta, entry.data)
        }
        writer.finish()
    }

    fun writeAllBytes(entries: List<TarEntryData>): ByteArray {
        val baos = ByteArrayOutputStream()
        writeAll(baos, entries)
        return baos.toByteArray()
    }

    fun readAll(input: InputStream): List<TarEntryData> {
        val out = mutableListOf<TarEntryData>()
        readStream(input) { meta, data -> out.add(TarEntryData(meta, data)) }
        return out
    }

    fun readStream(
        input: InputStream,
        onEntry: (meta: TarEntryMeta, data: ByteArray) -> Unit
    ) {
        val hdr = ByteArray(BLOCK_SIZE)
        var paxAttrs = linkedMapOf<String, ByteArray>()
        var gnuLongName: String? = null
        var gnuLongLink: String? = null

        while (true) {
            val got = readFullyOrEof(input, hdr)
            if (got == 0) break
            if (got != BLOCK_SIZE) throw EOFException("Truncated tar header block")
            if (isZeroBlock(hdr)) break

            verifyChecksum(hdr)
            val typeFlag = hdr[156]
            val rawSize = parseOctal(hdr, 124, 12)

            if (typeFlag == TYPE_PAX) {
                val paxData = readBytesExact(input, rawSize)
                skipPadding(input, rawSize)
                parsePaxRecords(paxData, paxAttrs)
                continue
            }
            if (typeFlag == TYPE_GNU_LONGNAME) {
                val nameBytes = readBytesExact(input, rawSize)
                skipPadding(input, rawSize)
                gnuLongName = trimNull(nameBytes)
                continue
            }
            if (typeFlag == TYPE_GNU_LONGLINK) {
                val linkBytes = readBytesExact(input, rawSize)
                skipPadding(input, rawSize)
                gnuLongLink = trimNull(linkBytes)
                continue
            }

            // Build entry metadata from ustar header + pending PAX / GNU overrides
            val rawPrefix = readAsciiZ(hdr, 345, 155)
            val rawName = readAsciiZ(hdr, 0, 100)
            val baseName = if (rawPrefix.isNotEmpty() && readAsciiZ(hdr, 257, 6).startsWith("ustar")) {
                "$rawPrefix/$rawName"
            } else {
                rawName
            }
            val rawLink = readAsciiZ(hdr, 157, 100)
            val mode = parseOctal(hdr, 100, 8).toInt() and 0b111_111_111_111
            val uid = paxAttrs["uid"]?.let { String(it, Charsets.UTF_8).toLongOrNull() } ?: parseOctal(hdr, 108, 8)
            val gid = paxAttrs["gid"]?.let { String(it, Charsets.UTF_8).toLongOrNull() } ?: parseOctal(hdr, 116, 8)
            val headerMtimeSec = parseOctal(hdr, 136, 12)
            var mtimeSec = headerMtimeSec
            var mtimeNsec = 0
            paxAttrs["mtime"]?.let { mb ->
                val ms = String(mb, Charsets.UTF_8).trim()
                val dot = ms.indexOf('.')
                if (dot >= 0) {
                    mtimeSec = ms.substring(0, dot).toLongOrNull() ?: headerMtimeSec
                    val frac = ms.substring(dot + 1).take(9).padEnd(9, '0')
                    mtimeNsec = frac.toIntOrNull() ?: 0
                } else {
                    mtimeSec = ms.toLongOrNull() ?: headerMtimeSec
                }
            }

            val paxSparseName = paxAttrs["GNU.sparse.name"]?.let { String(it, Charsets.UTF_8) }
            val paxPath = paxAttrs["path"]?.let { String(it, Charsets.UTF_8) }
            val resolvedPath = (paxSparseName ?: paxPath ?: gnuLongName ?: baseName).removeSuffix("/")
            val resolvedLink = paxAttrs["linkpath"]?.let { String(it, Charsets.UTF_8) } ?: gnuLongLink ?: rawLink

            val xattrs = linkedMapOf<String, ByteArray>()
            paxAttrs.forEach { (k, v) ->
                if (k.startsWith("SCHILY.xattr.")) {
                    xattrs[k.removePrefix("SCHILY.xattr.")] = v
                }
            }

            var storedSize = paxAttrs["size"]?.let { String(it, Charsets.UTF_8).toLongOrNull() } ?: rawSize
            var realSize = storedSize
            val sparseExtents = mutableListOf<SparseExtent>()

            // Detect GNU sparse formats
            val sparseMajor = paxAttrs["GNU.sparse.major"]?.let { String(it, Charsets.UTF_8).trim() }
            val sparseMinor = paxAttrs["GNU.sparse.minor"]?.let { String(it, Charsets.UTF_8).trim() }
            val paxSparseRealSize = paxAttrs["GNU.sparse.realsize"]?.let { String(it, Charsets.UTF_8).trim().toLongOrNull() }
                ?: paxAttrs["GNU.sparse.size"]?.let { String(it, Charsets.UTF_8).trim().toLongOrNull() }

            var payloadBytes: ByteArray
            if (typeFlag == TYPE_GNU_SPARSE) {
                // OldGNU sparse ('S'): 4 inline descriptors at offset 386, isextended at 482, realsize at 483
                readOldGnuSparseList(hdr, 386, 4, sparseExtents)
                var isExt = hdr[482].toInt() != 0
                val extBlock = ByteArray(BLOCK_SIZE)
                while (isExt) {
                    if (readFullyOrEof(input, extBlock) != BLOCK_SIZE) throw EOFException("Truncated GNU sparse extension block")
                    readOldGnuSparseList(extBlock, 0, 21, sparseExtents)
                    isExt = extBlock[504].toInt() != 0
                }
                realSize = parseOctal(hdr, 483, 12)
                payloadBytes = readBytesExact(input, storedSize)
                skipPadding(input, storedSize)
            } else if (sparseMajor == "1" && sparseMinor == "0") {
                realSize = paxSparseRealSize ?: storedSize
                val mapHeader = readSparse10Map(input, sparseExtents)
                val dataBytesLen = (storedSize - mapHeader.bytesConsumed).coerceAtLeast(0L)
                payloadBytes = readBytesExact(input, dataBytesLen)
                skipPadding(input, storedSize)
                storedSize = dataBytesLen
            } else if (sparseMajor == "0" && sparseMinor == "1") {
                realSize = paxSparseRealSize ?: storedSize
                val mapStr = paxAttrs["GNU.sparse.map"]?.let { String(it, Charsets.UTF_8).trim() }.orEmpty()
                if (mapStr.isNotEmpty()) {
                    val nums = mapStr.split(',').mapNotNull { it.trim().toLongOrNull() }
                    var i = 0
                    while (i + 1 < nums.size) {
                        sparseExtents.add(SparseExtent(nums[i], nums[i + 1]))
                        i += 2
                    }
                }
                payloadBytes = readBytesExact(input, storedSize)
                skipPadding(input, storedSize)
            } else if (typeFlag == TYPE_FILE || typeFlag == TYPE_FILE_OLD) {
                payloadBytes = readBytesExact(input, storedSize)
                skipPadding(input, storedSize)
            } else {
                if (storedSize > 0L) {
                    readBytesExact(input, storedSize)
                    skipPadding(input, storedSize)
                }
                payloadBytes = ByteArray(0)
            }

            paxAttrs = linkedMapOf()
            gnuLongName = null
            gnuLongLink = null

            val entryType = when (typeFlag) {
                TYPE_DIR -> EntryType.DIR
                TYPE_SYMLINK -> EntryType.SYMLINK
                TYPE_GNU_SPARSE, TYPE_FILE, TYPE_FILE_OLD -> EntryType.FILE
                else -> continue
            }

            if (resolvedPath.isEmpty() || resolvedPath == ".") continue
            if (!isSafeRelativePath(resolvedPath)) {
                throw SecurityException("ERR_UNSAFE_ARCHIVE: Unsafe path in tar stream: '$resolvedPath'")
            }

            onEntry(
                TarEntryMeta(
                    path = resolvedPath,
                    type = entryType,
                    mode = mode,
                    uid = uid,
                    gid = gid,
                    mtimeSec = mtimeSec,
                    mtimeNsec = mtimeNsec,
                    realSize = realSize,
                    linkTarget = resolvedLink,
                    xattrs = xattrs,
                    sparseExtents = sparseExtents
                ),
                payloadBytes
            )
        }
    }

    class TarWriter(private val out: OutputStream) {
        fun writeEntry(meta: TarEntryMeta, payload: ByteArray) {
            require(isSafeRelativePath(meta.path)) { "Unsafe tar path: ${meta.path}" }
            val normPath = if (meta.type == EntryType.DIR && !meta.path.endsWith("/")) "${meta.path}/" else meta.path
            val pathBytes = normPath.toByteArray(Charsets.UTF_8)
            val linkBytes = meta.linkTarget.toByteArray(Charsets.UTF_8)
            val isSparse = meta.isSparse
            val storedPayloadSize: Long
            val sparseMapBytes: ByteArray
            if (isSparse) {
                sparseMapBytes = buildSparse10Map(meta.sparseExtents)
                storedPayloadSize = sparseMapBytes.size.toLong() + payload.size.toLong()
            } else {
                sparseMapBytes = ByteArray(0)
                storedPayloadSize = payload.size.toLong()
            }

            // Build PAX extended header records when any extended attribute / long path / sparse / nsec is needed
            val pax = ByteArrayOutputStream()
            val needsPathPax = pathBytes.size > 100 || pathBytes.any { (it.toInt() and 0xFF) >= 0x80 }
            val needsLinkPax = meta.type == EntryType.SYMLINK && (linkBytes.size > 100 || linkBytes.any { (it.toInt() and 0xFF) >= 0x80 })
            if (needsPathPax && !isSparse) appendPaxRecord(pax, "path", pathBytes)
            if (needsLinkPax) appendPaxRecord(pax, "linkpath", linkBytes)
            if (meta.uid > 0x1FFFFFL) appendPaxRecord(pax, "uid", meta.uid.toString().toByteArray(Charsets.UTF_8))
            if (meta.gid > 0x1FFFFFL) appendPaxRecord(pax, "gid", meta.gid.toString().toByteArray(Charsets.UTF_8))
            if (storedPayloadSize > 0x1FFFFFFFFL || isSparse) {
                appendPaxRecord(pax, "size", storedPayloadSize.toString().toByteArray(Charsets.UTF_8))
            }
            if (meta.mtimeNsec != 0) {
                val frac = meta.mtimeNsec.coerceIn(0, 999_999_999).toString().padStart(9, '0')
                appendPaxRecord(pax, "mtime", "${meta.mtimeSec}.$frac".toByteArray(Charsets.UTF_8))
            }
            meta.xattrs.forEach { (k, v) ->
                appendPaxRecord(pax, "SCHILY.xattr.$k", v)
            }
            if (isSparse) {
                appendPaxRecord(pax, "GNU.sparse.major", "1".toByteArray(Charsets.US_ASCII))
                appendPaxRecord(pax, "GNU.sparse.minor", "0".toByteArray(Charsets.US_ASCII))
                appendPaxRecord(pax, "GNU.sparse.name", pathBytes)
                appendPaxRecord(pax, "GNU.sparse.realsize", meta.realSize.toString().toByteArray(Charsets.US_ASCII))
            }
            val paxBytes = pax.toByteArray()
            if (paxBytes.isNotEmpty()) {
                val baseName = normPath.trimEnd('/').substringAfterLast('/').ifEmpty { "entry" }
                val paxHdrName = "PaxHeaders.0/${baseName.take(80)}"
                val paxHdr = buildUstarHeader(
                    name = paxHdrName,
                    mode = 0b110_100_100,
                    uid = meta.uid,
                    gid = meta.gid,
                    size = paxBytes.size.toLong(),
                    mtimeSec = meta.mtimeSec,
                    typeFlag = TYPE_PAX,
                    linkName = ""
                )
                out.write(paxHdr)
                out.write(paxBytes)
                writePadding(out, paxBytes.size.toLong())
            }

            val ustarHdr = buildUstarHeader(
                name = normPath,
                mode = meta.mode,
                uid = meta.uid,
                gid = meta.gid,
                size = if (meta.type == EntryType.FILE) storedPayloadSize else 0L,
                mtimeSec = meta.mtimeSec,
                typeFlag = when (meta.type) {
                    EntryType.DIR -> TYPE_DIR
                    EntryType.SYMLINK -> TYPE_SYMLINK
                    EntryType.FILE -> TYPE_FILE
                },
                linkName = if (meta.type == EntryType.SYMLINK) meta.linkTarget else ""
            )
            out.write(ustarHdr)
            if (meta.type == EntryType.FILE) {
                if (sparseMapBytes.isNotEmpty()) out.write(sparseMapBytes)
                if (payload.isNotEmpty()) out.write(payload)
                writePadding(out, storedPayloadSize)
            }
        }

        fun finish() {
            val zeros = ByteArray(BLOCK_SIZE * 2)
            out.write(zeros)
        }
    }

    private fun buildSparse10Map(extents: List<SparseExtent>): ByteArray {
        val sb = StringBuilder()
        sb.append(extents.size).append('\n')
        for (e in extents) {
            sb.append(e.offset).append('\n').append(e.length).append('\n')
        }
        val raw = sb.toString().toByteArray(Charsets.US_ASCII)
        val paddedLen = ceil(raw.size.toDouble() / BLOCK_SIZE).toInt() * BLOCK_SIZE
        return raw.copyOf(paddedLen.coerceAtLeast(BLOCK_SIZE))
    }

    private data class MapReadResult(val bytesConsumed: Long)

    private fun readSparse10Map(input: InputStream, outExtents: MutableList<SparseExtent>): MapReadResult {
        val raw = ByteArrayOutputStream()
        var totalConsumed = 0L
        val blk = ByteArray(BLOCK_SIZE)
        var neededLines = -1
        var seenLines = 0
        while (true) {
            if (readFullyOrEof(input, blk) != BLOCK_SIZE) throw EOFException("Truncated PAX GNU sparse 1.0 map")
            totalConsumed += BLOCK_SIZE
            raw.write(blk)
            val txt = String(raw.toByteArray(), Charsets.US_ASCII)
            val lines = txt.split('\n')
            if (neededLines < 0 && lines.size >= 2) {
                val count = lines[0].trim().toIntOrNull() ?: throw IllegalStateException("Bad sparse map count")
                neededLines = 1 + (count * 2)
            }
            seenLines = lines.size - 1
            if (neededLines >= 0 && seenLines >= neededLines) {
                val count = lines[0].trim().toInt()
                for (i in 0 until count) {
                    val off = lines[1 + i * 2].trim().toLong()
                    val len = lines[2 + i * 2].trim().toLong()
                    outExtents.add(SparseExtent(off, len))
                }
                return MapReadResult(totalConsumed)
            }
        }
    }

    private fun readOldGnuSparseList(block: ByteArray, startOffset: Int, maxCount: Int, outExtents: MutableList<SparseExtent>) {
        var off = startOffset
        repeat(maxCount) {
            val eOff = parseOctal(block, off, 12)
            val eLen = parseOctal(block, off + 12, 12)
            if (eOff > 0L || eLen > 0L) {
                outExtents.add(SparseExtent(eOff, eLen))
            }
            off += 24
        }
    }

    private fun appendPaxRecord(out: ByteArrayOutputStream, key: String, value: ByteArray) {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        // Record format: "<decimal_len> <key>=<value>\n"
        val bodyLen = 1 + keyBytes.size + 1 + value.size + 1
        var totalLen = bodyLen + 1
        while (true) {
            val prefix = totalLen.toString().toByteArray(Charsets.US_ASCII)
            val actual = prefix.size + bodyLen
            if (actual == totalLen) {
                out.write(prefix)
                out.write(' '.code)
                out.write(keyBytes)
                out.write('='.code)
                out.write(value)
                out.write('\n'.code)
                return
            }
            totalLen = actual
        }
    }

    private fun parsePaxRecords(data: ByteArray, out: MutableMap<String, ByteArray>) {
        var pos = 0
        while (pos < data.size) {
            val sp = data.indexOfByte(' '.code.toByte(), pos)
            if (sp < 0) break
            val recLen = String(data, pos, sp - pos, Charsets.US_ASCII).toIntOrNull() ?: break
            val recEnd = pos + recLen
            if (recLen <= 0 || recEnd > data.size) break
            val eq = data.indexOfByte('='.code.toByte(), sp + 1, recEnd)
            if (eq > sp) {
                val key = String(data, sp + 1, eq - (sp + 1), Charsets.UTF_8)
                val valEnd = if (recEnd > eq + 1 && data[recEnd - 1] == '\n'.code.toByte()) recEnd - 1 else recEnd
                out[key] = data.copyOfRange(eq + 1, valEnd)
            }
            pos = recEnd
        }
    }

    private fun ByteArray.indexOfByte(target: Byte, from: Int, to: Int = size): Int {
        for (i in from until to) if (this[i] == target) return i
        return -1
    }

    private fun buildUstarHeader(
        name: String,
        mode: Int,
        uid: Long,
        gid: Long,
        size: Long,
        mtimeSec: Long,
        typeFlag: Byte,
        linkName: String
    ): ByteArray {
        val hdr = ByteArray(BLOCK_SIZE)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, hdr, 0, minOf(100, nameBytes.size))
        writeOctal(hdr, 100, 8, mode.toLong() and 0xFFFL)
        writeOctal(hdr, 108, 8, uid.coerceIn(0L, 0x1FFFFFL))
        writeOctal(hdr, 116, 8, gid.coerceIn(0L, 0x1FFFFFL))
        writeOctal(hdr, 124, 12, size.coerceAtLeast(0L))
        writeOctal(hdr, 136, 12, mtimeSec.coerceAtLeast(0L))
        for (i in 148 until 156) hdr[i] = ' '.code.toByte()
        hdr[156] = typeFlag
        val linkBytes = linkName.toByteArray(Charsets.UTF_8)
        System.arraycopy(linkBytes, 0, hdr, 157, minOf(100, linkBytes.size))
        // POSIX ustar magic + version
        System.arraycopy("ustar\u0000".toByteArray(Charsets.US_ASCII), 0, hdr, 257, 6)
        hdr[263] = '0'.code.toByte()
        hdr[264] = '0'.code.toByte()
        // Compute checksum
        var sum = 0L
        for (b in hdr) sum += (b.toInt() and 0xFF)
        val cs = sum.toString(8).padStart(6, '0').toByteArray(Charsets.US_ASCII)
        System.arraycopy(cs, 0, hdr, 148, minOf(6, cs.size))
        hdr[154] = 0
        hdr[155] = ' '.code.toByte()
        return hdr
    }

    private fun writeOctal(dst: ByteArray, off: Int, len: Int, value: Long) {
        val str = value.toString(8).padStart(len - 1, '0')
        val bytes = str.toByteArray(Charsets.US_ASCII)
        val start = maxOf(0, bytes.size - (len - 1))
        var pos = off
        for (i in start until bytes.size) {
            if (pos >= off + len - 1) break
            dst[pos++] = bytes[i]
        }
        dst[off + len - 1] = 0
    }

    private fun parseOctal(src: ByteArray, off: Int, len: Int): Long {
        if ((src[off].toInt() and 0x80) != 0) {
            // GNU base-256 big-endian encoding
            var v = 0L
            for (i in 1 until len) v = (v shl 8) or (src[off + i].toLong() and 0xFFL)
            return v
        }
        var end = off + len
        var start = off
        while (start < end && (src[start] == ' '.code.toByte() || src[start] == 0.toByte())) start++
        while (end > start && (src[end - 1] == ' '.code.toByte() || src[end - 1] == 0.toByte())) end--
        if (start >= end) return 0L
        var v = 0L
        for (i in start until end) {
            val d = src[i].toInt() - '0'.code
            if (d !in 0..7) break
            v = (v shl 3) or d.toLong()
        }
        return v
    }

    private fun verifyChecksum(hdr: ByteArray) {
        val expected = parseOctal(hdr, 148, 8)
        var unsignedSum = 0L
        for (i in 0 until BLOCK_SIZE) {
            unsignedSum += if (i in 148..155) ' '.code else (hdr[i].toInt() and 0xFF)
        }
        if (expected != unsignedSum) {
            throw IllegalStateException("Tar header checksum mismatch (expected=$expected actual=$unsignedSum)")
        }
    }

    private fun isZeroBlock(block: ByteArray): Boolean = block.all { it == 0.toByte() }

    private fun readAsciiZ(src: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && src[end] != 0.toByte()) end++
        return String(src, off, end - off, Charsets.UTF_8)
    }

    private fun trimNull(bytes: ByteArray): String {
        var end = bytes.size
        while (end > 0 && bytes[end - 1] == 0.toByte()) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun readFullyOrEof(input: InputStream, dst: ByteArray): Int {
        var off = 0
        while (off < dst.size) {
            val n = input.read(dst, off, dst.size - off)
            if (n < 0) return off
            off += n
        }
        return off
    }

    private fun readBytesExact(input: InputStream, len: Long): ByteArray {
        require(len >= 0L && len <= Int.MAX_VALUE) { "Tar entry size out of range: $len" }
        val out = ByteArray(len.toInt())
        var off = 0
        while (off < out.size) {
            val n = input.read(out, off, out.size - off)
            if (n < 0) throw EOFException("Truncated tar entry payload")
            off += n
        }
        return out
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val rem = (size % BLOCK_SIZE).toInt()
        if (rem == 0) return
        val pad = BLOCK_SIZE - rem
        val buf = ByteArray(pad)
        if (readFullyOrEof(input, buf) != pad) throw EOFException("Truncated tar padding")
    }

    private fun writePadding(out: OutputStream, size: Long) {
        val rem = (size % BLOCK_SIZE).toInt()
        if (rem == 0) return
        out.write(ByteArray(BLOCK_SIZE - rem))
    }
}
