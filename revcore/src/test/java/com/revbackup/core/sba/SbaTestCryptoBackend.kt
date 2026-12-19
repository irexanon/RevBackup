package com.revbackup.core.sba

/**
 * Unit-test-only crypto backend providing deterministic SHA-256 stand-in for Argon2id
 * and pure-Kotlin AEGIS-256 so JVM tests can exercise SBA1/SBA2 containers without
 * loading Android NDK `librevbackup_native.so`. Never packaged into main/release builds.
 */
internal object SbaTestCryptoBackend : SbaCryptoBackend {
    private val ARGON2_STANDIN_DOMAIN = "SBA-JVM-TEST-ARGON2ID-v1".toByteArray(Charsets.US_ASCII)

    @Volatile
    private var useRealArgon2: Boolean = false

    fun install(realArgon2: Boolean = false) {
        useRealArgon2 = realArgon2
        SbaCrypto.testBackendOverride = this
    }

    fun clear() {
        useRealArgon2 = false
        SbaCrypto.testBackendOverride = null
    }

    override fun deriveKeyArgon2id(
        passwordBytes: ByteArray,
        salt: ByteArray,
        iterations: Int,
        memoryKiB: Int,
        parallelism: Int,
        outLen: Int
    ): ByteArray {
        if (useRealArgon2) {
            return com.revbackup.core.crypto.Argon2id.deriveRaw(
                password = passwordBytes,
                salt = salt,
                memoryKiB = memoryKiB,
                iterations = iterations,
                parallelism = parallelism,
                outputLength = outLen
            )
        }
        val paramsBytes = ByteArray(16).apply {
            SbaCrypto.putLe32(this, 0, iterations)
            SbaCrypto.putLe32(this, 4, memoryKiB)
            SbaCrypto.putLe32(this, 8, parallelism)
            SbaCrypto.putLe32(this, 12, outLen)
        }
        var acc = SbaCrypto.sha256(ARGON2_STANDIN_DOMAIN, passwordBytes, salt, paramsBytes)
        repeat(iterations.coerceAtMost(8)) { i ->
            val idx = ByteArray(4).also { SbaCrypto.putLe32(it, 0, i) }
            acc = SbaCrypto.sha256(acc, salt, idx, passwordBytes)
        }
        val out = ByteArray(outLen)
        var filled = 0
        var counter = 0
        while (filled < outLen) {
            val cBytes = ByteArray(4).also { SbaCrypto.putLe32(it, 0, counter++) }
            val block = SbaCrypto.sha256(acc, cBytes)
            val take = minOf(block.size, outLen - filled)
            System.arraycopy(block, 0, out, filled, take)
            filled += take
        }
        return out
    }

    override fun sealChunkAegis256(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Long,
        entryNameUtf8: ByteArray,
        chunkIndex: Long,
        plain: ByteArray
    ): ByteArray {
        val nonce = SbaCrypto.deriveChunkNonce(nonceSeed, entryOrder, entryNameUtf8, chunkIndex)
        val aad = SbaCrypto.buildChunkAad(entryOrder, entryNameUtf8, chunkIndex, plain.size.toLong())
        return SbaAegis256.encrypt(key, nonce, aad, plain)
    }

    override fun openChunkAegis256(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Long,
        entryNameUtf8: ByteArray,
        chunkIndex: Long,
        cipherWithTag: ByteArray
    ): ByteArray {
        val nonce = SbaCrypto.deriveChunkNonce(nonceSeed, entryOrder, entryNameUtf8, chunkIndex)
        val aad = SbaCrypto.buildChunkAad(
            entryOrder,
            entryNameUtf8,
            chunkIndex,
            (cipherWithTag.size - SbaContainerFormat.AEGIS_TAG_LEN).coerceAtLeast(0).toLong()
        )
        return SbaAegis256.decrypt(key, nonce, aad, cipherWithTag)
            ?: throw SecurityException("AEGIS-256 chunk authentication failed (entry=$entryOrder chunk=$chunkIndex)")
    }
}
