package com.revbackup.core.archive

import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

/**
 * Native Kotlin restic-style deduplicated snapshot engine (zero Android framework dependency).
 *
 * Layout inside [repoDir]:
 *   repo.salt                       (16-byte per-repo KDF salt as 32-char hex for encrypted repos)
 *   chunks/<aa>/<sha256>.chunk      (or .rvb2 when encrypted)
 *   snapshots/<snapshotId>.revsnap  (structured UTF-8 manifest: header + entries + chunk hashes + HMAC)
 *
 * Guarantees:
 * - Content-addressed 256 KiB chunk deduplication across snapshots.
 * - Single per-repo Argon2id master key derivation with HKDF per-chunk AEAD encryption (RVB2 v4)
 *   and HMAC-SHA256 manifest authentication for encrypted repos.
 * - Per-repo lock prevents prune from racing with active snapshots or restores.
 * - Pre-flight chunk existence, SHA-256 hash, and file size verification BEFORE wiping/modifying target.
 * - Skips `.tmp`/in-flight chunks during prune and refuses to reap chunks if any manifest fails to parse.
 * - Preserves uid/gid/mode/mtime and skips unsafe symlinks with warnings instead of aborting restore.
 */
object RevSnapshotEngine {
    private const val CHUNK_SIZE = 256 * 1024
    private const val SNAPSHOT_EXT = ".revsnap"
    private const val REPO_SALT_FILE = "repo.salt"
    private const val SALT_LEN = 16
    private val DEFAULT_CACHE_DIRS = setOf("cache", "code_cache")
    private val MANIFEST_MAC_CONTEXT = "REVSNAP1".toByteArray(Charsets.US_ASCII)
    private val secureRandom = SecureRandom()
    private val repoLocks = ConcurrentHashMap<String, ReentrantLock>()

