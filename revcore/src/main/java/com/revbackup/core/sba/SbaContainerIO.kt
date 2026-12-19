package com.revbackup.core.sba

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom

data class SbaStreamingEntryInput(
    val name: String,
    val isTar: Boolean = true,
    val writePlainTo: (OutputStream) -> SbaTarStream.TarWriteCounts
)

/**
 * Big-endian SBA1 v2 container writer and reader matching the real Swift Backup v5.1.1
 * sample (`gg.altare.verify.dat`) byte-for-byte:
 * - SBA1 header: 144 bytes, big-endian, keyCheck[16] at 68..83, chunkSize u64 at 84..91,
 *   argon2MemoryKiB u32 at 92..95, parallelism u16 at 96..97, kdfFlag u16 at 98..99,
 *   kdfOutputLen u16 at 100..101, indexMacFlag u16 at 102..103, indexMac[32] at 104..135.
 * - SAE1 entry header: 24 bytes, big-endian, followed immediately by inline UTF-8 entry name.
 * - Encrypted payload: raw back-to-back AEGIS-256 chunks (ciphertext + 16B tag), NO 4B length prefix.
 * - SAI1 index: 16B header + UTF-8 JSON metadata + entryCount * (108B record + inline UTF-8 name).
 * - SAF1 footer: 32B big-endian with indexCrc32 (over SAI1) and footerCrc32 (over footer[0..27]).
 */
object SbaContainerWriter {
    private val rng = SecureRandom()

