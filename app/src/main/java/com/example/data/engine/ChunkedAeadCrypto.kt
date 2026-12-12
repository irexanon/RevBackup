package com.example.data.engine

import com.revbackup.core.crypto.RevVaultCrypto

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
 * Streaming, versioned chunked AEAD (AES-256-GCM) file encryption engine.
 *
 * VDB2 wire format:
 *   - Magic:      "VDB2" (4 bytes ASCII)
 *   - Version:    0x02 (1 byte)
 *   - Role:       1 byte (caller-defined file role bound into AAD)
 *   - Iterations: 4 bytes big-endian uint (default 600_000 PBKDF2-HMAC-SHA256)
 *   - Salt:       16 bytes random
 *   - NoncePref:  8 bytes random (combined with 4-byte chunk index for 12-byte GCM IV)
 *   - ChunkSize:  4 bytes big-endian uint (default 1 MiB)
 *   - Chunks*:    [4B ctLen][1B isFinal (0 or 1)][ctLen bytes AES-256-GCM ciphertext + 16B tag]
 *
 * Every chunk binds [Magic][Version][Role][ChunkIndex][IsFinal] into GCM AAD so
 * chunk reordering, truncation, role swapping, and header tampering all fail authentication.
 *
 * Legacy VDB1 decryption remains supported read-only for backward compatibility with older backups.
 */
object ChunkedAeadCrypto {

    const val FORMAT_MAGIC_V2 = "VDB2"
    const val FORMAT_VERSION_V2: Byte = 2
    const val DEFAULT_PBKDF2_ITERATIONS = 600_000
    const val DEFAULT_CHUNK_SIZE = 1024 * 1024 // 1 MiB
    const val MIN_CHUNK_SIZE = 4 * 1024
    const val MAX_CHUNK_SIZE = 4 * 1024 * 1024
    const val LEGACY_MAGIC_V1 = "VDB1"
    const val LEGACY_PBKDF2_ITERATIONS = 65_536
    private const val SALT_LEN = 16
    private const val NONCE_PREFIX_LEN = 8
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    private const val MAX_LEGACY_BYTES = 128 * 1024 * 1024 // 128 MiB guard for VDB1 legacy reads

    const val ROLE_ARCHIVE: Byte = 1
    const val ROLE_CONFIG: Byte = 2

