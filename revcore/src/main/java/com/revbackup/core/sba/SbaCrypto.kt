package com.revbackup.core.sba

import com.revbackup.core.BuildConfig
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pluggable crypto backend used ONLY to inject unit-test implementations from src/test.
 * Release builds (`!BuildConfig.DEBUG`) never consult [SbaCrypto.testBackendOverride].
 */
internal interface SbaCryptoBackend {
    fun deriveKeyArgon2id(
        passwordBytes: ByteArray,
        salt: ByteArray,
        iterations: Int,
        memoryKiB: Int,
        parallelism: Int,
        outLen: Int
    ): ByteArray

    fun sealChunkAegis256(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Int,
        chunkIndex: Int,
        isFinal: Boolean,
        plain: ByteArray
    ): ByteArray

    fun openChunkAegis256(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Int,
        chunkIndex: Int,
        isFinal: Boolean,
        cipherWithTag: ByteArray
    ): ByteArray
}

internal enum class CryptoBackendKind {
    NATIVE,
    TEST_OVERRIDE
}

/**
 * Unified SBA1/SBA2 crypto layer.
 * In release builds, Argon2id and AEGIS-256 strictly require native `librevbackup_native.so`.
 * Pure-Kotlin / deterministic test stand-ins live exclusively under `src/test` and are
 * unreachable when `BuildConfig.DEBUG` is false.
 */
object SbaCrypto {
    internal const val ERR_NATIVE_CRYPTO_REQUIRED =
        "ERR_NATIVE_CRYPTO_REQUIRED: Native librevbackup_native.so is required for SBA encryption/decryption in release builds"

    @Volatile
    internal var testBackendOverride: SbaCryptoBackend? = null

    internal fun resolveBackend(
        isDebugBuild: Boolean,
        nativeAvailable: Boolean,
        testOverride: SbaCryptoBackend?
    ): CryptoBackendKind {
        if (nativeAvailable) return CryptoBackendKind.NATIVE
        if (isDebugBuild && testOverride != null) return CryptoBackendKind.TEST_OVERRIDE
        throw SecurityException(ERR_NATIVE_CRYPTO_REQUIRED)
    }

    fun crc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Long {
        if (offset == 0 && length == data.size && RevNativeBridge.isAvailable) {
            return RevNativeBridge.nativeCrc32(data).toLong() and 0xFFFF_FFFFL
        }
        val c = CRC32()
        c.update(data, offset, length)
        return c.value
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        MessageDigest.isEqual(a, b)

    fun putLe16(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    fun putLe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun putLe64(dst: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) dst[off + i] = ((v ushr (i * 8)) and 0xFFL).toByte()
    }

    fun getLe16(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or ((src[off + 1].toInt() and 0xFF) shl 8)

    fun getLe32(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or
            ((src[off + 1].toInt() and 0xFF) shl 8) or
            ((src[off + 2].toInt() and 0xFF) shl 16) or
            ((src[off + 3].toInt() and 0xFF) shl 24)

    fun getLe64(src: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((src[off + i].toLong() and 0xFFL) shl (i * 8))
        return v
    }

    fun putBe16(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 1] = (v and 0xFF).toByte()
    }

    fun putBe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 3] = (v and 0xFF).toByte()
    }