    fun write(
        outputFile: File,
        entries: List<SbaEntryInput>,
        zstdLevel: Int = SbaContainerFormat.CompressionPreset.FASTEST.zstdLevel,
        passphrase: String? = null,
        archiveMetadata: String = "{}",
        chunkSize: Int = SbaContainerFormat.DEFAULT_CHUNK_SIZE,
        argon2Iterations: Int = SbaContainerFormat.DEFAULT_ARGON2_ITERS,
        argon2MemoryKiB: Int = SbaContainerFormat.DEFAULT_ARGON2_MEM_KIB,
        argon2Parallelism: Int = SbaContainerFormat.DEFAULT_ARGON2_PAR,
        creationTimeMs: Long = System.currentTimeMillis()
    ): SbaHeader {
        require(zstdLevel == 0 || zstdLevel in 1..22) { "zstd level must be 0 or 1..22" }
        val metaBytes = archiveMetadata.toByteArray(Charsets.UTF_8)
        require(metaBytes.size <= SbaContainerFormat.MAX_ARCHIVE_META_BYTES) {
            "Archive metadata exceeds 1 MiB limit (${metaBytes.size} bytes)"
        }

        val isCompressed = zstdLevel > 0
        val isEncrypted = !passphrase.isNullOrEmpty()
        val effChunkSize = chunkSize.coerceIn(SbaContainerFormat.MIN_CHUNK_SIZE, SbaContainerFormat.MAX_CHUNK_SIZE)
        val hdrSize = SbaContainerFormat.HEADER_SIZE_V2
        val flags = (if (isCompressed) SbaContainerFormat.FLAG_COMPRESSED else 0) or
            (if (isEncrypted) SbaContainerFormat.FLAG_ENCRYPTED else 0)

        val salt = ByteArray(SbaContainerFormat.SALT_LEN)
        val nonceSeed = ByteArray(SbaContainerFormat.NONCE_SEED_LEN)
        val keyCheck = ByteArray(SbaContainerFormat.KEY_CHECK_LEN)
        var masterKey: ByteArray? = null

        if (isEncrypted) {
            rng.nextBytes(salt)
            rng.nextBytes(nonceSeed)
            masterKey = SbaCrypto.deriveKeyArgon2id(
                password = passphrase,
                salt = salt,
                iterations = argon2Iterations,
                memoryKiB = argon2MemoryKiB,
                parallelism = argon2Parallelism,
                outLen = SbaContainerFormat.DEFAULT_KDF_OUT_LEN
            )
            val kc = SbaCrypto.computeKeyCheck(masterKey, salt, nonceSeed)
            System.arraycopy(kc, 0, keyCheck, 0, SbaContainerFormat.KEY_CHECK_LEN)
        }

        val memMiB = if (isEncrypted) (argon2MemoryKiB / 1024).coerceAtLeast(1) else 0
        val tmpFile = SbaLayoutManager.tempSiblingFile(outputFile)
        outputFile.parentFile?.mkdirs()
        val records = ArrayList<SbaIndexRecord>(entries.size)
        val nameBytesList = entries.map { it.name.toByteArray(Charsets.UTF_8) }
        val headerBytes = ByteArray(hdrSize)
        var ok = false
        try {
            RandomAccessFile(tmpFile, "rw").use { raf ->
                // 1. SBA1 v2 header (144 bytes, BIG-ENDIAN; indexMac patched after index is serialized)
                System.arraycopy(SbaContainerFormat.MAGIC_FILE_BYTES, 0, headerBytes, 0, 4)
                SbaCrypto.putBe16(headerBytes, 4, SbaContainerFormat.VERSION_2)
                SbaCrypto.putBe16(headerBytes, 6, hdrSize)
                SbaCrypto.putBe32(headerBytes, 8, flags)
                SbaCrypto.putBe64(headerBytes, 12, creationTimeMs)
                SbaCrypto.putBe16(headerBytes, 20, if (isCompressed) SbaContainerFormat.COMP_ZSTD else SbaContainerFormat.COMP_NONE)
                SbaCrypto.putBe16(headerBytes, 22, zstdLevel)
                SbaCrypto.putBe16(headerBytes, 24, if (isEncrypted) SbaContainerFormat.ENC_AEGIS_256 else SbaContainerFormat.ENC_NONE)
                SbaCrypto.putBe16(headerBytes, 26, if (isEncrypted) SbaContainerFormat.KDF_ARGON2ID else SbaContainerFormat.KDF_NONE)
                SbaCrypto.putBe16(headerBytes, 28, if (isEncrypted) argon2Iterations else 0)
                SbaCrypto.putBe16(headerBytes, 30, memMiB)
                SbaCrypto.putBe16(headerBytes, 32, if (isEncrypted) SbaContainerFormat.SALT_LEN else 0)
                SbaCrypto.putBe16(headerBytes, 34, if (isEncrypted) SbaContainerFormat.NONCE_SEED_LEN else 0)
                System.arraycopy(salt, 0, headerBytes, 36, SbaContainerFormat.SALT_LEN)
                System.arraycopy(nonceSeed, 0, headerBytes, 52, SbaContainerFormat.NONCE_SEED_LEN)
                System.arraycopy(keyCheck, 0, headerBytes, 68, SbaContainerFormat.KEY_CHECK_LEN)
                SbaCrypto.putBe64(headerBytes, 84, effChunkSize.toLong())
                SbaCrypto.putBe32(headerBytes, 92, if (isEncrypted) argon2MemoryKiB else 0)
                SbaCrypto.putBe16(headerBytes, 96, if (isEncrypted) argon2Parallelism else 0)
                SbaCrypto.putBe16(headerBytes, 98, if (isEncrypted) 1 else 0)
                SbaCrypto.putBe16(headerBytes, 100, if (isEncrypted) SbaContainerFormat.DEFAULT_KDF_OUT_LEN else 0)
                SbaCrypto.putBe16(headerBytes, 102, 1) // indexMacFlag
                raf.write(headerBytes)

                // 2. SAE1 entries (24B BE header + inline UTF-8 name + payload with NO chunk length prefix)
                var curOff = hdrSize.toLong()
                entries.forEachIndexed { order, entry ->
                    val nameBytes = nameBytesList[order]
                    require(nameBytes.size <= 0xFFFF) { "Entry name too long: ${entry.name}" }
                    val compBytes = if (isCompressed) Zstd.compress(entry.data, zstdLevel) else entry.data
                    val payloadOut = ByteArrayOutputStream(compBytes.size + if (isEncrypted) 64 else 0)
                    if (isEncrypted) {
                        val key = masterKey!!
                        if (compBytes.isEmpty()) {
                            val sealed = SbaCrypto.sealChunkAegis256(key, nonceSeed, order.toLong(), nameBytes, 0L, ByteArray(0))
                            payloadOut.write(sealed)
                        } else {
                            var off = 0
                            var chunkIdx = 0L
                            while (off < compBytes.size) {
                                val end = minOf(off + effChunkSize, compBytes.size)
                                val plainChunk = compBytes.copyOfRange(off, end)
                                val sealed = SbaCrypto.sealChunkAegis256(key, nonceSeed, order.toLong(), nameBytes, chunkIdx, plainChunk)
                                payloadOut.write(sealed)
                                chunkIdx++
                                off = end
                            }
                        }
                    } else {
                        payloadOut.write(compBytes)
                    }
                    val storedPayload = payloadOut.toByteArray()
                    val eFlags = SbaContainerFormat.entryFlags(isCompressed, isEncrypted, entry.isTar)

                    val ehdr = ByteArray(SbaContainerFormat.ENTRY_HEADER_SIZE)
                    System.arraycopy(SbaContainerFormat.MAGIC_ENTRY_BYTES, 0, ehdr, 0, 4)
                    SbaCrypto.putBe16(ehdr, 4, SbaContainerFormat.ENTRY_HEADER_SIZE)
                    SbaCrypto.putBe32(ehdr, 6, 0) // reserved
                    SbaCrypto.putBe16(ehdr, 10, eFlags)
                    SbaCrypto.putBe16(ehdr, 12, nameBytes.size)
                    // bytes 14..23 reserved zero

                    val entryOffset = curOff
                    val dataOffset = entryOffset + SbaContainerFormat.ENTRY_HEADER_SIZE + nameBytes.size
                    raf.write(ehdr)
                    raf.write(nameBytes)
                    raf.write(storedPayload)
                    curOff = dataOffset + storedPayload.size

                    records.add(
                        SbaIndexRecord(
                            name = entry.name,
                            entryOffset = entryOffset,
                            dataOffset = dataOffset,
                            storedSize = storedPayload.size.toLong(),
                            compressedSize = compBytes.size.toLong(),
                            uncompressedSize = entry.data.size.toLong(),
                            entryFlags = eFlags,
                            totalCount = entry.totalCount,
                            dirCount = entry.dirCount,
                            fileCount = entry.fileCount
                        )
                    )
                }

                // 3. Serialize SAI1 index (16B header + JSON + per-entry 108B record + inline UTF-8 name)
                val totalNames = nameBytesList.sumOf { it.size }
                val indexSize = SbaContainerFormat.INDEX_HEADER_SIZE +
                    metaBytes.size +
                    (records.size * SbaContainerFormat.INDEX_RECORD_SIZE_V2) +
                    totalNames
                val indexBuf = ByteArray(indexSize)
                System.arraycopy(SbaContainerFormat.MAGIC_INDEX_BYTES, 0, indexBuf, 0, 4)
                SbaCrypto.putBe16(indexBuf, 4, SbaContainerFormat.INDEX_HEADER_SIZE)
                SbaCrypto.putBe16(indexBuf, 6, SbaContainerFormat.VERSION_2)
                SbaCrypto.putBe32(indexBuf, 8, records.size)
                SbaCrypto.putBe32(indexBuf, 12, metaBytes.size)
                var p = SbaContainerFormat.INDEX_HEADER_SIZE
                System.arraycopy(metaBytes, 0, indexBuf, p, metaBytes.size)
                p += metaBytes.size

                records.forEachIndexed { i, rec ->
                    val nb = nameBytesList[i]
                    SbaCrypto.putBe64(indexBuf, p + 0, rec.entryOffset)
                    SbaCrypto.putBe64(indexBuf, p + 8, rec.dataOffset)
                    SbaCrypto.putBe64(indexBuf, p + 16, rec.storedSize)
                    SbaCrypto.putBe64(indexBuf, p + 24, rec.compressedSize)
                    SbaCrypto.putBe64(indexBuf, p + 32, rec.uncompressedSize)
                    SbaCrypto.putBe32(indexBuf, p + 40, rec.entryFlags)
                    SbaCrypto.putBe16(indexBuf, p + 44, nb.size)
                    SbaCrypto.putBe16(indexBuf, p + 46, 0) // reserved
                    // p+48..p+79: 32 zero bytes; p+80..p+83: reserved 0
                    SbaCrypto.putBe64(indexBuf, p + 84, rec.totalCount)
                    SbaCrypto.putBe64(indexBuf, p + 92, rec.dirCount)
                    SbaCrypto.putBe64(indexBuf, p + 100, rec.fileCount)
                    p += SbaContainerFormat.INDEX_RECORD_SIZE_V2
                    System.arraycopy(nb, 0, indexBuf, p, nb.size)
                    p += nb.size
                }

                val indexOffset = curOff
                raf.write(indexBuf)

                // 4. Write SAF1 footer (32B BE with indexCrc32 + footerCrc32)
                val indexCrc = SbaCrypto.crc32(indexBuf)
                val footer = ByteArray(SbaContainerFormat.FOOTER_SIZE)
                System.arraycopy(SbaContainerFormat.MAGIC_FOOTER_BYTES, 0, footer, 0, 4)
                SbaCrypto.putBe16(footer, 4, SbaContainerFormat.FOOTER_SIZE)
                SbaCrypto.putBe16(footer, 6, SbaContainerFormat.VERSION_2)
                SbaCrypto.putBe64(footer, 8, indexOffset)
                SbaCrypto.putBe64(footer, 16, indexBuf.size.toLong())
                SbaCrypto.putBe32(footer, 24, indexCrc.toInt())
                val footerCrc = SbaCrypto.crc32(footer, 0, 28)
                SbaCrypto.putBe32(footer, 28, footerCrc.toInt())
                raf.write(footer)

                // 5. Patch indexMac[32] at header offset 104 (covers zeroed header + footer metadata + SAI1 index)
                val indexMac = SbaCrypto.computeIndexMac(
                    key = masterKey,
                    salt = salt,
                    nonceSeed = nonceSeed,
                    headerBytes = headerBytes,
                    indexOffset = indexOffset,
                    indexSize = indexBuf.size.toLong(),
                    indexCrc32 = indexCrc,
                    indexBytes = indexBuf
                )
                System.arraycopy(indexMac, 0, headerBytes, SbaContainerFormat.INDEX_MAC_OFFSET_V2, SbaContainerFormat.INDEX_MAC_LEN)
                raf.seek(SbaContainerFormat.INDEX_MAC_OFFSET_V2.toLong())
                raf.write(indexMac)
                runCatching { raf.fd.sync() }
            }
            if (!tmpFile.renameTo(outputFile)) {
                tmpFile.copyTo(outputFile, overwrite = true)
                tmpFile.delete()
            }
            ok = true
            return SbaHeader(
                version = SbaContainerFormat.VERSION_2,
                headerSize = hdrSize,
                flags = flags,
                creationTimeMs = creationTimeMs,
                compressionMethod = if (isCompressed) SbaContainerFormat.COMP_ZSTD else SbaContainerFormat.COMP_NONE,
                zstdLevel = zstdLevel,
                encryptionMethod = if (isEncrypted) SbaContainerFormat.ENC_AEGIS_256 else SbaContainerFormat.ENC_NONE,
                kdfId = if (isEncrypted) SbaContainerFormat.KDF_ARGON2ID else SbaContainerFormat.KDF_NONE,
                argon2Iterations = if (isEncrypted) argon2Iterations else 0,
                argon2MemoryMiB = memMiB,
                saltLen = if (isEncrypted) SbaContainerFormat.SALT_LEN else 0,
                nonceSeedLen = if (isEncrypted) SbaContainerFormat.NONCE_SEED_LEN else 0,
                salt = salt,
                nonceSeed = nonceSeed,
                keyCheck = keyCheck,
                chunkSize = effChunkSize.toLong(),
                argon2MemoryKiB = if (isEncrypted) argon2MemoryKiB else 0,
                argon2Parallelism = if (isEncrypted) argon2Parallelism else 0,
                kdfFlag = if (isEncrypted) 1 else 0,
                kdfOutputLen = if (isEncrypted) SbaContainerFormat.DEFAULT_KDF_OUT_LEN else 0,
                indexMacFlag = 1,
                indexMac = headerBytes.copyOfRange(
                    SbaContainerFormat.INDEX_MAC_OFFSET_V2,
                    SbaContainerFormat.INDEX_MAC_OFFSET_V2 + SbaContainerFormat.INDEX_MAC_LEN
                )
            )
        } finally {
            masterKey?.fill(0)
            if (!ok) tmpFile.delete()
        }
    }

