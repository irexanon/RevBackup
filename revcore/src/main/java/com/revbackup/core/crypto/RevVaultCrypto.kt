package com.revbackup.core.crypto

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * RevCore streaming chunked AEAD (AES-256-GCM) vault crypto engine.
 *
 * Native RVB2 wire format (also reads legacy VDB2 & VDB1 backups for seamless migration):
 *   - Magic:      "RVB2" (4 bytes ASCII)
 *   - Version:    0x02 (1 byte)
 *   - Role:       1 byte (file role bound into GCM AAD)
 *   - Iterations: 4 bytes big-endian uint (default 600_000 PBKDF2-HMAC-SHA256)
 *   - Salt:       16 bytes random
 *   - NoncePref:  8 bytes random (12-byte IV = prefix || 4-byte chunkIndex)
 *   - ChunkSize:  4 bytes big-endian uint (default 1 MiB)
 *   - Chunks*:    [4B ctLen][1B isFinal][ctLen bytes AES-256-GCM ciphertext + 16B tag]
 */
object RevVaultCrypto {
    const val FORMAT_MAGIC_RVB2 = "RVB2"
    const val LEGACY_MAGIC_VDB2 = "VDB2"
    const val LEGACY_MAGIC_VDB1 = "VDB1"

    const val FORMAT_VERSION_2: Byte = 2
    const val DEFAULT_PBKDF2_ITERATIONS = 600_000
    const val LEGACY_PBKDF2_ITERATIONS = 65_536
    const val DEFAULT_CHUNK_SIZE = 1024 * 1024
    const val MIN_CHUNK_SIZE = 4 * 1024
    const val MAX_CHUNK_SIZE = 4 * 1024 * 1024

    private const val SALT_LEN = 16
    private const val NONCE_PREFIX_LEN = 8
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    private const val MAX_LEGACY_V1_BYTES = 128 * 1024 * 1024

    const val ROLE_ARCHIVE: Byte = 1
    const val ROLE_CONFIG: Byte = 2

