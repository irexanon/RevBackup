package com.revbackup.core.phonedata

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.PathBackupRecord
import com.revbackup.core.privilege.SecurityValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Android Storage Access Framework (SAF) folder tree backup & restore engine.
 */
class RevSafTreeEngine(
    private val context: Context,
    private val localEngine: RevVaultStore
) {
    private val engine: RevVaultStore get() = localEngine
    private val stampFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    suspend fun backupSafFolderTree(
        treeUri: Uri,
        passphrase: String,
        includeHidden: Boolean = false,
        skipCache: Boolean = true,
        preserveTimestamps: Boolean = true,
        onProgress: (Int, String, String) -> Unit
    ): Result<PathBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val folderName = queryDisplayName(treeUri, rootDocUri) ?: treeDocId.substringAfterLast(':').ifBlank { "Folder" }

            val ts = stampFormat.format(Date())
            val slug = folderName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "saf_folder" }
            val outDir = File(engine.pathBackupsRoot, "${slug}_$ts").apply { mkdirs() }
            val zipFile = File(outDir, "path.zip")

            onProgress(10, "scanning", folderName)
            val entries = mutableListOf<Triple<String, Uri, Long>>()
            collectSafFiles(treeUri, treeDocId, "", includeHidden, skipCache, entries)
            if (entries.isEmpty()) {
                // Some providers return no children through SAF even though the folder has files.
                // For primary storage, fall back to reading the real directory (needs All-files access).
                val vol = treeDocId.substringBefore(':', "")
                val sub = treeDocId.substringAfter(':', "")
                if (vol == "primary") {
                    val dir = if (sub.isBlank()) android.os.Environment.getExternalStorageDirectory()
                    else File(android.os.Environment.getExternalStorageDirectory(), sub)
                    runCatching {
                        dir.walkTopDown()
                            .onEnter { d -> skipCache.not() || d.name.lowercase(Locale.US) !in setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp") }
                            .filter { it.isFile && (includeHidden || !it.name.startsWith(".")) }
                            .forEach { f ->
                                entries.add(Triple(f.relativeTo(dir).path.replace('\\', '/'), Uri.fromFile(f), f.lastModified()))
                            }
                    }
                }
            }
            if (entries.isEmpty()) error("ERR_EMPTY_FOLDER: Selected folder '$folderName' has no readable files.")

            onProgress(25, "archiving", folderName)
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                entries.forEachIndexed { idx, (relPath, fileUri, lastModified) ->
                    runCatching {
                        resolver.openInputStream(fileUri)?.use { bis ->
                            val ze = ZipEntry(relPath).apply {
                                if (preserveTimestamps && lastModified > 0L) time = lastModified
                            }
                            zos.putNextEntry(ze)
                            bis.copyTo(zos, 64 * 1024)
                            zos.closeEntry()
                        }
                    }
                    onProgress(25 + ((idx + 1) * 55 / entries.size), "archiving", relPath)
                }
            }

            val encrypted = passphrase.isNotBlank()
            val finalFile = if (encrypted) {
                onProgress(85, "encrypting", "aes-256-gcm")
                val enc = File(outDir, "path.zip.rvb2")
                engine.encryptFileAesGcmPublic(zipFile, enc, passphrase)
                zipFile.delete()
                enc
            } else zipFile

            val sha = engine.sha256Public(finalFile)
            val created = engine.nowIso()
            val manifest = JSONObject().apply {
                put("format_version", 2)
                put("source_path", "SAF/$folderName ($treeDocId)")
                put("saf_tree_uri", treeUri.toString())
                put("created_at", created)
                put("archive_file", finalFile.name)
                put("sha256", sha)
                put("size_bytes", finalFile.length())
                put("encrypted", encrypted)
                put("compression", "zip-deflate")
            }
            File(outDir, "manifest.json").writeText(manifest.toString(2))
            onProgress(100, "verified", folderName)
            engine.appendAudit("path-backup", folderName, "ok", "Archived ${entries.size} SAF file(s) (${com.revbackup.core.api.RevFormatters.formatBytes(finalFile.length())})", "ERR_NONE")

            PathBackupRecord(
                ref = outDir.absolutePath,
                sourcePath = "SAF/$folderName",
                createdAt = created,
                sizeBytes = finalFile.length(),
                encrypted = encrypted,
                compression = "zip"
            )
        }
    }

    suspend fun restoreSafFolderTree(
        ref: String,
        targetTreeUri: Uri?,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) error("ERR_BAD_REF: Manifest missing")
            val m = JSONObject(mf.readText())
            val uriStr = targetTreeUri?.toString() ?: m.optString("saf_tree_uri", "")
            if (uriStr.isBlank()) error("ERR_NO_URI: No target folder URI")
            val treeUri = Uri.parse(uriStr)

            val archiveFile = File(dir, m.optString("archive_file", "path.zip"))
            val encrypted = m.optBoolean("encrypted", false)
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(20, "verifying", archiveFile.name)
            val expectedSha = m.optString("sha256", "")
            if (expectedSha.isNotBlank() && engine.sha256Public(archiveFile) != expectedSha) {
                error("ERR_VERIFY: SHA-256 mismatch")
            }

            val tempZip = if (encrypted) {
                if (passphrase.isBlank()) error("ERR_PASSPHRASE_REQUIRED: Passphrase required")
                File(context.cacheDir, "saf_dec_${System.currentTimeMillis()}.zip").also {
                    engine.decryptFileAesGcmPublic(archiveFile, it, passphrase)
                }
            } else archiveFile

            val resolver = context.contentResolver
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            var restored = 0
            try {
                onProgress(50, "restoring", m.optString("source_path"))
                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && !entry.name.contains("..") && !entry.name.startsWith("/")) {
                            val parts = entry.name.split('/').filter { it.isNotBlank() }
                            if (parts.isNotEmpty()) {
                                val fileName = parts.last()
                                var parentDocId = rootDocId
                                for (dirName in parts.dropLast(1)) {
                                    parentDocId = findOrCreateSafChildDir(treeUri, parentDocId, dirName) ?: parentDocId
                                }
                                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                                val existingFileUri = findSafChildUri(treeUri, parentDocId, fileName)
                                val targetFileUri = existingFileUri ?: DocumentsContract.createDocument(
                                    resolver,
                                    parentUri,
                                    "application/octet-stream",
                                    fileName
                                )
                                if (targetFileUri != null) {
                                    resolver.openOutputStream(targetFileUri, "wt")?.use { zis.copyTo(it) }
                                    restored++
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                onProgress(100, "restored", "$restored files")
                engine.appendAudit("path-restore", m.optString("source_path"), "ok", "Restored $restored SAF file(s)", "ERR_NONE")
                "Restored $restored file(s) back to selected folder"
            } finally {
                if (encrypted) tempZip.delete()
            }
        }
    }

    private fun queryDisplayName(treeUri: Uri, docUri: Uri): String? = runCatching {
        context.contentResolver.query(
            docUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun collectSafFiles(
        treeUri: Uri,
        docId: String,
        relPrefix: String,
        includeHidden: Boolean,
        skipCache: Boolean,
        out: MutableList<Triple<String, Uri, Long>>
    ) {
        val cacheNames = setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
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
                    collectSafFiles(treeUri, childId, rel, includeHidden, skipCache, out)
                } else {
                    if (skipCache && name.endsWith(".tmp", ignoreCase = true)) continue
                    out.add(Triple(rel, DocumentsContract.buildDocumentUriUsingTree(treeUri, childId), lastMod))
                }
            }
        }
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