    private fun <T> withRepoLock(repoDir: File, block: () -> T): T {
        val key = runCatching { repoDir.canonicalPath }.getOrDefault(repoDir.absolutePath)
        val lock = repoLocks.computeIfAbsent(key) { ReentrantLock() }
        return lock.withLock(block)
    }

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
        val reclaimedBytes: Long,
        val unparseableManifests: Int = 0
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
        val chunks: List<String> = emptyList(),
        val uid: Int = -1,
        val gid: Int = -1
    )

    private data class ParsedSnapshot(
        val snapshotId: String,
        val createdEpochMs: Long,
        val encrypted: Boolean,
        val pinned: Boolean,
        val entries: List<SnapshotEntry>,
        val repoSaltHex: String = "",
        val macHex: String = "",
        val canonicalBodyWithoutMac: String = ""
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
    ): SnapshotResult = withRepoLock(repoDir) {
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

        val repoSalt: ByteArray? = if (encrypted && !dryRun) loadOrCreateRepoSalt(repoDir) else null
        val repoMasterKey: ByteArray? = if (encrypted && !dryRun && repoSalt != null) {
            RevVaultCrypto.deriveRepoMasterKey(passphrase, repoSalt)
        } else null

        try {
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
                                entries.add(SnapshotEntry("dir", relPath, st.mode, st.mtimeSec, uid = st.uid, gid = st.gid))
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
                                    symlinkTarget = st.symlinkTarget.orEmpty(),
                                    uid = st.uid,
                                    gid = st.gid
                                )
                            )
                            filesProcessed++
                        }
                        RevPosixFs.PosixFileKind.REGULAR -> {
                            if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) {
                                continue
                            }
                            val fileChunks = mutableListOf<String>()
                            var fileActualSize = 0L
                            BufferedInputStream(FileInputStream(child), CHUNK_SIZE).use { inp ->
                                while (true) {
                                    val read = readFullChunk(inp, buf)
                                    if (read <= 0) break
                                    totalBytes += read
                                    fileActualSize += read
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
                                            writeChunkAtomic(chunkFile, chunkBytes, repoSalt, repoMasterKey)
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
                                    size = fileActualSize,
                                    chunks = fileChunks,
                                    uid = st.uid,
                                    gid = st.gid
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
                val saltHex = repoSalt?.let { bytesToHex(it) }.orEmpty()
                val body = serializeManifestBody(
                    snapshotId = snapshotId,
                    createdEpochMs = System.currentTimeMillis(),
                    encrypted = encrypted,
                    pinned = pinned,
                    repoSaltHex = saltHex,
                    note = note,
                    entries = entries
                )
                val serialized = if (encrypted && repoMasterKey != null) {
                    val macHex = computeManifestMacHex(repoMasterKey, body)
                    "${body}mac=$macHex\n"
                } else {
                    body
                }
                val outManifest = File(snapshotsRoot, "$snapshotId$SNAPSHOT_EXT")
                writeAtomicUtf8(outManifest, serialized)
            }

            onProgress(100, snapshotId)
            SnapshotResult(
                snapshotId = snapshotId,
                filesProcessed = filesProcessed,
                totalBytes = totalBytes,
                newChunksWritten = newChunks,
                reusedChunks = reusedChunks,
                skippedSpecial = skippedSpecial,
                dryRun = dryRun,
                warnings = warnings
            )
        } finally {
            repoMasterKey?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    fun restoreSnapshot(
        repoDir: File,
        snapshotId: String,
        targetDir: File,
        passphrase: String = "",
        cleanRestore: Boolean = false,
        skipExisting: Boolean = false,
        targetUid: Int = -1,
        targetGid: Int = -1
    ): Int = withRepoLock(repoDir) {
        val manifestFile = File(File(repoDir, "snapshots"), "$snapshotId$SNAPSHOT_EXT")
        require(manifestFile.exists()) { "ERR_NOT_FOUND: Snapshot $snapshotId not found" }
        val parsed = parseManifestStrict(manifestFile.readText(), manifestFile.lastModified())
        if (parsed.encrypted && passphrase.isBlank()) {
            throw SecurityException("ERR_CRYPTO: Passphrase required to restore encrypted snapshot")
        }

        val repoSalt: ByteArray? = if (parsed.encrypted) {
            resolveRepoSaltForRead(repoDir, parsed.repoSaltHex)
        } else null
        val repoMasterKey: ByteArray? = if (parsed.encrypted && repoSalt != null) {
            RevVaultCrypto.deriveRepoMasterKey(passphrase, repoSalt)
        } else null

        try {
            // Verify manifest HMAC-SHA256 for encrypted repos BEFORE touching targetDir
            if (parsed.encrypted) {
                if (parsed.macHex.isBlank() || repoMasterKey == null) {
                    throw SecurityException("ERR_CRYPTO: Unauthenticated or tampered encrypted snapshot manifest '$snapshotId'")
                }
                val expectedMac = computeManifestMacHex(repoMasterKey, parsed.canonicalBodyWithoutMac)
                val expectedBytes = expectedMac.toByteArray(Charsets.US_ASCII)
                val actualBytes = parsed.macHex.trim().lowercase(Locale.US).toByteArray(Charsets.US_ASCII)
                if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
                    throw SecurityException("ERR_WRONG_PASSWORD: Snapshot manifest authentication failed (wrong passphrase or tampered manifest)")
                }
            }

            val chunksRoot = File(repoDir, "chunks")

            // Pre-flight verification BEFORE touching/wiping targetDir:
            // verify every unique chunk exists, decrypts cleanly, and matches its SHA-256 hash,
            // and verify each file's total reconstructed byte length equals entry.size.
            val verifiedChunkSizes = HashMap<String, Long>()
            for (e in parsed.entries) {
                if (e.kind != "file") continue
                var fileTotalSize = 0L
                for (hash in e.chunks) {
                    val cachedLen = verifiedChunkSizes[hash]
                    if (cachedLen != null) {
                        fileTotalSize += cachedLen
                        continue
                    }
                    val chunkFile = chunkFileFor(chunksRoot, hash, parsed.encrypted)
                    if (!chunkFile.exists()) {
                        error("ERR_MISSING_CHUNK: Missing chunk $hash for ${e.path}")
                    }
                    val plainLen = verifyChunkHashAndLength(
                        chunkFile = chunkFile,
                        expectedHash = hash,
                        encrypted = parsed.encrypted,
                        passphrase = passphrase,
                        repoSalt = repoSalt,
                        repoMasterKey = repoMasterKey
                    )
                    verifiedChunkSizes[hash] = plainLen
                    fileTotalSize += plainLen
                }
                if (fileTotalSize != e.size) {
                    throw IOException("ERR_CORRUPT_SNAPSHOT: Reconstructed size mismatch for '${e.path}' (expected ${e.size}, got $fileTotalSize)")
                }
            }

            targetDir.mkdirs()

            // For cleanRestore, stage on the same filesystem first and swap only after extraction succeeds
            val effectiveClean = cleanRestore && !skipExisting
            val stageDir: File? = if (effectiveClean) {
                val parent = targetDir.parentFile?.takeIf { it.exists() && it.canWrite() } ?: targetDir
                File(parent, ".rev_snap_stage_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            } else null

            val extractRoot = stageDir ?: targetDir
            val deferredDirs = ArrayList<Pair<File, SnapshotEntry>>()
            var restored = 0
            try {
                for (e in parsed.entries) {
                    val outFile = RevSecurityGuards.requirePathUnderTarget(extractRoot, e.path)
                    val finalDest = RevSecurityGuards.requirePathUnderTarget(targetDir, e.path)
                    val effUid = if (targetUid > 0) targetUid else if (e.uid > 0) e.uid else -1
                    val effGid = if (targetGid > 0) targetGid else if (e.gid > 0) e.gid else -1
                    when (e.kind) {
                        "dir" -> {
                            outFile.mkdirs()
                            if (!(skipExisting && finalDest.exists())) {
                                deferredDirs.add(outFile to e)
                            }
                        }
                        "symlink" -> {
                            if (skipExisting && RevPosixFs.isReadableLinkOrFile(finalDest)) continue
                            // Allow intra-app absolute symlinks; skip escaping symlinks instead of aborting restore
                            if (!RevSecurityGuards.isSafeSymlinkTarget(targetDir, finalDest, e.symlinkTarget)) {
                                continue
                            }
                            RevPosixFs.createSymlink(e.symlinkTarget, outFile)
                            RevPosixFs.applyOwnershipAndMode(outFile, effUid, effGid, e.mode, true, e.mtime, null)
                            restored++
                        }
                        "file" -> {
                            if (skipExisting && RevPosixFs.isReadableLinkOrFile(finalDest)) continue
                            outFile.parentFile?.mkdirs()
                            if (RevPosixFs.isSymlink(outFile)) outFile.delete()
                            var writtenBytes = 0L
                            BufferedOutputStream(FileOutputStream(outFile), CHUNK_SIZE).use { fos ->
                                val buf = ByteArray(CHUNK_SIZE)
                                for (hash in e.chunks) {
                                    val chunkFile = chunkFileFor(chunksRoot, hash, parsed.encrypted)
                                    val digest = MessageDigest.getInstance("SHA-256")
                                    val input = if (parsed.encrypted) {
                                        RevVaultCrypto.openDecryptingStreamWithMasterKey(
                                            inputFile = chunkFile,
                                            passphrase = passphrase,
                                            cachedMasterSalt = repoSalt,
                                            cachedMasterKey = repoMasterKey
                                        )
                                    } else {
                                        FileInputStream(chunkFile)
                                    }
                                    input.use { stream ->
                                        while (true) {
                                            val n = stream.read(buf)
                                            if (n <= 0) break
                                            digest.update(buf, 0, n)
                                            fos.write(buf, 0, n)
                                            writtenBytes += n
                                        }
                                    }
                                    val actualHash = bytesToHex(digest.digest())
                                    if (!actualHash.equals(hash, ignoreCase = true)) {
                                        throw SecurityException("ERR_CORRUPT_CHUNK: Chunk SHA-256 mismatch for $hash")
                                    }
                                }
                            }
                            if (writtenBytes != e.size) {
                                throw IOException("ERR_CORRUPT_SNAPSHOT: Written size mismatch for '${e.path}' (expected ${e.size}, got $writtenBytes)")
                            }
                            RevPosixFs.applyOwnershipAndMode(outFile, effUid, effGid, e.mode, false, e.mtime, null)
                            if (e.mtime > 0L) runCatching { outFile.setLastModified(e.mtime * 1000L) }
                            restored++
                        }
                    }
                }

                // Apply directory modes/ownership/mtimes deepest-first after children are written
                for ((dirFile, dirEntry) in deferredDirs.asReversed()) {
                    val effUid = if (targetUid > 0) targetUid else if (dirEntry.uid > 0) dirEntry.uid else -1
                    val effGid = if (targetGid > 0) targetGid else if (dirEntry.gid > 0) dirEntry.gid else -1
                    RevPosixFs.applyOwnershipAndMode(dirFile, effUid, effGid, dirEntry.mode, false, dirEntry.mtime, null)
                    if (dirEntry.mtime > 0L) runCatching { dirFile.setLastModified(dirEntry.mtime * 1000L) }
                }

                if (stageDir != null) {
                    swapStagedIntoTarget(stageDir, targetDir)
                }
                if (targetUid > 0 && targetGid > 0) {
                    val cacheGid = RevPosixFs.computeCacheGidForUid(targetUid)
                    RevPosixFs.chownRecursive(targetDir, targetUid, targetGid, cacheGid)
                    RevPosixFs.chownTargetRootAndTopCacheDirs(targetDir, targetUid, targetGid, cacheGid)
                }
            } finally {
                if (stageDir != null && stageDir.exists()) {
                    runCatching { RevPosixFs.deleteRecursivelyNoFollow(stageDir) }
                }
            }
            restored
        } finally {
            repoMasterKey?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    /**
     * Evaluates [policy] across all snapshots in [repoDir], deletes expired snapshots,
     * and garbage-collects all chunks not referenced by any surviving snapshot.
     *
     * Safety guarantees:
     * - Acquires the per-repo lock so prune cannot race with active snapshots or restores.
     * - Never deletes `.tmp` / hidden in-flight chunk files.
     * - If ANY snapshot manifest fails to parse, keeps that manifest and skips chunk reaping
     *   altogether so chunks belonging to an unreadable/corrupt manifest are never lost.
     */
    fun pruneSnapshots(repoDir: File, policy: RetentionPolicy = RetentionPolicy()): PruneResult = withRepoLock(repoDir) {
        val snapshotsRoot = File(repoDir, "snapshots")
        val chunksRoot = File(repoDir, "chunks")
        if (!snapshotsRoot.exists()) return@withRepoLock PruneResult(0, 0, 0, 0L)

        val snapshotFiles = snapshotsRoot.listFiles()
            ?.filter { it.isFile && it.name.endsWith(SNAPSHOT_EXT) && !it.name.startsWith(".") }
            .orEmpty()

        val allSnaps = mutableListOf<Pair<File, ParsedSnapshot>>()
        var unparseableCount = 0
        for (f in snapshotFiles) {
            val parsed = runCatching { parseManifestStrict(f.readText(), f.lastModified()) }.getOrNull()
            if (parsed == null) {
                unparseableCount++
            } else {
                allSnaps.add(f to parsed)
            }
        }
        allSnaps.sortByDescending { it.second.createdEpochMs }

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

        var deletedChunks = 0
        var reclaimedBytes = 0L

        // If any manifest failed to parse, DO NOT reap chunks (its chunks may still be live!)
        if (unparseableCount == 0 && chunksRoot.exists()) {
            val liveChunks = mutableSetOf<String>()
            for ((_, snap) in kept) {
                for (entry in snap.entries) {
                    liveChunks.addAll(entry.chunks)
                }
            }
            chunksRoot.walkTopDown().filter { it.isFile }.forEach { chunkFile ->
                val name = chunkFile.name
                // Never delete in-flight .tmp or hidden temp files
                if (name.endsWith(".tmp") || name.startsWith(".")) return@forEach
                val hash = name.substringBefore('.')
                if (hash !in liveChunks) {
                    val len = chunkFile.length()
                    if (chunkFile.delete()) {
                        deletedChunks++
                        reclaimedBytes += len
                    }
                }
            }
        }

        PruneResult(
            deletedSnapshots = deletedSnaps,
            keptSnapshots = kept.size + unparseableCount,
            deletedChunks = deletedChunks,
            reclaimedBytes = reclaimedBytes,
            unparseableManifests = unparseableCount
        )
    }

    private fun swapStagedIntoTarget(stageDir: File, targetDir: File) {
        val preservedTopLevel = if (RevPosixFs.isPrivateAppDataRoot(targetDir)) setOf("lib") else emptySet()
        val backupParent = targetDir.parentFile?.takeIf { it.exists() && it.canWrite() } ?: stageDir.parentFile
        val prevBackupDir = backupParent?.let { File(it, ".rev_snap_prev_${UUID.randomUUID().toString().take(8)}") }
        val movedOld = mutableListOf<Pair<File, File>>()
        if (prevBackupDir != null && prevBackupDir.mkdirs()) {
            targetDir.listFiles()?.forEach { child ->
                if (child.name in preservedTopLevel) return@forEach
                val saved = File(prevBackupDir, child.name)
                if (child.renameTo(saved)) {
                    movedOld.add(saved to child)
                } else {
                    RevPosixFs.deleteRecursivelyNoFollow(child)
                }
            }
        } else {
            RevPosixFs.wipeDirectoryContents(targetDir, preserveTopLevelNames = preservedTopLevel)
        }
        try {
            stageDir.listFiles()?.forEach { child ->
                val dst = File(targetDir, child.name)
                if (!child.renameTo(dst)) {
                    moveRecursively(child, dst)
                }
            }
            prevBackupDir?.let { runCatching { RevPosixFs.deleteRecursivelyNoFollow(it) } }
        } catch (t: Throwable) {
            if (prevBackupDir != null && prevBackupDir.exists()) {
                runCatching {
                    RevPosixFs.wipeDirectoryContents(targetDir, preserveTopLevelNames = preservedTopLevel)
                    for ((saved, orig) in movedOld) {
                        saved.renameTo(orig)
                    }
                    RevPosixFs.deleteRecursivelyNoFollow(prevBackupDir)
                }
            }
            throw t
        }
    }

    private fun moveRecursively(src: File, dst: File) {
        val st = RevPosixFs.stat(src)
        when (st.kind) {
            RevPosixFs.PosixFileKind.DIRECTORY -> {
                dst.mkdirs()
                src.listFiles()?.forEach { child -> moveRecursively(child, File(dst, child.name)) }
                RevPosixFs.applyOwnershipAndMode(dst, -1, -1, st.mode, false, st.mtimeSec, null)
                src.delete()
            }
            RevPosixFs.PosixFileKind.SYMLINK -> {
                RevPosixFs.createSymlink(st.symlinkTarget.orEmpty(), dst)
                src.delete()
            }
            else -> {
                RevPosixFs.atomicReplaceFile(src, dst, fsyncFile = false)
                RevPosixFs.applyOwnershipAndMode(dst, -1, -1, st.mode, false, st.mtimeSec, null)
            }
        }
    }

    private fun verifyChunkHashAndLength(
        chunkFile: File,
        expectedHash: String,
        encrypted: Boolean,
        passphrase: String,
        repoSalt: ByteArray?,
        repoMasterKey: ByteArray?
    ): Long {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(CHUNK_SIZE)
        var total = 0L
        val stream = if (encrypted) {
            RevVaultCrypto.openDecryptingStreamWithMasterKey(
                inputFile = chunkFile,
                passphrase = passphrase,
                cachedMasterSalt = repoSalt,
                cachedMasterKey = repoMasterKey
            )
        } else {
            FileInputStream(chunkFile)
        }
        stream.use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
                total += n
            }
        }
        val actualHash = bytesToHex(digest.digest())
        if (!actualHash.equals(expectedHash, ignoreCase = true)) {
            throw SecurityException("ERR_CORRUPT_CHUNK: Chunk SHA-256 mismatch for $expectedHash (got $actualHash)")
        }
        return total
    }

    private fun loadOrCreateRepoSalt(repoDir: File): ByteArray {
        val saltFile = File(repoDir, REPO_SALT_FILE)
        if (saltFile.exists()) {
            val parsed = parseHexBytes(saltFile.readText().trim())
            if (parsed != null && parsed.size == SALT_LEN) return parsed
        }
        val salt = ByteArray(SALT_LEN).also { secureRandom.nextBytes(it) }
        writeAtomicUtf8(saltFile, bytesToHex(salt) + "\n")
        return salt
    }

    private fun resolveRepoSaltForRead(repoDir: File, manifestSaltHex: String): ByteArray? {
        if (manifestSaltHex.isNotBlank()) {
            val parsed = parseHexBytes(manifestSaltHex.trim())
            if (parsed != null && parsed.size == SALT_LEN) return parsed
        }
        val saltFile = File(repoDir, REPO_SALT_FILE)
        if (saltFile.exists()) {
            val parsed = parseHexBytes(saltFile.readText().trim())
            if (parsed != null && parsed.size == SALT_LEN) return parsed
        }
        return null
    }

    private fun computeManifestMacHex(repoMasterKey: ByteArray, canonicalBody: String): String {
        val macKey = RevVaultCrypto.deriveHkdfSubkey(repoMasterKey, MANIFEST_MAC_CONTEXT, RevVaultCrypto.ROLE_METADATA)
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(macKey, "HmacSHA256"))
            bytesToHex(mac.doFinal(canonicalBody.toByteArray(Charsets.UTF_8)))
        } finally {
            Arrays.fill(macKey, 0.toByte())
        }
    }

    private fun serializeManifestBody(
        snapshotId: String,
        createdEpochMs: Long,
        encrypted: Boolean,
        pinned: Boolean,
        repoSaltHex: String,
        note: String,
        entries: List<SnapshotEntry>
    ): String = buildString {
        append("REVSNAP_V1\n")
        append("id=$snapshotId\n")
        append("created_epoch_ms=$createdEpochMs\n")
        append("encrypted=$encrypted\n")
        append("pinned=$pinned\n")
        if (repoSaltHex.isNotBlank()) {
            append("repo_salt=$repoSaltHex\n")
        }
        append("note=${escapeField(note)}\n")
        for (e in entries) {
            val extra = when (e.kind) {
                "symlink" -> escapeField(e.symlinkTarget)
                "file" -> e.chunks.joinToString(",")
                else -> ""
            }
            append("E\t${e.kind}\t${escapeField(e.path)}\t${e.mode}\t${e.mtime}\t${e.size}\t$extra\t${e.uid}\t${e.gid}\n")
        }
    }

    private fun parseManifestStrict(text: String, fallbackTime: Long): ParsedSnapshot {
        val rawLines = text.split('\n').map { it.trimEnd('\r') }
        val firstNonBlank = rawLines.firstOrNull { it.isNotBlank() }
        if (firstNonBlank != "REVSNAP_V1") {
            throw IOException("ERR_CORRUPT_MANIFEST: Invalid snapshot manifest header")
        }
        var id = ""
        var epoch = fallbackTime
        var encrypted = false
        var pinned = false
        var repoSaltHex = ""
        var macHex = ""
        val entries = mutableListOf<SnapshotEntry>()
        val bodyBuilder = StringBuilder()

        for (line in rawLines) {
            if (line.isEmpty()) continue
            if (line.startsWith("mac=")) {
                macHex = line.removePrefix("mac=").trim()
                continue
            }
            bodyBuilder.append(line).append('\n')
            when {
                line == "REVSNAP_V1" -> Unit
                line.startsWith("id=") -> id = line.removePrefix("id=")
                line.startsWith("created_epoch_ms=") -> {
                    epoch = line.removePrefix("created_epoch_ms=").toLongOrNull()
                        ?: throw IOException("ERR_CORRUPT_MANIFEST: Invalid created_epoch_ms")
                }
                line.startsWith("encrypted=") -> encrypted = line.removePrefix("encrypted=").toBoolean()
                line.startsWith("pinned=") -> pinned = line.removePrefix("pinned=").toBoolean()
                line.startsWith("repo_salt=") -> repoSaltHex = line.removePrefix("repo_salt=").trim()
                line.startsWith("note=") -> Unit
                line.startsWith("E\t") -> {
                    val parts = line.split('\t')
                    if (parts.size < 7) {
                        throw IOException("ERR_CORRUPT_MANIFEST: Malformed entry row")
                    }
                    val kind = parts[1]
                    if (kind != "dir" && kind != "symlink" && kind != "file") {
                        throw IOException("ERR_CORRUPT_MANIFEST: Unknown entry kind '$kind'")
                    }
                    val path = unescapeField(parts[2])
                    val mode = parts[3].toIntOrNull() ?: throw IOException("ERR_CORRUPT_MANIFEST: Invalid mode")
                    val mtime = parts[4].toLongOrNull() ?: throw IOException("ERR_CORRUPT_MANIFEST: Invalid mtime")
                    val size = parts[5].toLongOrNull() ?: throw IOException("ERR_CORRUPT_MANIFEST: Invalid size")
                    val extra = parts[6]
                    val uid = parts.getOrNull(7)?.toIntOrNull() ?: -1
                    val gid = parts.getOrNull(8)?.toIntOrNull() ?: -1
                    entries.add(
                        SnapshotEntry(
                            kind = kind,
                            path = path,
                            mode = mode,
                            mtime = mtime,
                            size = size,
                            symlinkTarget = if (kind == "symlink") unescapeField(extra) else "",
                            chunks = if (kind == "file" && extra.isNotBlank()) extra.split(',') else emptyList(),
                            uid = uid,
                            gid = gid
                        )
                    )
                }
                else -> throw IOException("ERR_CORRUPT_MANIFEST: Unrecognized manifest line")
            }
        }
        if (id.isBlank()) {
            throw IOException("ERR_CORRUPT_MANIFEST: Missing snapshot id")
        }
        return ParsedSnapshot(
            snapshotId = id,
            createdEpochMs = epoch,
            encrypted = encrypted,
            pinned = pinned,
            entries = entries,
            repoSaltHex = repoSaltHex,
            macHex = macHex,
            canonicalBodyWithoutMac = bodyBuilder.toString()
        )
    }

    private fun writeAtomicUtf8(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        var ok = false
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(text.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            RevPosixFs.atomicReplaceFile(tmp, target, fsyncFile = false)
            ok = true
        } finally {
            if (!ok && tmp.exists()) runCatching { tmp.delete() }
        }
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

    private fun writeChunkAtomic(
        chunkFile: File,
        plainBytes: ByteArray,
        repoSalt: ByteArray?,
        repoMasterKey: ByteArray?
    ) {
        chunkFile.parentFile?.mkdirs()
        val tmp = File(chunkFile.parentFile, ".${chunkFile.name}.${UUID.randomUUID().toString().take(6)}.tmp")
        var ok = false
        try {
            FileOutputStream(tmp).use { fos ->
                if (repoSalt != null && repoMasterKey != null) {
                    val enc = RevVaultCrypto.openEncryptingStreamWithMasterKey(
                        rawOut = fos,
                        masterSalt = repoSalt,
                        masterKey = repoMasterKey,
                        role = RevVaultCrypto.ROLE_APP_ARCHIVE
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
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
            }
            RevPosixFs.atomicReplaceFile(tmp, chunkFile, fsyncFile = true)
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
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun parseHexBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0 || hex.isEmpty()) return null
        return runCatching {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}
