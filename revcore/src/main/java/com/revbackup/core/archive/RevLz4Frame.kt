package com.revbackup.core.archive

import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Pure-Kotlin standard LZ4 Frame Format (v1.6.4, magic 0x184D2204) streaming encoder & decoder.
 * Produces frames 100% compatible with standard `lz4` CLI on Linux, macOS, and Windows,
 * with zero native `.so` dependencies.
 */
object RevLz4Frame {
    const val MAGIC: Int = 0x184D2204
    const val DEFAULT_BLOCK_SIZE: Int = 64 * 1024 // BD = 0x40 (64 KiB)

    private const val MIN_MATCH = 4
    private const val HASH_LOG = 14
    private const val HASH_SIZE = 1 shl HASH_LOG
    private const val MAX_DISTANCE = 65535
    private const val MFLIMIT = 12
    private const val LAST_LITERALS = 5

    /** Streaming xxHash32 (official Cyan4973 specification) for LZ4 frame header & content checksums. */
    class XxHash32(private val seed: Int = 0) {
        private var v1 = seed + PRIME1 + PRIME2
        private var v2 = seed + PRIME2
        private var v3 = seed
        private var v4 = seed - PRIME1
        private var totalLen = 0L
        private val mem = ByteArray(16)
        private var memSize = 0

        fun update(input: ByteArray, off: Int = 0, len: Int = input.size - off) {
            if (len <= 0) return
            totalLen += len
            var p = off
            val end = off + len

            if (memSize + len < 16) {
                System.arraycopy(input, p, mem, memSize, len)
                memSize += len
                return
            }

            if (memSize > 0) {
                val fill = 16 - memSize
                System.arraycopy(input, p, mem, memSize, fill)
                v1 = round(v1, readLeInt(mem, 0))
                v2 = round(v2, readLeInt(mem, 4))
                v3 = round(v3, readLeInt(mem, 8))
                v4 = round(v4, readLeInt(mem, 12))
                p += fill
                memSize = 0
            }

            val limit = end - 16
            while (p <= limit) {
                v1 = round(v1, readLeInt(input, p))
                v2 = round(v2, readLeInt(input, p + 4))
                v3 = round(v3, readLeInt(input, p + 8))
                v4 = round(v4, readLeInt(input, p + 12))
                p += 16
            }

            if (p < end) {
                memSize = end - p
                System.arraycopy(input, p, mem, 0, memSize)
            }
        }

        fun digest(): Int {
            var h = if (totalLen >= 16L) {
                Integer.rotateLeft(v1, 1) +
                    Integer.rotateLeft(v2, 7) +
                    Integer.rotateLeft(v3, 12) +
                    Integer.rotateLeft(v4, 18)
            } else {
                seed + PRIME5
            }
            h += totalLen.toInt()

            var p = 0
            while (p + 4 <= memSize) {
                h += readLeInt(mem, p) * PRIME3
                h = Integer.rotateLeft(h, 17) * PRIME4
                p += 4
            }
            while (p < memSize) {
                h += (mem[p].toInt() and 0xFF) * PRIME5
                h = Integer.rotateLeft(h, 11) * PRIME1
                p++
            }

            h = h xor (h ushr 15)
            h *= PRIME2
            h = h xor (h ushr 13)
            h *= PRIME3
            h = h xor (h ushr 16)
            return h
        }

        companion object {
            private const val PRIME1 = -1640531535 // 0x9E3779B1
            private const val PRIME2 = -2048144777 // 0x85EBCA77
            private const val PRIME3 = -1028477379 // 0xC2B2AE3D
            private const val PRIME4 = 668265263   // 0x27D4EB2F
            private const val PRIME5 = 374761393   // 0x165667B1

            private fun round(acc: Int, input: Int): Int {
                var a = acc + input * PRIME2
                a = Integer.rotateLeft(a, 13)
                return a * PRIME1
            }

            fun hash(data: ByteArray, off: Int = 0, len: Int = data.size - off, seed: Int = 0): Int {
                val xxh = XxHash32(seed)
                xxh.update(data, off, len)
                return xxh.digest()
            }
        }
    }