    /**
     * Streaming SBA1 v2 writer that pipes plaintext (e.g. TAR) -> Zstd -> 1 MiB AEGIS-256 chunks
     * directly to [outputFile] without buffering full entries in heap memory.
     */
    fun writeStreaming(
        outputFile: File,
        entries: List<SbaStreamingEntryInput>,
        zstdLevel: Int = SbaContainerFormat.CompressionPreset.FASTEST.zstdLevel,
        passphrase: String? = null,
        archiveMetadata: String = "{}",
        chunkSize: Int = SbaContainerFormat.DEFAULT_CHUNK_SIZE,
        argon2Iterations: Int = SbaContainerFormat.DEFAULT_ARGON2_ITERS,
        argon2MemoryKiB: Int = SbaContainerFormat.DEFAULT_ARGON2_MEM_KIB,
        argon2Parallelism: Int = SbaContainerFormat.DEFAULT_ARGON2_PAR,
        creationTimeMs: Long = System.currentTimeMillis()
    ): Pair<SbaHeader, List<SbaIndexRecord>> {
        require(zstdLevel == 0 || zstdLevel in 1..22) { "zstd level must be 0 or 1..22" }
        val metaBytes = archiveMetadata.toByteArray(Charsets.UTF_8)
        require(metaBytes.size <= SbaContainerFormat.MAX_ARCHIVE_META_BYTES) {
            "Archive metadata exceeds 1 MiB limit (${metaBytes.size} bytes)"
        }

        val isCompressed = zstdLevel > 0
        val isEncrypted = !passphrase.isNullOrEmpty()
        val effChunkSize = chunkSize.coerceIn(SbaContainerFormat.MIN_CHUNK_SIZE, SbaContainerFormat.MAX_CHUNK_SIZE)
        val hdrSize = SbaContainerFormat.HEADER_SIZE_V2
        val flags = (if (isCompressed) SbaContainerFormat.FLAG_COMPRESSED else 0) or
            (if (isEncrypted) SbaContainerFormat.FLAG_ENCRYPTED else 0)

        val salt = ByteArray(SbaContainerFormat.SALT_LEN)
        val nonceSeed = ByteArray(SbaContainerFormat.NONCE_SEED_LEN)
        val keyCheck = ByteArray(SbaContainerFormat.KEY_CHECK_LEN)
        var masterKey: ByteArray? = null

        if (isEncrypted) {
            rng.nextBytes(salt)
            rng.nextBytes(nonceSeed)
            masterKey = SbaCrypto.deriveKeyArgon2id(
                password = passphrase,
                salt = salt,
                iterations = argon2Iterations,
                memoryKiB = argon2MemoryKiB,
                parallelism = argon2Parallelism,
                outLen = SbaContainerFormat.DEFAULT_KDF_OUT_LEN
            )
            val kc = SbaCrypto.computeKeyCheck(masterKey, salt, nonceSeed)
            System.arraycopy(kc, 0, keyCheck, 0, SbaContainerFormat.KEY_CHECK_LEN)
        }

        val memMiB = if (isEncrypted) (argon2MemoryKiB / 1024).coerceAtLeast(1) else 0
        val tmpFile = SbaLayoutManager.tempSiblingFile(outputFile)
        outputFile.parentFile?.mkdirs()
        val records = ArrayList<SbaIndexRecord>(entries.size)
        val nameBytesList = entries.map { it.name.toByteArray(Charsets.UTF_8) }
        val headerBytes = ByteArray(hdrSize)
        val chunkAccum = ByteArray(effChunkSize)
        var ok = false
        try {
            RandomAccessFile(tmpFile, "rw").use { raf ->
                System.arraycopy(SbaContainerFormat.MAGIC_FILE_BYTES, 0, headerBytes, 0, 4)
                SbaCrypto.putBe16(headerBytes, 4, SbaContainerFormat.VERSION_2)
                SbaCrypto.putBe16(headerBytes, 6, hdrSize)
                SbaCrypto.putBe32(headerBytes, 8, flags)
                SbaCrypto.putBe64(headerBytes, 12, creationTimeMs)
                SbaCrypto.putBe16(headerBytes, 20, if (isCompressed) SbaContainerFormat.COMP_ZSTD else SbaContainerFormat.COMP_NONE)
                SbaCrypto.putBe16(headerBytes, 22, zstdLevel)
                SbaCrypto.putBe16(headerBytes, 24, if (isEncrypted) SbaContainerFormat.ENC_AEGIS_256 else SbaContainerFormat.ENC_NONE)
                SbaCrypto.putBe16(headerBytes, 26, if (isEncrypted) SbaContainerFormat.KDF_ARGON2ID else SbaContainerFormat.KDF_NONE)
                SbaCrypto.putBe16(headerBytes, 28, if (isEncrypted) argon2Iterations else 0)
                SbaCrypto.putBe16(headerBytes, 30, memMiB)
                SbaCrypto.putBe16(headerBytes, 32, if (isEncrypted) SbaContainerFormat.SALT_LEN else 0)
                SbaCrypto.putBe16(headerBytes, 34, if (isEncrypted) SbaContainerFormat.NONCE_SEED_LEN else 0)
                System.arraycopy(salt, 0, headerBytes, 36, SbaContainerFormat.SALT_LEN)
                System.arraycopy(nonceSeed, 0, headerBytes, 52, SbaContainerFormat.NONCE_SEED_LEN)
                System.arraycopy(keyCheck, 0, headerBytes, 68, SbaContainerFormat.KEY_CHECK_LEN)
                SbaCrypto.putBe64(headerBytes, 84, effChunkSize.toLong())
                SbaCrypto.putBe32(headerBytes, 92, if (isEncrypted) argon2MemoryKiB else 0)
                SbaCrypto.putBe16(headerBytes, 96, if (isEncrypted) argon2Parallelism else 0)
                SbaCrypto.putBe16(headerBytes, 98, if (isEncrypted) 1 else 0)
                SbaCrypto.putBe16(headerBytes, 100, if (isEncrypted) SbaContainerFormat.DEFAULT_KDF_OUT_LEN else 0)
                SbaCrypto.putBe16(headerBytes, 102, 1)
                raf.write(headerBytes)

                var curOff = hdrSize.toLong()
                entries.forEachIndexed { order, entry ->
                    val nameBytes = nameBytesList[order]
                    require(nameBytes.size <= 0xFFFF) { "Entry name too long: ${entry.name}" }
                    val eFlags = SbaContainerFormat.entryFlags(isCompressed, isEncrypted, entry.isTar)
                    val ehdr = ByteArray(SbaContainerFormat.ENTRY_HEADER_SIZE)
                    System.arraycopy(SbaContainerFormat.MAGIC_ENTRY_BYTES, 0, ehdr, 0, 4)
                    SbaCrypto.putBe16(ehdr, 4, SbaContainerFormat.ENTRY_HEADER_SIZE)
                    SbaCrypto.putBe32(ehdr, 6, 0)
                    SbaCrypto.putBe16(ehdr, 10, eFlags)
                    SbaCrypto.putBe16(ehdr, 12, nameBytes.size)

                    val entryOffset = curOff
                    val dataOffset = entryOffset + SbaContainerFormat.ENTRY_HEADER_SIZE + nameBytes.size
                    raf.write(ehdr)
                    raf.write(nameBytes)

                    var storedBytes = 0L
                    var compressedBytes = 0L
                    var uncompressedBytes = 0L
                    var chunkIdx = 0L
                    var chunkFill = 0

                    fun flushEncryptedChunk(forceEmpty: Boolean) {
                        if (chunkFill == 0 && !forceEmpty) return
                        val plainSlice = if (chunkFill == effChunkSize) chunkAccum else chunkAccum.copyOf(chunkFill)
                        val sealed = SbaCrypto.sealChunkAegis256(
                            key = masterKey!!,
                            nonceSeed = nonceSeed,
                            entryOrder = order.toLong(),
                            entryNameUtf8 = nameBytes,
                            chunkIndex = chunkIdx,
                            plain = plainSlice
                        )
                        if (plainSlice !== chunkAccum) plainSlice.fill(0)
                        raf.write(sealed)
                        storedBytes += sealed.size
                        chunkIdx++
                        chunkFill = 0
                    }

                    val chunkSink = object : OutputStream() {
                        override fun write(b: Int) {
                            write(byteArrayOf(b.toByte()), 0, 1)
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (len <= 0) return
                            compressedBytes += len
                            if (!isEncrypted) {
                                raf.write(b, off, len)
                                storedBytes += len
                                return
                            }
                            var pos = off
                            var rem = len
                            while (rem > 0) {
                                val take = minOf(effChunkSize - chunkFill, rem)
                                System.arraycopy(b, pos, chunkAccum, chunkFill, take)
                                chunkFill += take
                                pos += take
                                rem -= take
                                if (chunkFill == effChunkSize) {
                                    flushEncryptedChunk(forceEmpty = false)
                                }
                            }
                        }
                    }

                    val plainCounterSink = object : OutputStream() {
                        private val downstream: OutputStream = if (isCompressed) {
                            ZstdOutputStream(chunkSink, zstdLevel)
                        } else {
                            chunkSink
                        }

                        override fun write(b: Int) {
                            uncompressedBytes += 1L
                            downstream.write(b)
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (len <= 0) return
                            uncompressedBytes += len.toLong()
                            downstream.write(b, off, len)
                        }

                        override fun flush() {
                            downstream.flush()
                        }

                        override fun close() {
                            if (isCompressed) downstream.close() else downstream.flush()
                        }
                    }

                    val counts = plainCounterSink.use { sink ->
                        entry.writePlainTo(sink)
                    }
                    if (isEncrypted) {
                        flushEncryptedChunk(forceEmpty = (compressedBytes == 0L && chunkIdx == 0L))
                    }
                    curOff = dataOffset + storedBytes

                    records.add(
                        SbaIndexRecord(
                            name = entry.name,
                            entryOffset = entryOffset,
                            dataOffset = dataOffset,
                            storedSize = storedBytes,
                            compressedSize = compressedBytes,
                            uncompressedSize = uncompressedBytes,
                            entryFlags = eFlags,
                            totalCount = counts.totalCount,
                            dirCount = counts.dirCount,
                            fileCount = counts.fileCount
                        )
                    )
                }

                val totalNames = nameBytesList.sumOf { it.size }
                val indexSize = SbaContainerFormat.INDEX_HEADER_SIZE +
                    metaBytes.size +
                    (records.size * SbaContainerFormat.INDEX_RECORD_SIZE_V2) +
                    totalNames
                val indexBuf = ByteArray(indexSize)
                System.arraycopy(SbaContainerFormat.MAGIC_INDEX_BYTES, 0, indexBuf, 0, 4)
                SbaCrypto.putBe16(indexBuf, 4, SbaContainerFormat.INDEX_HEADER_SIZE)
                SbaCrypto.putBe16(indexBuf, 6, SbaContainerFormat.VERSION_2)
                SbaCrypto.putBe32(indexBuf, 8, records.size)
                SbaCrypto.putBe32(indexBuf, 12, metaBytes.size)
                var p = SbaContainerFormat.INDEX_HEADER_SIZE
                System.arraycopy(metaBytes, 0, indexBuf, p, metaBytes.size)
                p += metaBytes.size

                records.forEachIndexed { i, rec ->
                    val nb = nameBytesList[i]
                    SbaCrypto.putBe64(indexBuf, p + 0, rec.entryOffset)
                    SbaCrypto.putBe64(indexBuf, p + 8, rec.dataOffset)
                    SbaCrypto.putBe64(indexBuf, p + 16, rec.storedSize)
                    SbaCrypto.putBe64(indexBuf, p + 24, rec.compressedSize)
                    SbaCrypto.putBe64(indexBuf, p + 32, rec.uncompressedSize)
                    SbaCrypto.putBe32(indexBuf, p + 40, rec.entryFlags)
                    SbaCrypto.putBe16(indexBuf, p + 44, nb.size)
                    SbaCrypto.putBe16(indexBuf, p + 46, 0)
                    SbaCrypto.putBe64(indexBuf, p + 84, rec.totalCount)
                    SbaCrypto.putBe64(indexBuf, p + 92, rec.dirCount)
                    SbaCrypto.putBe64(indexBuf, p + 100, rec.fileCount)
                    p += SbaContainerFormat.INDEX_RECORD_SIZE_V2
                    System.arraycopy(nb, 0, indexBuf, p, nb.size)
                    p += nb.size
                }

                val indexOffset = curOff
                raf.write(indexBuf)

                val indexCrc = SbaCrypto.crc32(indexBuf)
                val footer = ByteArray(SbaContainerFormat.FOOTER_SIZE)
                System.arraycopy(SbaContainerFormat.MAGIC_FOOTER_BYTES, 0, footer, 0, 4)
                SbaCrypto.putBe16(footer, 4, SbaContainerFormat.FOOTER_SIZE)
                SbaCrypto.putBe16(footer, 6, SbaContainerFormat.VERSION_2)
                SbaCrypto.putBe64(footer, 8, indexOffset)
                SbaCrypto.putBe64(footer, 16, indexBuf.size.toLong())
                SbaCrypto.putBe32(footer, 24, indexCrc.toInt())
                val footerCrc = SbaCrypto.crc32(footer, 0, 28)
                SbaCrypto.putBe32(footer, 28, footerCrc.toInt())
                raf.write(footer)

                val indexMac = SbaCrypto.computeIndexMac(
                    key = masterKey,
                    salt = salt,
                    nonceSeed = nonceSeed,
                    headerBytes = headerBytes,
                    indexOffset = indexOffset,
                    indexSize = indexBuf.size.toLong(),
                    indexCrc32 = indexCrc,
                    indexBytes = indexBuf
                )
                System.arraycopy(indexMac, 0, headerBytes, SbaContainerFormat.INDEX_MAC_OFFSET_V2, SbaContainerFormat.INDEX_MAC_LEN)
                raf.seek(SbaContainerFormat.INDEX_MAC_OFFSET_V2.toLong())
                raf.write(indexMac)
                runCatching { raf.fd.sync() }
            }
            if (!tmpFile.renameTo(outputFile)) {
                tmpFile.copyTo(outputFile, overwrite = true)
                tmpFile.delete()
            }
            ok = true
            val outHeader = SbaHeader(
                version = SbaContainerFormat.VERSION_2,
                headerSize = hdrSize,
                flags = flags,
                creationTimeMs = creationTimeMs,
                compressionMethod = if (isCompressed) SbaContainerFormat.COMP_ZSTD else SbaContainerFormat.COMP_NONE,
                zstdLevel = zstdLevel,
                encryptionMethod = if (isEncrypted) SbaContainerFormat.ENC_AEGIS_256 else SbaContainerFormat.ENC_NONE,
                kdfId = if (isEncrypted) SbaContainerFormat.KDF_ARGON2ID else SbaContainerFormat.KDF_NONE,
                argon2Iterations = if (isEncrypted) argon2Iterations else 0,
                argon2MemoryMiB = memMiB,
                saltLen = if (isEncrypted) SbaContainerFormat.SALT_LEN else 0,
                nonceSeedLen = if (isEncrypted) SbaContainerFormat.NONCE_SEED_LEN else 0,
                salt = salt,
                nonceSeed = nonceSeed,
                keyCheck = keyCheck,
                chunkSize = effChunkSize.toLong(),
                argon2MemoryKiB = if (isEncrypted) argon2MemoryKiB else 0,
                argon2Parallelism = if (isEncrypted) argon2Parallelism else 0,
                kdfFlag = if (isEncrypted) 1 else 0,
                kdfOutputLen = if (isEncrypted) SbaContainerFormat.DEFAULT_KDF_OUT_LEN else 0,
                indexMacFlag = 1,
                indexMac = headerBytes.copyOfRange(
                    SbaContainerFormat.INDEX_MAC_OFFSET_V2,
                    SbaContainerFormat.INDEX_MAC_OFFSET_V2 + SbaContainerFormat.INDEX_MAC_LEN
                )
            )
            return outHeader to records
        } finally {
            chunkAccum.fill(0)
            masterKey?.fill(0)
            if (!ok) tmpFile.delete()
        }
    }
}

