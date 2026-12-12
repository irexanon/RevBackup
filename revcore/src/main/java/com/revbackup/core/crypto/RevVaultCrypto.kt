package com.revbackup.core.crypto

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * RevBackup Chunked Authenticated Encryption Engine (RVB2 / legacy VDB2 & VDB1).
 *
 * Supports true zero-plaintext-temp-file streaming via [openEncryptingStream] and
 * [openDecryptingStream]: TAR -> Zstd -> Chunked AES-256-GCM directly to disk and back.
 *
 * RVB2 / VDB2 binary container format:
 *   [0..3]   4B  magic: "RVB2" (or legacy "VDB2")
 *   [4]      1B  format version: 2
 *   [5]      1B  role: 0x01=app-archive, 0x02=phone-data, 0x03=cloud-bundle, 0x04=path-archive
 *   [6..9]   4B  PBKDF2-HMAC-SHA256 iterations (big-endian int, default 600,000)
 *   [10..13] 4B  chunk size in bytes (big-endian int, default 262,144 = 256 KiB)
 *   [14..29] 16B random salt
 *   [30..37] 8B  random nonce prefix
 *   Chunks (0..N):
 *     [0..3] 4B ciphertext+tag length (big-endian int)
 *     [4]    1B final chunk flag (0x00 or 0x01)
 *     [5..]  ciphertext || 16B GCM tag
 *     IV = noncePrefix(8B) || chunkIndex(4B big-endian)
 *     AAD = magic(4B) || version(1B) || role(1B) || chunkIndex(4B) || finalFlag(1B)
 */
