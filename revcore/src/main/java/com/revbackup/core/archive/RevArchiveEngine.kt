package com.revbackup.core.archive

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * RevCore streaming POSIX TAR + PAX + multi-frame Zstandard (.tar.zst) & RVB2 chunked-AEAD archive engine.
 *
 * Security & performance guarantees:
 * 1. ZERO plaintext temp files: streams TAR -> multi-frame Zstd / raw Zstd STORE (2..4 workers) -> Chunked AEAD directly.
 *    Computes SHA-256 inline during pack (no second 1 GB read pass).
 * 2. Skips Zstd compression (writes RFC 8878 Raw Zstd frames) for incompressible media/APK/archive extensions.
 * 3. Writes an inline `RVAIDX01` Zstd Skippable Frame index footer so [extractSingleEntry] seeks O(1)
 *    without decompressing the whole archive (for both unencrypted `.tar.zst` and encrypted `.rvb2`).
 * 4. Single-pass streaming DFS walk with 256 KiB I/O buffers and `SEEK_DATA`/`SEEK_HOLE` sparse detection.
 * 5. Path traversal, symlink-escape, explicit UID/GID ownership, merge-over/clean restore, and batched `restorecon`.
 */
object RevArchiveEngine {
    private const val IO_BUFFER_SIZE = RevTarWire.IO_BUFFER_SIZE
    private const val FRAME_TARGET_PLAIN_BYTES = 64L * 1024L * 1024L
    private const val ZSTD_SKIPPABLE_MAGIC = 0x184D2A5D
    private const val ENTRY_CACHE_MAX = 8
    private const val ENTRY_CACHE_TTL_MS = 10L * 60L * 1000L
    private val INDEX_FOOTER_MAGIC = byteArrayOf('R'.code.toByte(), 'V'.code.toByte(), 'A'.code.toByte(), 'I'.code.toByte(), 'D'.code.toByte(), 'X'.code.toByte(), '0'.code.toByte(), '1'.code.toByte())
    private val DEFAULT_CACHE_DIR_NAMES = setOf("cache", "code_cache")
    private val INCOMPRESSIBLE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "mp4", "mkv", "zip", "apk",
        "gz", "zst", "lz4", "mp3", "aac", "ogg", "opus", "m4a", "flac", "mov", "avi", "webm", "heic", "avif", "7z", "rar", "xz", "br", "jar", "obb", "woff2", "pdf"
    )
    private val ZERO_BUF = ByteArray(IO_BUFFER_SIZE)

    data class ArchiveEntryMeta(
        val path: String,
        val sizeBytes: Long,
        val isDir: Boolean = false,
        val isSymlink: Boolean = false
    )

    data class ArchiveEntryPage(
        val totalEntries: Int,
        val offset: Int,
        val limit: Int,
        val entries: List<ArchiveEntryMeta>
    ) {
        val totalCount: Int get() = totalEntries
        val hasMore: Boolean get() = (offset + entries.size) < totalEntries
    }

    private data class CachedEntryListing(
        val fileLength: Long,
        val fileMtime: Long,
        val createdAtMs: Long,
        val entries: List<ArchiveEntryMeta>
    )

    private val entryCacheLock = Any()
    private val entryListingCache = object : LinkedHashMap<String, CachedEntryListing>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntryListing>?): Boolean =
            size > ENTRY_CACHE_MAX
    }

    data class ArchiveStats(
        val entriesProcessed: Int,
        val bytesProcessed: Long,
        val encrypted: Boolean,
        val skippedSpecial: Int = 0,
        val warnings: List<String> = emptyList(),
        val archiveSha256: String = "",
        val incompressibleStoredCount: Int = 0,
        val sparseHolesDetected: Int = 0,
        val skippedExisting: Int = 0,
        val skippedRestoreconViaXattr: Boolean = false
    )

    data class TreeSource(
        val rootDir: File,
        val archivePrefix: String,
        val excludeCache: Boolean = true,
        val includeGlobs: List<String> = emptyList(),
        val excludeGlobs: List<String> = emptyList(),
        val isAppData: Boolean = archivePrefix == "ce" || archivePrefix == "de",
        val exactPaths: Set<String> = emptySet()
    )

    data class RestoreTarget(
        val archivePrefix: String,
        val targetDir: File,
        val targetUid: Int = -1,
        val targetGid: Int = -1,
        val cacheGid: Int = -1,
        val restoreSelinux: Boolean = true,
        val requireExplicitOwnership: Boolean = false
    )

    private data class IndexedEntry(
        val path: String,
        val frameRawStart: Long,
        val offsetInFrame: Long,
        val fileSize: Long
    )

    fun defaultZstdWorkers(): Int =
        Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

    fun isIncompressibleExtension(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in INCOMPRESSIBLE_EXTENSIONS
    }

    /** Resolves canonical codec name (`zstd`, `gzip`, `lz4`, `none`) from explicit spec or archive filename. */
    fun resolveCodecName(codecSpec: String, fileName: String = ""): String {
        val raw = codecSpec.trim().lowercase().substringBefore(':')
        if (raw in setOf("zstd", "gzip", "gz", "lz4", "none", "tar")) {
            return when (raw) {
                "gz" -> "gzip"
                "tar" -> "none"
                else -> raw
            }
        }
        val base = fileName.lowercase().removeSuffix(".rvb2").removeSuffix(".enc").removeSuffix(".vdb2").removeSuffix(".vdb1")
        return when {
            base.endsWith(".lz4") -> "lz4"
            base.endsWith(".gz") || base.endsWith(".tgz") -> "gzip"
            base.endsWith(".tar") -> "none"
            else -> "zstd"
        }
    }

    /** Parses optional compression level suffix (e.g. `zstd:10` -> 10). */
    fun resolveZstdLevel(codecSpec: String, fallback: Int = 1): Int {
        val part = codecSpec.substringAfter(':', "").toIntOrNull()
        return (part ?: fallback).coerceIn(1, 19)
    }

    fun archiveExtensionForCodec(codecSpec: String, encrypted: Boolean): String {
        val base = when (resolveCodecName(codecSpec)) {
            "gzip" -> "tar.gz"
            "lz4" -> "tar.lz4"
            "none" -> "tar"
            else -> "tar.zst"
        }
        return if (encrypted) "$base.rvb2" else base
    }

    fun findArchiveFile(dir: File, baseName: String): File? {
        val candidates = listOf(
            "$baseName.tar.zst.rvb2",
            "$baseName.tar.lz4.rvb2",
            "$baseName.tar.gz.rvb2",
            "$baseName.tar.rvb2",
            "$baseName.tar.zst.enc",
            "$baseName.tar.gz.enc",
            "$baseName.tar.zst",
            "$baseName.tar.lz4",
            "$baseName.tar.gz",
            "$baseName.tar"
        )
        return candidates.map { File(dir, it) }.firstOrNull { it.exists() }
    }

    fun packTreesToArchive(
        sources: List<TreeSource>,
        outArchiveFile: File,
        passphrase: String = "",
        zstdLevel: Int = 1,
        zstdWorkers: Int = defaultZstdWorkers(),
        tempDir: File? = null,
        codec: String = "",
        isCancelled: () -> Boolean = { false },
        onWarning: (String) -> Unit = {},
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        outArchiveFile.parentFile?.mkdirs()
        val encrypted = passphrase.isNotBlank()
        val tmpParent = tempDir?.takeIf { it.exists() || it.mkdirs() } ?: outArchiveFile.parentFile!!
        val tmpOutFile = File(tmpParent, ".${outArchiveFile.name}.root-${System.nanoTime()}")

        val warnings = mutableListOf<String>()
        var entries = 0
        var skippedSpecial = 0
        var incompressibleStored = 0
        var sparseHolesDetected = 0
        var bytesDone = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        var succeeded = false
        val shaDigest = MessageDigest.getInstance("SHA-256")
        val indexedEntries = ArrayList<IndexedEntry>()

        fun warn(msg: String) {
            warnings.add(msg)
            onWarning(msg)
        }

        try {
            FileOutputStream(tmpOutFile).use { rawFos ->
                val digestFos = DigestOutputStream(rawFos, shaDigest)
                val baseOut: OutputStream = if (encrypted) {
                    RevVaultCrypto.openEncryptingStream(
                        rawOut = digestFos,
                        passphrase = passphrase,
                        role = RevVaultCrypto.ROLE_APP_ARCHIVE,
                        chunkSize = RevVaultCrypto.LARGE_CHUNK_SIZE,
                        useSessionSubkey = true
                    )
                } else {
                    BufferedOutputStream(digestFos, IO_BUFFER_SIZE)
                }
                try {
                    val cipherOrBuf = baseOut
                    val resolvedCodec = resolveCodecName(codec, outArchiveFile.name)
                    val effectiveLevel = resolveZstdLevel(codec, zstdLevel)
                    if (resolvedCodec == "zstd") {
                        val countingRaw = CountingOutputStream(cipherOrBuf)
                        val rawFrameBuf = ByteArray(128 * 1024)
                        var persistentZstd: ZstdOutputStream? = null
                        var frameOut: CountingOutputStream? = null
                        var hasActiveZstdFrame = false
                        var currentFrameRawStart = 0L
                        var currentFramePlainBytes = 0L

                        fun ensureZstdFrame(): CountingOutputStream {
                            if (persistentZstd == null) {
                                persistentZstd = ZstdOutputStream(NonClosingOutputStream(countingRaw), effectiveLevel).apply {
                                    runCatching { setCloseFrameOnFlush(true) }
                                    runCatching { setChecksum(true) }
                                    runCatching { setWorkers(zstdWorkers.coerceIn(1, 4)) }
                                }
                            }
                            if (!hasActiveZstdFrame) {
                                currentFrameRawStart = countingRaw.count
                                currentFramePlainBytes = 0L
                                hasActiveZstdFrame = true
                                frameOut = CountingOutputStream(persistentZstd!!)
                            }
                            return frameOut!!
                        }

                        fun endZstdFrame() {
                            if (hasActiveZstdFrame) {
                                persistentZstd?.flush()
                                hasActiveZstdFrame = false
                                frameOut = null
                            }
                        }

                        try {
                            for (src in sources) {
                                if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                                if (!src.rootDir.exists() || !src.rootDir.isDirectory) continue
                                val cleanPrefix = src.archivePrefix.trim('/')
                                walkAndStream(
                                    dir = src.rootDir,
                                    relBase = "",
                                    prefix = cleanPrefix,
                                    src = src,
                                    isCancelled = isCancelled,
                                    onEntry = { entryPath, st, file ->
                                        entries++
                                        val useStore = file != null &&
                                            st.kind == RevPosixFs.PosixFileKind.REGULAR &&
                                            st.size >= 16L * 1024L &&
                                            isIncompressibleExtension(file.name)

                                        val maybeSparse = st.size >= 64L * 1024L && (st.stBlocks < 0L || (st.stBlocks * 512L) < st.size)
                                        val sparseExtents = if (file != null && st.kind == RevPosixFs.PosixFileKind.REGULAR && maybeSparse) {
                                            RevPosixFs.detectSparseDataExtents(file)
                                        } else null
                                        if (sparseExtents != null) sparseHolesDetected++

                                        if (useStore) {
                                            endZstdFrame()
                                            val storeStart = countingRaw.count
                                            ZstdRawFrameOutputStream(NonClosingOutputStream(countingRaw), rawFrameBuf).use { rawFrame ->
                                                writeTarEntryWithSparse(
                                                    out = rawFrame,
                                                    entryName = entryPath,
                                                    stat = st,
                                                    sourceFile = file,
                                                    sparseExtents = sparseExtents,
                                                    ioBuffer = ioBuf,
                                                    isCancelled = isCancelled
                                                ) { chunkBytes ->
                                                    bytesDone += chunkBytes
                                                }
                                            }
                                            incompressibleStored++
                                            indexedEntries.add(
                                                IndexedEntry(
                                                    path = entryPath,
                                                    frameRawStart = storeStart,
                                                    offsetInFrame = 0L,
                                                    fileSize = st.size
                                                )
                                            )
                                        } else {
                                            if (!hasActiveZstdFrame || currentFramePlainBytes >= FRAME_TARGET_PLAIN_BYTES) {
                                                endZstdFrame()
                                            }
                                            val activeOut = ensureZstdFrame()
                                            val offsetInFrame = currentFramePlainBytes
                                            val before = activeOut.count
                                            writeTarEntryWithSparse(
                                                out = activeOut,
                                                entryName = entryPath,
                                                stat = st,
                                                sourceFile = file,
                                                sparseExtents = sparseExtents,
                                                ioBuffer = ioBuf,
                                                isCancelled = isCancelled
                                            ) { chunkBytes ->
                                                bytesDone += chunkBytes
                                            }
                                            val written = activeOut.count - before
                                            currentFramePlainBytes += written
                                            if (st.kind == RevPosixFs.PosixFileKind.REGULAR) {
                                                indexedEntries.add(
                                                    IndexedEntry(
                                                        path = entryPath,
                                                        frameRawStart = currentFrameRawStart,
                                                        offsetInFrame = offsetInFrame,
                                                        fileSize = st.size
                                                    )
                                                )
                                            }
                                        }
                                        if (entries % 25 == 0) {
                                            onProgress(50, entryPath, bytesDone, bytesDone)
                                        }
                                    },
                                    onSpecialSkipped = { entryPath, kind ->
                                        skippedSpecial++
                                        warn("Skipped special file ($kind): $entryPath")
                                    }
                                )
                            }
                            val trailerOut = ensureZstdFrame()
                            RevTarWire.writeTarTrailer(trailerOut)
                            endZstdFrame()
                        } finally {
                            runCatching { persistentZstd?.close() }
                        }
                        writeSkippableIndexFrame(countingRaw, indexedEntries)
                        countingRaw.flush()
                    } else {
                        val compOut: OutputStream = when (resolvedCodec) {
                            "none" -> cipherOrBuf
                            "gzip" -> GZIPOutputStream(cipherOrBuf, IO_BUFFER_SIZE)
                            "lz4" -> RevLz4Frame.Lz4FrameOutputStream(cipherOrBuf)
                            else -> cipherOrBuf
                        }
                        compOut.use { tarOut ->
                            val bufferedTar = BufferedOutputStream(tarOut, IO_BUFFER_SIZE)
                            for (src in sources) {
                                if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                                if (!src.rootDir.exists() || !src.rootDir.isDirectory) continue
                                val cleanPrefix = src.archivePrefix.trim('/')
                                walkAndStream(
                                    dir = src.rootDir,
                                    relBase = "",
                                    prefix = cleanPrefix,
                                    src = src,
                                    isCancelled = isCancelled,
                                    onEntry = { entryPath, st, file ->
                                        entries++
                                        val maybeSparse = st.size >= 64L * 1024L && (st.stBlocks < 0L || (st.stBlocks * 512L) < st.size)
                                        val sparseExtents = if (file != null && st.kind == RevPosixFs.PosixFileKind.REGULAR && maybeSparse) {
                                            RevPosixFs.detectSparseDataExtents(file)
                                        } else null
                                        if (sparseExtents != null) sparseHolesDetected++
                                        writeTarEntryWithSparse(
                                            out = bufferedTar,
                                            entryName = entryPath,
                                            stat = st,
                                            sourceFile = file,
                                            sparseExtents = sparseExtents,
                                            ioBuffer = ioBuf,
                                            isCancelled = isCancelled
                                        ) { chunkBytes ->
                                            bytesDone += chunkBytes
                                        }
                                        if (entries % 25 == 0) {
                                            onProgress(50, entryPath, bytesDone, bytesDone)
                                        }
                                    },
                                    onSpecialSkipped = { entryPath, kind ->
                                        skippedSpecial++
                                        warn("Skipped special file ($kind): $entryPath")
                                    }
                                )
                            }
                            RevTarWire.writeTarTrailer(bufferedTar)
                            bufferedTar.flush()
                        }
                    }
                } catch (t: Throwable) {
                    (baseOut as? RevVaultCrypto.EncryptingOutputStream)?.abort()
                    throw t
                } finally {
                    runCatching { baseOut.close() }
                }
                runCatching { rawFos.flush() }
            }

            if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
            RevPosixFs.atomicReplaceFile(tmpOutFile, outArchiveFile, fsyncFile = false)
            RevPosixFs.alignMediaOwnership(outArchiveFile)
            val shaHex = shaDigest.digest().joinToString("") { "%02x".format(it) }
            succeeded = true
            onProgress(100, outArchiveFile.name, bytesDone, bytesDone)
            return ArchiveStats(
                entriesProcessed = entries,
                bytesProcessed = bytesDone,
                encrypted = encrypted,
                skippedSpecial = skippedSpecial,
                warnings = warnings,
                archiveSha256 = shaHex,
                incompressibleStoredCount = incompressibleStored,
                sparseHolesDetected = sparseHolesDetected
            )
        } finally {
            if (!succeeded) {
                runCatching { tmpOutFile.delete() }
            }
        }
    }

    /**
     * Zero-copy FD streaming pack overload: streams TAR -> Zstd/Gzip/LZ4 -> optional RVB2 v4 AEAD
     * directly into an already-opened [rawOutputStream] (such as a `ParcelFileDescriptor` opened by
     * the non-privileged app in shared/SAF storage), computing SHA-256 inline with zero temp copies.
     */
    fun packTreesToStream(
        sources: List<TreeSource>,
        rawOutputStream: OutputStream,
        archiveFileNameHint: String = "data.tar.zst",
        passphrase: String = "",
        zstdLevel: Int = 1,
        zstdWorkers: Int = defaultZstdWorkers(),
        codec: String = "",
        isCancelled: () -> Boolean = { false },
        onWarning: (String) -> Unit = {},
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        val encrypted = passphrase.isNotBlank()
        val warnings = mutableListOf<String>()
        var entries = 0
        var skippedSpecial = 0
        var incompressibleStored = 0
        var sparseHolesDetected = 0
        var bytesDone = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        val shaDigest = MessageDigest.getInstance("SHA-256")
        val indexedEntries = ArrayList<IndexedEntry>()

        fun warn(msg: String) {
            warnings.add(msg)
            onWarning(msg)
        }

        val digestOut = DigestOutputStream(rawOutputStream, shaDigest)
        val baseOut: OutputStream = if (encrypted) {
            RevVaultCrypto.openEncryptingStream(
                rawOut = digestOut,
                passphrase = passphrase,
                role = RevVaultCrypto.ROLE_APP_ARCHIVE,
                chunkSize = RevVaultCrypto.LARGE_CHUNK_SIZE,
                useSessionSubkey = true
            )
        } else {
            BufferedOutputStream(digestOut, IO_BUFFER_SIZE)
        }

        try {
            val resolvedCodec = resolveCodecName(codec, archiveFileNameHint)
            val effectiveLevel = resolveZstdLevel(codec, zstdLevel)
            if (resolvedCodec == "zstd") {
                val countingRaw = CountingOutputStream(baseOut)
                val rawFrameBuf = ByteArray(128 * 1024)
                var persistentZstd: ZstdOutputStream? = null
                var frameOut: CountingOutputStream? = null
                var hasActiveZstdFrame = false
                var currentFrameRawStart = 0L
                var currentFramePlainBytes = 0L

                fun ensureZstdFrame(): CountingOutputStream {
                    if (persistentZstd == null) {
                        persistentZstd = ZstdOutputStream(NonClosingOutputStream(countingRaw), effectiveLevel).apply {
                            runCatching { setCloseFrameOnFlush(true) }
                            runCatching { setChecksum(true) }
                            runCatching { setWorkers(zstdWorkers.coerceIn(1, 4)) }
                        }
                    }
                    if (!hasActiveZstdFrame) {
                        currentFrameRawStart = countingRaw.count
                        currentFramePlainBytes = 0L
                        hasActiveZstdFrame = true
                        frameOut = CountingOutputStream(persistentZstd!!)
                    }
                    return frameOut!!
                }

                fun endZstdFrame() {
                    if (hasActiveZstdFrame) {
                        persistentZstd?.flush()
                        hasActiveZstdFrame = false
                        frameOut = null
                    }
                }

                try {
                    for (src in sources) {
                        if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                        if (!src.rootDir.exists() || !src.rootDir.isDirectory) continue
                        val cleanPrefix = src.archivePrefix.trim('/')
                        walkAndStream(
                            dir = src.rootDir,
                            relBase = "",
                            prefix = cleanPrefix,
                            src = src,
                            isCancelled = isCancelled,
                            onEntry = { entryPath, st, file ->
                                entries++
                                val useStore = file != null &&
                                    st.kind == RevPosixFs.PosixFileKind.REGULAR &&
                                    st.size >= 16L * 1024L &&
                                    isIncompressibleExtension(file.name)
                                val maybeSparse = st.size >= 64L * 1024L && (st.stBlocks < 0L || (st.stBlocks * 512L) < st.size)
                                val sparseExtents = if (file != null && st.kind == RevPosixFs.PosixFileKind.REGULAR && maybeSparse) {
                                    RevPosixFs.detectSparseDataExtents(file)
                                } else null
                                if (sparseExtents != null) sparseHolesDetected++

                                if (useStore) {
                                    endZstdFrame()
                                    val storeStart = countingRaw.count
                                    ZstdRawFrameOutputStream(NonClosingOutputStream(countingRaw), rawFrameBuf).use { rawFrame ->
                                        writeTarEntryWithSparse(rawFrame, entryPath, st, file, sparseExtents, ioBuf, isCancelled) { bytesDone += it }
                                    }
                                    incompressibleStored++
                                    indexedEntries.add(IndexedEntry(entryPath, storeStart, 0L, st.size))
                                } else {
                                    if (!hasActiveZstdFrame || currentFramePlainBytes >= FRAME_TARGET_PLAIN_BYTES) {
                                        endZstdFrame()
                                    }
                                    val activeOut = ensureZstdFrame()
                                    val offsetInFrame = currentFramePlainBytes
                                    val before = activeOut.count
                                    writeTarEntryWithSparse(activeOut, entryPath, st, file, sparseExtents, ioBuf, isCancelled) { bytesDone += it }
                                    currentFramePlainBytes += (activeOut.count - before)
                                    if (st.kind == RevPosixFs.PosixFileKind.REGULAR) {
                                        indexedEntries.add(IndexedEntry(entryPath, currentFrameRawStart, offsetInFrame, st.size))
                                    }
                                }
                                if (entries % 25 == 0) onProgress(50, entryPath, bytesDone, bytesDone)
                            },
                            onSpecialSkipped = { entryPath, kind ->
                                skippedSpecial++
                                warn("Skipped special file ($kind): $entryPath")
                            }
                        )
                    }
                    val trailerOut = ensureZstdFrame()
                    RevTarWire.writeTarTrailer(trailerOut)
                    endZstdFrame()
                } finally {
                    runCatching { persistentZstd?.close() }
                }
                writeSkippableIndexFrame(countingRaw, indexedEntries)
                countingRaw.flush()
            } else {
                val compOut: OutputStream = when (resolvedCodec) {
                    "none" -> baseOut
                    "gzip" -> GZIPOutputStream(baseOut, IO_BUFFER_SIZE)
                    "lz4" -> RevLz4Frame.Lz4FrameOutputStream(baseOut)
                    else -> baseOut
                }
                compOut.use { tarOut ->
                    val bufferedTar = BufferedOutputStream(tarOut, IO_BUFFER_SIZE)
                    for (src in sources) {
                        if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                        if (!src.rootDir.exists() || !src.rootDir.isDirectory) continue
                        val cleanPrefix = src.archivePrefix.trim('/')
                        walkAndStream(
                            dir = src.rootDir,
                            relBase = "",
                            prefix = cleanPrefix,
                            src = src,
                            isCancelled = isCancelled,
                            onEntry = { entryPath, st, file ->
                                entries++
                                val maybeSparse = st.size >= 64L * 1024L && (st.stBlocks < 0L || (st.stBlocks * 512L) < st.size)
                                val sparseExtents = if (file != null && st.kind == RevPosixFs.PosixFileKind.REGULAR && maybeSparse) {
                                    RevPosixFs.detectSparseDataExtents(file)
                                } else null
                                if (sparseExtents != null) sparseHolesDetected++
                                writeTarEntryWithSparse(bufferedTar, entryPath, st, file, sparseExtents, ioBuf, isCancelled) { bytesDone += it }
                                if (entries % 25 == 0) onProgress(50, entryPath, bytesDone, bytesDone)
                            },
                            onSpecialSkipped = { entryPath, kind ->
                                skippedSpecial++
                                warn("Skipped special file ($kind): $entryPath")
                            }
                        )
                    }
                    RevTarWire.writeTarTrailer(bufferedTar)
                    bufferedTar.flush()
                }
            }
        } catch (t: Throwable) {
            (baseOut as? RevVaultCrypto.EncryptingOutputStream)?.abort()
            throw t
        } finally {
            runCatching { baseOut.close() }
        }
        val shaHex = shaDigest.digest().joinToString("") { "%02x".format(it) }
        onProgress(100, archiveFileNameHint, bytesDone, bytesDone)
        return ArchiveStats(
            entriesProcessed = entries,
            bytesProcessed = bytesDone,
            encrypted = encrypted,
            skippedSpecial = skippedSpecial,
            warnings = warnings,
            archiveSha256 = shaHex,
            incompressibleStoredCount = incompressibleStored,
            sparseHolesDetected = sparseHolesDetected
        )
    }

    /**
     * Paginated archive entry listing with an in-memory LRU cache (`ENTRY_CACHE_MAX` = 8, 10 min TTL).
     * Uses the O(1) `RVAIDX01` skippable index footer whenever present so listing 100,000-entry
     * archives takes <5ms without decompressing TAR frames and never overflows Android's 1 MiB Binder IPC limit.
     */
    fun listArchiveEntriesPage(
        archiveFile: File,
        passphrase: String = "",
        offset: Int = 0,
        limit: Int = 500
    ): ArchiveEntryPage {
        require(archiveFile.exists()) { "ERR_NOT_FOUND: Archive not found at ${archiveFile.absolutePath}" }
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 2_000)
        val cacheKey = "${archiveFile.canonicalPath}:${archiveFile.length()}:${archiveFile.lastModified()}"
        val now = System.currentTimeMillis()
        val cached = synchronized(entryCacheLock) {
            val hit = entryListingCache[cacheKey]
            if (hit != null && (now - hit.createdAtMs) <= ENTRY_CACHE_TTL_MS) {
                hit.entries
            } else {
                if (hit != null) entryListingCache.remove(cacheKey)
                null
            }
        }
        val allEntries = cached ?: loadAllArchiveEntryMetas(archiveFile, passphrase).also { loaded ->
            synchronized(entryCacheLock) {
                entryListingCache[cacheKey] = CachedEntryListing(
                    fileLength = archiveFile.length(),
                    fileMtime = archiveFile.lastModified(),
                    createdAtMs = now,
                    entries = loaded
                )
            }
        }
        val slice = if (safeOffset >= allEntries.size) {
            emptyList()
        } else {
            allEntries.subList(safeOffset, minOf(allEntries.size, safeOffset + safeLimit))
        }
        return ArchiveEntryPage(
            totalEntries = allEntries.size,
            offset = safeOffset,
            limit = safeLimit,
            entries = slice
        )
    }

    private fun loadAllArchiveEntryMetas(archiveFile: File, passphrase: String): List<ArchiveEntryMeta> {
        val isEncrypted = RevVaultCrypto.isEncryptedContainer(archiveFile)
        if (isEncrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }
        // Fast O(1) footer index read first
        val footerMap = if (isEncrypted) {
            readEncryptedFooterIndex(archiveFile, passphrase)
        } else {
            readPlainFooterIndex(archiveFile)
        }
        if (footerMap != null && footerMap.isNotEmpty()) {
            return footerMap.values.map { e ->
                ArchiveEntryMeta(path = e.path, sizeBytes = e.fileSize, isDir = false, isSymlink = false)
            }
        }
        // Sequential TAR header scan fallback
        val result = ArrayList<ArchiveEntryMeta>()
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        val baseInput: InputStream = if (isEncrypted) {
            RevVaultCrypto.openDecryptingStream(archiveFile, passphrase)
        } else {
            BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE)
        }
        baseInput.use { cipherOrRaw ->
            val buffered = BufferedInputStream(cipherOrRaw, IO_BUFFER_SIZE)
            openDecompressStream(buffered).use { tarStream ->
                val headerBuf = ByteArray(RevTarWire.TAR_BLOCK)
                var pendingLongName: String? = null
                var pendingPax: Map<String, ByteArray>? = null
                while (RevTarWire.readExact(tarStream, headerBuf)) {
                    if (RevTarWire.isZeroBlock(headerBuf)) break
                    val hdr = RevTarWire.parseUstarHeader(headerBuf)
                    val type = hdr.typeFlag
                    if (type == 'x'.code.toByte()) {
                        val paxBytes = readEntryBytes(tarStream, hdr.size)
                        skipTarPadding(tarStream, hdr.size, ioBuf)
                        pendingPax = RevTarWire.parsePaxPayloadBinary(paxBytes)
                        continue
                    }
                    if (type == 'L'.code.toByte()) {
                        val nameBytes = readEntryBytes(tarStream, hdr.size)
                        skipTarPadding(tarStream, hdr.size, ioBuf)
                        pendingLongName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000', '\n')
                        continue
                    }
                    if (type == 'g'.code.toByte() || type == 'K'.code.toByte()) {
                        skipPayloadAndPadding(tarStream, hdr.size, ioBuf)
                        continue
                    }
                    val pax = pendingPax
                    val longName = pendingLongName
                    pendingPax = null
                    pendingLongName = null
                    val rawName = pax?.get("path")?.let { String(it, Charsets.UTF_8) } ?: longName ?: hdr.name
                    val entrySize = pax?.get("size")?.let { String(it, Charsets.UTF_8).toLongOrNull() } ?: hdr.size
                    val safe = RevSecurityGuards.sanitizeArchiveEntry(rawName)
                    if (safe != null) {
                        result.add(
                            ArchiveEntryMeta(
                                path = safe,
                                sizeBytes = entrySize,
                                isDir = type == '5'.code.toByte(),
                                isSymlink = type == '2'.code.toByte()
                            )
                        )
                    }
                    skipPayloadAndPadding(tarStream, entrySize, ioBuf)
                }
            }
        }
        return result
    }

    private fun readPlainFooterIndex(archiveFile: File): Map<String, IndexedEntry>? = runCatching {
        RandomAccessFile(archiveFile, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 20L) return@runCatching null
            raf.seek(fileLen - 8L)
            val tail = ByteArray(8)
            raf.readFully(tail)
            if (!tail.contentEquals(INDEX_FOOTER_MAGIC)) return@runCatching null
            raf.seek(fileLen - 12L)
            val frameTotalSize = readIntLE(raf)
            if (frameTotalSize <= 20 || frameTotalSize > fileLen) return@runCatching null
            val frameStart = fileLen - frameTotalSize
            raf.seek(frameStart)
            if (readIntLE(raf) != ZSTD_SKIPPABLE_MAGIC) return@runCatching null
            val payloadLen = readIntLE(raf)
            if (payloadLen < 12 || payloadLen > frameTotalSize - 8) return@runCatching null
            val payload = ByteArray(payloadLen - 12)
            raf.readFully(payload)
            parseIndexPayload(payload)
        }
    }.getOrNull()

    private fun readEncryptedFooterIndex(archiveFile: File, passphrase: String): Map<String, IndexedEntry>? {
        val reader = RevVaultCrypto.openRandomAccessReader(archiveFile, passphrase)
        return reader.use {
            runCatching {
                if (reader.chunkCount == 0) return@runCatching null
                val tailChunkStart = (reader.chunkCount - 2).coerceAtLeast(0)
                val baos = ByteArrayOutputStream()
                for (i in tailChunkStart until reader.chunkCount) {
                    baos.write(reader.decryptChunk(i))
                }
                val tailBytes = baos.toByteArray()
                if (tailBytes.size < 20) return@runCatching null
                val suffix = tailBytes.copyOfRange(tailBytes.size - 8, tailBytes.size)
                if (!suffix.contentEquals(INDEX_FOOTER_MAGIC)) return@runCatching null
                val frameTotalSize = ByteBuffer.wrap(tailBytes, tailBytes.size - 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (frameTotalSize <= 20) return@runCatching null
                val totalPlainApprox = (reader.chunkCount - 1).toLong() * reader.chunkSize +
                    reader.decryptChunk(reader.chunkCount - 1).size
                if (frameTotalSize > totalPlainApprox) return@runCatching null
                val framePlainStart = (totalPlainApprox - frameTotalSize).coerceAtLeast(0L)
                val indexBytes = reader.openStreamAtPlainOffset(framePlainStart).use { it.readBytes() }
                if (indexBytes.size < 20) return@runCatching null
                val bb = ByteBuffer.wrap(indexBytes).order(ByteOrder.LITTLE_ENDIAN)
                if (bb.int != ZSTD_SKIPPABLE_MAGIC) return@runCatching null
                val payloadLen = bb.int
                if (payloadLen < 12 || payloadLen - 12 > bb.remaining()) return@runCatching null
                val payload = ByteArray(payloadLen - 12)
                bb.get(payload)
                parseIndexPayload(payload)
            }.onFailure { err ->
                if (err is javax.crypto.AEADBadTagException || err is SecurityException) throw err
            }.getOrNull()
        }
    }

    /**
     * Random-access single-entry extraction. Uses the inline `RVAIDX01` Zstd skippable index footer
     * to jump directly to the single Zstd frame containing [entryPath] (for both unencrypted `.tar.zst`
     * and encrypted `.rvb2` containers) without decompressing the rest of the archive.
     * Falls back to sequential scan if no index footer is present.
     */
    fun extractSingleEntry(
        archiveFile: File,
        entryPath: String,
        outFile: File,
        passphrase: String = ""
    ): Boolean {
        require(archiveFile.exists()) { "ERR_NOT_FOUND: Archive not found at ${archiveFile.absolutePath}" }
        val normalizedTarget = RevSecurityGuards.sanitizeArchiveEntry(entryPath)
            ?: throw SecurityException("ERR_UNSAFE_ARCHIVE: Rejected path '$entryPath'")
        val isEncrypted = RevVaultCrypto.isEncryptedContainer(archiveFile)
        if (isEncrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }

        val indexedMatch = if (isEncrypted) {
            extractSingleEntryEncryptedIndexed(archiveFile, normalizedTarget, outFile, passphrase)
        } else {
            extractSingleEntryPlainIndexed(archiveFile, normalizedTarget, outFile)
        }
        if (indexedMatch != null) return indexedMatch

        // Fallback sequential TAR scan (for gzip/lz4/none or legacy single-frame archives without RVAIDX01)
        val baseInput: InputStream = if (isEncrypted) {
            RevVaultCrypto.openDecryptingStream(archiveFile, passphrase)
        } else {
            BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE)
        }
        baseInput.use { cipherOrRaw ->
            val buffered = BufferedInputStream(cipherOrRaw, IO_BUFFER_SIZE)
            openDecompressStream(buffered).use { tarStream ->
                return scanTarStreamForSingleEntry(tarStream, normalizedTarget, outFile)
            }
        }
    }

    private fun extractSingleEntryPlainIndexed(
        archiveFile: File,
        targetPath: String,
        outFile: File
    ): Boolean? = runCatching {
        RandomAccessFile(archiveFile, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 20L) return null
            raf.seek(fileLen - 8L)
            val tail = ByteArray(8)
            raf.readFully(tail)
            if (!tail.contentEquals(INDEX_FOOTER_MAGIC)) return null
            raf.seek(fileLen - 12L)
            val frameTotalSize = readIntLE(raf)
            if (frameTotalSize <= 20 || frameTotalSize > fileLen) return null
            val frameStart = fileLen - frameTotalSize
            raf.seek(frameStart)
            if (readIntLE(raf) != ZSTD_SKIPPABLE_MAGIC) return null
            val payloadLen = readIntLE(raf)
            if (payloadLen < 12 || payloadLen > frameTotalSize - 8) return null
            val payload = ByteArray(payloadLen - 12)
            raf.readFully(payload)
            val indexMap = parseIndexPayload(payload) ?: return null
            val entry = indexMap[targetPath] ?: return false
            if (entry.frameRawStart < 0L || entry.frameRawStart >= frameStart) return null

            raf.seek(entry.frameRawStart)
            val sliceStream = object : InputStream() {
                override fun read(): Int = raf.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
            }
            val zis = ZstdInputStream(BufferedInputStream(sliceStream, IO_BUFFER_SIZE)).apply {
                setContinuous(true)
            }
            zis.use { tarStream ->
                if (entry.offsetInFrame > 0L) {
                    RevTarWire.skipFully(tarStream, entry.offsetInFrame, ByteArray(IO_BUFFER_SIZE))
                }
                return scanTarStreamForSingleEntry(tarStream, targetPath, outFile)
            }
        }
    }.getOrNull()

    private fun extractSingleEntryEncryptedIndexed(
        archiveFile: File,
        targetPath: String,
        outFile: File,
        passphrase: String
    ): Boolean? {
        // Propagate wrong-password / corrupt-container AEAD errors directly, only falling back on malformed index frames
        val reader = RevVaultCrypto.openRandomAccessReader(archiveFile, passphrase)
        return reader.use {
            runCatching {
                if (reader.chunkCount == 0) return@runCatching null
                val tailChunkStart = (reader.chunkCount - 2).coerceAtLeast(0)
                val baos = ByteArrayOutputStream()
                for (i in tailChunkStart until reader.chunkCount) {
                    baos.write(reader.decryptChunk(i))
                }
                val tailBytes = baos.toByteArray()
                if (tailBytes.size < 20) return@runCatching null
                val suffix = tailBytes.copyOfRange(tailBytes.size - 8, tailBytes.size)
                if (!suffix.contentEquals(INDEX_FOOTER_MAGIC)) return@runCatching null
                val frameTotalSize = ByteBuffer.wrap(tailBytes, tailBytes.size - 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (frameTotalSize <= 20) return@runCatching null
                val totalPlainApprox = (reader.chunkCount - 1).toLong() * reader.chunkSize +
                    reader.decryptChunk(reader.chunkCount - 1).size
                if (frameTotalSize > totalPlainApprox) return@runCatching null
                val framePlainStart = (totalPlainApprox - frameTotalSize).coerceAtLeast(0L)
                val indexBytes = reader.openStreamAtPlainOffset(framePlainStart).use { it.readBytes() }
                if (indexBytes.size < 20) return@runCatching null
                val bb = ByteBuffer.wrap(indexBytes).order(ByteOrder.LITTLE_ENDIAN)
                if (bb.int != ZSTD_SKIPPABLE_MAGIC) return@runCatching null
                val payloadLen = bb.int
                if (payloadLen < 12 || payloadLen - 12 > bb.remaining()) return@runCatching null
                val payload = ByteArray(payloadLen - 12)
                bb.get(payload)
                val indexMap = parseIndexPayload(payload) ?: return@runCatching null
                val entry = indexMap[targetPath] ?: return@runCatching false
                if (entry.frameRawStart < 0L || entry.frameRawStart >= framePlainStart) return@runCatching null

                reader.openStreamAtPlainOffset(entry.frameRawStart).use { plainSlice ->
                    val zis = ZstdInputStream(BufferedInputStream(plainSlice, IO_BUFFER_SIZE)).apply {
                        setContinuous(true)
                    }
                    zis.use { tarStream ->
                        if (entry.offsetInFrame > 0L) {
                            RevTarWire.skipFully(tarStream, entry.offsetInFrame, ByteArray(IO_BUFFER_SIZE))
                        }
                        scanTarStreamForSingleEntry(tarStream, targetPath, outFile)
                    }
                }
            }.onFailure { err ->
                if (err is javax.crypto.AEADBadTagException || err is SecurityException) throw err
            }.getOrNull()
        }
    }

    private fun scanTarStreamForSingleEntry(
        tarStream: InputStream,
        normalizedTarget: String,
        outFile: File
    ): Boolean {
        val headerBuf = ByteArray(RevTarWire.TAR_BLOCK)
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        var pendingLongName: String? = null
        var pendingPax: Map<String, ByteArray>? = null
        while (RevTarWire.readExact(tarStream, headerBuf)) {
            if (RevTarWire.isZeroBlock(headerBuf)) break
            if (!RevTarWire.verifyUstarHeaderChecksum(headerBuf)) {
                throw IOException("ERR_CORRUPT_ARCHIVE: Invalid TAR header checksum")
            }
            val hdr = RevTarWire.parseUstarHeader(headerBuf)
            val type = hdr.typeFlag
            if (type == 'x'.code.toByte()) {
                val paxBytes = readEntryBytes(tarStream, hdr.size)
                skipTarPadding(tarStream, hdr.size, ioBuf)
                pendingPax = RevTarWire.parsePaxPayloadBinary(paxBytes)
                continue
            }
            if (type == 'L'.code.toByte()) {
                val nameBytes = readEntryBytes(tarStream, hdr.size)
                skipTarPadding(tarStream, hdr.size, ioBuf)
                pendingLongName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000', '\n')
                continue
            }
            val pax = pendingPax
            val longName = pendingLongName
            pendingPax = null
            pendingLongName = null

            val sparseSpec = RevTarWire.parseSparsePax(pax)
            val rawName = sparseSpec?.realName?.takeIf { it.isNotBlank() }
                ?: pax?.get("path")?.let { String(it, Charsets.UTF_8) }
                ?: longName
                ?: hdr.name
            val entrySize = pax?.get("size")?.let { String(it, Charsets.UTF_8).toLongOrNull() } ?: hdr.size
            val safe = RevSecurityGuards.sanitizeArchiveEntry(rawName)
            if (safe == normalizedTarget && (type == '0'.code.toByte() || type == 0.toByte() || sparseSpec != null)) {
                outFile.parentFile?.mkdirs()
                if (sparseSpec != null) {
                    var remainingPayload = entrySize
                    val extents = if (sparseSpec.formatMajor == 1 && sparseSpec.formatMinor == 0 && sparseSpec.extents.isEmpty()) {
                        val (parsedExtents, headerConsumed) = RevTarWire.readPax10SparseHeader(tarStream)
                        remainingPayload = (entrySize - headerConsumed).coerceAtLeast(0L)
                        parsedExtents
                    } else {
                        sparseSpec.extents
                    }
                    RandomAccessFile(outFile, "rw").use { raf ->
                        raf.setLength(sparseSpec.realSize.coerceAtLeast(0L))
                        for (ext in extents) {
                            raf.seek(ext.offset)
                            var left = minOf(ext.length, remainingPayload)
                            while (left > 0L) {
                                val want = minOf(ioBuf.size.toLong(), left).toInt()
                                val read = tarStream.read(ioBuf, 0, want)
                                if (read <= 0) {
                                    throw EOFException("ERR_TRUNCATED_ARCHIVE: Unexpected EOF while extracting sparse '$rawName'")
                                }
                                raf.write(ioBuf, 0, read)
                                left -= read
                                remainingPayload -= read
                            }
                        }
                    }
                } else {
                    BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_SIZE).use { fos ->
                        var left = entrySize
                        while (left > 0L) {
                            val want = minOf(ioBuf.size.toLong(), left).toInt()
                            val read = tarStream.read(ioBuf, 0, want)
                            if (read <= 0) {
                                throw EOFException("ERR_TRUNCATED_ARCHIVE: Unexpected EOF while extracting '$rawName'")
                            }
                            fos.write(ioBuf, 0, read)
                            left -= read
                        }
                    }
                }
                return true
            } else {
                skipPayloadAndPadding(tarStream, entrySize, ioBuf)
            }
        }
        return false
    }

    /**
     * Streams Chunked AEAD (if encrypted) -> Zstd/GZIP/LZ4 -> TAR directly to [targets] with ZERO
     * decrypted plaintext temporary files.
     */
    fun unpackArchiveToTargets(
        archiveFile: File,
        targets: List<RestoreTarget>,
        passphrase: String = "",
        cleanRestore: Boolean = false,
        skipExisting: Boolean = false,
        excludeRelPaths: Set<String> = emptySet(),
        stagingParentDir: File? = null,
        expectedSha256: String = "",
        isCancelled: () -> Boolean = { false },
        onWarning: (String) -> Unit = {},
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        require(archiveFile.exists()) { "ERR_NOT_FOUND: Archive not found at ${archiveFile.absolutePath}" }
        val isEncrypted = RevVaultCrypto.isEncryptedContainer(archiveFile)
        if (isEncrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }
        val trimmedExpectedSha = expectedSha256.trim()
        if (trimmedExpectedSha.isEmpty()) {
            val baseInput: InputStream = if (isEncrypted) {
                RevVaultCrypto.openDecryptingStream(archiveFile, passphrase)
            } else {
                BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE)
            }
            return baseInput.use { stream ->
                unpackStreamToTargets(
                    rawInputStream = stream,
                    isAlreadyDecrypted = true,
                    encryptedFlag = isEncrypted,
                    totalArchiveBytesHint = archiveFile.length().coerceAtLeast(1L),
                    archiveNameHint = archiveFile.name,
                    targets = targets,
                    passphrase = "",
                    cleanRestore = cleanRestore,
                    skipExisting = skipExisting,
                    excludeRelPaths = excludeRelPaths,
                    stagingParentDir = stagingParentDir ?: archiveFile.parentFile,
                    isCancelled = isCancelled,
                    onWarning = onWarning,
                    onProgress = onProgress
                )
            }
        }

        val shaDigest = MessageDigest.getInstance("SHA-256")
        var computedSha = ""
        return DigestInputStream(BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE), shaDigest).use { digestIn ->
            val nonClosing = NonClosingInputStream(digestIn)
            val baseInput: InputStream = if (isEncrypted) {
                RevVaultCrypto.openDecryptingStream(nonClosing, passphrase)
            } else {
                nonClosing
            }
            val stats = unpackStreamToTargets(
                rawInputStream = baseInput,
                isAlreadyDecrypted = true,
                encryptedFlag = isEncrypted,
                totalArchiveBytesHint = archiveFile.length().coerceAtLeast(1L),
                archiveNameHint = archiveFile.name,
                targets = targets,
                passphrase = "",
                cleanRestore = cleanRestore,
                skipExisting = skipExisting,
                excludeRelPaths = excludeRelPaths,
                stagingParentDir = stagingParentDir ?: archiveFile.parentFile,
                preCommitVerify = {
                    val drainBuf = ByteArray(64 * 1024)
                    while (digestIn.read(drainBuf) >= 0) {
                        // Drain trailing skippable index footer bytes so SHA-256 covers 100% of file before commit
                    }
                    computedSha = shaDigest.digest().joinToString("") { "%02x".format(it) }
                    if (!computedSha.equals(trimmedExpectedSha, ignoreCase = true)) {
                        throw SecurityException(
                            "ERR_VERIFY: Checksum mismatch for ${archiveFile.name} (expected $trimmedExpectedSha, got $computedSha)"
                        )
                    }
                },
                isCancelled = isCancelled,
                onWarning = onWarning,
                onProgress = onProgress
            )
            stats.copy(archiveSha256 = computedSha)
        }
    }

    /**
     * Zero-copy stream / `ParcelFileDescriptor` restore pipeline supporting `FULL_RESTORE` ([cleanRestore] = true),
     * `OVERWRITE` ([cleanRestore] = false, [skipExisting] = false), and `MISSING_ONLY` ([skipExisting] = true).
     */
    fun unpackStreamToTargets(
        rawInputStream: InputStream,
        isAlreadyDecrypted: Boolean = false,
        encryptedFlag: Boolean = false,
        totalArchiveBytesHint: Long = 1L,
        archiveNameHint: String = "archive",
        targets: List<RestoreTarget>,
        passphrase: String = "",
        cleanRestore: Boolean = false,
        skipExisting: Boolean = false,
        excludeRelPaths: Set<String> = emptySet(),
        stagingParentDir: File? = null,
        preCommitVerify: (() -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
        onWarning: (String) -> Unit = {},
        onProgress: (percent: Int, currentItem: String, bytesDone: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): ArchiveStats {
        val targetMap = targets.associateBy { it.archivePrefix.trim('/') }
        for (target in targets) {
            if (target.requireExplicitOwnership && (target.targetUid <= 0 || target.targetGid <= 0)) {
                throw IllegalStateException(
                    "ERR_UID_NOT_FOUND: Refusing restore into ${target.targetDir.absolutePath} without valid current UID/GID (got uid=${target.targetUid}, gid=${target.targetGid})"
                )
            }
        }

        val warnings = mutableListOf<String>()
        var entries = 0
        var skippedSpecial = 0
        var skippedExistingCount = 0
        var bytesDone = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        val stageDirs = linkedMapOf<RestoreTarget, File>()
        val stageInsideTarget = HashMap<RestoreTarget, Boolean>()
        val isDirectMediaByTarget = HashMap<RestoreTarget, Boolean>()
        val directMediaGidByTarget = HashMap<RestoreTarget, Int>()
        val hasSymlinkInStage = HashMap<RestoreTarget, Boolean>()
        val createdStageDirs = HashMap<RestoreTarget, HashSet<String>>()
        val nonSymlinkCountByTarget = HashMap<RestoreTarget, Int>()
        val selinuxRecordedCountByTarget = HashMap<RestoreTarget, Int>()
        val entryMetaByTarget = HashMap<RestoreTarget, LinkedHashMap<String, StagedEntryMeta>>()

        fun warn(msg: String) {
            warnings.add(msg)
            onWarning(msg)
        }

        fun resolveUidGid(target: RestoreTarget, relPath: String): Pair<Int, Int> {
            val isDirectMedia = isDirectMediaByTarget[target] == true
            val isCache = relPath.startsWith("cache/") || relPath == "cache" ||
                relPath.startsWith("code_cache/") || relPath == "code_cache"
            val uid = when {
                isDirectMedia -> 1023
                target.targetUid > 0 -> target.targetUid
                else -> -1
            }
            val gid = when {
                isDirectMedia -> directMediaGidByTarget[target] ?: 1023
                target.targetGid <= 0 -> -1
                isCache && target.cacheGid > 0 -> target.cacheGid
                else -> target.targetGid
            }
            return uid to gid
        }

        // Swift Backup parity: merge-extract writes directly into targetDir via atomic per-file temp+rename
        // (no staging dir, no wipe; existing files remain untouched on error). Keep staging only for cleanRestore
        // or when a caller explicitly requests preCommitVerify (e.g. standalone whole-file SHA verification).
        val directMergeMode = !cleanRestore && preCommitVerify == null

        try {
            for (target in targets) {
                target.targetDir.mkdirs()
                val directMedia = RevPosixFs.isDirectMediaBackingPath(target.targetDir)
                isDirectMediaByTarget[target] = directMedia
                directMediaGidByTarget[target] = if (target.targetGid in setOf(1023, 1078, 1079)) target.targetGid else 1023
                if (directMergeMode) {
                    stageDirs[target] = target.targetDir
                    stageInsideTarget[target] = true
                } else {
                    val insideWritable = target.targetDir.exists() && target.targetDir.isDirectory && target.targetDir.canWrite()
                    val parent = if (insideWritable) {
                        target.targetDir
                    } else {
                        target.targetDir.parentFile?.takeIf { it.exists() && it.canWrite() }
                            ?: stagingParentDir?.takeIf { it.exists() || it.mkdirs() }
                            ?: target.targetDir.parentFile
                            ?: target.targetDir
                    }
                    val stage = File(parent, ".rev_stage_${UUID.randomUUID().toString().take(8)}")
                    stage.mkdirs()
                    stageDirs[target] = stage
                    stageInsideTarget[target] = (parent == target.targetDir)
                }
                hasSymlinkInStage[target] = false
                createdStageDirs[target] = HashSet()
                entryMetaByTarget[target] = LinkedHashMap()
            }

            val totalArchiveSize = totalArchiveBytesHint.coerceAtLeast(1L)
            val baseInput: InputStream = if (!isAlreadyDecrypted && passphrase.isNotBlank()) {
                RevVaultCrypto.openDecryptingStream(rawInputStream, passphrase)
            } else {
                rawInputStream
            }
            val isEncrypted = encryptedFlag || (!isAlreadyDecrypted && passphrase.isNotBlank())

            val pendingXattrsByFile = linkedMapOf<File, Map<String, ByteArray>>()
            val pendingSelinuxByFile = linkedMapOf<File, Pair<RestoreTarget, String>>()
            var sawEndOfArchive = false
            baseInput.use { cipherOrRaw ->
                val buffered = BufferedInputStream(cipherOrRaw, IO_BUFFER_SIZE)
                openDecompressStream(buffered).use { tarStream ->
                    val headerBuf = ByteArray(RevTarWire.TAR_BLOCK)
                    val secondZeroBuf = ByteArray(RevTarWire.TAR_BLOCK)
                    var pendingLongName: String? = null
                    var pendingLongLink: String? = null
                    var pendingPax: Map<String, ByteArray>? = null

                    while (RevTarWire.readExact(tarStream, headerBuf)) {
                        if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                        if (RevTarWire.isZeroBlock(headerBuf)) {
                            if (RevTarWire.readExact(tarStream, secondZeroBuf) && RevTarWire.isZeroBlock(secondZeroBuf)) {
                                sawEndOfArchive = true
                                break
                            }
                            throw EOFException("ERR_TRUNCATED_ARCHIVE: Missing second TAR end-of-archive zero block")
                        }
                        if (!RevTarWire.verifyUstarHeaderChecksum(headerBuf)) {
                            throw IOException("ERR_CORRUPT_ARCHIVE: Invalid TAR header checksum")
                        }

                        val hdr = RevTarWire.parseUstarHeader(headerBuf)
                        val type = hdr.typeFlag

                        if (type == 'x'.code.toByte()) {
                            val paxBytes = readEntryBytes(tarStream, hdr.size)
                            skipTarPadding(tarStream, hdr.size, ioBuf)
                            pendingPax = RevTarWire.parsePaxPayloadBinary(paxBytes)
                            continue
                        }
                        if (type == 'g'.code.toByte()) {
                            skipPayloadAndPadding(tarStream, hdr.size, ioBuf)
                            continue
                        }
                        if (type == 'L'.code.toByte()) {
                            val nameBytes = readEntryBytes(tarStream, hdr.size)
                            skipTarPadding(tarStream, hdr.size, ioBuf)
                            pendingLongName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000', '\n')
                            continue
                        }
                        if (type == 'K'.code.toByte()) {
                            val linkBytes = readEntryBytes(tarStream, hdr.size)
                            skipTarPadding(tarStream, hdr.size, ioBuf)
                            pendingLongLink = String(linkBytes, Charsets.UTF_8).trimEnd('\u0000', '\n')
                            continue
                        }

                        val pax = pendingPax
                        val longName = pendingLongName
                        val longLink = pendingLongLink
                        pendingPax = null
                        pendingLongName = null
                        pendingLongLink = null

                        val sparseSpec = RevTarWire.parseSparsePax(pax)
                        val rawName = sparseSpec?.realName?.takeIf { it.isNotBlank() }
                            ?: pax?.get("path")?.let { String(it, Charsets.UTF_8) }
                            ?: longName
                            ?: hdr.name
                        val linkName = pax?.get("linkpath")?.let { String(it, Charsets.UTF_8) } ?: longLink ?: hdr.linkName
                        val entrySize = pax?.get("size")?.let { String(it, Charsets.UTF_8).toLongOrNull() } ?: hdr.size
                        val selinux = pax?.get(RevTarWire.PAX_SELINUX_KEY)?.let { String(it, Charsets.UTF_8) }
                        val entryXattrs = pax?.entries
                            ?.filter { it.key.startsWith(RevTarWire.PAX_XATTR_PREFIX) && it.key != RevTarWire.PAX_SELINUX_KEY }
                            ?.associate { it.key.removePrefix(RevTarWire.PAX_XATTR_PREFIX) to it.value }
                            .orEmpty()

                        val isSupportedType = type == '0'.code.toByte() ||
                            type == 0.toByte() ||
                            type == '5'.code.toByte() ||
                            type == '2'.code.toByte() ||
                            (sparseSpec != null)
                        if (!isSupportedType) {
                            skippedSpecial++
                            val kindDesc = when (type.toInt().toChar()) {
                                '1' -> "hardlink"
                                '3' -> "char-device"
                                '4' -> "block-device"
                                '6' -> "fifo"
                                's', 'S' -> "socket"
                                else -> "type=${type.toInt()}"
                            }
                            warn("Skipped unsupported TAR entry ($kindDesc): $rawName")
                            skipPayloadAndPadding(tarStream, entrySize, ioBuf)
                            continue
                        }

                        val safeFull = RevSecurityGuards.sanitizeArchiveEntry(rawName)
                            ?: throw SecurityException("ERR_UNSAFE_ARCHIVE: Rejected path '$rawName'")

                        val matched = matchTarget(safeFull, targetMap)
                        if (matched == null) {
                            skipPayloadAndPadding(tarStream, entrySize, ioBuf)
                            continue
                        }

                        val (target, relPath) = matched
                        val extractRoot = stageDirs.getValue(target)
                        val stageHasSym = hasSymlinkInStage[target] == true
                        val touchesReservedLib = relPath == "lib" || relPath.startsWith("lib/")
                        // relPath is already sanitized (no "..", no leading "/", no NUL). Avoid expensive
                        // per-file canonicalPath syscalls unless symlinks exist in staging or path hits `lib`.
                        val outFile = if (stageHasSym || touchesReservedLib) {
                            RevSecurityGuards.requirePathUnderTarget(extractRoot, relPath)
                        } else {
                            File(extractRoot, relPath)
                        }
                        val finalDestCheck = if (skipExisting || touchesReservedLib || type == '2'.code.toByte() || entryXattrs.isNotEmpty() || !selinux.isNullOrBlank()) {
                            RevSecurityGuards.requirePathUnderTarget(target.targetDir, relPath)
                        } else {
                            File(target.targetDir, relPath)
                        }
                        if (type != '5'.code.toByte() &&
                            (relPath in excludeRelPaths || (skipExisting && RevPosixFs.isReadableLinkOrFile(finalDestCheck)))
                        ) {
                            skippedExistingCount++
                            skipPayloadAndPadding(tarStream, entrySize, ioBuf)
                            continue
                        }
                        val targetMeta = entryMetaByTarget.getValue(target)
                        val dirSet = createdStageDirs.getValue(target)
                        val (uid, gid) = resolveUidGid(target, relPath)
                        val isDirectMedia = isDirectMediaByTarget[target] == true

                        when {
                            type == '5'.code.toByte() -> {
                                if (dirSet.add(relPath)) {
                                    outFile.mkdirs()
                                }
                                val dirMode = if (isDirectMedia) {
                                    (if (hdr.mode > 0) hdr.mode else 0b111_111_101) or 0b111_111_000
                                } else {
                                    hdr.mode
                                }
                                targetMeta[relPath] = StagedEntryMeta(
                                    kind = RevPosixFs.PosixFileKind.DIRECTORY,
                                    mode = dirMode,
                                    mtimeSec = hdr.mtime,
                                    uid = uid,
                                    gid = gid
                                )
                                nonSymlinkCountByTarget[target] = (nonSymlinkCountByTarget[target] ?: 0) + 1
                                if (entryXattrs.isNotEmpty()) pendingXattrsByFile[finalDestCheck] = entryXattrs
                                if (target.restoreSelinux && !selinux.isNullOrBlank()) {
                                    pendingSelinuxByFile[finalDestCheck] = target to selinux
                                    selinuxRecordedCountByTarget[target] = (selinuxRecordedCountByTarget[target] ?: 0) + 1
                                }
                            }
                            type == '2'.code.toByte() -> {
                                // Validate symlink against target.targetDir so intra-app absolute symlinks (e.g. Termux)
                                // are preserved; escaping symlinks are skipped with a warning rather than aborting restore.
                                if (!RevSecurityGuards.isSafeSymlinkTarget(target.targetDir, finalDestCheck, linkName)) {
                                    warn("Skipped unsafe symlink '$rawName' -> '$linkName'")
                                    continue
                                }
                                hasSymlinkInStage[target] = true
                                val parentRel = relPath.substringBeforeLast('/', "")
                                if (parentRel.isNotEmpty() && dirSet.add(parentRel)) {
                                    outFile.parentFile?.mkdirs()
                                }
                                RevPosixFs.createSymlink(linkName, outFile)
                                RevPosixFs.applyOwnershipAndMode(outFile, uid, gid, hdr.mode, true, hdr.mtime, null)
                                targetMeta[relPath] = StagedEntryMeta(
                                    kind = RevPosixFs.PosixFileKind.SYMLINK,
                                    mode = hdr.mode,
                                    mtimeSec = hdr.mtime,
                                    symlinkTarget = linkName,
                                    uid = uid,
                                    gid = gid,
                                    metadataApplied = true
                                )
                            }
                            else -> {
                                val parentRel = relPath.substringBeforeLast('/', "")
                                if (parentRel.isNotEmpty() && dirSet.add(parentRel)) {
                                    outFile.parentFile?.mkdirs()
                                }
                                if (stageHasSym && RevPosixFs.isSymlink(outFile)) outFile.delete()
                                val fileMode = if (isDirectMedia) {
                                    (if (hdr.mode > 0) hdr.mode else 0b110_110_100) or 0b110_110_000
                                } else {
                                    hdr.mode
                                }
                                if (directMergeMode) {
                                    // Direct merge-extract: write to sibling temp .<name>.root-<nanoTime> and atomic-rename
                                    val writeFile = File(outFile.parentFile ?: target.targetDir, ".${outFile.name}.root-${System.nanoTime()}")
                                    var replaceOk = false
                                    try {
                                        if (sparseSpec != null) {
                                            var remainingPayload = entrySize
                                            val extents = if (sparseSpec.formatMajor == 1 && sparseSpec.formatMinor == 0 && sparseSpec.extents.isEmpty()) {
                                                val (parsedExtents, headerConsumed) = RevTarWire.readPax10SparseHeader(tarStream)
                                                remainingPayload = (entrySize - headerConsumed).coerceAtLeast(0L)
                                                parsedExtents
                                            } else {
                                                sparseSpec.extents
                                            }
                                            RandomAccessFile(writeFile, "rw").use { raf ->
                                                raf.setLength(sparseSpec.realSize.coerceAtLeast(0L))
                                                for (ext in extents) {
                                                    if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                                                    raf.seek(ext.offset)
                                                    var left = minOf(ext.length, remainingPayload)
                                                    while (left > 0L) {
                                                        if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                                                        val want = minOf(ioBuf.size.toLong(), left).toInt()
                                                        val read = tarStream.read(ioBuf, 0, want)
                                                        if (read <= 0) {
                                                            throw EOFException("ERR_TRUNCATED_ARCHIVE: Unexpected EOF while reading sparse '$rawName' ($left bytes remaining)")
                                                        }
                                                        raf.write(ioBuf, 0, read)
                                                        left -= read
                                                        remainingPayload -= read
                                                        bytesDone += read
                                                    }
                                                }
                                                RevPosixFs.applyOwnershipAndModeFd(raf.fd, writeFile, uid, gid, fileMode)
                                            }
                                            if (remainingPayload > 0L) {
                                                RevTarWire.skipFully(tarStream, remainingPayload, ioBuf)
                                            }
                                            skipTarPadding(tarStream, entrySize, ioBuf)
                                        } else {
                                            FileOutputStream(writeFile).use { fos ->
                                                var left = entrySize
                                                while (left > 0L) {
                                                    if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                                                    val want = minOf(ioBuf.size.toLong(), left).toInt()
                                                    val read = tarStream.read(ioBuf, 0, want)
                                                    if (read <= 0) {
                                                        throw EOFException("ERR_TRUNCATED_ARCHIVE: Unexpected EOF while reading '$rawName' ($left bytes remaining)")
                                                    }
                                                    fos.write(ioBuf, 0, read)
                                                    left -= read
                                                    bytesDone += read
                                                }
                                                RevPosixFs.applyOwnershipAndModeFd(fos.fd, writeFile, uid, gid, fileMode)
                                            }
                                            skipTarPadding(tarStream, entrySize, ioBuf)
                                        }
                                        if (hdr.mtime > 0L) {
                                            runCatching { writeFile.setLastModified(hdr.mtime * 1000L) }
                                        }
                                        RevPosixFs.atomicReplaceFile(writeFile, outFile, fsyncFile = false)
                                        replaceOk = true
                                    } finally {
                                        if (!replaceOk) runCatching { writeFile.delete() }
                                    }
                                } else if (sparseSpec != null) {
                                    var remainingPayload = entrySize
                                    val extents = if (sparseSpec.formatMajor == 1 && sparseSpec.formatMinor == 0 && sparseSpec.extents.isEmpty()) {
                                        val (parsedExtents, headerConsumed) = RevTarWire.readPax10SparseHeader(tarStream)
                                        remainingPayload = (entrySize - headerConsumed).coerceAtLeast(0L)
                                        parsedExtents
                                    } else {
                                        sparseSpec.extents
                                    }
                                    RandomAccessFile(outFile, "rw").use { raf ->
                                        raf.setLength(sparseSpec.realSize.coerceAtLeast(0L))
                                        for (ext in extents) {
                                            if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                                            raf.seek(ext.offset)
                                            var left = minOf(ext.length, remainingPayload)
                                            while (left > 0L) {
                                                if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                                                val want = minOf(ioBuf.size.toLong(), left).toInt()
                                                val read = tarStream.read(ioBuf, 0, want)
                                                if (read <= 0) {
                                                    throw EOFException("ERR_TRUNCATED_ARCHIVE: Unexpected EOF while reading sparse '$rawName' ($left bytes remaining)")
                                                }
                                                raf.write(ioBuf, 0, read)
                                                left -= read
                                                remainingPayload -= read
                                                bytesDone += read
                                            }
                                        }
                                        RevPosixFs.applyOwnershipAndModeFd(raf.fd, outFile, uid, gid, fileMode)
                                    }
                                    if (remainingPayload > 0L) {
                                        RevTarWire.skipFully(tarStream, remainingPayload, ioBuf)
                                    }
                                    skipTarPadding(tarStream, entrySize, ioBuf)
                                } else {
                                    // Direct FileOutputStream using shared ioBuf (zero per-file 512 KiB BufferedOutputStream garbage!)
                                    FileOutputStream(outFile).use { fos ->
                                        var left = entrySize
                                        while (left > 0L) {
                                            if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                                            val want = minOf(ioBuf.size.toLong(), left).toInt()
                                            val read = tarStream.read(ioBuf, 0, want)
                                            if (read <= 0) {
                                                throw EOFException("ERR_TRUNCATED_ARCHIVE: Unexpected EOF while reading '$rawName' ($left bytes remaining)")
                                            }
                                            fos.write(ioBuf, 0, read)
                                            left -= read
                                            bytesDone += read
                                        }
                                        RevPosixFs.applyOwnershipAndModeFd(fos.fd, outFile, uid, gid, fileMode)
                                    }
                                    skipTarPadding(tarStream, entrySize, ioBuf)
                                }
                                if (!directMergeMode && hdr.mtime > 0L) {
                                    runCatching { outFile.setLastModified(hdr.mtime * 1000L) }
                                }
                                targetMeta[relPath] = StagedEntryMeta(
                                    kind = RevPosixFs.PosixFileKind.REGULAR,
                                    mode = fileMode,
                                    mtimeSec = hdr.mtime,
                                    uid = uid,
                                    gid = gid,
                                    metadataApplied = true
                                )
                                nonSymlinkCountByTarget[target] = (nonSymlinkCountByTarget[target] ?: 0) + 1
                                if (entryXattrs.isNotEmpty()) pendingXattrsByFile[finalDestCheck] = entryXattrs
                                if (target.restoreSelinux && !selinux.isNullOrBlank()) {
                                    pendingSelinuxByFile[finalDestCheck] = target to selinux
                                    selinuxRecordedCountByTarget[target] = (selinuxRecordedCountByTarget[target] ?: 0) + 1
                                }
                            }
                        }

                        entries++
                        if (entries % 25 == 0) {
                            val pct = ((bytesDone * 85L) / totalArchiveSize).toInt().coerceIn(5, 85)
                            onProgress(pct, relPath, bytesDone, totalArchiveSize)
                        }
                    }
                    if (sawEndOfArchive) {
                        // Drain remaining compressed frame trailer / final AEAD chunk tag before closing
                        while (tarStream.read(ioBuf) >= 0) {
                            // consume trailer
                        }
                    }
                }
            }

            if (!sawEndOfArchive) {
                throw EOFException("ERR_TRUNCATED_ARCHIVE: Archive ended before TAR end-of-archive marker")
            }

            // Verify inline SHA-256 (when requested) BEFORE touching targetDir
            preCommitVerify?.invoke()

            // In directMergeMode, every file was already extracted straight into targetDir with atomic rename
            // and inline fchown/fchmod. Only staged modes need the post-extract swap/merge pass.
            if (directMergeMode) {
                for (target in targets) {
                    val metaMap = entryMetaByTarget[target].orEmpty()
                    for ((relPath, meta) in metaMap) {
                        if (meta.kind == RevPosixFs.PosixFileKind.DIRECTORY) {
                            val dirFile = File(target.targetDir, relPath)
                            val (uid, gid) = resolveUidGid(target, relPath)
                            if (dirFile.isDirectory) {
                                RevPosixFs.applyOwnershipAndMode(dirFile, uid, gid, meta.mode, false, meta.mtimeSec, null)
                            }
                        }
                    }
                }
            } else {
                // Archive is fully authenticated and extracted to same-FS staging dirs (with fchown/fchmod already applied).
                // Now commit each staged tree into targetDir (O(top-level) swap on cleanRestore).
                for ((target, stageDir) in stageDirs) {
                    if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Restore cancelled")
                    val metaMap = entryMetaByTarget[target].orEmpty()
                    if (cleanRestore && !skipExisting) {
                        replaceTargetFromStagedTree(
                            stageDir = stageDir,
                            targetDir = target.targetDir,
                            target = target,
                            metaByRelPath = metaMap,
                            ioBuf = ioBuf,
                            onWarning = ::warn
                        )
                    } else {
                        mergeStagedTree(
                            stageDir = stageDir,
                            targetDir = target.targetDir,
                            target = target,
                            metaByRelPath = metaMap,
                            ioBuf = ioBuf,
                            skipExisting = skipExisting,
                            onWarning = ::warn
                        )
                    }
                }
            }

            for (target in targets) {
                if (RevPosixFs.isDirectMediaBackingPath(target.targetDir)) {
                    val mediaGid = if (target.targetGid in setOf(1023, 1078, 1079)) target.targetGid else 1023
                    RevPosixFs.applyOwnershipAndMode(
                        file = target.targetDir,
                        uid = 1023,
                        gid = mediaGid,
                        mode = 0b111_111_101,
                        isSymlink = false,
                        mtimeSec = 0L,
                        selinuxContext = null
                    )
                } else if (target.targetUid > 0 && target.targetGid > 0) {
                    RevPosixFs.chownTargetRootAndTopCacheDirs(
                        target.targetDir,
                        target.targetUid,
                        target.targetGid,
                        target.cacheGid
                    )
                } else {
                    RevPosixFs.alignMediaOwnershipRecursive(target.targetDir)
                }
            }

            // Swift-parity SELinux handling:
            // When we staged directly inside targetDir (and targetDir already carries a valid app_data_file
            // SELinux context with current MCS categories), the Linux kernel automatically labeled EVERY
            // extracted file & directory with the exact current app_data_file context on creation —
            // zero per-file setxattr and zero `restorecon -RF` needed!
            val currentDirCtxByTarget = targets.associateWith { target ->
                if (target.restoreSelinux) RevPosixFs.readSelinuxContext(target.targetDir) else null
            }
            val inheritedSelinuxTargets = HashSet<RestoreTarget>()
            for (target in targets) {
                if (!target.restoreSelinux) continue
                val dirCtx = currentDirCtxByTarget[target]
                if (stageInsideTarget[target] == true && dirCtx != null && dirCtx.contains(":app_data_file:")) {
                    inheritedSelinuxTargets.add(target)
                }
            }

            val inlineSelinuxOkCount = HashMap<RestoreTarget, Int>()
            for ((dstFile, pair) in pendingSelinuxByFile) {
                val (tgt, ctx) = pair
                if (tgt in inheritedSelinuxTargets) continue
                val currentDirCtx = currentDirCtxByTarget[tgt]
                if (dstFile.exists() &&
                    !RevPosixFs.isSymlink(dstFile) &&
                    RevPosixFs.isSelinuxMcsCompatible(ctx, currentDirCtx)
                ) {
                    if (RevPosixFs.trySetSelinuxContext(dstFile, ctx)) {
                        inlineSelinuxOkCount[tgt] = (inlineSelinuxOkCount[tgt] ?: 0) + 1
                    }
                }
            }

            val fallbackRestoreconDirs = mutableListOf<File>()
            var skippedRestorecon = false
            for (target in targets) {
                if (!target.restoreSelinux) continue
                if (target in inheritedSelinuxTargets) {
                    skippedRestorecon = true
                    continue
                }
                val totalNonSym = nonSymlinkCountByTarget[target] ?: 0
                val appliedOk = inlineSelinuxOkCount[target] ?: 0
                val recorded = selinuxRecordedCountByTarget[target] ?: 0
                if (totalNonSym > 0 && recorded == totalNonSym && appliedOk == totalNonSym) {
                    skippedRestorecon = true
                } else {
                    fallbackRestoreconDirs.add(target.targetDir)
                }
            }
            if (fallbackRestoreconDirs.isNotEmpty()) {
                RevPosixFs.restoreconBatch(fallbackRestoreconDirs)
            }

            for ((dstFile, xattrs) in pendingXattrsByFile) {
                if (dstFile.exists() && !RevPosixFs.isSymlink(dstFile)) {
                    RevPosixFs.applyXattrs(dstFile, xattrs)
                }
            }

            onProgress(100, archiveNameHint, bytesDone, totalArchiveSize)
            return ArchiveStats(
                entriesProcessed = entries,
                bytesProcessed = bytesDone,
                encrypted = isEncrypted,
                skippedSpecial = skippedSpecial,
                warnings = warnings,
                skippedExisting = skippedExistingCount,
                skippedRestoreconViaXattr = skippedRestorecon && fallbackRestoreconDirs.isEmpty()
            )
        } finally {
            if (!directMergeMode) {
                for (stageDir in stageDirs.values) {
                    runCatching { RevPosixFs.deleteRecursivelyNoFollow(stageDir) }
                }
            }
        }
    }

    /**
     * Streams through [archiveFile] verifying optional SHA-256, AEAD authentication tags,
     * decompression checksums, TAR header checksums, PAX payload sizes, and TAR end-of-archive
     * markers without writing any file to disk.
     */
    fun verifyArchive(
        archiveFile: File,
        passphrase: String = "",
        expectedSha256: String? = null
    ): ArchiveStats {
        require(archiveFile.exists()) { "ERR_NOT_FOUND: Archive not found at ${archiveFile.absolutePath}" }
        val isEncrypted = RevVaultCrypto.isEncryptedContainer(archiveFile)
        if (isEncrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }
        var entries = 0
        var bytesDone = 0L
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        val shaDigest = MessageDigest.getInstance("SHA-256")
        var sawEndOfArchive = false

        DigestInputStream(BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE), shaDigest).use { digestIn ->
            val nonClosingDigest = NonClosingInputStream(digestIn)
            val baseInput: InputStream = if (isEncrypted) {
                RevVaultCrypto.openDecryptingStream(nonClosingDigest, passphrase)
            } else {
                nonClosingDigest
            }
            baseInput.use { cipherOrRaw ->
                val buffered = BufferedInputStream(cipherOrRaw, IO_BUFFER_SIZE)
                openDecompressStream(buffered).use { tarStream ->
                    val headerBuf = ByteArray(RevTarWire.TAR_BLOCK)
                    val secondZeroBuf = ByteArray(RevTarWire.TAR_BLOCK)
                    var pendingPax: Map<String, ByteArray>? = null
                    while (RevTarWire.readExact(tarStream, headerBuf)) {
                        if (RevTarWire.isZeroBlock(headerBuf)) {
                            if (RevTarWire.readExact(tarStream, secondZeroBuf) && RevTarWire.isZeroBlock(secondZeroBuf)) {
                                sawEndOfArchive = true
                                break
                            }
                            throw EOFException("ERR_TRUNCATED_ARCHIVE: Missing second TAR end-of-archive zero block")
                        }
                        if (!RevTarWire.verifyUstarHeaderChecksum(headerBuf)) {
                            throw IOException("ERR_CORRUPT_ARCHIVE: Invalid TAR header checksum")
                        }
                        val hdr = RevTarWire.parseUstarHeader(headerBuf)
                        val type = hdr.typeFlag
                        if (type == 'x'.code.toByte()) {
                            val paxBytes = readEntryBytes(tarStream, hdr.size)
                            skipTarPadding(tarStream, hdr.size, ioBuf)
                            pendingPax = RevTarWire.parsePaxPayloadBinary(paxBytes)
                            continue
                        }
                        if (type == 'g'.code.toByte() || type == 'L'.code.toByte() || type == 'K'.code.toByte()) {
                            skipPayloadAndPadding(tarStream, hdr.size, ioBuf)
                            continue
                        }
                        val pax = pendingPax
                        pendingPax = null
                        val entrySize = pax?.get("size")?.let { String(it, Charsets.UTF_8).toLongOrNull() } ?: hdr.size
                        entries++
                        bytesDone += entrySize
                        skipPayloadAndPadding(tarStream, entrySize, ioBuf)
                    }
                    // Drain any remaining compressed/decompressed trailing data (triggers final zstd checksum / AEAD final tag)
                    while (tarStream.read(ioBuf) >= 0) {
                        // consume until EOF
                    }
                }
            }
            // Drain any trailing raw bytes (e.g. skippable index frames) so SHA-256 covers the entire file
            while (digestIn.read(ioBuf) >= 0) {
                // consume remaining bytes for digest
            }
        }
        if (!sawEndOfArchive) {
            throw EOFException("ERR_TRUNCATED_ARCHIVE: Archive ended before TAR end-of-archive marker")
        }
        val actualSha = shaDigest.digest().joinToString("") { "%02x".format(it) }
        if (!expectedSha256.isNullOrBlank() && !actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
            throw SecurityException("ERR_CHECKSUM_MISMATCH: Archive SHA-256 mismatch (expected $expectedSha256, got $actualSha)")
        }
        return ArchiveStats(
            entriesProcessed = entries,
            bytesProcessed = bytesDone,
            encrypted = isEncrypted,
            archiveSha256 = actualSha
        )
    }

    private fun writeTarEntryWithSparse(
        out: OutputStream,
        entryName: String,
        stat: RevPosixFs.PosixStat,
        sourceFile: File?,
        sparseExtents: List<LongRange>?,
        ioBuffer: ByteArray,
        isCancelled: () -> Boolean,
        onBytesWritten: (Long) -> Unit
    ) {
        if (sparseExtents == null || sourceFile == null || !stat.isRegularFile || stat.size <= 0L) {
            RevTarWire.writeTarEntry(out, entryName, stat, sourceFile, ioBuffer, isCancelled, onBytesWritten)
            return
        }
        val packedDataBytes = sparseExtents.sumOf { (it.last - it.first + 1L).coerceAtLeast(0L) }
        val holeSavings = (stat.size - packedDataBytes).coerceAtLeast(0L)
        val useGnuSparsePax = holeSavings >= 32L * 1024L && sparseExtents.size <= 512

        val paxRecords = linkedMapOf<String, ByteArray>()
        if (entryName.toByteArray(Charsets.UTF_8).size > 99) paxRecords["path"] = entryName.toByteArray(Charsets.UTF_8)
        val wireSize = if (useGnuSparsePax) packedDataBytes else stat.size
        if (wireSize > 8_589_934_591L) paxRecords["size"] = wireSize.toString().toByteArray(Charsets.UTF_8)
        if (useGnuSparsePax) {
            paxRecords[RevTarWire.PAX_GNU_SPARSE_MAJOR] = "0".toByteArray(Charsets.UTF_8)
            paxRecords[RevTarWire.PAX_GNU_SPARSE_MINOR] = "1".toByteArray(Charsets.UTF_8)
            paxRecords[RevTarWire.PAX_GNU_SPARSE_NAME] = entryName.toByteArray(Charsets.UTF_8)
            paxRecords[RevTarWire.PAX_GNU_SPARSE_REALSIZE] = stat.size.toString().toByteArray(Charsets.UTF_8)
            paxRecords[RevTarWire.PAX_GNU_SPARSE_SIZE] = stat.size.toString().toByteArray(Charsets.UTF_8)
            paxRecords[RevTarWire.PAX_GNU_SPARSE_MAP] = RevTarWire.encodeSparseMap(sparseExtents).toByteArray(Charsets.UTF_8)
        }
        if (!stat.selinuxContext.isNullOrBlank()) paxRecords[RevTarWire.PAX_SELINUX_KEY] = stat.selinuxContext.toByteArray(Charsets.UTF_8)
        for ((xName, xVal) in stat.xattrs) {
            if (xName.isNotBlank() && xName != "security.selinux") {
                paxRecords["${RevTarWire.PAX_XATTR_PREFIX}$xName"] = xVal
            }
        }
        if (paxRecords.isNotEmpty()) {
            val paxPayload = RevTarWire.buildPaxPayloadBinary(paxRecords)
            val paxName = "PaxHeaders.0/${entryName.takeLast(60)}"
            out.write(RevTarWire.buildUstarHeader(paxName, 0b110100100, 0, 0, paxPayload.size.toLong(), stat.mtimeSec, 'x'.code.toByte(), ""))
            out.write(paxPayload)
            val rem = (paxPayload.size.toLong() % RevTarWire.TAR_BLOCK).toInt()
            if (rem != 0) out.write(ByteArray(RevTarWire.TAR_BLOCK - rem))
        }
        out.write(
            RevTarWire.buildUstarHeader(
                name = entryName.take(99),
                mode = stat.mode,
                uid = stat.uid,
                gid = stat.gid,
                size = wireSize,
                mtimeSec = stat.mtimeSec,
                typeFlag = '0'.code.toByte(),
                linkName = ""
            )
        )
        RandomAccessFile(sourceFile, "r").use { raf ->
            var cursor = 0L
            for (ext in sparseExtents) {
                if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                if (!useGnuSparsePax && ext.first > cursor) {
                    writeZeroSpan(out, ext.first - cursor, onBytesWritten)
                    cursor = ext.first
                }
                val len = (ext.last - ext.first + 1L).coerceAtMost(stat.size - ext.first)
                if (len > 0L) {
                    raf.seek(ext.first)
                    var left = len
                    while (left > 0L) {
                        if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
                        val want = minOf(ioBuffer.size.toLong(), left).toInt()
                        val read = raf.read(ioBuffer, 0, want)
                        if (read <= 0) break
                        out.write(ioBuffer, 0, read)
                        left -= read
                        cursor = ext.first + (len - left)
                        onBytesWritten(read.toLong())
                    }
                }
            }
            if (!useGnuSparsePax && cursor < stat.size) {
                writeZeroSpan(out, stat.size - cursor, onBytesWritten)
            }
        }
        val rem = (wireSize % RevTarWire.TAR_BLOCK).toInt()
        if (rem != 0) out.write(ByteArray(RevTarWire.TAR_BLOCK - rem))
    }

    private fun writeZeroSpan(out: OutputStream, count: Long, onBytesWritten: (Long) -> Unit) {
        var left = count
        while (left > 0L) {
            val chunk = minOf(left, ZERO_BUF.size.toLong()).toInt()
            out.write(ZERO_BUF, 0, chunk)
            left -= chunk
            onBytesWritten(chunk.toLong())
        }
    }

    private fun writeSkippableIndexFrame(out: OutputStream, entries: List<IndexedEntry>) {
        val payloadOut = ByteArrayOutputStream()
        val dos = DataOutputStream(payloadOut)
        dos.writeInt(entries.size)
        for (e in entries) {
            val pathBytes = e.path.toByteArray(Charsets.UTF_8)
            dos.writeInt(pathBytes.size)
            dos.write(pathBytes)
            dos.writeLong(e.frameRawStart)
            dos.writeLong(e.offsetInFrame)
            dos.writeLong(e.fileSize)
        }
        dos.flush()
        val payloadBytes = payloadOut.toByteArray()
        val framePayloadLen = payloadBytes.size + 12
        val totalFrameLen = 8 + framePayloadLen
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(ZSTD_SKIPPABLE_MAGIC)
            .putInt(framePayloadLen)
            .array()
        val footer = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(totalFrameLen)
            .put(INDEX_FOOTER_MAGIC)
            .array()
        out.write(header)
        out.write(payloadBytes)
        out.write(footer)
    }

    private fun parseIndexPayload(payload: ByteArray): Map<String, IndexedEntry>? = runCatching {
        val dis = DataInputStream(ByteArrayInputStream(payload))
        val count = dis.readInt()
        if (count < 0 || count > 2_000_000) return@runCatching null
        val map = HashMap<String, IndexedEntry>(count)
        repeat(count) {
            val pLen = dis.readInt()
            if (pLen <= 0 || pLen > 8192) return@runCatching null
            val pBytes = ByteArray(pLen)
            dis.readFully(pBytes)
            val frameStart = dis.readLong()
            val offsetInFrame = dis.readLong()
            val size = dis.readLong()
            val path = String(pBytes, Charsets.UTF_8)
            map[path] = IndexedEntry(path, frameStart, offsetInFrame, size)
        }
        map
    }.getOrNull()

    private fun readIntLE(raf: RandomAccessFile): Int {
        val b = ByteArray(4)
        raf.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun walkAndStream(
        dir: File,
        relBase: String,
        prefix: String,
        src: TreeSource,
        isCancelled: () -> Boolean,
        onEntry: (String, RevPosixFs.PosixStat, File?) -> Unit,
        onSpecialSkipped: (String, RevPosixFs.PosixFileKind) -> Unit
    ) {
        val children = dir.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            if (isCancelled()) throw InterruptedException("ERR_CANCELLED: Backup cancelled")
            if (relBase.isEmpty()) {
                if (src.isAppData && (child.name == "code_cache" || child.name == "lib")) {
                    continue
                }
                if (src.excludeCache && child.name in DEFAULT_CACHE_DIR_NAMES) {
                    continue
                }
            }
            val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
            if (src.isAppData && relPath.startsWith("shared_prefs/com.google.android.gms.")) {
                continue
            }
            if (src.excludeGlobs.any { RevSecurityGuards.matchesGlob(relPath, it) }) {
                continue
            }
            // For app data (CE/DE), kernel SELinux inheritance handles labels on restore, so fastStat()
            // avoids 3 xattr syscalls + ErrnoException + PAX header doubling per file (Swift Backup parity).
            val st = if (src.isAppData) {
                RevPosixFs.fastStat(child)
            } else {
                RevPosixFs.stat(child, includeSelinux = true, includeXattrs = true)
            }
            val entryPath = if (prefix.isEmpty()) relPath else "$prefix/$relPath"

            if (st.isSpecial) {
                onSpecialSkipped(entryPath, st.kind)
                continue
            }

            if (st.kind == RevPosixFs.PosixFileKind.DIRECTORY) {
                val hasExactMatchOrDescendant = src.exactPaths.isEmpty() ||
                    src.exactPaths.any { it == relPath || it.startsWith("$relPath/") }
                if (!hasExactMatchOrDescendant) {
                    continue
                }
                val includeDir = if (src.exactPaths.isNotEmpty()) {
                    relPath in src.exactPaths || src.exactPaths.any { it.startsWith("$relPath/") }
                } else {
                    src.includeGlobs.isEmpty() ||
                        src.includeGlobs.any { pat ->
                            RevSecurityGuards.matchesGlob(relPath, pat) ||
                                pat.startsWith("$relPath/") ||
                                pat.startsWith("**")
                        }
                }
                if (includeDir) {
                    onEntry(entryPath, st, null)
                }
                walkAndStream(child, relPath, prefix, src, isCancelled, onEntry, onSpecialSkipped)
            } else {
                if (src.exactPaths.isNotEmpty() && relPath !in src.exactPaths) {
                    continue
                }
                if (src.includeGlobs.isNotEmpty() &&
                    src.includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }
                ) {
                    continue
                }
                if (st.kind == RevPosixFs.PosixFileKind.REGULAR && !child.exists()) {
                    continue
                }
                onEntry(entryPath, st, if (st.kind == RevPosixFs.PosixFileKind.REGULAR) child else null)
            }
        }
    }

    private data class StagedEntryMeta(
        val kind: RevPosixFs.PosixFileKind,
        val mode: Int,
        val mtimeSec: Long,
        val symlinkTarget: String? = null,
        val uid: Int = -1,
        val gid: Int = -1,
        val metadataApplied: Boolean = false
    )

    /**
     * Applies directory ownership, mode, and mtime deepest-first inside [stageDir] for any directories
     * extracted in [metaByRelPath] (plus any implicitly created parent directories not explicitly listed
     * as TAR dir entries), so a subsequent O(top-level) `renameTo` commit requires ZERO per-file walks!
     */
    private fun applyStagedDirectoryMetadata(
        stageDir: File,
        target: RestoreTarget,
        metaByRelPath: Map<String, StagedEntryMeta>
    ) {
        val isDirectMedia = RevPosixFs.isDirectMediaBackingPath(target.targetDir)
        val directMediaGid = if (target.targetGid in setOf(1023, 1078, 1079)) target.targetGid else 1023
        val dirsByDepth = ArrayList<Pair<String, File>>()
        fun collectDirs(dir: File, relBase: String) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val rel = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                val meta = metaByRelPath[rel]
                val isDir = when {
                    meta != null -> meta.kind == RevPosixFs.PosixFileKind.DIRECTORY
                    else -> !RevPosixFs.isSymlink(child) && child.isDirectory
                }
                if (isDir) {
                    collectDirs(child, rel)
                    dirsByDepth.add(rel to child)
                }
            }
        }
        collectDirs(stageDir, "")
        // Post-order traversal naturally places deepest subdirectories before parents so mtimes stay intact.
        for ((rel, dirFile) in dirsByDepth) {
            val meta = metaByRelPath[rel]
            val isCache = rel.startsWith("cache/") || rel == "cache" ||
                rel.startsWith("code_cache/") || rel == "code_cache"
            val uid = meta?.uid?.takeIf { it > 0 } ?: when {
                isDirectMedia -> 1023
                target.targetUid > 0 -> target.targetUid
                else -> -1
            }
            val gid = meta?.gid?.takeIf { it > 0 } ?: when {
                isDirectMedia -> directMediaGid
                target.targetGid <= 0 -> -1
                isCache && target.cacheGid > 0 -> target.cacheGid
                else -> target.targetGid
            }
            val mode = meta?.mode ?: if (isDirectMedia) 0b111_111_101 else 0
            val mtime = meta?.mtimeSec ?: 0L
            RevPosixFs.applyOwnershipAndMode(dirFile, uid, gid, mode, false, mtime, null)
        }
    }

    /**
     * Clean-restore swap after a verified staging extraction:
     * 1. Applies directory ownership/modes/mtimes inside [stageDir] deepest-first (files already had
     *    fchown/fchmod/mtime applied during extraction).
     * 2. Moves existing target children aside into a sibling backup folder on the same filesystem.
     * 3. Moves staged top-level entries directly into [targetDir] in **O(top-level entries)** via atomic
     *    `renameTo` (zero per-file tree walk!), falling back to [mergeStagedTree] only if a rename fails.
     * 4. Deletes the old backup only after commit succeeds; rolls back on error.
     */
    private fun replaceTargetFromStagedTree(
        stageDir: File,
        targetDir: File,
        target: RestoreTarget,
        metaByRelPath: Map<String, StagedEntryMeta>,
        ioBuf: ByteArray,
        onWarning: (String) -> Unit
    ) {
        applyStagedDirectoryMetadata(stageDir, target, metaByRelPath)

        // Never delete installd's `/data/user/<uId>/<pkg>/lib` native JNI symlink or our own stageDir!
        val preservedTopLevel = buildSet {
            if (RevPosixFs.isPrivateAppDataRoot(targetDir)) add("lib")
            if (stageDir.parentFile == targetDir) add(stageDir.name)
        }
        val backupParent = targetDir.parentFile?.takeIf { it.exists() && it.canWrite() }
            ?: targetDir.takeIf { it.exists() && it.canWrite() }
            ?: stageDir.parentFile
        val prevBackupDir = backupParent?.let { File(it, ".rev_prev_${UUID.randomUUID().toString().take(8)}") }
        val skipDuringWipe = buildSet {
            addAll(preservedTopLevel)
            if (prevBackupDir != null && prevBackupDir.parentFile == targetDir) add(prevBackupDir.name)
        }
        val movedOldChildren = mutableListOf<Pair<File, File>>()
        if (prevBackupDir != null && prevBackupDir.mkdirs()) {
            targetDir.listFiles()?.forEach { oldChild ->
                if (oldChild.name in skipDuringWipe) return@forEach
                val saved = File(prevBackupDir, oldChild.name)
                if (oldChild.renameTo(saved)) {
                    movedOldChildren.add(saved to oldChild)
                } else {
                    RevPosixFs.deleteRecursivelyNoFollow(oldChild)
                }
            }
        } else {
            RevPosixFs.wipeDirectoryContents(targetDir, preserveTopLevelNames = skipDuringWipe)
        }
        try {
            // Fast O(top-level) atomic rename of entire subtrees from stageDir -> targetDir
            var needsFallbackMerge = false
            val stagedTop = stageDir.listFiles().orEmpty()
            for (child in stagedTop) {
                val dst = File(targetDir, child.name)
                if (child.name in preservedTopLevel || dst.exists() || RevPosixFs.isSymlink(dst)) {
                    needsFallbackMerge = true
                    continue
                }
                if (!child.renameTo(dst)) {
                    needsFallbackMerge = true
                }
            }
            if (needsFallbackMerge) {
                mergeStagedTree(
                    stageDir = stageDir,
                    targetDir = targetDir,
                    target = target,
                    metaByRelPath = metaByRelPath,
                    ioBuf = ioBuf,
                    skipExisting = false,
                    onWarning = onWarning
                )
            }
            prevBackupDir?.let { runCatching { RevPosixFs.deleteRecursivelyNoFollow(it) } }
        } catch (t: Throwable) {
            if (prevBackupDir != null && prevBackupDir.exists()) {
                runCatching {
                    RevPosixFs.wipeDirectoryContents(targetDir, preserveTopLevelNames = skipDuringWipe)
                    for ((saved, orig) in movedOldChildren) {
                        saved.renameTo(orig)
                    }
                    RevPosixFs.deleteRecursivelyNoFollow(prevBackupDir)
                }
            }
            throw t
        }
    }

    private fun mergeStagedTree(
        stageDir: File,
        targetDir: File,
        target: RestoreTarget,
        metaByRelPath: Map<String, StagedEntryMeta> = emptyMap(),
        ioBuf: ByteArray,
        skipExisting: Boolean = false,
        onWarning: (String) -> Unit = {}
    ) {
        val isDirectMedia = RevPosixFs.isDirectMediaBackingPath(targetDir)
        val directMediaGid = if (target.targetGid in setOf(1023, 1078, 1079)) target.targetGid else 1023
        val deferredDirs = ArrayList<Triple<File, StagedEntryMeta?, Pair<Int, Int>>>()
        fun copyRecursive(srcDir: File, relBase: String) {
            val children = srcDir.listFiles() ?: return
            for (child in children) {
                val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                val dst = if (relPath == "lib" || relPath.startsWith("lib/")) {
                    RevSecurityGuards.requirePathUnderTarget(targetDir, relPath)
                } else {
                    File(targetDir, relPath)
                }
                val meta = metaByRelPath[relPath]
                val fallbackStat = if (meta == null) RevPosixFs.fastStat(child) else null
                val kind = meta?.kind ?: fallbackStat!!.kind
                val rawMode = meta?.mode?.takeIf { it > 0 } ?: (fallbackStat?.mode ?: 0)
                val effectiveMtime = meta?.mtimeSec?.takeIf { it > 0L } ?: (fallbackStat?.mtimeSec ?: 0L)
                val isCache = relPath.startsWith("cache/") || relPath == "cache" ||
                    relPath.startsWith("code_cache/") || relPath == "code_cache"
                val uid = meta?.uid?.takeIf { it > 0 } ?: when {
                    isDirectMedia -> 1023
                    target.targetUid > 0 -> target.targetUid
                    else -> -1
                }
                val gid = meta?.gid?.takeIf { it > 0 } ?: when {
                    isDirectMedia -> directMediaGid
                    target.targetGid <= 0 -> -1
                    isCache && target.cacheGid > 0 -> target.cacheGid
                    else -> target.targetGid
                }
                when (kind) {
                    RevPosixFs.PosixFileKind.DIRECTORY -> {
                        val dirMode = if (isDirectMedia) {
                            (if (rawMode > 0) rawMode else 0b111_111_101) or 0b111_111_000
                        } else {
                            rawMode
                        }
                        if (RevPosixFs.isSymlink(dst) || (dst.exists() && !dst.isDirectory)) {
                            if (skipExisting) continue
                            RevPosixFs.deleteRecursivelyNoFollow(dst)
                        }
                        if (!dst.exists()) {
                            dst.mkdirs()
                        }
                        copyRecursive(child, relPath)
                        deferredDirs.add(
                            Triple(
                                dst,
                                StagedEntryMeta(RevPosixFs.PosixFileKind.DIRECTORY, dirMode, effectiveMtime),
                                uid to gid
                            )
                        )
                    }
                    RevPosixFs.PosixFileKind.SYMLINK -> {
                        if (skipExisting && RevPosixFs.isReadableLinkOrFile(dst)) continue
                        val linkTarget = meta?.symlinkTarget ?: RevPosixFs.stat(child).symlinkTarget.orEmpty()
                        if (!RevSecurityGuards.isSafeSymlinkTarget(targetDir, dst, linkTarget)) {
                            onWarning("Skipped unsafe symlink during merge '$relPath' -> '$linkTarget'")
                            continue
                        }
                        RevPosixFs.deleteRecursivelyNoFollow(dst)
                        val renamed = child.renameTo(dst)
                        if (!renamed) {
                            RevPosixFs.createSymlink(linkTarget, dst)
                        }
                        if (!renamed || meta?.metadataApplied != true) {
                            RevPosixFs.applyOwnershipAndMode(dst, uid, gid, rawMode, true, effectiveMtime, null)
                        }
                    }
                    RevPosixFs.PosixFileKind.REGULAR -> {
                        val fileMode = if (isDirectMedia) {
                            (if (rawMode > 0) rawMode else 0b110_110_100) or 0b110_110_000
                        } else {
                            rawMode
                        }
                        if (skipExisting && RevPosixFs.isReadableLinkOrFile(dst)) continue
                        if (dst.parentFile?.exists() != true) dst.parentFile?.mkdirs()
                        if (RevPosixFs.isSymlink(dst) || dst.isDirectory) {
                            RevPosixFs.deleteRecursivelyNoFollow(dst)
                        }
                        val renamed = child.renameTo(dst)
                        if (!renamed) {
                            RevPosixFs.atomicReplaceFile(child, dst, fsyncFile = false)
                        }
                        // If atomic rename succeeded and fchown/fchmod/mtime were already applied during extraction, skip redundant syscalls!
                        if (!renamed || meta?.metadataApplied != true) {
                            RevPosixFs.applyOwnershipAndMode(dst, uid, gid, fileMode, false, effectiveMtime, null)
                        }
                    }
                    else -> Unit
                }
            }
        }
        copyRecursive(stageDir, "")
        for ((dirFile, dirMeta, ownerPair) in deferredDirs) {
            val mode = dirMeta?.mode ?: 0
            val mtime = dirMeta?.mtimeSec ?: 0L
            RevPosixFs.applyOwnershipAndMode(dirFile, ownerPair.first, ownerPair.second, mode, false, mtime, null)
        }
    }

    private fun openDecompressStream(buffered: BufferedInputStream): InputStream {
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        val b2 = buffered.read()
        val b3 = buffered.read()
        buffered.reset()
        return when {
            b0 == 0x28 && b1 == 0xB5 && b2 == 0x2F && b3 == 0xFD ->
                ZstdInputStream(buffered).apply { setContinuous(true) }
            b0 == 0x1F && b1 == 0x8B -> GZIPInputStream(buffered, IO_BUFFER_SIZE)
            b0 == 0x04 && b1 == 0x22 && b2 == 0x4D && b3 == 0x18 -> RevLz4Frame.Lz4FrameInputStream(buffered)
            else -> buffered
        }
    }

    private fun matchTarget(
        safeFull: String,
        targetMap: Map<String, RestoreTarget>
    ): Pair<RestoreTarget, String>? {
        val exact = targetMap[""]
        if (exact != null && targetMap.size == 1) {
            return exact to safeFull
        }
        for ((prefix, target) in targetMap) {
            if (prefix.isEmpty()) continue
            if (safeFull == prefix) return null
            if (safeFull.startsWith("$prefix/")) {
                val rel = safeFull.removePrefix("$prefix/")
                if (rel.isNotEmpty()) return target to rel
            }
        }
        return exact?.let { it to safeFull }
    }

    private fun readEntryBytes(input: InputStream, size: Long): ByteArray {
        if (size <= 0L || size > 4 * 1024 * 1024L) return ByteArray(0)
        val out = ByteArray(size.toInt())
        if (!RevTarWire.readExact(input, out, out.size)) {
            throw EOFException("ERR_TRUNCATED_ARCHIVE: Truncated TAR metadata entry ($size bytes)")
        }
        return out
    }

    private fun skipTarPadding(input: InputStream, dataSize: Long, scratch: ByteArray) {
        val rem = (dataSize % RevTarWire.TAR_BLOCK).toInt()
        if (rem != 0) {
            RevTarWire.skipFully(input, (RevTarWire.TAR_BLOCK - rem).toLong(), scratch)
        }
    }

    private fun skipPayloadAndPadding(input: InputStream, dataSize: Long, scratch: ByteArray) {
        if (dataSize > 0L) {
            RevTarWire.skipFully(input, dataSize, scratch)
            skipTarPadding(input, dataSize, scratch)
        }
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }

    private class DigestOutputStream(
        out: OutputStream,
        private val digest: MessageDigest
    ) : FilterOutputStream(out) {
        override fun write(b: Int) {
            out.write(b)
            digest.update(b.toByte())
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            digest.update(b, off, len)
        }
    }

    private class NonClosingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
        }

        override fun close() {
            out.flush()
        }
    }

    private class NonClosingInputStream(private val delegate: InputStream) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun available(): Int = delegate.available()
        override fun close() {
            // Intentionally keep delegate open so trailing bytes can be hashed by caller
        }
    }

    /**
     * Writes an RFC 8878 valid Zstd frame containing uncompressed Raw_Block blocks (<= 128 KiB each),
     * skipping CPU compression completely for incompressible files while remaining 100% readable
     * by any Zstd decoder.
     */
    private class ZstdRawFrameOutputStream(
        private val out: OutputStream,
        private val blockBuf: ByteArray = ByteArray(128 * 1024)
    ) : OutputStream() {
        private var bufPos = 0
        private var headerWritten = false
        private var closed = false

        private fun writeFrameHeaderIfNeeded() {
            if (!headerWritten) {
                headerWritten = true
                // Magic: 0xFD2FB528 LE, FHD: 0x00, Window_Descriptor: 0x40 (256 KiB)
                out.write(byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x00, 0x40))
            }
        }

        private fun emitBlock(isLast: Boolean) {
            writeFrameHeaderIfNeeded()
            val headerVal = (bufPos shl 3) or (if (isLast) 1 else 0)
            out.write(
                byteArrayOf(
                    (headerVal and 0xFF).toByte(),
                    ((headerVal ushr 8) and 0xFF).toByte(),
                    ((headerVal ushr 16) and 0xFF).toByte()
                )
            )
            if (bufPos > 0) {
                out.write(blockBuf, 0, bufPos)
                bufPos = 0
            }
        }

        override fun write(b: Int) {
            if (closed) throw IllegalStateException("Stream closed")
            if (bufPos == blockBuf.size) emitBlock(isLast = false)
            blockBuf[bufPos++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IllegalStateException("Stream closed")
            var pos = off
            var left = len
            while (left > 0) {
                if (bufPos == blockBuf.size) emitBlock(isLast = false)
                val take = minOf(blockBuf.size - bufPos, left)
                System.arraycopy(b, pos, blockBuf, bufPos, take)
                bufPos += take
                pos += take
                left -= take
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            emitBlock(isLast = true)
            out.flush()
        }
    }
}