object SbaContainerReader {
    data class StructureInfo(
        val header: SbaHeader,
        val archiveMetadata: String,
        val records: List<SbaIndexRecord>,
        val footer: SbaFooter
    )

    fun readHeader(hdrBytes: ByteArray): SbaHeader {
        require(hdrBytes.size >= SbaContainerFormat.HEADER_SIZE_V2) { "Truncated SBA1 header" }
        require(String(hdrBytes, 0, 4, Charsets.US_ASCII) == SbaContainerFormat.MAGIC_FILE) {
            "Invalid SBA1 header magic"
        }
        val version = SbaCrypto.getBe16(hdrBytes, 4)
        val headerSize = SbaCrypto.getBe16(hdrBytes, 6)
        require(version == SbaContainerFormat.VERSION_2 && headerSize == SbaContainerFormat.HEADER_SIZE_V2) {
            "Invalid SBA header version/size: v$version / $headerSize"
        }
        return SbaHeader(
            version = version,
            headerSize = headerSize,
            flags = SbaCrypto.getBe32(hdrBytes, 8),
            creationTimeMs = SbaCrypto.getBe64(hdrBytes, 12),
            compressionMethod = SbaCrypto.getBe16(hdrBytes, 20),
            zstdLevel = SbaCrypto.getBe16(hdrBytes, 22),
            encryptionMethod = SbaCrypto.getBe16(hdrBytes, 24),
            kdfId = SbaCrypto.getBe16(hdrBytes, 26),
            argon2Iterations = SbaCrypto.getBe16(hdrBytes, 28),
            argon2MemoryMiB = SbaCrypto.getBe16(hdrBytes, 30),
            saltLen = SbaCrypto.getBe16(hdrBytes, 32),
            nonceSeedLen = SbaCrypto.getBe16(hdrBytes, 34),
            salt = hdrBytes.copyOfRange(36, 52),
            nonceSeed = hdrBytes.copyOfRange(52, 68),
            keyCheck = hdrBytes.copyOfRange(68, 84),
            chunkSize = SbaCrypto.getBe64(hdrBytes, 84),
            argon2MemoryKiB = SbaCrypto.getBe32(hdrBytes, 92),
            argon2Parallelism = SbaCrypto.getBe16(hdrBytes, 96),
            kdfFlag = SbaCrypto.getBe16(hdrBytes, 98),
            kdfOutputLen = SbaCrypto.getBe16(hdrBytes, 100),
            indexMacFlag = SbaCrypto.getBe16(hdrBytes, 102),
            indexMac = hdrBytes.copyOfRange(SbaContainerFormat.INDEX_MAC_OFFSET_V2, SbaContainerFormat.INDEX_MAC_OFFSET_V2 + SbaContainerFormat.INDEX_MAC_LEN)
        )
    }