object RevVaultCrypto {
    val MAGIC_RVB2: ByteArray = byteArrayOf('R'.code.toByte(), 'V'.code.toByte(), 'B'.code.toByte(), '2'.code.toByte())
    val LEGACY_MAGIC_VDB2: ByteArray = byteArrayOf('V'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), '2'.code.toByte())
    private val MAGIC_VDB2 = LEGACY_MAGIC_VDB2
    private val MAGIC_VDB1 = byteArrayOf('V'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())

    private const val FORMAT_VERSION_2: Byte = 2
    private const val SALT_LEN = 16
    private const val NONCE_PREFIX_LEN = 8
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    const val MIN_CHUNK_SIZE = 4 * 1024
    const val DEFAULT_CHUNK_SIZE = 256 * 1024
    const val DEFAULT_PBKDF2_ITERATIONS = 600_000
    const val LEGACY_PBKDF2_ITERATIONS = 120_000

    const val ROLE_APP_ARCHIVE: Byte = 1
    const val ROLE_ARCHIVE: Byte = ROLE_APP_ARCHIVE
    const val ROLE_PHONE_DATA: Byte = 2
    const val ROLE_CONFIG: Byte = ROLE_PHONE_DATA
    const val ROLE_CLOUD_BUNDLE: Byte = 3
    const val ROLE_PATH_ARCHIVE: Byte = 4

    enum class KdfAlgorithm(val label: String) {
        ARGON2ID("Argon2id"),
        PBKDF2_HMAC_SHA256_600K("PBKDF2-HMAC-SHA256 (600,000 iterations)")
    }

    /** Optional external Argon2id KDF hook if a native Argon2id provider is registered at runtime. */
    @Volatile
    var argon2idDeriver: ((passphrase: CharArray, salt: ByteArray) -> ByteArray)? = null

    fun activeKdfAlgorithm(): KdfAlgorithm =
        if (argon2idDeriver != null) KdfAlgorithm.ARGON2ID else KdfAlgorithm.PBKDF2_HMAC_SHA256_600K

    private val secureRandom = SecureRandom()

    fun isEncryptedVaultFile(file: File): Boolean = isEncryptedContainer(file)

    fun isEncryptedContainer(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 4) return false
        val magic = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(magic) < 4) return false
        }
        return magic.contentEquals(MAGIC_RVB2) ||
            magic.contentEquals(MAGIC_VDB2) ||
            magic.contentEquals(MAGIC_VDB1)
    }

    /**
     * Opens a streaming RVB2 chunked AES-256-GCM OutputStream over [rawOut].
     * Plaintext bytes written to this stream are buffered in RAM up to [chunkSize]
     * and written directly as authenticated ciphertext chunks — never touching disk in plaintext.
     */
    fun openEncryptingStream(
        rawOut: OutputStream,
        passphrase: String,
        role: Byte = ROLE_APP_ARCHIVE,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
        magic: ByteArray = MAGIC_RVB2
    ): OutputStream {
        require(passphrase.isNotEmpty()) { "ERR_CRYPTO: Passphrase cannot be empty" }
        require(chunkSize in MIN_CHUNK_SIZE..(4 * 1024 * 1024)) { "ERR_CRYPTO: Invalid chunk size $chunkSize" }
        require(magic.size == 4) { "ERR_CRYPTO: Magic must be 4 bytes" }
        val salt = ByteArray(SALT_LEN).also { secureRandom.nextBytes(it) }
        val noncePrefix = ByteArray(NONCE_PREFIX_LEN).also { secureRandom.nextBytes(it) }
        val key = deriveKey(passphrase, salt, iterations)
        val dataOut = DataOutputStream(BufferedOutputStream(rawOut, chunkSize))
        dataOut.write(magic)
        dataOut.writeByte(FORMAT_VERSION_2.toInt())
        dataOut.writeByte(role.toInt())
        dataOut.writeInt(iterations)
        dataOut.writeInt(chunkSize)
        dataOut.write(salt)
        dataOut.write(noncePrefix)
        return ChunkedAeadOutputStream(
            out = dataOut,
            key = key,
            magicBytes = magic,
            role = role,
            noncePrefix = noncePrefix,
            chunkSize = chunkSize
        )
    }

    /**
     * Opens a streaming decrypting InputStream for RVB2, legacy VDB2, or legacy VDB1 containers.
     * Verifies GCM authentication tags chunk-by-chunk as bytes are read; throws [AEADBadTagException]
     * on wrong password or tampered ciphertext.
     */
    fun openDecryptingStream(
        inputFile: File,
        passphrase: String,
        expectedRole: Byte? = null
    ): InputStream {
        require(passphrase.isNotEmpty()) { "ERR_CRYPTO: Passphrase cannot be empty" }
        val fis = FileInputStream(inputFile)
        val bis = BufferedInputStream(fis, DEFAULT_CHUNK_SIZE)
        val dataIn = DataInputStream(bis)
        var handedOff = false
        try {
            val magic = ByteArray(4)
            dataIn.readFully(magic)
            val stream: InputStream = when {
                magic.contentEquals(MAGIC_RVB2) || magic.contentEquals(MAGIC_VDB2) -> {
                    val version = dataIn.readByte()
                    if (version != FORMAT_VERSION_2) {
                        throw IllegalArgumentException("ERR_CRYPTO: Unsupported container version $version")
                    }
                    val role = dataIn.readByte()
                    if (expectedRole != null && role != expectedRole) {
                        throw IllegalArgumentException("ERR_CRYPTO: Archive role mismatch (expected $expectedRole, got $role)")
                    }
                    val iterations = dataIn.readInt()
                    val chunkSize = dataIn.readInt()
                    if (iterations !in 10_000..5_000_000 || chunkSize !in 4096..(16 * 1024 * 1024)) {
                        throw IllegalArgumentException("ERR_CRYPTO: Invalid KDF or chunk parameters")
                    }
                    val salt = ByteArray(SALT_LEN).also { dataIn.readFully(it) }
                    val noncePrefix = ByteArray(NONCE_PREFIX_LEN).also { dataIn.readFully(it) }
                    val key = deriveKey(passphrase, salt, iterations)
                    ChunkedAeadInputStream(
                        input = dataIn,
                        key = key,
                        magicBytes = magic,
                        role = role,
                        noncePrefix = noncePrefix,
                        maxChunkPlaintext = chunkSize
                    )
                }
                magic.contentEquals(MAGIC_VDB1) -> {
                    val salt = ByteArray(SALT_LEN).also { dataIn.readFully(it) }
                    val iv = ByteArray(GCM_IV_LEN).also { dataIn.readFully(it) }
                    val ct = dataIn.readBytes()
                    dataIn.close()
                    val key = deriveKey(passphrase, salt, LEGACY_PBKDF2_ITERATIONS)
                    try {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                        val plain = cipher.doFinal(ct)
                        plain.inputStream()
                    } finally {
                        Arrays.fill(key.encoded, 0.toByte())
                    }
                }
                else -> throw IllegalArgumentException("ERR_CRYPTO: Unknown encrypted archive format")
            }
            handedOff = true
            return stream
        } finally {
            if (!handedOff) runCatching { dataIn.close() }
        }
    }

    /**
     * Verifies integrity and password validity of an encrypted container by streaming and
     * authenticating every chunk in memory without writing any plaintext to disk.
     */
    fun verifyEncryptedContainer(
        inputFile: File,
        passphrase: String,
        expectedRole: Byte? = null
    ): Long {
        var totalPlainBytes = 0L
        val sink = ByteArray(DEFAULT_CHUNK_SIZE)
        openDecryptingStream(inputFile, passphrase, expectedRole).use { plainIn ->
            while (true) {
                val n = plainIn.read(sink)
                if (n < 0) break
                totalPlainBytes += n
            }
        }
        return totalPlainBytes
    }

    fun encryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        role: Byte = ROLE_APP_ARCHIVE,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
        magic: ByteArray = MAGIC_RVB2,
        onProgress: (bytesDone: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) {
        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, ".${outputFile.name}.enc.tmp")
        val total = inputFile.length().coerceAtLeast(1L)
        var succeeded = false
        try {
            FileOutputStream(tmpFile).use { fos ->
                openEncryptingStream(fos, passphrase, role, chunkSize, iterations, magic).use { encOut ->
                    BufferedInputStream(FileInputStream(inputFile), chunkSize).use { input ->
                        val buf = ByteArray(chunkSize)
                        var written = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            encOut.write(buf, 0, read)
                            written += read
                            onProgress(written, total)
                        }
                    }
                }
            }
            atomicReplace(tmpFile, outputFile)
            succeeded = true
        } finally {
            if (!succeeded) tmpFile.delete()
        }
    }

    fun decryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        expectedRole: Byte? = null,
        onProgress: (bytesDone: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) {
        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, ".${outputFile.name}.dec.tmp")
        val total = inputFile.length().coerceAtLeast(1L)
        var succeeded = false
        try {
            openDecryptingStream(inputFile, passphrase, expectedRole).use { decIn ->
                BufferedOutputStream(FileOutputStream(tmpFile), DEFAULT_CHUNK_SIZE).use { out ->
                    val buf = ByteArray(DEFAULT_CHUNK_SIZE)
                    var written = 0L
                    while (true) {
                        val read = decIn.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        written += read
                        onProgress(written.coerceAtMost(total), total)
                    }
                }
            }
            atomicReplace(tmpFile, outputFile)
            succeeded = true
        } finally {
            if (!succeeded) tmpFile.delete()
        }
    }

    fun encryptBytes(
        plaintext: ByteArray,
        passphrase: String,
        role: Byte = ROLE_PHONE_DATA,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS
    ): ByteArray {
        val baos = ByteArrayOutputStream(plaintext.size + 128)
        openEncryptingStream(baos, passphrase, role, DEFAULT_CHUNK_SIZE, iterations).use { enc ->
            enc.write(plaintext)
        }
        return baos.toByteArray()
    }

    fun decryptBytes(
        ciphertext: ByteArray,
        passphrase: String,
        expectedRole: Byte? = null
    ): ByteArray {
        val tmp = File.createTempFile("rev_dec_bytes_", ".bin")
        try {
            tmp.writeBytes(ciphertext)
            return openDecryptingStream(tmp, passphrase, expectedRole).use { it.readBytes() }
        } finally {
            tmp.delete()
        }
    }

    private fun atomicReplace(tmpFile: File, targetFile: File) {
        if (targetFile.exists()) targetFile.delete()
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.copyTo(targetFile, overwrite = true)
            tmpFile.delete()
        }
    }

    private class ChunkedAeadOutputStream(
        private val out: DataOutputStream,
        private val key: SecretKeySpec,
        private val magicBytes: ByteArray,
        private val role: Byte,
        private val noncePrefix: ByteArray,
        private val chunkSize: Int
    ) : OutputStream() {
        private val buf = ByteArray(chunkSize)
        private var pos = 0
        private var chunkIndex = 0
        private var closed = false

        override fun write(b: Int) {
            if (closed) throw IllegalStateException("Stream already closed")
            buf[pos++] = b.toByte()
            if (pos == chunkSize) {
                emitChunk(isFinal = false)
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IllegalStateException("Stream already closed")
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val space = chunkSize - pos
                val toCopy = minOf(space, remaining)
                System.arraycopy(b, offset, buf, pos, toCopy)
                pos += toCopy
                offset += toCopy
                remaining -= toCopy
                if (pos == chunkSize) {
                    emitChunk(isFinal = false)
                }
            }
        }

        private fun emitChunk(isFinal: Boolean) {
            val plain = if (pos == chunkSize) buf else buf.copyOf(pos)
            writeEncryptedChunk(out, key, magicBytes, role, noncePrefix, chunkIndex, isFinal, plain)
            if (plain !== buf) Arrays.fill(plain, 0.toByte())
            pos = 0
            chunkIndex++
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                emitChunk(isFinal = true)
                out.flush()
            } finally {
                Arrays.fill(buf, 0.toByte())
                Arrays.fill(key.encoded, 0.toByte())
                runCatching { out.close() }
            }
        }
    }

    private class ChunkedAeadInputStream(
        private val input: DataInputStream,
        private val key: SecretKeySpec,
        private val magicBytes: ByteArray,
        private val role: Byte,
        private val noncePrefix: ByteArray,
        private val maxChunkPlaintext: Int
    ) : InputStream() {
        private var currentPlain: ByteArray = ByteArray(0)
        private var currentPos = 0
        private var chunkIndex = 0
        private var reachedFinal = false
        private var closed = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else (one[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (closed) return -1
            while (currentPos >= currentPlain.size) {
                if (reachedFinal) return -1
                loadNextChunk()
            }
            val avail = currentPlain.size - currentPos
            val toCopy = minOf(avail, len)
            System.arraycopy(currentPlain, currentPos, b, off, toCopy)
            currentPos += toCopy
            return toCopy
        }

        private fun loadNextChunk() {
            val ctLen = try {
                input.readInt()
            } catch (_: EOFException) {
                throw SecurityException("ERR_CRYPTO_TRUNCATED: Encrypted archive ended unexpectedly before final chunk")
            }
            if (ctLen < 16 || ctLen > maxChunkPlaintext + 64) {
                throw IllegalArgumentException("ERR_CRYPTO: Corrupt chunk length $ctLen")
            }
            val finalFlag = input.readByte().toInt() != 0
            val ct = ByteArray(ctLen)
            input.readFully(ct)
            val iv = buildChunkIv(noncePrefix, chunkIndex)
            val aad = buildChunkAad(magicBytes, role, chunkIndex, finalFlag)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val plain = try {
                cipher.doFinal(ct)
            } catch (e: AEADBadTagException) {
                throw AEADBadTagException("ERR_WRONG_PASSWORD: Wrong passphrase or corrupted encrypted archive")
            }
            Arrays.fill(currentPlain, 0.toByte())
            currentPlain = plain
            currentPos = 0
            chunkIndex++
            if (finalFlag) {
                reachedFinal = true
                if (input.read() != -1) {
                    throw SecurityException("ERR_CRYPTO_TRAILING: Unexpected trailing bytes after authenticated final chunk")
                }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            Arrays.fill(currentPlain, 0.toByte())
            Arrays.fill(key.encoded, 0.toByte())
            runCatching { input.close() }
        }
    }

    private fun writeEncryptedChunk(
        out: DataOutputStream,
        key: SecretKeySpec,
        magicBytes: ByteArray,
        role: Byte,
        noncePrefix: ByteArray,
        chunkIndex: Int,
        isFinal: Boolean,
        plain: ByteArray
    ) {
        val iv = buildChunkIv(noncePrefix, chunkIndex)
        val aad = buildChunkAad(magicBytes, role, chunkIndex, isFinal)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plain)
        out.writeInt(ct.size)
        out.writeByte(if (isFinal) 1 else 0)
        out.write(ct)
    }

    private fun buildChunkIv(noncePrefix: ByteArray, chunkIndex: Int): ByteArray =
        ByteBuffer.allocate(GCM_IV_LEN)
            .put(noncePrefix)
            .putInt(chunkIndex)
            .array()

    private fun buildChunkAad(magicBytes: ByteArray, role: Byte, chunkIndex: Int, isFinal: Boolean): ByteArray =
        ByteBuffer.allocate(4 + 1 + 1 + 4 + 1)
            .put(magicBytes)
            .put(FORMAT_VERSION_2)
            .put(role)
            .putInt(chunkIndex)
            .put(if (isFinal) 1.toByte() else 0.toByte())
            .array()

    internal fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        val raw = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(raw, "AES")
    }
}