    fun compressBlock(src: ByteArray, srcLen: Int, dst: ByteArray): Int {
        if (srcLen < MFLIMIT) return -1
        val hashTable = IntArray(HASH_SIZE) { -1 }
        val maxDst = srcLen // If we cannot beat raw size, caller writes uncompressed block
        var ip = 0
        var anchor = 0
        var op = 0
        val matchLimit = srcLen - LAST_LITERALS
        val mfLimit = srcLen - MFLIMIT

        while (ip <= mfLimit) {
            val seq = readLeInt(src, ip)
            val h = ((seq * -1640531535) ushr (32 - HASH_LOG)) and (HASH_SIZE - 1)
            val ref = hashTable[h]
            hashTable[h] = ip

            if (ref < 0 || (ip - ref) > MAX_DISTANCE || readLeInt(src, ref) != seq) {
                ip++
                continue
            }

            val litLen = ip - anchor
            // Count full match length
            var matchPos = ip + MIN_MATCH
            var refPos = ref + MIN_MATCH
            while (matchPos < matchLimit && src[matchPos] == src[refPos]) {
                matchPos++
                refPos++
            }
            val matchLen = matchPos - ip - MIN_MATCH

            // Worst-case space check before writing sequence
            val needed = 1 + (litLen / 255 + 1) + litLen + 2 + (matchLen / 255 + 1)
            if (op + needed >= maxDst) return -1

            val tokenPos = op++
            val litToken = if (litLen >= 15) 15 else litLen
            val matchToken = if (matchLen >= 15) 15 else matchLen
            dst[tokenPos] = ((litToken shl 4) or matchToken).toByte()

            if (litLen >= 15) {
                var rem = litLen - 15
                while (rem >= 255) {
                    dst[op++] = 255.toByte()
                    rem -= 255
                }
                dst[op++] = rem.toByte()
            }
            if (litLen > 0) {
                System.arraycopy(src, anchor, dst, op, litLen)
                op += litLen
            }

            val offset = ip - ref
            dst[op++] = (offset and 0xFF).toByte()
            dst[op++] = ((offset ushr 8) and 0xFF).toByte()

            if (matchLen >= 15) {
                var rem = matchLen - 15
                while (rem >= 255) {
                    dst[op++] = 255.toByte()
                    rem -= 255
                }
                dst[op++] = rem.toByte()
            }

            ip = matchPos
            anchor = ip
        }

        val lastLit = srcLen - anchor
        val neededEnd = 1 + (lastLit / 255 + 1) + lastLit
        if (op + neededEnd >= maxDst) return -1

        val litToken = if (lastLit >= 15) 15 else lastLit
        dst[op++] = (litToken shl 4).toByte()
        if (lastLit >= 15) {
            var rem = lastLit - 15
            while (rem >= 255) {
                dst[op++] = 255.toByte()
                rem -= 255
            }
            dst[op++] = rem.toByte()
        }
        if (lastLit > 0) {
            System.arraycopy(src, anchor, dst, op, lastLit)
            op += lastLit
        }
        return op
    }

    fun decompressBlock(src: ByteArray, srcLen: Int, dst: ByteArray): Int {
        var ip = 0
        var op = 0
        while (ip < srcLen) {
            val token = src[ip++].toInt() and 0xFF
            var litLen = token ushr 4
            if (litLen == 15) {
                while (true) {
                    if (ip >= srcLen) throw IOException("ERR_LZ4: Truncated literal length")
                    val b = src[ip++].toInt() and 0xFF
                    litLen += b
                    if (b != 255) break
                }
            }
            if (ip + litLen > srcLen || op + litLen > dst.size) {
                throw IOException("ERR_LZ4: Literal overrun")
            }
            if (litLen > 0) {
                System.arraycopy(src, ip, dst, op, litLen)
                ip += litLen
                op += litLen
            }
            if (ip >= srcLen) break

            if (ip + 2 > srcLen) throw IOException("ERR_LZ4: Truncated match offset")
            val offset = (src[ip].toInt() and 0xFF) or ((src[ip + 1].toInt() and 0xFF) shl 8)
            ip += 2
            if (offset == 0 || offset > op) throw IOException("ERR_LZ4: Invalid match offset $offset")

            var matchLen = (token and 0x0F) + MIN_MATCH
            if ((token and 0x0F) == 15) {
                while (true) {
                    if (ip >= srcLen) throw IOException("ERR_LZ4: Truncated match length")
                    val b = src[ip++].toInt() and 0xFF
                    matchLen += b
                    if (b != 255) break
                }
            }
            if (op + matchLen > dst.size) throw IOException("ERR_LZ4: Match overrun")
            var ref = op - offset
            for (i in 0 until matchLen) {
                dst[op++] = dst[ref++]
            }
        }
        return op
    }