    fun readFooter(footerBytes: ByteArray): SbaFooter {
        require(footerBytes.size == SbaContainerFormat.FOOTER_SIZE) { "Truncated SAF1 footer" }
        val footerMagic = String(footerBytes, 0, 4, Charsets.US_ASCII)
        require(footerMagic == SbaContainerFormat.MAGIC_FOOTER) { "Invalid SBA footer magic" }
        val storedFooterCrc = SbaCrypto.getBe32(footerBytes, 28).toLong() and 0xFFFF_FFFFL
        val computedFooterCrc = SbaCrypto.crc32(footerBytes, 0, 28)
        if (storedFooterCrc != computedFooterCrc) {
            throw IllegalStateException(SbaContainerFormat.ERROR_FOOTER_CRC_MISMATCH)
        }
        return SbaFooter(
            footerSize = SbaCrypto.getBe16(footerBytes, 4),
            version = SbaCrypto.getBe16(footerBytes, 6),
            indexOffset = SbaCrypto.getBe64(footerBytes, 8),
            indexSize = SbaCrypto.getBe64(footerBytes, 16),
            indexCrc32 = SbaCrypto.getBe32(footerBytes, 24).toLong() and 0xFFFF_FFFFL,
            footerCrc32 = storedFooterCrc
        )
    }

