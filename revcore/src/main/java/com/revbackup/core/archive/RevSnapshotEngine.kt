package com.revbackup.core.archive

import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Native Kotlin restic-style deduplicated snapshot engine (zero Android framework dependency).
 *
 * Layout inside [repoDir]:
 *   chunks/<aa>/<sha256>.chunk      (or .rvb2 when encrypted)
 *   snapshots/<snapshotId>.revsnap  (structured UTF-8 manifest: header + entries + chunk hashes)
 *
 * Guarantees:
 * - Content-addressed 256 KiB chunk deduplication across snapshots.
 * - Optional chunked AEAD encryption with zero plaintext chunk temp files.
 * - Skips sockets/FIFOs/devices cleanly with warnings; enforces traversal & symlink guards.
 * - Supports dry-run planning without writing any files.
 * - Garbage-collecting [pruneSnapshots] removes old snapshots (respecting pinned snapshots)
 *   and reclaims all unreferenced chunks.
 */
object RevSnapshotEngine {
    private const val CHUNK_SIZE = 256 * 1024
    private const val SNAPSHOT_EXT = ".revsnap"
    private val DEFAULT_CACHE_DIRS = setOf("cache", "code_cache")

    data class SnapshotResult(
        val snapshotId: String,
        val filesProcessed: Int,
        val totalBytes: Long,
        val newChunksWritten: Int,
        val reusedChunks: Int,
        val skippedSpecial: Int,
        val dryRun: Boolean,
        val warnings: List<String> = emptyList()
    )

    data class PruneResult(
        val deletedSnapshots: Int,
        val keptSnapshots: Int,
        val deletedChunks: Int,
        val reclaimedBytes: Long
    )

    data class RetentionPolicy(
        val keepLast: Int = 5,
        val respectPinned: Boolean = true
    )

    private data class SnapshotEntry(
        val kind: String, // dir | symlink | file
        val path: String,
        val mode: Int,
        val mtime: Long,
        val size: Long = 0L,
        val symlinkTarget: String = "",
        val chunks: List<String> = emptyList()
    )

    private data class ParsedSnapshot(
        val snapshotId: String,
        val createdEpochMs: Long,
        val encrypted: Boolean,
        val pinned: Boolean,
        val entries: List<SnapshotEntry>
    )

