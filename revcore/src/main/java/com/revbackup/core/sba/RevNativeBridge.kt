package com.revbackup.core.sba

import kotlinx.coroutines.delay

/**
 * JNI bridge to librevbackup_native.so (fd-relative tar + multi-threaded zstd + AEGIS-256 + Argon2id).
 * Gracefully reports [isAvailable] = false on JVM unit-test hosts where Android .so files aren't loaded.
 */
object RevNativeBridge {
    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("revbackup_native")
            nativeAvailable()
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    data class ProgressSnapshot(
        val bytesProcessed: Long,
        val entriesProcessed: Long,
        val warnings: Int,
        val done: Boolean,
        val errorCode: Int
    )

    @JvmStatic external fun nativeAvailable(): Boolean
    @JvmStatic external fun nativeCrc32(data: ByteArray): Int
    @JvmStatic external fun nativeArgon2idDerive(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        memoryKib: Int,
        parallelism: Int,
        outLen: Int
    ): ByteArray?
    @JvmStatic external fun nativeAegis256SealChunk(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Long,
        entryNameUtf8: ByteArray,
        chunkIndex: Long,
        plain: ByteArray
    ): ByteArray?
    @JvmStatic external fun nativeAegis256OpenChunk(
        key: ByteArray,
        nonceSeed: ByteArray,
        entryOrder: Long,
        entryNameUtf8: ByteArray,
        chunkIndex: Long,
        cipherWithTag: ByteArray
    ): ByteArray?

    @JvmStatic external fun nativeCreateProgressHandle(): Long
    @JvmStatic external fun nativeReadProgress(handle: Long): LongArray
    @JvmStatic external fun nativeReadProgressError(handle: Long): String
    @JvmStatic external fun nativeCancelProgress(handle: Long)
    @JvmStatic external fun nativeDestroyProgressHandle(handle: Long)

    @JvmStatic external fun nativePackTreeToFd(
        outFd: Int,
        sourceDirs: Array<String>,
        entryNames: Array<String>,
        excludeCache: Boolean,
        zstdLevel: Int,
        encMethod: Int,
        passphrase: String?,
        argon2Iters: Int,
        argon2MemKib: Int,
        argon2Par: Int,
        chunkSize: Int,
        archiveMetaJson: String?,
        progressHandle: Long
    ): Int

    @JvmStatic external fun nativeUnpackFdToTree(
        inFd: Int,
        entryNames: Array<String>,
        targetDirs: Array<String>,
        passphrase: String?,
        targetUid: Int,
        targetGid: Int,
        cacheGid: Int,
        restoreSelinux: Boolean,
        progressHandle: Long
    ): Int

    fun readProgress(handle: Long): ProgressSnapshot {
        val raw = nativeReadProgress(handle)
        return ProgressSnapshot(
            bytesProcessed = raw.getOrElse(0) { 0L },
            entriesProcessed = raw.getOrElse(1) { 0L },
            warnings = raw.getOrElse(2) { 0L }.toInt(),
            done = raw.getOrElse(3) { 1L } != 0L,
            errorCode = raw.getOrElse(4) { -1L }.toInt()
        )
    }

    /**
     * Polls native progress with Swift Backup v5.1.1 backoff: 20ms doubling up to 250ms.
     */
    suspend fun pollUntilDone(
        handle: Long,
        onUpdate: (ProgressSnapshot) -> Unit
    ): ProgressSnapshot {
        var sleepMs = 20L
        while (true) {
            val snap = readProgress(handle)
            onUpdate(snap)
            if (snap.done) return snap
            delay(sleepMs)
            sleepMs = (sleepMs * 2L).coerceAtMost(250L)
        }
    }
}