    /**
     * Parses and validates header, footer (both CRCs), SAI1 index, and contiguous SAE1 entry headers
     * without requiring a passphrase.
     */
    fun readStructure(inputFile: File): StructureInfo {
        require(inputFile.isFile) { "Archive file does not exist: ${inputFile.absolutePath}" }
        val fileLen = inputFile.length()
        require(fileLen >= (SbaContainerFormat.HEADER_SIZE_V2 + SbaContainerFormat.FOOTER_SIZE).toLong()) {
            "SBA archive truncated or too small"
        }
        RandomAccessFile(inputFile, "r").use { raf ->
            val footerBytes = ByteArray(SbaContainerFormat.FOOTER_SIZE)
            raf.seek(fileLen - SbaContainerFormat.FOOTER_SIZE)
            raf.readFully(footerBytes)
            val footer = readFooter(footerBytes)

            val hdrBytes = ByteArray(SbaContainerFormat.HEADER_SIZE_V2)
            raf.seek(0L)
            raf.readFully(hdrBytes)
            val header = readHeader(hdrBytes)
            require(footer.footerSize == SbaContainerFormat.FOOTER_SIZE && footer.version == header.version) {
                "SBA header/footer version mismatch"
            }

            require(
                footer.indexOffset >= header.headerSize.toLong() &&
                    footer.indexSize >= SbaContainerFormat.INDEX_HEADER_SIZE.toLong() &&
                    footer.indexOffset + footer.indexSize == fileLen - SbaContainerFormat.FOOTER_SIZE
            ) { "Invalid SBA index bounds" }

            val indexBuf = ByteArray(footer.indexSize.toInt())
            raf.seek(footer.indexOffset)
            raf.readFully(indexBuf)
            val actualIdxCrc = SbaCrypto.crc32(indexBuf)
            if (actualIdxCrc != footer.indexCrc32) {
                throw IllegalStateException(SbaContainerFormat.ERROR_INDEX_CRC_MISMATCH)
            }
            require(String(indexBuf, 0, 4, Charsets.US_ASCII) == SbaContainerFormat.MAGIC_INDEX) {
                "Invalid SAI1 index magic"
            }
            val idxHdrSize = SbaCrypto.getBe16(indexBuf, 4)
            val idxVer = SbaCrypto.getBe16(indexBuf, 6)
            val entryCount = SbaCrypto.getBe32(indexBuf, 8)
            val metaLen = SbaCrypto.getBe32(indexBuf, 12)
            require(idxHdrSize == SbaContainerFormat.INDEX_HEADER_SIZE && idxVer == SbaContainerFormat.VERSION_2) {
                "Invalid SAI1 header size/version: $idxHdrSize / v$idxVer"
            }
            require(metaLen in 0..SbaContainerFormat.MAX_ARCHIVE_META_BYTES && idxHdrSize + metaLen <= indexBuf.size) {
                "Archive metadata exceeds limit or truncated: $metaLen"
            }
            val archiveMeta = String(indexBuf, idxHdrSize, metaLen, Charsets.UTF_8)

            var pos = idxHdrSize + metaLen
            var expectedOff = header.headerSize.toLong()
            val records = ArrayList<SbaIndexRecord>(entryCount)
            for (i in 0 until entryCount) {
                require(pos + SbaContainerFormat.INDEX_RECORD_SIZE_V2 <= indexBuf.size) {
                    "Truncated SAI1 record at index $i"
                }
                val entryOffset = SbaCrypto.getBe64(indexBuf, pos + 0)
                val dataOffset = SbaCrypto.getBe64(indexBuf, pos + 8)
                val storedSize = SbaCrypto.getBe64(indexBuf, pos + 16)
                val compressedSize = SbaCrypto.getBe64(indexBuf, pos + 24)
                val uncompressedSize = SbaCrypto.getBe64(indexBuf, pos + 32)
                val entryFlags = SbaCrypto.getBe32(indexBuf, pos + 40)
                val nameLen = SbaCrypto.getBe16(indexBuf, pos + 44)
                val totalCount = SbaCrypto.getBe64(indexBuf, pos + 84)
                val dirCount = SbaCrypto.getBe64(indexBuf, pos + 92)
                val fileCount = SbaCrypto.getBe64(indexBuf, pos + 100)
                pos += SbaContainerFormat.INDEX_RECORD_SIZE_V2
                require(pos + nameLen <= indexBuf.size) { "Truncated inline entry name at index $i" }
                val name = String(indexBuf, pos, nameLen, Charsets.UTF_8)
                pos += nameLen

                require(entryOffset == expectedOff) { "Non-contiguous SBA entry at index $i" }
                require(dataOffset == entryOffset + SbaContainerFormat.ENTRY_HEADER_SIZE + nameLen) {
                    "Mismatched dataOffset for entry '$name'"
                }
                require(storedSize >= 0L && dataOffset + storedSize <= footer.indexOffset) {
                    "SBA entry '$name' overflows into index region"
                }

                val ehdr = ByteArray(SbaContainerFormat.ENTRY_HEADER_SIZE + nameLen)
                raf.seek(entryOffset)
                raf.readFully(ehdr)
                require(String(ehdr, 0, 4, Charsets.US_ASCII) == SbaContainerFormat.MAGIC_ENTRY) {
                    "Invalid SAE1 entry header magic for $name"
                }
                require(SbaCrypto.getBe16(ehdr, 4) == SbaContainerFormat.ENTRY_HEADER_SIZE) {
                    "Invalid SAE1 header size for $name"
                }
                require(SbaCrypto.getBe16(ehdr, 12) == nameLen) {
                    "SAE1 name length mismatch for $name"
                }
                val inlineName = String(ehdr, SbaContainerFormat.ENTRY_HEADER_SIZE, nameLen, Charsets.UTF_8)
                require(inlineName == name) { "SAE1 inline name mismatch: expected=$name actual=$inlineName" }

                expectedOff = dataOffset + storedSize
                records.add(
                    SbaIndexRecord(
                        name = name,
                        entryOffset = entryOffset,
                        dataOffset = dataOffset,
                        storedSize = storedSize,
                        compressedSize = compressedSize,
                        uncompressedSize = uncompressedSize,
                        entryFlags = entryFlags,
                        totalCount = totalCount,
                        dirCount = dirCount,
                        fileCount = fileCount
                    )
                )
            }
            require(pos == indexBuf.size) { "Trailing unexpected bytes in SAI1 index" }
            require(expectedOff == footer.indexOffset) { "Gap between last SBA entry and SAI1 index" }

            return StructureInfo(header, archiveMeta, records, footer)
        }
    }