    fun createSnapshot(
        sourceDir: File,
        repoDir: File,
        passphrase: String = "",
        excludeCache: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        dryRun: Boolean = false,
        pinned: Boolean = false,
        note: String = "",
        isAppData: Boolean = false,
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): SnapshotResult {
        require(sourceDir.exists() && sourceDir.isDirectory) {
            "ERR_NOT_FOUND: Source directory not found: ${sourceDir.absolutePath}"
        }
        val encrypted = passphrase.isNotBlank()
        val chunksRoot = File(repoDir, "chunks")
        val snapshotsRoot = File(repoDir, "snapshots")
        if (!dryRun) {
            chunksRoot.mkdirs()
            snapshotsRoot.mkdirs()
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val snapshotId = "snap_${stamp}_${UUID.randomUUID().toString().take(6)}"

        val entries = mutableListOf<SnapshotEntry>()
        val warnings = mutableListOf<String>()
        var filesProcessed = 0
        var totalBytes = 0L
        var newChunks = 0
        var reusedChunks = 0
        var skippedSpecial = 0
        val seenNewChunkIds = mutableSetOf<String>()
        val buf = ByteArray(CHUNK_SIZE)

        fun walk(dir: File, relBase: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (relBase.isEmpty()) {
                    if (isAppData && (child.name == "code_cache" || child.name == "lib")) continue
                    if (excludeCache && child.name in DEFAULT_CACHE_DIRS) continue
                }
                val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                if (isAppData && relPath.startsWith("shared_prefs/com.google.android.gms.")) continue
                if (excludeGlobs.any { RevSecurityGuards.matchesGlob(relPath, it) }) continue

                val st = RevPosixFs.stat(child)
                if (st.isSpecial) {
                    skippedSpecial++
                    warnings.add("Skipped special file (${st.kind}): $relPath")
                    continue
                }

                when (st.kind) {
                    RevPosixFs.PosixFileKind.DIRECTORY -> {
                        val includeDir = includeGlobs.isEmpty() ||
                            includeGlobs.any { pat ->
                                RevSecurityGuards.matchesGlob(relPath, pat) || pat.startsWith("$relPath/") || pat.startsWith("**")
                            }
                        if (includeDir) {
                            entries.add(SnapshotEntry("dir", relPath, st.mode, st.mtimeSec))
                        }
                        walk(child, relPath)
                    }
                    RevPosixFs.PosixFileKind.SYMLINK -> {
                        if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) {
                            continue
                        }
                        entries.add(
                            SnapshotEntry(
                                kind = "symlink",
                                path = relPath,
                                mode = st.mode,
                                mtime = st.mtimeSec,
                                symlinkTarget = st.symlinkTarget.orEmpty()
                            )
                        )
                        filesProcessed++
                    }
                    RevPosixFs.PosixFileKind.REGULAR -> {
                        if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) {
                            continue
                        }
                        val fileChunks = mutableListOf<String>()
                        BufferedInputStream(FileInputStream(child), CHUNK_SIZE).use { inp ->
                            while (true) {
                                val read = readFullChunk(inp, buf)
                                if (read <= 0) break
                                totalBytes += read
                                val chunkBytes = if (read == buf.size) buf else buf.copyOf(read)
                                val chunkHash = sha256Hex(chunkBytes)
                                fileChunks.add(chunkHash)
                                val chunkFile = chunkFileFor(chunksRoot, chunkHash, encrypted)
                                if (chunkFile.exists() || chunkHash in seenNewChunkIds) {
                                    reusedChunks++
                                } else {
                                    seenNewChunkIds.add(chunkHash)
                                    newChunks++
                                    if (!dryRun) {
                                        writeChunkAtomic(chunkFile, chunkBytes, passphrase)
                                    }
                                }
                            }
                        }
                        entries.add(
                            SnapshotEntry(
                                kind = "file",
                                path = relPath,
                                mode = st.mode,
                                mtime = st.mtimeSec,
                                size = st.size,
                                chunks = fileChunks
                            )
                        )
                        filesProcessed++
                        if (filesProcessed % 20 == 0) onProgress(50, relPath)
                    }
                    else -> Unit
                }
            }
        }

        walk(sourceDir, "")

        if (!dryRun) {
            val serialized = serializeManifest(
                snapshotId = snapshotId,
                createdEpochMs = System.currentTimeMillis(),
                encrypted = encrypted,
                pinned = pinned,
                note = note,
                entries = entries
            )
            val outManifest = File(snapshotsRoot, "$snapshotId$SNAPSHOT_EXT")
            val tmpManifest = File(snapshotsRoot, ".$snapshotId$SNAPSHOT_EXT.tmp")
            tmpManifest.writeText(serialized)
            if (!tmpManifest.renameTo(outManifest)) {
                tmpManifest.copyTo(outManifest, overwrite = true)
                tmpManifest.delete()
            }
        }

        onProgress(100, snapshotId)
        return SnapshotResult(
            snapshotId = snapshotId,
            filesProcessed = filesProcessed,
            totalBytes = totalBytes,
            newChunksWritten = newChunks,
            reusedChunks = reusedChunks,
            skippedSpecial = skippedSpecial,
            dryRun = dryRun,
            warnings = warnings
        )
    }

    fun restoreSnapshot(
        repoDir: File,
        snapshotId: String,
        targetDir: File,
        passphrase: String = "",
        cleanRestore: Boolean = false
    ): Int {
        val manifestFile = File(File(repoDir, "snapshots"), "$snapshotId$SNAPSHOT_EXT")
        require(manifestFile.exists()) { "ERR_NOT_FOUND: Snapshot $snapshotId not found" }
        val parsed = parseManifest(manifestFile.readText(), manifestFile.lastModified())
        if (parsed.encrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Passphrase required to restore encrypted snapshot")
        }
        val chunksRoot = File(repoDir, "chunks")
        targetDir.mkdirs()
        if (cleanRestore) {
            RevPosixFs.wipeDirectoryContents(targetDir)
        }
        var restored = 0
        val deferredDirs = ArrayList<Pair<File, SnapshotEntry>>()
        for (e in parsed.entries) {
            val outFile = RevSecurityGuards.requirePathUnderTarget(targetDir, e.path)
            when (e.kind) {
                "dir" -> {
                    outFile.mkdirs()
                    deferredDirs.add(outFile to e)
                }
                "symlink" -> {
                    if (!RevSecurityGuards.isSafeSymlinkTarget(targetDir, outFile, e.symlinkTarget)) {
                        throw SecurityException("ERR_UNSAFE_ARCHIVE: Symlink escape '${e.path}' -> '${e.symlinkTarget}'")
                    }
                    RevPosixFs.createSymlink(e.symlinkTarget, outFile)
                    RevPosixFs.applyOwnershipAndMode(outFile, -1, -1, e.mode, true, e.mtime, null)
                    restored++
                }
                "file" -> {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile), CHUNK_SIZE).use { fos ->
                        for (hash in e.chunks) {
                            val chunkFile = chunkFileFor(chunksRoot, hash, parsed.encrypted)
                            if (!chunkFile.exists()) {
                                error("ERR_MISSING_CHUNK: Missing chunk $hash for ${e.path}")
                            }
                            if (parsed.encrypted) {
                                RevVaultCrypto.openDecryptingStream(chunkFile, passphrase).use { dec ->
                                    dec.copyTo(fos, CHUNK_SIZE)
                                }
                            } else {
                                FileInputStream(chunkFile).use { fis -> fis.copyTo(fos, CHUNK_SIZE) }
                            }
                        }
                    }
                    RevPosixFs.applyOwnershipAndMode(outFile, -1, -1, e.mode, false, e.mtime, null)
                    if (e.mtime > 0L) runCatching { outFile.setLastModified(e.mtime * 1000L) }
                    restored++
                }
            }
        }
        // Apply directory mtimes & modes deepest-first after children are written
        for ((dirFile, dirEntry) in deferredDirs.asReversed()) {
            RevPosixFs.applyOwnershipAndMode(dirFile, -1, -1, dirEntry.mode, false, dirEntry.mtime, null)
            if (dirEntry.mtime > 0L) runCatching { dirFile.setLastModified(dirEntry.mtime * 1000L) }
        }
        return restored
    }

    /**
     * Evaluates [policy] across all snapshots in [repoDir], deletes expired snapshots,
     * and garbage-collects all chunks not referenced by any surviving snapshot.
     */
    fun pruneSnapshots(repoDir: File, policy: RetentionPolicy = RetentionPolicy()): PruneResult {
        val snapshotsRoot = File(repoDir, "snapshots")
        val chunksRoot = File(repoDir, "chunks")
        if (!snapshotsRoot.exists()) return PruneResult(0, 0, 0, 0L)

        val allSnaps = snapshotsRoot.listFiles()
            ?.filter { it.isFile && it.name.endsWith(SNAPSHOT_EXT) }
            ?.mapNotNull { f ->
                runCatching { f to parseManifest(f.readText(), f.lastModified()) }.getOrNull()
            }
            ?.sortedByDescending { it.second.createdEpochMs }
            .orEmpty()

        val kept = mutableListOf<Pair<File, ParsedSnapshot>>()
        val toDelete = mutableListOf<File>()
        var nonPinnedKept = 0
        for (pair in allSnaps) {
            if (policy.respectPinned && pair.second.pinned) {
                kept.add(pair)
            } else if (nonPinnedKept < policy.keepLast.coerceAtLeast(1)) {
                kept.add(pair)
                nonPinnedKept++
            } else {
                toDelete.add(pair.first)
            }
        }

        var deletedSnaps = 0
        toDelete.forEach { if (it.delete()) deletedSnaps++ }

        val liveChunks = mutableSetOf<String>()
        for ((_, snap) in kept) {
            for (entry in snap.entries) {
                liveChunks.addAll(entry.chunks)
            }
        }

        var deletedChunks = 0
        var reclaimedBytes = 0L
        if (chunksRoot.exists()) {
            chunksRoot.walkTopDown().filter { it.isFile }.forEach { chunkFile ->
                val hash = chunkFile.name.substringBefore('.')
                if (hash !in liveChunks) {
                    val len = chunkFile.length()
                    if (chunkFile.delete()) {
                        deletedChunks++
                        reclaimedBytes += len
                    }
                }
            }
        }

        return PruneResult(
            deletedSnapshots = deletedSnaps,
            keptSnapshots = kept.size,
            deletedChunks = deletedChunks,
            reclaimedBytes = reclaimedBytes
        )
    }

    private fun serializeManifest(
        snapshotId: String,
        createdEpochMs: Long,
        encrypted: Boolean,
        pinned: Boolean,
        note: String,
        entries: List<SnapshotEntry>
    ): String = buildString {
        appendLine("REVSNAP_V1")
        appendLine("id=$snapshotId")
        appendLine("created_epoch_ms=$createdEpochMs")
        appendLine("encrypted=$encrypted")
        appendLine("pinned=$pinned")
        appendLine("note=${escapeField(note)}")
        for (e in entries) {
            val extra = when (e.kind) {
                "symlink" -> escapeField(e.symlinkTarget)
                "file" -> e.chunks.joinToString(",")
                else -> ""
            }
            appendLine("E\t${e.kind}\t${escapeField(e.path)}\t${e.mode}\t${e.mtime}\t${e.size}\t$extra")
        }
    }

    private fun parseManifest(text: String, fallbackTime: Long): ParsedSnapshot {
        var id = ""
        var epoch = fallbackTime
        var encrypted = false
        var pinned = false
        val entries = mutableListOf<SnapshotEntry>()
        for (line in text.lineSequence()) {
            when {
                line.startsWith("id=") -> id = line.removePrefix("id=")
                line.startsWith("created_epoch_ms=") -> epoch = line.removePrefix("created_epoch_ms=").toLongOrNull() ?: fallbackTime
                line.startsWith("encrypted=") -> encrypted = line.removePrefix("encrypted=").toBoolean()
                line.startsWith("pinned=") -> pinned = line.removePrefix("pinned=").toBoolean()
                line.startsWith("E\t") -> {
                    val parts = line.split('\t')
                    if (parts.size >= 7) {
                        val kind = parts[1]
                        val path = unescapeField(parts[2])
                        val mode = parts[3].toIntOrNull() ?: 0
                        val mtime = parts[4].toLongOrNull() ?: 0L
                        val size = parts[5].toLongOrNull() ?: 0L
                        val extra = parts[6]
                        entries.add(
                            SnapshotEntry(
                                kind = kind,
                                path = path,
                                mode = mode,
                                mtime = mtime,
                                size = size,
                                symlinkTarget = if (kind == "symlink") unescapeField(extra) else "",
                                chunks = if (kind == "file" && extra.isNotBlank()) extra.split(',') else emptyList()
                            )
                        )
                    }
                }
            }
        }
        return ParsedSnapshot(id, epoch, encrypted, pinned, entries)
    }

    private fun escapeField(s: String): String =
        s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

    private fun unescapeField(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun chunkFileFor(chunksRoot: File, hash: String, encrypted: Boolean): File {
        val ext = if (encrypted) "rvb2" else "chunk"
        return File(File(chunksRoot, hash.take(2)), "$hash.$ext")
    }

    private fun writeChunkAtomic(chunkFile: File, plainBytes: ByteArray, passphrase: String) {
        chunkFile.parentFile?.mkdirs()
        val tmp = File(chunkFile.parentFile, ".${chunkFile.name}.${UUID.randomUUID().toString().take(6)}.tmp")
        var ok = false
        try {
            FileOutputStream(tmp).use { fos ->
                if (passphrase.isNotBlank()) {
                    val enc = RevVaultCrypto.openEncryptingStream(
                        rawOut = fos,
                        passphrase = passphrase,
                        role = RevVaultCrypto.ROLE_APP_ARCHIVE,
                        useSessionSubkey = true
                    )
                    try {
                        enc.write(plainBytes)
                    } catch (t: Throwable) {
                        enc.abort()
                        throw t
                    } finally {
                        enc.close()
                    }
                } else {
                    fos.write(plainBytes)
                }
            }
            if (!tmp.renameTo(chunkFile)) {
                tmp.copyTo(chunkFile, overwrite = true)
                tmp.delete()
            }
            ok = true
        } finally {
            if (!ok) tmp.delete()
        }
    }

    private fun readFullChunk(input: BufferedInputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