    fun encryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        role: Byte = ROLE_ARCHIVE,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
        chunkSize: Int = DEFAULT_CHUNK_SIZE
    ) {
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
                    out.write(FORMAT_MAGIC_V2.toByteArray(Charsets.US_ASCII))
                    out.writeByte(FORMAT_VERSION_V2.toInt())
                    out.writeByte(role.toInt())
                    out.writeInt(safeIterations)
                    out.write(salt)
                    out.write(noncePrefix)
                    out.writeInt(boundedChunkSize)

                    val buffer = ByteArray(boundedChunkSize)
                    var chunkIndex = 0
                    var pending = readUpTo(input, buffer)
                    // Always emit at least one final chunk (handles 0-byte files cleanly).
                    if (pending == 0) {
                        val ct = encryptChunk(key, noncePrefix, chunkIndex, role, true, ByteArray(0), 0)
                        out.writeInt(ct.size)
                        out.writeByte(1)
                        out.write(ct)
                    } else {
                        while (pending > 0) {
                            val nextBuf = ByteArray(boundedChunkSize)
                            val nextCount = readUpTo(input, nextBuf)
                            val isFinal = nextCount <= 0
                            val ct = encryptChunk(key, noncePrefix, chunkIndex, role, isFinal, buffer, pending)
                            out.writeInt(ct.size)
                            out.writeByte(if (isFinal) 1 else 0)
                            out.write(ct)
                            if (isFinal) break
                            System.arraycopy(nextBuf, 0, buffer, 0, nextCount)
                            pending = nextCount
                            chunkIndex++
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
            if (!succeeded) tmpFile.delete()
        }
    }

    fun decryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        expectedRole: Byte = ROLE_ARCHIVE
    ) {
        require(passphrase.isNotEmpty()) { "ERR_PASSPHRASE_REQUIRED: Passphrase cannot be empty" }
        require(inputFile.isFile && inputFile.length() >= 4L) { "ERR_DECRYPT: Invalid archive header" }

        val magic = ByteArray(4)
        FileInputStream(inputFile).use { it.read(magic) }
        val magicStr = String(magic, Charsets.US_ASCII)

        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, ".${outputFile.name}.tmp")
        var succeeded = false
        try {
            when (magicStr) {
                FORMAT_MAGIC_V2 -> decryptV2Stream(inputFile, tmpFile, passphrase, expectedRole)
                LEGACY_MAGIC_V1 -> decryptLegacyV1(inputFile, tmpFile, passphrase)
                else -> error("ERR_DECRYPT: Unsupported archive header '$magicStr'")
            }
            if (outputFile.exists()) outputFile.delete()
            if (!tmpFile.renameTo(outputFile)) {
                tmpFile.copyTo(outputFile, overwrite = true)
                tmpFile.delete()
            }
            succeeded = true
        } finally {
            if (!succeeded) tmpFile.delete()
        }
    }

    private fun decryptV2Stream(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        expectedRole: Byte
    ) {
        DataInputStream(BufferedInputStream(FileInputStream(inputFile), 64 * 1024)).use { inp ->
            val magic = ByteArray(4)
            inp.readFully(magic)
            val version = inp.readByte()
            if (version != FORMAT_VERSION_V2) {
                error("ERR_DECRYPT: Unsupported encryption format version $version")
            }
            val role = inp.readByte()
            if (role != expectedRole) {
                error("ERR_DECRYPT: Archive role mismatch (expected $expectedRole, got $role)")
            }
            val iterations = inp.readInt()
            if (iterations < 100_000 || iterations > 5_000_000) {
                error("ERR_DECRYPT: Invalid KDF iteration count $iterations")
            }
            val salt = ByteArray(SALT_LEN).also { inp.readFully(it) }
            val noncePrefix = ByteArray(NONCE_PREFIX_LEN).also { inp.readFully(it) }
            val chunkSize = inp.readInt()
            if (chunkSize !in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
                error("ERR_DECRYPT: Invalid chunk size $chunkSize")
            }

            val key = deriveKey(passphrase, salt, iterations)
            var chunkIndex = 0
            var sawFinal = false

            BufferedOutputStream(FileOutputStream(outputFile), chunkSize).use { out ->
                while (true) {
                    val ctLen = runCatching { inp.readInt() }.getOrElse {
                        error("ERR_TRUNCATED: Encrypted archive ended before final chunk")
                    }
                    if (ctLen < 16 || ctLen > chunkSize + 64) {
                        error("ERR_DECRYPT: Invalid encrypted chunk length $ctLen")
                    }
                    val finalFlag = inp.readUnsignedByte()
                    val isFinal = when (finalFlag) {
                        0 -> false
                        1 -> true
                        else -> error("ERR_DECRYPT: Invalid final flag $finalFlag")
                    }
                    val ciphertext = ByteArray(ctLen).also {
                        runCatching { inp.readFully(it) }
                            .getOrElse { error("ERR_TRUNCATED: Incomplete encrypted chunk") }
                    }
                    val plaintext = decryptChunk(key, noncePrefix, chunkIndex, role, isFinal, ciphertext)
                    out.write(plaintext)
                    if (isFinal) {
                        sawFinal = true
                        break
                    }
                    chunkIndex++
                }
                // Reject trailing garbage after final chunk (truncation/concatenation guard)
                if (inp.read() != -1) {
                    error("ERR_DECRYPT: Unexpected trailing data after final chunk")
                }
                out.flush()
            }
            if (!sawFinal) {
                error("ERR_TRUNCATED: Missing final encrypted chunk")
            }
        }
    }

    private fun decryptLegacyV1(inputFile: File, outputFile: File, passphrase: String) {
        if (inputFile.length() > MAX_LEGACY_BYTES) {
            error("ERR_DECRYPT: Legacy VDB1 archive exceeds safe in-memory size limit")
        }
        val all = inputFile.readBytes()
        if (all.size < 32 + 16) error("ERR_DECRYPT: Invalid legacy VDB1 archive header")
        val salt = all.copyOfRange(4, 20)
        val iv = all.copyOfRange(20, 32)
        val payload = all.copyOfRange(32, all.size)
        val key = deriveKey(passphrase, salt, LEGACY_PBKDF2_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val decrypted = runCatching { cipher.doFinal(payload) }
            .getOrElse { error("ERR_BAD_PASSPHRASE: Wrong passphrase or corrupted ciphertext") }
        FileOutputStream(outputFile).use { it.write(decrypted) }
    }

    private fun encryptChunk(
        key: SecretKeySpec,
        noncePrefix: ByteArray,
        chunkIndex: Int,
        role: Byte,
        isFinal: Boolean,
        input: ByteArray,
        length: Int
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, buildIv(noncePrefix, chunkIndex)))
        cipher.updateAAD(buildAad(role, chunkIndex, isFinal))
        return cipher.doFinal(input, 0, length)
    }

    private fun decryptChunk(
        key: SecretKeySpec,
        noncePrefix: ByteArray,
        chunkIndex: Int,
        role: Byte,
        isFinal: Boolean,
        ciphertext: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, buildIv(noncePrefix, chunkIndex)))
        cipher.updateAAD(buildAad(role, chunkIndex, isFinal))
        return runCatching { cipher.doFinal(ciphertext) }
            .getOrElse { error("ERR_BAD_PASSPHRASE: Wrong passphrase or corrupted encrypted chunk #$chunkIndex") }
    }

    private fun buildIv(noncePrefix: ByteArray, chunkIndex: Int): ByteArray {
        val buf = ByteBuffer.allocate(GCM_IV_LEN)
        buf.put(noncePrefix, 0, NONCE_PREFIX_LEN)
        buf.putInt(chunkIndex)
        return buf.array()
    }

    private fun buildAad(role: Byte, chunkIndex: Int, isFinal: Boolean): ByteArray {
        val buf = ByteBuffer.allocate(11)
        buf.put(FORMAT_MAGIC_V2.toByteArray(Charsets.US_ASCII))
        buf.put(FORMAT_VERSION_V2)
        buf.put(role)
        buf.putInt(chunkIndex)
        buf.put(if (isFinal) 1.toByte() else 0.toByte())
        return buf.array()
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val chars = passphrase.toCharArray()
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        return try {
            val encoded = factory.generateSecret(spec).encoded
            try {
                SecretKeySpec(encoded, "AES")
            } finally {
                Arrays.fill(encoded, 0.toByte())
            }
        } finally {
            spec.clearPassword()
            Arrays.fill(chars, '\u0000')
        }
    }

    private fun readUpTo(input: BufferedInputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val r = input.read(buffer, total, buffer.size - total)
            if (r <= 0) break
            total += r
        }
        return total
    }
}