    class Lz4FrameOutputStream(
        private val out: OutputStream,
        private val blockSize: Int = DEFAULT_BLOCK_SIZE
    ) : OutputStream() {
        private val rawBuf = ByteArray(blockSize)
        private val compBuf = ByteArray(blockSize + 64)
        private var rawPos = 0
        private val contentHash = XxHash32(0)
        private var closed = false

        init {
            val bdByte = when {
                blockSize <= 64 * 1024 -> 0x40
                blockSize <= 256 * 1024 -> 0x50
                blockSize <= 1024 * 1024 -> 0x60
                else -> 0x70
            }
            val flgByte = 0x64 // Version=01, B.Indep=1, B.Checksum=0, C.Size=0, C.Checksum=1
            val descriptor = byteArrayOf(flgByte.toByte(), bdByte.toByte())
            val hc = (XxHash32.hash(descriptor) ushr 8) and 0xFF
            writeLeInt(out, MAGIC)
            out.write(flgByte)
            out.write(bdByte)
            out.write(hc)
        }

        override fun write(b: Int) {
            rawBuf[rawPos++] = b.toByte()
            if (rawPos == rawBuf.size) flushBlock()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var p = off
            var rem = len
            while (rem > 0) {
                val space = rawBuf.size - rawPos
                val take = minOf(space, rem)
                System.arraycopy(b, p, rawBuf, rawPos, take)
                rawPos += take
                p += take
                rem -= take
                if (rawPos == rawBuf.size) flushBlock()
            }
        }

        private fun flushBlock() {
            if (rawPos == 0) return
            contentHash.update(rawBuf, 0, rawPos)
            val compLen = compressBlock(rawBuf, rawPos, compBuf)
            if (compLen > 0 && compLen < rawPos) {
                writeLeInt(out, compLen)
                out.write(compBuf, 0, compLen)
            } else {
                writeLeInt(out, rawPos or Int.MIN_VALUE)
                out.write(rawBuf, 0, rawPos)
            }
            rawPos = 0
        }

        override fun flush() {
            flushBlock()
            out.flush()
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                flushBlock()
                writeLeInt(out, 0) // EndMark
                writeLeInt(out, contentHash.digest()) // Content checksum
                out.flush()
            } finally {
                out.close()
            }
        }
    }

    class Lz4FrameInputStream(input: InputStream) : FilterInputStream(input) {
        private val hasBlockChecksum: Boolean
        private val hasContentChecksum: Boolean
        private val maxBlockSize: Int
        private val contentHash = XxHash32(0)
        private var outBuf: ByteArray
        private var outPos = 0
        private var outLen = 0
        private var eof = false

        init {
            val magic = readLeIntStream(input)
            if (magic != MAGIC) {
                throw IOException("ERR_LZ4: Invalid LZ4 frame magic 0x${magic.toUInt().toString(16)}")
            }
            val flg = readByteChecked(input)
            val bd = readByteChecked(input)
            val version = (flg ushr 6) and 0x03
            if (version != 1) throw IOException("ERR_LZ4: Unsupported frame version $version")
            hasBlockChecksum = (flg and 0x10) != 0
            val hasContentSize = (flg and 0x08) != 0
            hasContentChecksum = (flg and 0x04) != 0
            val hasDictId = (flg and 0x01) != 0

            val descBytes = mutableListOf(flg.toByte(), bd.toByte())
            if (hasContentSize) {
                repeat(8) { descBytes.add(readByteChecked(input).toByte()) }
            }
            if (hasDictId) {
                repeat(4) { descBytes.add(readByteChecked(input).toByte()) }
            }
            val expectedHc = (XxHash32.hash(descBytes.toByteArray()) ushr 8) and 0xFF
            val actualHc = readByteChecked(input)
            if (expectedHc != actualHc) {
                throw IOException("ERR_LZ4: Frame header checksum mismatch")
            }

            maxBlockSize = when ((bd ushr 4) and 0x07) {
                4 -> 64 * 1024
                5 -> 256 * 1024
                6 -> 1024 * 1024
                7 -> 4 * 1024 * 1024
                else -> throw IOException("ERR_LZ4: Unsupported block size code ${(bd ushr 4) and 0x07}")
            }
            outBuf = ByteArray(maxBlockSize)
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (outPos >= outLen) {
                if (eof) return -1
                readNextBlock()
            }
            val avail = minOf(len, outLen - outPos)
            System.arraycopy(outBuf, outPos, b, off, avail)
            outPos += avail
            return avail
        }

        private fun readNextBlock() {
            val blockHeader = readLeIntStream(`in`)
            if (blockHeader == 0) {
                if (hasContentChecksum) {
                    val expected = readLeIntStream(`in`)
                    val actual = contentHash.digest()
                    if (expected != actual) {
                        throw IOException("ERR_LZ4: Content checksum mismatch")
                    }
                }
                eof = true
                outPos = 0
                outLen = 0
                return
            }
            val uncompressed = (blockHeader and Int.MIN_VALUE) != 0
            val blockLen = blockHeader and 0x7FFFFFFF
            if (blockLen > maxBlockSize) {
                throw IOException("ERR_LZ4: Block size $blockLen exceeds max $maxBlockSize")
            }
            val blockData = ByteArray(blockLen)
            readFully(`in`, blockData, blockLen)
            if (hasBlockChecksum) {
                val bChk = readLeIntStream(`in`)
                val calc = XxHash32.hash(blockData, 0, blockLen)
                if (bChk != calc) throw IOException("ERR_LZ4: Block checksum mismatch")
            }
            if (uncompressed) {
                System.arraycopy(blockData, 0, outBuf, 0, blockLen)
                outLen = blockLen
            } else {
                outLen = decompressBlock(blockData, blockLen, outBuf)
            }
            if (hasContentChecksum) {
                contentHash.update(outBuf, 0, outLen)
            }
            outPos = 0
        }
    }

    private fun readLeInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun writeLeInt(out: OutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun readByteChecked(input: InputStream): Int {
        val v = input.read()
        if (v < 0) throw EOFException("ERR_LZ4: Unexpected EOF")
        return v
    }

    private fun readLeIntStream(input: InputStream): Int {
        val b0 = readByteChecked(input)
        val b1 = readByteChecked(input)
        val b2 = readByteChecked(input)
        val b3 = readByteChecked(input)
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) throw EOFException("ERR_LZ4: Truncated block payload")
            off += n
        }
    }
}