    fun putBe64(dst: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) dst[off + i] = ((v ushr ((7 - i) * 8)) and 0xFFL).toByte()
    }

    fun getBe16(src: ByteArray, off: Int): Int =
        ((src[off].toInt() and 0xFF) shl 8) or (src[off + 1].toInt() and 0xFF)

    fun getBe32(src: ByteArray, off: Int): Int =
        ((src[off].toInt() and 0xFF) shl 24) or
            ((src[off + 1].toInt() and 0xFF) shl 16) or
            ((src[off + 2].toInt() and 0xFF) shl 8) or
            (src[off + 3].toInt() and 0xFF)

    fun getBe64(src: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (src[off + i].toLong() and 0xFFL)
        return v
    }

    fun validateArgon2Params(
        saltLen: Int,
        iterations: Int,
        memoryKiB: Int,
        parallelism: Int,
        outLen: Int
    ) {
        require(saltLen == SbaContainerFormat.SALT_LEN) { "Argon2id salt must be 16 bytes" }
        require(iterations in SbaContainerFormat.MIN_ARGON2_ITERS..SbaContainerFormat.MAX_ARGON2_ITERS) {
            "Argon2id iterations out of range (1..100): $iterations"
        }
        require(memoryKiB in SbaContainerFormat.MIN_ARGON2_MEM_KIB..SbaContainerFormat.MAX_ARGON2_MEM_KIB) {
            "Argon2id memory out of range (16384..65536 KiB): $memoryKiB"
        }
        require(parallelism in SbaContainerFormat.MIN_ARGON2_PAR..SbaContainerFormat.MAX_ARGON2_PAR) {
            "Argon2id parallelism out of range (1..8): $parallelism"
        }
        require(outLen in SbaContainerFormat.MIN_KDF_OUT_LEN..SbaContainerFormat.MAX_KDF_OUT_LEN) {
            "Argon2id output length out of range (16..128 bytes): $outLen"
        }
    }

    fun deriveKeyArgon2id(
        password: String,
        salt: ByteArray,
        iterations: Int = SbaContainerFormat.DEFAULT_ARGON2_ITERS,
        memoryKiB: Int = SbaContainerFormat.DEFAULT_ARGON2_MEM_KIB,
        parallelism: Int = SbaContainerFormat.DEFAULT_ARGON2_PAR,
        outLen: Int = SbaContainerFormat.DEFAULT_KDF_OUT_LEN
    ): ByteArray {
        validateArgon2Params(salt.size, iterations, memoryKiB, parallelism, outLen)
        val pwdBytes = password.toByteArray(Charsets.UTF_8)
        val override = if (BuildConfig.DEBUG) testBackendOverride else null
        return when (resolveBackend(BuildConfig.DEBUG, RevNativeBridge.isAvailable, override)) {
            CryptoBackendKind.NATIVE ->
                RevNativeBridge.nativeArgon2idDerive(pwdBytes, salt, iterations, memoryKiB, parallelism, outLen)
                    ?: error("Native Argon2id key derivation failed")
            CryptoBackendKind.TEST_OVERRIDE ->
                checkNotNull(override).deriveKeyArgon2id(pwdBytes, salt, iterations, memoryKiB, parallelism, outLen)
        }
    }

    fun computeKeyCheck(key: ByteArray, salt: ByteArray, nonceSeed: ByteArray): ByteArray =
        sha256(
            SbaContainerFormat.DOMAIN_KEY_CHECK.toByteArray(Charsets.US_ASCII),
            key,
            salt,
            nonceSeed
        ).copyOf(SbaContainerFormat.KEY_CHECK_LEN)

    fun computeIndexMac(
        key: ByteArray?,
        salt: ByteArray,
        nonceSeed: ByteArray,
        indexBytes: ByteArray
    ): ByteArray {
        val domain = SbaContainerFormat.DOMAIN_INDEX_MAC.toByteArray(Charsets.US_ASCII)
        return if (key != null && key.isNotEmpty()) {
            val macKey = sha256(domain, key, salt, nonceSeed)
            hmacSha256(macKey, indexBytes)
        } else {
            sha256(domain, indexBytes)
        }
    }

    fun deriveChunkNonce(
        nonceSeed: ByteArray,
        entryOrder: Int,
        chunkIndex: Int,
        isFinal: Boolean
    ): ByteArray {
        val meta = ByteArray(9)
        putLe32(meta, 0, entryOrder)
        putLe32(meta, 4, chunkIndex)
        meta[8] = if (isFinal) 1 else 0
        return sha256(
            SbaContainerFormat.DOMAIN_NONCE.toByteArray(Charsets.US_ASCII),
            nonceSeed,
            meta
        )
    }

    fun buildChunkAad(
        entryOrder: Int,
        chunkIndex: Int,
        isFinal: Boolean,
        plaintextLen: Int
    ): ByteArray {
        val domain = SbaContainerFormat.DOMAIN_AAD.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(domain.size + 13)
        System.arraycopy(domain, 0, out, 0, domain.size)
        putLe32(out, domain.size, entryOrder)
        putLe32(out, domain.size + 4, chunkIndex)
        out[domain.size + 8] = if (isFinal) 1 else 0
        putLe32(out, domain.size + 9, plaintextLen)
        return out
    }

    fun sealChunkAegis256(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Int,
        chunkIndex: Int,
        isFinal: Boolean,
        plain: ByteArray
    ): ByteArray {
        val k32 = if (key.size == 32) key else key.copyOf(32)
        val override = if (BuildConfig.DEBUG) testBackendOverride else null
        return when (resolveBackend(BuildConfig.DEBUG, RevNativeBridge.isAvailable, override)) {
            CryptoBackendKind.NATIVE ->
                RevNativeBridge.nativeAegis256SealChunk(k32, nonceSeed, entryOrder, chunkIndex, isFinal, plain)
                    ?: error("Native AEGIS-256 seal failed")
            CryptoBackendKind.TEST_OVERRIDE ->
                checkNotNull(override).sealChunkAegis256(k32, nonceSeed, entryOrder, chunkIndex, isFinal, plain)
        }
    }

    fun openChunkAegis256(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Int,
        chunkIndex: Int,
        isFinal: Boolean,
        cipherWithTag: ByteArray
    ): ByteArray {
        val k32 = if (key.size == 32) key else key.copyOf(32)
        val override = if (BuildConfig.DEBUG) testBackendOverride else null
        return when (resolveBackend(BuildConfig.DEBUG, RevNativeBridge.isAvailable, override)) {
            CryptoBackendKind.NATIVE ->
                RevNativeBridge.nativeAegis256OpenChunk(k32, nonceSeed, entryOrder, chunkIndex, isFinal, cipherWithTag)
                    ?: throw SecurityException("AEGIS-256 chunk authentication failed (entry=$entryOrder chunk=$chunkIndex final=$isFinal)")
            CryptoBackendKind.TEST_OVERRIDE ->
                checkNotNull(override).openChunkAegis256(k32, nonceSeed, entryOrder, chunkIndex, isFinal, cipherWithTag)
        }
    }
}
