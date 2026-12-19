package com.revbackup.core.phonedata

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.FolderRestoreStrategy
import com.revbackup.core.model.PathBackupRecord
import com.revbackup.core.privilege.SecurityValidators
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.FolderBackupType
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedFolderMeta
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Android Storage Access Framework (SAF) folder tree backup & restore engine
 * stored inside the unified store (`folders/<folderId>/<backupId>`).
 */
class RevSafTreeEngine(
    private val context: Context,
    private val localEngine: RevVaultStore
) {
    private val engine: RevVaultStore get() = localEngine

    suspend fun backupSafFolderTree(
        treeUri: Uri,
        passphrase: String,
        includeHidden: Boolean = false,
        skipCache: Boolean = true,
        preserveTimestamps: Boolean = true,
        compression: String = "zstd:1",
        onProgress: (Int, String, String) -> Unit
    ): Result<PathBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val startMs = System.currentTimeMillis()
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val rootMeta = queryRootDocMeta(rootDocUri)
                ?: error("ERR_NOT_FOUND: Selected SAF folder does not exist or access was revoked: $treeUri")
            if (rootMeta.second.isNotBlank() && rootMeta.second != DocumentsContract.Document.MIME_TYPE_DIR) {
                error("ERR_NOT_FOUND: Selected SAF URI is not a directory: $treeUri")
            }
            val folderName = rootMeta.first.ifBlank { treeDocId.substringAfterLast(':').ifBlank { "Folder" } }

            val folderId = UnifiedManifestCodec.computeFolderId("saf:$treeDocId")
            val outDir = engine.unifiedStore.allocateBackupDir(BackupKind.FOLDER, folderId)
            var completed = false
            try {
                val zipFile = File(outDir, "path.zip")
                val tmpZipFile = File(outDir, ".path.zip.${UUID.randomUUID().toString().take(8)}.tmp")

                onProgress(10, "scanning", folderName)
                val entries = mutableListOf<Triple<String, Uri, Long>>()
                val emptySubDirs = mutableListOf<Pair<String, Long>>()
                collectSafFiles(treeUri, treeDocId, "", includeHidden, skipCache, entries, emptySubDirs)
                if (entries.isEmpty() && emptySubDirs.isEmpty()) {
                    val vol = treeDocId.substringBefore(':', "")
                    val sub = treeDocId.substringAfter(':', "")
                    if (vol == "primary") {
                        val dir = if (sub.isBlank()) android.os.Environment.getExternalStorageDirectory()
                        else File(android.os.Environment.getExternalStorageDirectory(), sub)
                        runCatching {
                            if (dir.exists() && dir.isDirectory && dir.canRead()) {
                                dir.walkTopDown()
                                    .onEnter { d -> skipCache.not() || d.name.lowercase(Locale.US) !in setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp") }
                                    .filter { it.isFile && (includeHidden || !it.name.startsWith(".")) }
                                    .forEach { f ->
                                        entries.add(Triple(f.relativeTo(dir).path.replace('\\', '/'), Uri.fromFile(f), f.lastModified()))
                                    }
                            }
                        }
                    }
                }
                onProgress(25, "archiving", folderName)
                var archivedFiles = 0
                var unreadableFiles = 0
                val noComp = com.revbackup.core.model.CompressionCodec.fromApiKey(compression) == com.revbackup.core.model.CompressionCodec.NONE
                FileOutputStream(tmpZipFile).use { fos ->
                    ZipOutputStream(BufferedOutputStream(fos)).use { zos ->
                        zos.setLevel(if (noComp) java.util.zip.Deflater.NO_COMPRESSION else java.util.zip.Deflater.BEST_SPEED)
                        for ((relDir, lastMod) in emptySubDirs) {
                            val ze = ZipEntry("${relDir.trimEnd('/')}/").apply {
                                if (preserveTimestamps && lastMod > 0L) time = lastMod
                            }
                            zos.putNextEntry(ze)
                            zos.closeEntry()
                        }
                        if (entries.isEmpty()) {
                            onProgress(80, "archiving", folderName)
                        } else {
                            entries.forEachIndexed { idx, (relPath, fileUri, lastModified) ->
                                val ok = runCatching {
                                    val stream = resolver.openInputStream(fileUri) ?: return@runCatching false
                                    stream.use { bis ->
                                        val ze = ZipEntry(relPath).apply {
                                            if (preserveTimestamps && lastModified > 0L) time = lastModified
                                        }
                                        zos.putNextEntry(ze)
                                        bis.copyTo(zos, 64 * 1024)
                                        zos.closeEntry()
                                    }
                                    true
                                }.getOrDefault(false)
                                if (ok) archivedFiles++ else unreadableFiles++
                                onProgress(25 + ((idx + 1) * 55 / entries.size), "archiving", relPath)
                            }
                        }
                        zos.finish()
                        zos.flush()
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                }
                RevPosixFs.atomicReplaceFile(tmpZipFile, zipFile, fsyncFile = false)
                if (entries.isNotEmpty() && archivedFiles == 0) {
                    error("ERR_SAF_READ: Unable to read any of the ${entries.size} file(s) in $folderName (re-grant folder access)")
                }

                val encrypted = passphrase.isNotBlank()
                val finalFile = if (encrypted) {
                    onProgress(85, "encrypting", "aes-256-gcm")
                    val enc = File(outDir, "path.zip.rvb2")
                    val tmpEnc = File(outDir, ".path.zip.rvb2.${UUID.randomUUID().toString().take(8)}.tmp")
                    try {
                        engine.encryptFileAesGcmPublic(zipFile, tmpEnc, passphrase)
                        RevPosixFs.atomicReplaceFile(tmpEnc, enc, fsyncFile = true)
                    } finally {
                        if (tmpEnc.exists()) runCatching { tmpEnc.delete() }
                    }
                    zipFile.delete()
                    RevRecoveryKit.writeRecoveryKit(outDir, folderName, "zip", encrypted = true)
                    enc
                } else zipFile

                val sha = engine.sha256Public(finalFile)
            val nowMs = System.currentTimeMillis()
            val created = UnifiedManifestCodec.formatMsToIso(nowMs)
            val displaySource = "SAF/$folderName ($treeDocId)"
            val parts = buildList {
                add(
                    UnifiedBackupPart(
                        partId = "folder_saf",
                        archiveFile = finalFile.name,
                        sha256 = sha,
                        sizeBytes = finalFile.length(),
                        status = PartStatus.SUCCESS,
                        durationMs = (nowMs - startMs).coerceAtLeast(1L),
                        sourcePath = displaySource
                    )
                )
                if (unreadableFiles > 0) {
                    add(
                        UnifiedBackupPart(
                            partId = "folder_saf_unreadable",
                            status = PartStatus.SKIPPED,
                            errorCode = "ERR_UNREADABLE",
                            errorMessage = "$unreadableFiles file(s) could not be read via SAF"
                        )
                    )
                }
            }
            val committed = engine.unifiedStore.commitBackup(
                dir = outDir,
                manifest = UnifiedManifest(
                    backupId = outDir.name,
                    ref = outDir.absolutePath,
                    kind = BackupKind.FOLDER,
                    scopeId = folderId,
                    title = folderName,
                    createdAt = created,
                    createdAtMs = nowMs,
                    mode = "base",
                    compression = if (noComp) "none" else "zip-deflate",
                    encrypted = encrypted,
                    sizeBytes = finalFile.length(),
                    parts = parts,
                    folderMeta = UnifiedFolderMeta(
                        folderId = folderId,
                        displayName = folderName,
                        sourcePath = displaySource,
                        safTreeUri = treeUri.toString(),
                        backupType = FolderBackupType.BASE,
                        baseBackupId = outDir.name,
                        baseRef = outDir.absolutePath,
                        changedCount = archivedFiles,
                        includeHidden = includeHidden,
                        skipCache = skipCache,
                        preserveTimestamps = preserveTimestamps,
                        engine = "revbackup-saf"
                    )
                ),
                passphrase = if (encrypted) passphrase else ""
            )
            onProgress(100, "verified", folderName)
            engine.appendAudit(
                "path-backup",
                folderName,
                if (unreadableFiles > 0) "partial" else "ok",
                "Archived $archivedFiles SAF file(s) (${RevFormatters.formatBytes(finalFile.length())})" +
                    if (unreadableFiles > 0) ", $unreadableFiles unreadable" else "",
                "ERR_NONE"
            )

                completed = true
                committed.toPathBackupRecord()
            } finally {
                if (!completed && outDir.exists()) {
                    runCatching { outDir.deleteRecursively() }
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun restoreSafFolderTree(
        ref: String,
        targetTreeUri: Uri?,
        passphrase: String,
        strategy: FolderRestoreStrategy = FolderRestoreStrategy.OVERWRITE,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = engine.unifiedStore.inspectBackupWithStoredKeys(dir, BackupKind.FOLDER, passphrase)
                ?: error("ERR_BAD_REF: Manifest missing")
            val uriStr = targetTreeUri?.toString() ?: mf.folderMeta?.safTreeUri.orEmpty()
            if (uriStr.isBlank()) error("ERR_NO_URI: No target folder URI")
            val treeUri = Uri.parse(uriStr)

            val part = mf.parts.firstOrNull { it.archiveFile.isNotBlank() }
            val archiveFile = File(dir, part?.archiveFile ?: File(dir, "path.zip.rvb2").takeIf { it.exists() }?.name ?: "path.zip")
            val encrypted = mf.encrypted || archiveFile.name.endsWith(".rvb2")
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(20, "verifying", archiveFile.name)
            val expectedSha = part?.sha256.orEmpty()
            if (expectedSha.isNotBlank() && engine.sha256Public(archiveFile) != expectedSha) {
                error("ERR_VERIFY: SHA-256 mismatch")
            }

            val rawStream = if (encrypted) {
                val candidates = engine.resolveCandidatePasswords(mf.scopeId.ifBlank { "folder" }, passphrase)
                if (candidates.isEmpty()) error("ERR_PASSPHRASE_REQUIRED: Passphrase required")
                onProgress(35, "decrypting", "aes-256-gcm")
                RevPasswordKeyring.openDecryptingStreamWithFallback(
                    file = archiveFile,
                    primaryPassphrase = candidates.first(),
                    oldPasswords = candidates.drop(1)
                ).stream
            } else {
                FileInputStream(archiveFile)
            }

            val resolver = context.contentResolver
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            if (queryRootDocMeta(rootDocUri) == null) {
                error("ERR_NOT_FOUND: Target SAF folder does not exist or access was revoked: $treeUri")
            }
            var restored = 0
            val srcName = mf.folderMeta?.sourcePath?.ifBlank { mf.title } ?: mf.title
            val skipExisting = strategy == FolderRestoreStrategy.MISSING_ONLY
            val cleanSync = strategy == FolderRestoreStrategy.CLEAN_SYNC
            val expectedSafPaths = HashSet<String>()
            fun markExpected(relPath: String) {
                var cur = relPath.trim('/').replace('\\', '/')
                while (cur.isNotEmpty()) {
                    if (!expectedSafPaths.add(cur)) break
                    cur = cur.substringBeforeLast('/', "")
                }
            }
            var sawAnyEntry = false
            val legacyEmptyPlaceholder = "${mf.title.trimEnd('/')}/"
            onProgress(50, "restoring", srcName)
            try {
                rawStream.use { decOrRaw ->
                    val nonClosing = object : java.io.FilterInputStream(decOrRaw) {
                        override fun close() { /* Keep outer stream open so final AEAD GCM tag is verified */ }
                    }
                    ZipInputStream(BufferedInputStream(nonClosing)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val rawNorm = entry.name.replace('\\', '/').trimStart('/')
                            if (entry.isDirectory && !sawAnyEntry && rawNorm == legacyEmptyPlaceholder) {
                                val next = zis.nextEntry
                                if (next == null) break
                                sawAnyEntry = true
                                val safeFirst = SecurityValidators.sanitizeArchiveEntry(rawNorm)
                                if (safeFirst != null) {
                                    var parentDocId = rootDocId
                                    for (dirName in safeFirst.split('/').filter { it.isNotBlank() }) {
                                        parentDocId = findOrCreateSafChildDir(treeUri, parentDocId, dirName) ?: parentDocId
                                    }
                                    markExpected(safeFirst)
                                }
                                entry = next
                                continue
                            }
                            sawAnyEntry = true
                            val safeRel = SecurityValidators.sanitizeArchiveEntry(rawNorm)
                            if (safeRel != null) {
                                markExpected(safeRel)
                                val parts = safeRel.split('/').filter { it.isNotBlank() }
                                if (parts.isNotEmpty()) {
                                    if (entry.isDirectory) {
                                        var parentDocId = rootDocId
                                        for (dirName in parts) {
                                            parentDocId = findOrCreateSafChildDir(treeUri, parentDocId, dirName) ?: parentDocId
                                        }
                                    } else {
                                        val fileName = parts.last()
                                        var parentDocId = rootDocId
                                        for (dirName in parts.dropLast(1)) {
                                            parentDocId = findOrCreateSafChildDir(treeUri, parentDocId, dirName) ?: parentDocId
                                        }
                                        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                                        val existingFileUri = findSafChildUri(treeUri, parentDocId, fileName)
                                        if (!(skipExisting && existingFileUri != null)) {
                                            val targetFileUri = existingFileUri ?: DocumentsContract.createDocument(
                                                resolver,
                                                parentUri,
                                                "application/octet-stream",
                                                fileName
                                            )
                                            if (targetFileUri != null) {
                                                resolver.openOutputStream(targetFileUri, "wt")?.use { out ->
                                                    zis.copyTo(out, 64 * 1024)
                                                    out.flush()
                                                }
                                                restored++
                                            }
                                        }
                                    }
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                    if (encrypted) {
                        val drainBuf = ByteArray(16 * 1024)
                        while (decOrRaw.read(drainBuf) >= 0) { /* verify final AEAD GCM tag */ }
                    }
                }
                if (cleanSync) {
                    pruneExtraneousSafChildren(treeUri, rootDocId, "", expectedSafPaths)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (encrypted && RevPasswordKeyring.isWrongPasswordError(e)) {
                    error("ERR_WRONG_PASSWORD: Wrong password or corrupted encrypted folder archive")
                }
                throw e
            }
            onProgress(100, "restored", "$restored files")
            engine.appendAudit("path-restore", srcName, "ok", "Restored $restored SAF file(s)", "ERR_NONE")
            "Restored $restored file(s) back to selected folder"
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun queryRootDocMeta(docUri: Uri): Pair<String, String>? = runCatching {
        context.contentResolver.query(
            docUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                (c.getString(0) ?: "") to (c.getString(1) ?: "")
            } else null
        }
    }.getOrNull()

    private fun pruneExtraneousSafChildren(
        treeUri: Uri,
        docId: String,
        relPrefix: String,
        expectedPaths: Set<String>
    ) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val children = mutableListOf<Triple<String, String, String>>()
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val cid = c.getString(0) ?: continue
                val cname = c.getString(1) ?: continue
                val cmime = c.getString(2) ?: ""
                children.add(Triple(cid, cname, cmime))
            }
        }
        for ((childId, name, mime) in children) {
            val rel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
            val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (rel in expectedPaths) {
                    pruneExtraneousSafChildren(treeUri, childId, rel, expectedPaths)
                } else {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, childUri) }
                }
            } else if (rel !in expectedPaths) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, childUri) }
            }
        }
    }

    private fun collectSafFiles(
        treeUri: Uri,
        docId: String,
        relPrefix: String,
        includeHidden: Boolean,
        skipCache: Boolean,
        out: MutableList<Triple<String, Uri, Long>>,
        emptySubDirs: MutableList<Pair<String, Long>>
    ): Boolean {
        val cacheNames = setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        var hasEntries = false
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val childId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                val lastMod = runCatching { c.getLong(3) }.getOrDefault(0L)
                if (!includeHidden && name.startsWith(".")) continue
                if (skipCache && name.lowercase(Locale.US) in cacheNames) continue
                val rel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val childHas = collectSafFiles(treeUri, childId, rel, includeHidden, skipCache, out, emptySubDirs)
                    if (!childHas) {
                        emptySubDirs.add(rel to lastMod)
                    }
                    hasEntries = true
                } else {
                    if (skipCache && name.endsWith(".tmp", ignoreCase = true)) continue
                    out.add(Triple(rel, DocumentsContract.buildDocumentUriUsingTree(treeUri, childId), lastMod))
                    hasEntries = true
                }
            }
        }
        return hasEntries
    }

    private fun findSafChildUri(treeUri: Uri, parentDocId: String, displayName: String): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == displayName) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                }
            }
        }
        return null
    }

    private fun findOrCreateSafChildDir(treeUri: Uri, parentDocId: String, dirName: String): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == dirName && c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    return c.getString(0)
                }
            }
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val createdUri = runCatching {
            DocumentsContract.createDocument(context.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName)
        }.getOrNull() ?: return null
        return DocumentsContract.getDocumentId(createdUri)
    }
}