    fun encryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        role: Byte = ROLE_ARCHIVE,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        magic: String = FORMAT_MAGIC_RVB2
    ) {
        require(magic == FORMAT_MAGIC_RVB2 || magic == LEGACY_MAGIC_VDB2) {
            "ERR_CRYPTO: Unsupported chunked magic '$magic'"
        }
        require(passphrase.isNotEmpty()) { "ERR_PASSPHRASE_REQUIRED: Passphrase cannot be empty" }
        require(inputFile.isFile) { "ERR_IO: Input file does not exist: ${inputFile.name}" }

        val boundedChunkSize = chunkSize.coerceIn(MIN_CHUNK_SIZE, MAX_CHUNK_SIZE)
        val safeIterations = iterations.coerceAtLeast(DEFAULT_PBKDF2_ITERATIONS)
        val random = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val noncePrefix = ByteArray(NONCE_PREFIX_LEN).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt, safeIterations)

        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, ".${outputFile.name}.tmp")
        var succeeded = false
        try {
            BufferedInputStream(FileInputStream(inputFile), boundedChunkSize).use { input ->
                DataOutputStream(BufferedOutputStream(FileOutputStream(tmpFile), boundedChunkSize)).use { out ->
                    out.write(magic.toByteArray(Charsets.US_ASCII))
                    out.writeByte(FORMAT_VERSION_2.toInt())
                    out.writeByte(role.toInt())
                    out.writeInt(safeIterations)
                    out.write(salt)
                    out.write(noncePrefix)
                    out.writeInt(boundedChunkSize)

                    val buffer = ByteArray(boundedChunkSize)
                    var chunkIndex = 0
                    var pending = readUpTo(input, buffer)
                    if (pending <= 0) {
                        writeEncryptedChunk(
                            out = out,
                            key = key,
                            magicBytes = magic.toByteArray(Charsets.US_ASCII),
                            role = role,
                            noncePrefix = noncePrefix,
                            chunkIndex = 0,
                            isFinal = true,
                            plain = ByteArray(0)
                        )
                    } else {
                        while (pending > 0) {
                            val chunkBytes = buffer.copyOf(pending)
                            val nextRead = readUpTo(input, buffer)
                            val isFinal = nextRead <= 0
                            writeEncryptedChunk(
                                out = out,
                                key = key,
                                magicBytes = magic.toByteArray(Charsets.US_ASCII),
                                role = role,
                                noncePrefix = noncePrefix,
                                chunkIndex = chunkIndex,
                                isFinal = isFinal,
                                plain = chunkBytes
                            )
                            Arrays.fill(chunkBytes, 0.toByte())
                            chunkIndex++
                            pending = nextRead
                        }
                    }
                    out.flush()
                }
            }
            if (outputFile.exists()) outputFile.delete()
            if (!tmpFile.renameTo(outputFile)) {
                tmpFile.copyTo(outputFile, overwrite = true)
                tmpFile.delete()
            }
            succeeded = true
        } finally {
            Arrays.fill(key.encoded, 0.toByte())
            if (!succeeded) tmpFile.delete()
        }
    }

    fun decryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        expectedRole: Byte = ROLE_ARCHIVE
    ) {
        require(passphrase.isNotEmpty()) { "ERR_PASSPHRASE_REQUIRED: Passphrase is required to decrypt" }
        require(inputFile.isFile && inputFile.length() >= 4) {
            "ERR_CRYPTO: Encrypted file is missing or truncated"
        }

        val magicBuf = ByteArray(4)
        FileInputStream(inputFile).use { fis ->
            val r = fis.read(magicBuf)
            if (r < 4) error("ERR_CRYPTO: Truncated encrypted header")
        }
        val magic = String(magicBuf, Charsets.US_ASCII)
        when (magic) {
            FORMAT_MAGIC_RVB2, LEGACY_MAGIC_VDB2 ->
                decryptChunkedV2(inputFile, outputFile, passphrase, expectedRole, magic)
            LEGACY_MAGIC_VDB1 ->
                decryptLegacyV1(inputFile, outputFile, passphrase)
            else ->
                error("ERR_CRYPTO_HEADER: Unknown encrypted file format")
        }
    }

    fun isEncryptedVaultFile(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        val magicBuf = ByteArray(4)
        return runCatching {
            FileInputStream(file).use { it.read(magicBuf) == 4 }
        }.getOrDefault(false) && String(magicBuf, Charsets.US_ASCII) in setOf(
            FORMAT_MAGIC_RVB2,
            LEGACY_MAGIC_VDB2,
            LEGACY_MAGIC_VDB1
        )
    }

    private fun decryptChunkedV2(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        expectedRole: Byte,
        magic: String
    ) {
        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, ".${outputFile.name}.dec.tmp")
        var succeeded = false
        var key: SecretKeySpec? = null
        try {
            DataInputStream(BufferedInputStream(FileInputStream(inputFile), 64 * 1024)).use { input ->
                val magicBytes = ByteArray(4).also { input.readFully(it) }
                require(String(magicBytes, Charsets.US_ASCII) == magic) { "ERR_CRYPTO_HEADER: Invalid magic" }
                val version = input.readByte()
                require(version == FORMAT_VERSION_2) { "ERR_CRYPTO_VERSION: Unsupported version $version" }
                val role = input.readByte()
                require(role == expectedRole) { "ERR_CRYPTO_ROLE: Unexpected file role $role" }
                val iterations = input.readInt()
                require(iterations in 10_000..5_000_000) { "ERR_CRYPTO_PARAMS: Invalid PBKDF2 iterations" }
                val salt = ByteArray(SALT_LEN).also { input.readFully(it) }
                val noncePrefix = ByteArray(NONCE_PREFIX_LEN).also { input.readFully(it) }
                val chunkSize = input.readInt()
                require(chunkSize in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
                    "ERR_CRYPTO_PARAMS: Invalid chunk size $chunkSize"
                }

                key = deriveKey(passphrase, salt, iterations)
                val maxCtLen = chunkSize + 32

                BufferedOutputStream(FileOutputStream(tmpFile), chunkSize).use { out ->
                    var chunkIndex = 0
                    var sawFinal = false
                    while (!sawFinal) {
                        val ctLen = input.readInt()
                        require(ctLen in 16..maxCtLen) { "ERR_CRYPTO_CHUNK: Invalid ciphertext chunk size $ctLen" }
                        val finalFlag = input.readByte().toInt()
                        require(finalFlag == 0 || finalFlag == 1) { "ERR_CRYPTO_CHUNK: Invalid final flag" }
                        val isFinal = finalFlag == 1
                        val ct = ByteArray(ctLen).also { input.readFully(it) }

                        val iv = buildChunkIv(noncePrefix, chunkIndex)
                        val aad = buildChunkAad(magicBytes, role, chunkIndex, isFinal)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                        cipher.updateAAD(aad)
                        val plain = cipher.doFinal(ct)
                        out.write(plain)
                        Arrays.fill(plain, 0.toByte())
                        chunkIndex++
                        sawFinal = isFinal
                    }
                    if (input.read() != -1) {
                        error("ERR_CRYPTO_TRAILING: Unexpected trailing data after final AEAD chunk")
                    }
                    out.flush()
                }
            }
            if (outputFile.exists()) outputFile.delete()
            if (!tmpFile.renameTo(outputFile)) {
                tmpFile.copyTo(outputFile, overwrite = true)
                tmpFile.delete()
            }
            succeeded = true
        } finally {
            key?.let { Arrays.fill(it.encoded, 0.toByte()) }
            if (!succeeded) tmpFile.delete()
        }
    }

    private fun decryptLegacyV1(inputFile: File, outputFile: File, passphrase: String) {
        val fileLen = inputFile.length()
        require(fileLen <= MAX_LEGACY_V1_BYTES) {
            "ERR_CRYPTO_LEGACY_LIMIT: Legacy VDB1 file exceeds 128 MiB safety cap"
        }
        val bytes = inputFile.readBytes()
        require(bytes.size > 32) { "ERR_CRYPTO: Encrypted payload too short" }
        val salt = bytes.copyOfRange(4, 20)
        val iv = bytes.copyOfRange(20, 32)
        val ct = bytes.copyOfRange(32, bytes.size)
        val key = deriveKey(passphrase, salt, LEGACY_PBKDF2_ITERATIONS)
        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, ".${outputFile.name}.v1.tmp")
        var succeeded = false
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(ct)
            FileOutputStream(tmpFile).use { it.write(plain) }
            Arrays.fill(plain, 0.toByte())
            if (outputFile.exists()) outputFile.delete()
            if (!tmpFile.renameTo(outputFile)) {
                tmpFile.copyTo(outputFile, overwrite = true)
                tmpFile.delete()
            }
            succeeded = true
        } finally {
            Arrays.fill(key.encoded, 0.toByte())
            if (!succeeded) tmpFile.delete()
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

    private fun readUpTo(input: BufferedInputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        val raw = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(raw, "AES")
    }
}
