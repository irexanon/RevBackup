package com.revbackup.core.engine

import android.content.Context
import android.os.Build
import android.os.Environment
import com.revbackup.core.privilege.RootShell
import java.util.Locale
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.core.privilege.SecurityValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Vault browsing, metadata notes/pinning, export-as-zip, folder backup/restore,
 * storage volumes, and encrypted config export/import.
 */
class RevVaultBrowserEngine(private val store: RevVaultStore) {
    private val context: Context get() = store.context
    private val backupsRoot: File get() = store.backupsRoot
    private val pathBackupsRoot: File get() = store.pathBackupsRoot
    private val configExportsDir: File get() = store.configExportsDir
    private val stateDir: File get() = store.stateDir
    private val configFile: File get() = store.configFile
    private val destsFile: File get() = store.destsFile
    private val remotesFile: File get() = store.remotesFile
    private val schedulesFile: File get() = store.schedulesFile
    private fun allBackupRoots(): List<File> = store.allBackupRoots()
    private fun nowIso(): String = store.nowIso()
    private fun stampNow(): String = store.stampNow
    private fun getStorageStats(dir: File = backupsRoot): Pair<Long, Long> = store.getStorageStats(dir)
    private fun calculateDirectorySize(dir: File): Long = store.calculateDirectorySize(dir)
    private fun encryptFileAesGcm(input: File, out: File, pass: String) = store.encryptFileAesGcmPublic(input, out, pass)
    private fun decryptFileAesGcm(input: File, out: File, pass: String) = store.decryptFileAesGcmPublic(input, out, pass)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)
    private fun deleteBackup(ref: String): Boolean = runCatching { File(ref).deleteRecursively() }.getOrDefault(false)
    private suspend fun appendAudit(op: String, target: String, status: String, detail: String, code: String = "") =
        store.appendAudit(op, target, status, detail, code)

    suspend fun exportAppBackupBundle(ref: String): Result<File> = exportDirectoryAsZip(ref, "app")

    suspend fun exportDirectoryAsZip(ref: String, prefix: String = "revbackup"): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            if (!dir.exists() || !dir.isDirectory) error("Backup directory missing")
            val slug = (dir.parentFile?.name?.takeIf { !it.startsWith(".") } ?: prefix)
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val outZip = File(context.cacheDir, "${slug}_${dir.name}.zip")
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
                dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                    zos.putNextEntry(ZipEntry(file.name))
                    BufferedInputStream(FileInputStream(file)).use { it.copyTo(zos, 64 * 1024) }
                    zos.closeEntry()
                }
            }
            outZip
        }
    }


    suspend fun listLocalBackups(packageFilter: String? = null): List<BackupRecord> = withContext(Dispatchers.IO) {
        val result = mutableListOf<BackupRecord>()
        val seenRefs = HashSet<String>()
        for (root in allBackupRoots()) {
            val pkgDirs = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
            for (pkgDir in pkgDirs) {
                if (packageFilter != null && pkgDir.name != packageFilter) continue
                val instances = pkgDir.listFiles()?.filter { it.isDirectory }.orEmpty()
                for (inst in instances) {
                    if (!seenRefs.add(inst.absolutePath)) continue
                    val manifestFile = File(inst, "manifest.json")
                    if (!manifestFile.exists()) continue
                runCatching {
                    val m = JSONObject(manifestFile.readText())
                    val sidecar = File(inst, "note.json")
                    val sideObj = if (sidecar.exists()) runCatching { JSONObject(sidecar.readText()) }.getOrNull() else null
                    val note = sideObj?.optString("note", m.optString("note", "")) ?: m.optString("note", "")
                    val tagsArr = sideObj?.optJSONArray("tags") ?: m.optJSONArray("tags")
                    val tags = buildList {
                        if (tagsArr != null) {
                            for (i in 0 until tagsArr.length()) add(tagsArr.optString(i))
                        }
                    }
                    val itemsArr = m.optJSONArray("items")
                    val items = buildList {
                        if (itemsArr != null) {
                            for (i in 0 until itemsArr.length()) add(itemsArr.optString(i))
                        } else add("apk")
                    }
                    result.add(
                        BackupRecord(
                            ref = inst.absolutePath,
                            packageName = m.optString("package", pkgDir.name),
                            label = m.optString("label", "").ifBlank { pkgDir.name },
                            versionName = m.optString("versionName", "1.0"),
                            versionCode = m.optLong("versionCode", 1L),
                            createdAt = m.optString("created_at", ""),
                            mode = m.optString("mode", "full"),
                            compression = m.optString("compression", "gzip"),
                            sizeBytes = m.optLong("size_bytes", calculateDirectorySize(inst)),
                            note = note,
                            tags = tags,
                            encrypted = m.optBoolean("encrypted", false),
                            locked = File(inst, ".protectedBackup").exists() || File(inst, ".locked").exists() || m.optBoolean("locked", false),
                            verified = true,
                            items = items,
                            pinned = File(inst, ".pinned").exists(),
                            dest = m.optString("dest", "local"),
                            userId = m.optInt("user", 0)
                        )
                    )
                }
            }
            }
        }
        val sorted = result.sortedByDescending { it.createdAt }
        if (packageFilter == null) {
            runCatching { store.indexRepository.syncSnapshots(sorted) }
        }
        sorted
    }

    suspend fun listCachedBackups(packageFilter: String? = null): List<BackupRecord> = withContext(Dispatchers.IO) {
        runCatching { store.indexRepository.getCachedSnapshots(packageFilter) }.getOrDefault(emptyList())
    }

    suspend fun setBackupPinned(ref: String, pinned: Boolean): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val inRoot = allBackupRoots().any { root ->
            runCatching { dir.canonicalPath.startsWith(root.canonicalPath) }.getOrDefault(false)
        }
        if (!dir.exists() || !inRoot) return@withContext false
        val marker = File(dir, ".pinned")
        if (pinned) marker.writeText("") else marker.delete()
        runCatching { listLocalBackups(dir.parentFile?.name).firstOrNull { it.ref == dir.absolutePath }?.let { store.indexRepository.upsertSnapshot(it) } }
        appendAudit("pin-set", dir.parentFile?.name ?: dir.name, "ok", if (pinned) "Pinned backup" else "Unpinned backup", "ERR_NONE")
        true
    }

    suspend fun setBackupLocked(ref: String, locked: Boolean): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val inRoot = allBackupRoots().any { root ->
            runCatching { dir.canonicalPath.startsWith(root.canonicalPath) }.getOrDefault(false)
        }
        if (!dir.exists() || !inRoot) return@withContext false
        val marker = File(dir, ".protectedBackup")
        val legacyMarker = File(dir, ".locked")
        if (locked) {
            marker.writeText("locked=${nowIso()}\n")
        } else {
            marker.delete()
            legacyMarker.delete()
        }
        runCatching { listLocalBackups(dir.parentFile?.name).firstOrNull { it.ref == dir.absolutePath }?.let { store.indexRepository.upsertSnapshot(it) } }
        appendAudit("lock-set", dir.parentFile?.name ?: dir.name, "ok", if (locked) "Locked snapshot against deletion/pruning" else "Unlocked snapshot", "ERR_NONE")
        true
    }

    suspend fun getLocalBackupDetailInfo(ref: String, passphrase: String = ""): BackupDetailInfo? = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return@withContext null
        runCatching {
            val rawM = JSONObject(mf.readText())
            val pkgName = rawM.optString("package", dir.parentFile?.name ?: dir.name)
            val effectivePass = passphrase.ifBlank { store.resolvePassphrase(pkgName) }
            val (m, isUnlocked) = RevSealedMetadata.unsealManifest(dir, rawM, effectivePass, strict = false)
            val arcName = m.optString("archive_file", "apk.zip")
            val arcFile = File(dir, arcName)
            val enc = m.optBoolean("encrypted", false)
            val metaArr = m.optJSONArray("items_meta")
            val itemInfos = if (metaArr != null && metaArr.length() > 0) {
                (0 until metaArr.length()).map { idx ->
                    val io = metaArr.getJSONObject(idx)
                    val f = File(dir, io.optString("archive"))
                    BackupDetailItemInfo(
                        type = io.optString("type", "apk"),
                        archive = io.optString("archive", arcName),
                        sha256 = io.optString("sha256", ""),
                        sizeBytes = if (f.exists()) f.length() else io.optLong("size", 0L)
                    )
                }
            } else {
                listOf(
                    BackupDetailItemInfo(
                        type = "apk",
                        archive = arcName,
                        sha256 = m.optString("sha256", ""),
                        sizeBytes = if (arcFile.exists()) arcFile.length() else m.optLong("size_bytes", 0L)
                    )
                )
            }
            val grantedCount = m.optJSONArray("granted_permissions")?.length() ?: 0
            BackupDetailInfo(
                ref = dir.absolutePath,
                createdAt = m.optString("created_at", ""),
                mode = m.optString("mode", "full"),
                userId = m.optInt("user", 0),
                sizeBytes = m.optLong("size_bytes", calculateDirectorySize(dir)),
                packageName = m.optString("package", dir.parentFile?.name ?: dir.name),
                label = m.optString("label", "").ifBlank { dir.parentFile?.name ?: dir.name },
                versionName = m.optString("versionName", "1.0"),
                versionCode = m.optLong("versionCode", 1L),
                deviceSdk = Build.VERSION.SDK_INT,
                deviceAbi = RootShell.primaryAbi(),
                deviceRoot = "Standard Mode",
                items = itemInfos,
                grantedPermsCount = grantedCount,
                encrypted = enc,
                locked = File(dir, ".protectedBackup").exists() || File(dir, ".locked").exists() || m.optBoolean("locked", false),
                unlocked = isUnlocked,
                hasAccessibilityService = (m.optJSONArray("accessibility_services")?.length() ?: 0) > 0,
                hasNotificationListener = (m.optJSONArray("notification_listeners")?.length() ?: 0) > 0,
                hasNotificationPolicyXml = m.optString("notification_policy_xml", "").isNotBlank(),
                sharedLibs = buildList {
                    m.optJSONArray("shared_libs")?.let { a -> for (idx in 0 until a.length()) add(a.optString(idx)) }
                }
            )
        }.getOrNull()
    }

    suspend fun updateBackupNote(ref: String, note: String, tags: List<String>): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val inRoot = allBackupRoots().any { root ->
            runCatching { dir.canonicalPath.startsWith(root.canonicalPath) }.getOrDefault(false)
        }
        if (!dir.exists() || !inRoot) return@withContext false
        val sidecar = JSONObject().apply {
            put("note", note)
            put("tags", JSONArray(tags))
        }
        File(dir, "note.json").writeText(sidecar.toString(2))
        runCatching { listLocalBackups(dir.parentFile?.name).firstOrNull { it.ref == dir.absolutePath }?.let { store.indexRepository.upsertSnapshot(it) } }
        appendAudit("note-set", dir.parentFile?.name ?: dir.name, "ok", "Updated note/tags", "ERR_NONE")
        true
    }


    suspend fun prunePathBackups(sourcePath: String, keep: Int): Int = withContext(Dispatchers.IO) {
        if (keep <= 0) return@withContext 0
        val matching = listPathBackups().filter { it.sourcePath == sourcePath }
        if (matching.size <= keep) return@withContext 0
        var removed = 0
        matching.drop(keep).forEach { rec ->
            if (deleteBackup(rec.ref)) removed++
        }
        if (removed > 0) {
            appendAudit("prune-path", sourcePath, "ok", "Pruned $removed old folder backup(s), kept $keep", "ERR_NONE")
        }
        removed
    }

    suspend fun backupPath(
        sourcePath: String,
        passphrase: String,
        includeHidden: Boolean = false,
        skipCache: Boolean = true,
        preserveTimestamps: Boolean = true,
        onProgress: (Int, String, String) -> Unit
    ): Result<PathBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            if (sourcePath.contains("..")) error("ERR_BAD_PATH: Path cannot contain '..'")
            val src = File(sourcePath)
            if (!src.exists()) error("ERR_NO_PATH: Path does not exist: $sourcePath")
            if (!src.canRead()) error("ERR_PERMISSION: Cannot read $sourcePath without root")

            val ts = stampNow()
            val slug = src.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "root" }
            val outDir = File(pathBackupsRoot, "${slug}_$ts").apply { mkdirs() }
            val zipFile = File(outDir, "path.zip")

            onProgress(15, "scanning", src.name)
            val cacheNames = setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp")
            var base = src
            var files = if (src.isFile) {
                listOf(src)
            } else {
                src.walkTopDown()
                    .onEnter { dir ->
                        if (dir == src) return@onEnter true
                        val n = dir.name
                        if (!includeHidden && n.startsWith(".")) return@onEnter false
                        if (skipCache && n.lowercase(Locale.US) in cacheNames) return@onEnter false
                        true
                    }
                    .filter { f ->
                        f.isFile && f.canRead() &&
                            (includeHidden || !f.name.startsWith(".")) &&
                            (!skipCache || !f.name.endsWith(".tmp", ignoreCase = true))
                    }
                    .toList()
            }
            if (files.isEmpty() && !src.isFile) {
                // Root fallback: the app user may not be able to read these files directly.
                // Copy the folder with root into app cache, make it readable, and archive the copy.
                val mirror = File(context.cacheDir, "rootmirror_${System.currentTimeMillis()}").apply { mkdirs() }
                val r = com.revbackup.core.privilege.RootShell.execRoot(
                    "cp -a '${src.absolutePath}/.' '${mirror.absolutePath}/' && chmod -R a+rX '${mirror.absolutePath}'",
                    timeoutSec = 600
                )
                if (r.exitCode == 0) {
                    base = mirror
                    files = mirror.walkTopDown()
                        .onEnter { dir ->
                            if (dir == mirror) return@onEnter true
                            val n = dir.name
                            if (!includeHidden && n.startsWith(".")) return@onEnter false
                            if (skipCache && n.lowercase(Locale.US) in cacheNames) return@onEnter false
                            true
                        }
                        .filter { f -> f.isFile && f.canRead() && (includeHidden || !f.name.startsWith(".")) }
                        .toList()
                }
            }
            if (files.isEmpty()) error("ERR_EMPTY_FOLDER: No matching files found in ${src.name}. " +
                if (includeHidden) "The folder is empty or unreadable." else "Hidden files (starting with '.') are skipped - turn on 'Include hidden files' if this folder only has those.")

            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                files.forEachIndexed { idx, file ->
                    val rel = if (src.isFile) file.name else file.relativeTo(base).path
                    val entry = ZipEntry(rel).apply {
                        if (preserveTimestamps) time = file.lastModified()
                    }
                    zos.putNextEntry(entry)
                    BufferedInputStream(FileInputStream(file)).use { it.copyTo(zos, 64 * 1024) }
                    zos.closeEntry()
                    onProgress(20 + ((idx + 1) * 55 / files.size.coerceAtLeast(1)), "archiving", rel)
                }
            }

            if (base != src) runCatching { base.deleteRecursively() }

            val encrypted = passphrase.isNotBlank()
            val finalFile = if (encrypted) {
                onProgress(80, "encrypting", "aes-256-gcm")
                val enc = File(outDir, "path.zip.rvb2")
                encryptFileAesGcm(zipFile, enc, passphrase)
                zipFile.delete()
                RevRecoveryKit.writeRecoveryKit(outDir, src.name, "zip", encrypted = true)
                enc
            } else {
                zipFile
            }

            val sha = sha256OfFile(finalFile)
            val created = nowIso()
            val manifest = JSONObject().apply {
                put("format_version", 2)
                put("source_path", sourcePath)
                put("created_at", created)
                put("archive_file", finalFile.name)
                put("sha256", sha)
                put("size_bytes", finalFile.length())
                put("encrypted", encrypted)
                put("compression", "zip-deflate")
                put("include_hidden", includeHidden)
                put("skip_cache", skipCache)
                put("preserve_timestamps", preserveTimestamps)
            }
            File(outDir, "manifest.json").writeText(manifest.toString(2))
            onProgress(100, "verified", src.name)
            appendAudit("path-backup", sourcePath, "ok", "Archived ${files.size} file(s) (${RevFormatters.formatBytes(finalFile.length())})", "ERR_NONE")

            PathBackupRecord(
                ref = outDir.absolutePath,
                sourcePath = sourcePath,
                createdAt = created,
                sizeBytes = finalFile.length(),
                encrypted = encrypted,
                compression = "zip"
            )
        }
    }

    suspend fun listPathBackups(): List<PathBackupRecord> = withContext(Dispatchers.IO) {
        allBackupRoots().flatMap { root ->
            val pathsDir = File(root, ".paths")
            pathsDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
                val mf = File(dir, "manifest.json")
                if (!mf.exists()) return@mapNotNull null
                runCatching {
                    val m = JSONObject(mf.readText())
                    PathBackupRecord(
                        ref = dir.absolutePath,
                        sourcePath = m.optString("source_path", dir.name),
                        createdAt = m.optString("created_at", ""),
                        sizeBytes = m.optLong("size_bytes", calculateDirectorySize(dir)),
                        encrypted = m.optBoolean("encrypted", false),
                        compression = m.optString("compression", "zip")
                    )
                }.getOrNull()
            }.orEmpty()
        }.distinctBy { it.ref }.sortedByDescending { it.createdAt }
    }

    suspend fun restorePathBackup(
        ref: String,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) error("ERR_BAD_REF: Path manifest missing")
            val m = JSONObject(mf.readText())
            val targetPath = m.optString("source_path")
            val archiveFile = File(dir, m.optString("archive_file", "path.zip"))
            val encrypted = m.optBoolean("encrypted", false)
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(25, "verifying", archiveFile.name)
            val expectedSha = m.optString("sha256", "")
            if (expectedSha.isNotBlank() && sha256OfFile(archiveFile) != expectedSha) {
                error("ERR_VERIFY: Path archive SHA-256 mismatch")
            }

            val tempZip = if (encrypted) {
                if (passphrase.isBlank()) error("ERR_PASSPHRASE_REQUIRED: Passphrase required")
                onProgress(45, "decrypting", "aes-256-gcm")
                File(context.cacheDir, "path_dec_${System.currentTimeMillis()}.zip").also {
                    decryptFileAesGcm(archiveFile, it, passphrase)
                }
            } else archiveFile

            try {
                val targetDir = File(targetPath).apply { mkdirs() }
                var count = 0
                onProgress(65, "restoring", targetPath)
                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val out = com.revbackup.core.privilege.SecurityValidators.requirePathUnderTarget(targetDir, entry.name)
                        if (!entry.isDirectory) {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { zis.copyTo(it, 64 * 1024) }
                            count++
                        } else {
                            out.mkdirs()
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                if (count == 0) {
                    error("ERR_EMPTY_ARCHIVE: Path backup archive contains no files")
                }
                onProgress(100, "restored", targetPath)
                appendAudit("path-restore", targetPath, "ok", "Restored $count file(s)", "ERR_NONE")
                "Restored $count file(s) to $targetPath"
            } finally {
                if (encrypted) tempZip.delete()
            }
        }
    }

    suspend fun listLocalVolumes(): List<StorageVolumeInfo> = withContext(Dispatchers.IO) {
        buildList {
            add(StorageVolumeInfo(stateDir.absolutePath, "App Vault Storage", false, "vault"))
            val ext = Environment.getExternalStorageDirectory()
            if (ext != null && ext.exists()) {
                add(StorageVolumeInfo(ext.absolutePath, "Internal Shared Storage", false, "primary"))
            }
            context.getExternalFilesDir(null)?.let {
                add(StorageVolumeInfo(it.absolutePath, "App External Files", false, "app_ext"))
            }
        }.distinctBy { it.path }
    }

    suspend fun listLocalDirectory(path: String): Pair<String?, List<DirectoryEntry>> = withContext(Dispatchers.IO) {
        val dir = File(path)
        val parent = dir.parentFile?.takeIf { it.canRead() }?.absolutePath
        val entries = dir.listFiles()?.map { f ->
            DirectoryEntry(
                name = f.name,
                path = f.absolutePath,
                isDirectory = f.isDirectory,
                sizeBytes = if (f.isFile) f.length() else 0L
            )
        }?.sortedWith(compareByDescending<DirectoryEntry> { it.isDirectory }.thenBy { it.name.lowercase(Locale.US) })
            .orEmpty()
        parent to entries
    }


    suspend fun exportEncryptedConfig(passphrase: String): Result<ConfigExportEntry> = withContext(Dispatchers.IO) {
        runCatching {
            if (passphrase.length < 4) error("Passphrase must be at least 4 characters")
            val bundle = JSONObject().apply {
                put("exported_at", nowIso())
                put("config", if (configFile.exists()) JSONObject(configFile.readText()) else JSONObject())
                put("dests", if (destsFile.exists()) JSONArray(destsFile.readText()) else JSONArray())
                put("remotes", if (remotesFile.exists()) JSONArray(remotesFile.readText()) else JSONArray())
                put("schedules", if (schedulesFile.exists()) JSONArray(schedulesFile.readText()) else JSONArray())
            }
            val tmpPlain = File(context.cacheDir, "cfg_export_${System.currentTimeMillis()}.json")
            tmpPlain.writeText(bundle.toString(2))
            val outFile = File(configExportsDir, "revbackup-config-${stampNow()}.vdbcfg.enc")
            try {
                encryptFileAesGcm(tmpPlain, outFile, passphrase)
            } finally {
                tmpPlain.delete()
            }
            appendAudit("config-export", outFile.name, "ok", "Exported encrypted configuration (${RevFormatters.formatBytes(outFile.length())})", "ERR_NONE")
            ConfigExportEntry(outFile.absolutePath, outFile.name, outFile.length())
        }
    }

    suspend fun listConfigExports(): List<ConfigExportEntry> = withContext(Dispatchers.IO) {
        configExportsDir.listFiles()?.filter { it.isFile }?.map { f ->
            ConfigExportEntry(f.absolutePath, f.name, f.length())
        }?.sortedByDescending { it.name }.orEmpty()
    }

    suspend fun importEncryptedConfig(ref: String, passphrase: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val enc = File(ref)
            if (!enc.exists()) error("ERR_BAD_REF: Config export file not found")
            val tmpPlain = File(context.cacheDir, "cfg_import_${System.currentTimeMillis()}.json")
            try {
                decryptFileAesGcm(enc, tmpPlain, passphrase)
                val obj = JSONObject(tmpPlain.readText())
                obj.optJSONObject("config")?.let { configFile.writeText(it.toString(2)) }
                obj.optJSONArray("dests")?.let { destsFile.writeText(it.toString(2)) }
                obj.optJSONArray("remotes")?.let { remotesFile.writeText(it.toString(2)) }
                obj.optJSONArray("schedules")?.let { schedulesFile.writeText(it.toString(2)) }
                appendAudit("config-import", enc.name, "ok", "Merged encrypted config archive", "ERR_NONE")
                "Imported configuration from ${enc.name}"
            } finally {
                tmpPlain.delete()
            }
        }
    }

}