    fun readAll(inputFile: File, passphrase: String? = null): SbaArchiveContents {
        val info = readStructure(inputFile)
        val header = info.header
        val footer = info.footer
        val isCompressed = header.isCompressed
        val isEncrypted = header.isEncrypted
        val chunkSize = header.chunkSize.toInt()
        require(header.chunkSize in SbaContainerFormat.MIN_CHUNK_SIZE.toLong()..SbaContainerFormat.MAX_CHUNK_SIZE.toLong()) {
            "Invalid chunk size: ${header.chunkSize}"
        }

        RandomAccessFile(inputFile, "r").use { raf ->
            var masterKey: ByteArray? = null
            try {
                if (isEncrypted) {
                    if (passphrase.isNullOrEmpty() || header.encryptionMethod != SbaContainerFormat.ENC_AEGIS_256) {
                        throw SecurityException(SbaContainerFormat.ERROR_WRONG_PASSWORD)
                    }
                    masterKey = SbaCrypto.deriveKeyArgon2id(
                        password = passphrase,
                        salt = header.salt,
                        iterations = header.argon2Iterations,
                        memoryKiB = header.argon2MemoryKiB,
                        parallelism = header.argon2Parallelism,
                        outLen = if (header.kdfOutputLen > 0) header.kdfOutputLen else SbaContainerFormat.DEFAULT_KDF_OUT_LEN
                    )
                    val gotKc = SbaCrypto.computeKeyCheck(masterKey, header.salt, header.nonceSeed)
                    if (!SbaCrypto.constantTimeEquals(gotKc, header.keyCheck)) {
                        throw SecurityException(SbaContainerFormat.ERROR_WRONG_PASSWORD)
                    }
                }

                // Verify indexMac[32] (covers zeroed 144B header + footer metadata + SAI1 index)
                val hdrBytes = ByteArray(SbaContainerFormat.HEADER_SIZE_V2)
                raf.seek(0L)
                raf.readFully(hdrBytes)
                val indexBuf = ByteArray(footer.indexSize.toInt())
                raf.seek(footer.indexOffset)
                raf.readFully(indexBuf)
                if (header.indexMacFlag != 0) {
                    val computedMac = SbaCrypto.computeIndexMac(
                        key = masterKey,
                        salt = header.salt,
                        nonceSeed = header.nonceSeed,
                        headerBytes = hdrBytes,
                        indexOffset = footer.indexOffset,
                        indexSize = footer.indexSize,
                        indexCrc32 = footer.indexCrc32,
                        indexBytes = indexBuf
                    )
                    if (!SbaCrypto.constantTimeEquals(computedMac, header.indexMac)) {
                        throw SecurityException(SbaContainerFormat.ERROR_INDEX_MAC_MISMATCH)
                    }
                }

                val entries = linkedMapOf<String, ByteArray>()
                info.records.forEachIndexed { order, rec ->
                    val nameBytes = rec.name.toByteArray(Charsets.UTF_8)
                    val payload = ByteArray(rec.storedSize.toInt())
                    raf.seek(rec.dataOffset)
                    raf.readFully(payload)

                    val compBytes = if (isEncrypted) {
                        val key = masterKey!!
                        val expectedChunks = SbaContainerFormat.encryptedChunkCount(rec.compressedSize, chunkSize)
                        val expectedStored = rec.compressedSize + (expectedChunks.toLong() * SbaContainerFormat.AEGIS_TAG_LEN)
                        require(rec.storedSize == expectedStored) {
                            "Encrypted payload size mismatch for ${rec.name}: stored=${rec.storedSize} expected=$expectedStored"
                        }
                        val out = ByteArrayOutputStream(rec.compressedSize.toInt())
                        var off = 0
                        var remComp = rec.compressedSize
                        for (chunkIdx in 0 until expectedChunks) {
                            val plainChunkLen = if (remComp == 0L) 0 else minOf(chunkSize.toLong(), remComp).toInt()
                            val cipherLen = plainChunkLen + SbaContainerFormat.AEGIS_TAG_LEN
                            require(off + cipherLen <= payload.size) { "Truncated encrypted chunk for ${rec.name}" }
                            val chunk = payload.copyOfRange(off, off + cipherLen)
                            off += cipherLen
                            remComp -= plainChunkLen
                            val plainChunk = SbaCrypto.openChunkAegis256(
                                key = key,
                                nonceSeed = header.nonceSeed,
                                entryOrder = order.toLong(),
                                entryNameUtf8 = nameBytes,
                                chunkIndex = chunkIdx.toLong(),
                                cipherWithTag = chunk
                            )
                            out.write(plainChunk)
                        }
                        require(off == payload.size) { "Trailing bytes in encrypted payload for ${rec.name}" }
                        out.toByteArray()
                    } else {
                        payload
                    }

                    val plain = if (isCompressed) {
                        Zstd.decompress(compBytes, rec.uncompressedSize.toInt())
                    } else {
                        compBytes
                    }
                    require(plain.size.toLong() == rec.uncompressedSize) {
                        "Uncompressed size mismatch for ${rec.name}"
                    }
                    entries[rec.name] = plain
                }

                return SbaArchiveContents(
                    header = header,
                    archiveMetadata = info.archiveMetadata,
                    records = info.records,
                    entries = entries,
                    footer = footer
                )
            } finally {
                masterKey?.fill(0)
            }
        }
    }

    /**
     * Verifies whether [passphrase] matches the 16-byte `keyCheck` in the 144-byte SBA1 v2 header
     * without reading or decrypting entry payloads. Returns `true` if unencrypted or keyCheck matches.
     */
    fun verifyPassphraseFast(inputFile: File, passphrase: String): Boolean {
        if (!inputFile.isFile || inputFile.length() < SbaContainerFormat.HEADER_SIZE_V2.toLong()) return false
        return runCatching {
            val hdrBytes = ByteArray(SbaContainerFormat.HEADER_SIZE_V2)
            RandomAccessFile(inputFile, "r").use { raf -> raf.readFully(hdrBytes) }
            val header = readHeader(hdrBytes)
            if (!header.isEncrypted) return@runCatching true
            if (passphrase.isEmpty() || header.encryptionMethod != SbaContainerFormat.ENC_AEGIS_256) return@runCatching false
            val key = SbaCrypto.deriveKeyArgon2id(
                password = passphrase,
                salt = header.salt,
                iterations = header.argon2Iterations,
                memoryKiB = header.argon2MemoryKiB,
                parallelism = header.argon2Parallelism,
                outLen = if (header.kdfOutputLen > 0) header.kdfOutputLen else SbaContainerFormat.DEFAULT_KDF_OUT_LEN
            )
            try {
                val gotKc = SbaCrypto.computeKeyCheck(key, header.salt, header.nonceSeed)
                SbaCrypto.constantTimeEquals(gotKc, header.keyCheck)
            } finally {
                key.fill(0)
            }
        }.getOrDefault(false)
    }

    /**
     * Streams a single entry (`[entryName]` or the first entry if null) from [inputFile] through
     * chunked AEGIS-256 authentication + Zstd decompression into [consumer] without allocating
     * full-entry heap buffers.
     */
    fun <T> streamEntry(
        inputFile: File,
        entryName: String? = null,
        passphrase: String? = null,
        consumer: (SbaIndexRecord, InputStream) -> T
    ): T {
        val info = readStructure(inputFile)
        val header = info.header
        val footer = info.footer
        val isCompressed = header.isCompressed
        val isEncrypted = header.isEncrypted
        val chunkSize = header.chunkSize.toInt()
        require(header.chunkSize in SbaContainerFormat.MIN_CHUNK_SIZE.toLong()..SbaContainerFormat.MAX_CHUNK_SIZE.toLong()) {
            "Invalid chunk size: ${header.chunkSize}"
        }
        val targetIndex = if (entryName != null) {
            info.records.indexOfFirst { it.name == entryName }.let { idx ->
                if (idx >= 0) idx else if (info.records.size == 1) 0 else -1
            }
        } else {
            if (info.records.isNotEmpty()) 0 else -1
        }
        require(targetIndex >= 0) { "SBA entry '${entryName.orEmpty()}' not found in ${inputFile.name}" }
        val rec = info.records[targetIndex]

        RandomAccessFile(inputFile, "r").use { raf ->
            var masterKey: ByteArray? = null
            try {
                if (isEncrypted) {
                    if (passphrase.isNullOrEmpty() || header.encryptionMethod != SbaContainerFormat.ENC_AEGIS_256) {
                        throw SecurityException(SbaContainerFormat.ERROR_WRONG_PASSWORD)
                    }
                    masterKey = SbaCrypto.deriveKeyArgon2id(
                        password = passphrase,
                        salt = header.salt,
                        iterations = header.argon2Iterations,
                        memoryKiB = header.argon2MemoryKiB,
                        parallelism = header.argon2Parallelism,
                        outLen = if (header.kdfOutputLen > 0) header.kdfOutputLen else SbaContainerFormat.DEFAULT_KDF_OUT_LEN
                    )
                    val gotKc = SbaCrypto.computeKeyCheck(masterKey, header.salt, header.nonceSeed)
                    if (!SbaCrypto.constantTimeEquals(gotKc, header.keyCheck)) {
                        throw SecurityException(SbaContainerFormat.ERROR_WRONG_PASSWORD)
                    }
                }

                val hdrBytes = ByteArray(SbaContainerFormat.HEADER_SIZE_V2)
                raf.seek(0L)
                raf.readFully(hdrBytes)
                val indexBuf = ByteArray(footer.indexSize.toInt())
                raf.seek(footer.indexOffset)
                raf.readFully(indexBuf)
                if (header.indexMacFlag != 0) {
                    val computedMac = SbaCrypto.computeIndexMac(
                        key = masterKey,
                        salt = header.salt,
                        nonceSeed = header.nonceSeed,
                        headerBytes = hdrBytes,
                        indexOffset = footer.indexOffset,
                        indexSize = footer.indexSize,
                        indexCrc32 = footer.indexCrc32,
                        indexBytes = indexBuf
                    )
                    if (!SbaCrypto.constantTimeEquals(computedMac, header.indexMac)) {
                        throw SecurityException(SbaContainerFormat.ERROR_INDEX_MAC_MISMATCH)
                    }
                }

                val nameBytes = rec.name.toByteArray(Charsets.UTF_8)
                val expectedChunks = if (isEncrypted) {
                    val c = SbaContainerFormat.encryptedChunkCount(rec.compressedSize, chunkSize)
                    val expectedStored = rec.compressedSize + (c.toLong() * SbaContainerFormat.AEGIS_TAG_LEN)
                    require(rec.storedSize == expectedStored) {
                        "Encrypted payload size mismatch for ${rec.name}: stored=${rec.storedSize} expected=$expectedStored"
                    }
                    c
                } else {
                    0
                }

                raf.seek(rec.dataOffset)
                val decryptedCompStream = object : InputStream() {
                    private var curPlain: ByteArray = ByteArray(0)
                    private var curPos = 0
                    private var chunksRead = 0
                    private var remComp = rec.compressedSize
                    private var remRaw = rec.storedSize
                    private val rawBuf = if (!isEncrypted) ByteArray(minOf(chunkSize.toLong(), maxOf(1L, rec.storedSize)).toInt()) else ByteArray(0)

                    override fun read(): Int {
                        val one = ByteArray(1)
                        val n = read(one, 0, 1)
                        return if (n < 0) -1 else (one[0].toInt() and 0xFF)
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (len == 0) return 0
                        while (curPos >= curPlain.size) {
                            if (isEncrypted) {
                                if (chunksRead >= expectedChunks) return -1
                                val plainChunkLen = if (remComp == 0L) 0 else minOf(chunkSize.toLong(), remComp).toInt()
                                val cipherLen = plainChunkLen + SbaContainerFormat.AEGIS_TAG_LEN
                                val cipherChunk = ByteArray(cipherLen)
                                raf.readFully(cipherChunk)
                                val opened = SbaCrypto.openChunkAegis256(
                                    key = masterKey!!,
                                    nonceSeed = header.nonceSeed,
                                    entryOrder = targetIndex.toLong(),
                                    entryNameUtf8 = nameBytes,
                                    chunkIndex = chunksRead.toLong(),
                                    cipherWithTag = cipherChunk
                                )
                                chunksRead++
                                remComp -= plainChunkLen
                                curPlain = opened
                                curPos = 0
                                if (opened.isEmpty() && chunksRead >= expectedChunks) return -1
                            } else {
                                if (remRaw <= 0L) return -1
                                val take = minOf(rawBuf.size.toLong(), remRaw).toInt()
                                raf.readFully(rawBuf, 0, take)
                                remRaw -= take
                                curPlain = if (take == rawBuf.size) rawBuf else rawBuf.copyOf(take)
                                curPos = 0
                            }
                        }
                        val avail = curPlain.size - curPos
                        val copy = minOf(avail, len)
                        System.arraycopy(curPlain, curPos, b, off, copy)
                        curPos += copy
                        return copy
                    }
                }

                val plainStream: InputStream = if (isCompressed) {
                    ZstdInputStream(decryptedCompStream)
                } else {
                    decryptedCompStream
                }
                return plainStream.use { ps -> consumer(rec, ps) }
            } finally {
                masterKey?.fill(0)
            }
        }
    }
}
