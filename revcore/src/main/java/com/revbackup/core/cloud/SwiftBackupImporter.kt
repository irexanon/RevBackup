package com.revbackup.core.cloud

import com.revbackup.core.archive.ArchiveCodecEngine
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import com.revbackup.core.store.UnifiedPhoneDataMeta
import com.revbackup.core.privilege.RootShell

import com.revbackup.core.installer.ApkBundleImporter

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import com.revbackup.core.model.ImportCandidate
import com.revbackup.core.model.ImportSourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Scanner and Importer/Restorer for unencrypted Swift Backup (org.swiftapps.swiftbackup) folders.
 * Supports:
 * - Direct local directories (/sdcard/SwiftBackup or custom path)
 * - SAF Document Tree URIs selected via the Android folder picker (Scoped Storage safe)
 *
 * Detects:
 * - Apps: base/split APKs (*.apk) + unencrypted data/ext/obb/media (*.tar.zst / *.tar.gz)
 * - Encrypted proprietary Swift Archives (*.sba): flagged transparently as encrypted (not silently skipped)
 * - Phone Data: SMS XML/JSON, Call Logs XML/JSON, Contacts VCF/JSON, Wallpapers
 */
class SwiftBackupImporter(
    private val context: Context,
    private val engine: com.revbackup.core.engine.RevVaultStore,
    private val installer: com.revbackup.core.installer.LocalPackageInstaller,
    private val phoneDataEngine: com.revbackup.core.phonedata.RevPhoneDataEngine
) {
    private val isoFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)

    suspend fun scanDirectory(path: String): List<ImportCandidate> = withContext(Dispatchers.IO) {
        val root = File(path)
        if (!root.exists() || !root.isDirectory) return@withContext emptyList()
        val out = mutableListOf<ImportCandidate>()

        val searchDirs = listOfNotNull(
            File(root, "apps").takeIf { it.isDirectory },
            File(root, "Apps").takeIf { it.isDirectory },
            File(root, "backups").takeIf { it.isDirectory },
            root
        ).distinctBy { it.absolutePath }

        val seenRefs = HashSet<String>()
        for (appsParent in searchDirs) {
            val subDirs = appsParent.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
            for (pkgDir in subDirs) {
                val leafCandidates = buildList {
                    val hasDirectFiles = pkgDir.listFiles()?.any {
                        it.isFile && (it.name.endsWith(".apk", true) || it.name.endsWith(".sba", true) ||
                            it.name.endsWith(".tar.zst", true) || it.name.endsWith(".tar.gz", true) ||
                            it.name.equals("app.xml", true) || it.name.equals("backup.xml", true))
                    } == true
                    if (hasDirectFiles) {
                        add(pkgDir)
                    } else {
                        pkgDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
                    }
                }
                for (dir in leafCandidates) {
                    if (!seenRefs.add(dir.absolutePath)) continue
                    val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
                    if (files.isEmpty()) continue
                    val hasApkOrTar = files.any {
                        it.name.endsWith(".apk", true) || it.name.endsWith(".tar.zst", true) ||
                            it.name.endsWith(".tar.gz", true) || it.name.endsWith(".sba", true)
                    }
                    if (!hasApkOrTar) continue

                    val isEnc = files.any { it.name.endsWith(".sba", true) || it.name.endsWith(".enc", true) } &&
                        files.none { it.name.endsWith(".apk", true) }
                    val meta = parseSwiftAppXml(files.firstOrNull { it.name.endsWith(".xml", true) })
                    val pkg = meta.first.ifBlank {
                        if (dir == pkgDir) pkgDir.name else dir.parentFile?.name ?: pkgDir.name
                    }
                    val label = meta.second.ifBlank { pkg }
                    val parts = buildList {
                        val apks = files.count { it.name.endsWith(".apk", true) }
                        if (apks > 0) add("$apks APK")
                        if (files.any { it.name.contains("data", true) && !it.name.endsWith(".sba", true) }) add("Data")
                        if (files.any { it.name.contains("ext", true) }) add("External")
                        if (files.any { it.name.contains("obb", true) }) add("OBB")
                        if (files.any { it.name.contains("media", true) }) add("Media")
                        if (files.any { it.name.endsWith(".sba", true) }) add("SBA encrypted")
                    }
                    out.add(
                        ImportCandidate(
                            ref = dir.absolutePath,
                            packageName = pkg,
                            label = label,
                            source = ImportSourceType.SWIFT_BACKUP,
                            encrypted = isEnc,
                            sizeBytes = files.sumOf { it.length() },
                            timestamp = isoFormat.format(Date(dir.lastModified())),
                            summary = parts.joinToString(" · "),
                            kind = "app"
                        )
                    )
                }
            }
        }

        // Detect Swift Backup SMS / Calls / Contacts / Wallpapers exports
        scanPhoneDataFiles(root, out)

        out.sortedWith(compareBy<ImportCandidate> { it.kind != "app" }.thenBy { it.label.lowercase(Locale.US) })
    }

    suspend fun scanSafTree(treeUri: Uri): List<ImportCandidate> = withContext(Dispatchers.IO) {
        val out = mutableListOf<ImportCandidate>()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val topChildren = listSafChildren(treeUri, rootDocId)

        // Look into Apps / apps / root children
        val appRoots = topChildren.filter {
            it.isDir && it.name.lowercase(Locale.US) in setOf("apps", "backups", "app")
        }.ifEmpty {
            listOf(SafChild(rootDocId, "Root", true, 0L, 0L))
        }

        for (appRoot in appRoots) {
            val entries = listSafChildren(treeUri, appRoot.docId).filter { it.isDir }
            for (pkgChild in entries.take(80)) {
                val childFiles = listSafChildren(treeUri, pkgChild.docId)
                val targetDirs = if (childFiles.any { !it.isDir && isSwiftPayloadFile(it.name) }) {
                    listOf(pkgChild to childFiles)
                } else {
                    childFiles.filter { it.isDir }.map { sub -> sub to listSafChildren(treeUri, sub.docId) }
                }
                for ((dirNode, files) in targetDirs) {
                    val payloadFiles = files.filter { !it.isDir && isSwiftPayloadFile(it.name) }
                    if (payloadFiles.isEmpty()) continue
                    val isEnc = payloadFiles.any { it.name.endsWith(".sba", true) } &&
                        payloadFiles.none { it.name.endsWith(".apk", true) }
                    val parts = buildList {
                        val apks = payloadFiles.count { it.name.endsWith(".apk", true) }
                        if (apks > 0) add("$apks APK")
                        if (payloadFiles.any { it.name.contains("data", true) }) add("Data")
                        if (payloadFiles.any { it.name.contains("ext", true) }) add("External")
                        if (payloadFiles.any { it.name.contains("obb", true) }) add("OBB")
                        if (payloadFiles.any { it.name.endsWith(".sba", true) }) add("SBA encrypted")
                    }
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, dirNode.docId)
                    out.add(
                        ImportCandidate(
                            ref = "saf::$treeUri::${dirNode.docId}",
                            packageName = pkgChild.name,
                            label = if (dirNode.docId == pkgChild.docId) pkgChild.name else "${pkgChild.name} (${dirNode.name})",
                            source = ImportSourceType.SWIFT_BACKUP,
                            encrypted = isEnc,
                            sizeBytes = payloadFiles.sumOf { it.size },
                            timestamp = if (dirNode.lastModified > 0L) isoFormat.format(Date(dirNode.lastModified)) else engine.nowIso(),
                            summary = parts.joinToString(" · "),
                            kind = "app"
                        )
                    )
                }
            }
        }

        // Also detect top-level XML/JSON/VCF Swift phone data exports inside SAF tree
        val phoneSubdirs = topChildren.filter {
            it.isDir && it.name.lowercase(Locale.US) in setOf("sms", "messages", "calls", "calllogs", "contacts", "wallpapers")
        }
        for (sub in phoneSubdirs) {
            val files = listSafChildren(treeUri, sub.docId).filter { !it.isDir }
            for (f in files) {
                val lower = f.name.lowercase(Locale.US)
                val kind = when {
                    lower.endsWith(".sba") -> null
                    lower.contains("sms") || sub.name.contains("sms", true) || sub.name.contains("message", true) -> "messages"
                    lower.contains("call") || sub.name.contains("call", true) -> "call_logs"
                    lower.contains("contact") || lower.endsWith(".vcf") -> "contacts"
                    lower.contains("wall") || lower.endsWith(".png") || lower.endsWith(".jpg") -> "wallpaper"
                    else -> null
                } ?: continue
                out.add(
                    ImportCandidate(
                        ref = "saf-file::$treeUri::${f.docId}::${f.name}",
                        packageName = f.name,
                        label = "${kind.replace('_', ' ').replaceFirstChar { it.uppercase() }} · ${f.name}",
                        source = ImportSourceType.SWIFT_BACKUP,
                        encrypted = false,
                        sizeBytes = f.size,
                        timestamp = if (f.lastModified > 0L) isoFormat.format(Date(f.lastModified)) else engine.nowIso(),
                        summary = "Swift ${kind.replace('_', ' ')} export",
                        kind = kind
                    )
                )
            }
        }

        out.sortedWith(compareBy<ImportCandidate> { it.kind != "app" }.thenBy { it.label.lowercase(Locale.US) })
    }

    suspend fun importAndRestoreCandidate(
        candidate: ImportCandidate,
        isRooted: Boolean,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val stageDir = File(context.cacheDir, "swift_import_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            if (candidate.encrypted) {
                error(
                    "This Swift Backup item uses proprietary encrypted '.sba' format. " +
                        "Disable cloud/file encryption in Swift Backup (or export unencrypted) to migrate & restore cleanly."
                )
            }

            if (candidate.ref.startsWith("saf-file::")) {
                val parts = candidate.ref.split("::", limit = 4)
                val treeUri = Uri.parse(parts[1])
                val docId = parts[2]
                val fileName = parts.getOrElse(3) { "export.xml" }
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val localFile = File(stageDir, fileName)
                context.contentResolver.openInputStream(docUri)?.use { inp ->
                    FileOutputStream(localFile).use { out -> inp.copyTo(out, 64 * 1024) }
                } ?: error("Cannot read SAF file $fileName")
                return@withContext restorePhoneDataFile(localFile, candidate.kind, onProgress)
            }

            if (candidate.kind != "app") {
                return@withContext restorePhoneDataFile(File(candidate.ref), candidate.kind, onProgress)
            }

            // App candidate (either SAF directory or local File directory)
            val workDir = File(stageDir, "payload").apply { mkdirs() }
            if (candidate.ref.startsWith("saf::")) {
                val parts = candidate.ref.split("::", limit = 3)
                val treeUri = Uri.parse(parts[1])
                val dirDocId = parts[2]
                val children = listSafChildren(treeUri, dirDocId).filter { !it.isDir }
                onProgress(15, "copying", candidate.label)
                children.forEachIndexed { idx, child ->
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.docId)
                    val dest = File(workDir, child.name)
                    context.contentResolver.openInputStream(docUri)?.use { inp ->
                        FileOutputStream(dest).use { out -> inp.copyTo(out, 64 * 1024) }
                    }
                    onProgress(15 + ((idx + 1) * 20 / children.size.coerceAtLeast(1)), "staging", child.name)
                }
            } else {
                val srcDir = File(candidate.ref)
                if (!srcDir.exists()) error("Swift Backup folder missing: ${candidate.ref}")
                onProgress(20, "reading", srcDir.name)
                srcDir.listFiles()?.filter { it.isFile }?.forEach { f ->
                    f.copyTo(File(workDir, f.name), overwrite = true)
                }
            }

            val files = workDir.listFiles()?.filter { it.isFile }.orEmpty()
            val apkFiles = files.filter { it.name.endsWith(".apk", true) }
                .sortedWith(compareByDescending<File> { it.name.equals("base.apk", true) }.thenBy { it.name })
            val dataArchives = files.filter {
                it.name.endsWith(".tar.zst", true) || it.name.endsWith(".tar.gz", true) || it.name.endsWith(".tgz", true)
            }

            val pkg = candidate.packageName
            val notes = mutableListOf<String>()

            if (apkFiles.isNotEmpty()) {
                onProgress(40, "installing-apk", pkg)
                val bundleImporter = ApkBundleImporter(context, installer)
                val msg = bundleImporter.installFromFiles(pkg, apkFiles, null) { pct, ph, itm ->
                    onProgress(40 + (pct / 3), ph, itm)
                }.getOrThrow()
                notes.add(msg)
            }

            // Extract unencrypted data/ext/obb/media .tar.zst / .tar.gz archives
            for (arc in dataArchives) {
                val lower = arc.name.lowercase(Locale.US)
                onProgress(78, "extracting", arc.name)
                when {
                    lower.contains("obb") -> {
                        val dest = File(Environment.getExternalStorageDirectory(), "Android/obb/$pkg")
                        val cnt = ArchiveCodecEngine.extractArchiveAuto(arc, dest).getOrDefault(0)
                        if (cnt > 0) notes.add("$cnt OBB file(s)")
                    }
                    lower.contains("media") -> {
                        val dest = File(Environment.getExternalStorageDirectory(), "Android/media/$pkg")
                        val cnt = ArchiveCodecEngine.extractArchiveAuto(arc, dest).getOrDefault(0)
                        if (cnt > 0) notes.add("$cnt media file(s)")
                    }
                    lower.contains("ext") && isRooted -> {
                        val safePkg = com.revbackup.core.privilege.SecurityValidators.requireValidPackageName(pkg)
                        val tmpExt = File(stageDir, "ext_out").apply { mkdirs() }
                        val cnt = ArchiveCodecEngine.extractArchiveAuto(arc, tmpExt).getOrDefault(0)
                        if (cnt > 0) {
                            val target = "/sdcard/Android/data/$safePkg"
                            RootShell.execRootArgs(
                                "mkdir -p \"\$1\" && cp -a \"\$2/.\" \"\$1/\"",
                                listOf(target, tmpExt.absolutePath),
                                timeoutSec = 30
                            )
                            notes.add("$cnt external data file(s)")
                        }
                    }
                    lower.contains("data") && isRooted -> {
                        val safePkg = com.revbackup.core.privilege.SecurityValidators.requireValidPackageName(pkg)
                        val tmpData = File(stageDir, "data_out").apply { mkdirs() }
                        val cnt = ArchiveCodecEngine.extractArchiveAuto(arc, tmpData).getOrDefault(0)
                        if (cnt > 0) {
                            val restoreRes = RootShell.execRootArgs(
                                "PKG=\"\$1\"; SRC=\"\$2\"; " +
                                    "UID=\$(dumpsys package \"\$PKG\" | awk -F= '/userId=/{print \$2; exit}' | tr -d ' \\r'); " +
                                    "DEST=\"/data/data/\$PKG\"; [ -d \"/data/user/0/\$PKG\" ] && DEST=\"/data/user/0/\$PKG\"; " +
                                    "mkdir -p \"\$DEST\" && cp -a \"\$SRC/.\" \"\$DEST/\" && " +
                                    "if [ -n \"\$UID\" ]; then chown -R \"\$UID:\$UID\" \"\$DEST\"; fi && " +
                                    "restorecon -RF \"\$DEST\" 2>/dev/null || true",
                                listOf(safePkg, tmpData.absolutePath),
                                timeoutSec = 45
                            )
                            if (restoreRes.exitCode == 0) notes.add("$cnt app data file(s) restored")
                        }
                    }
                }
            }

            if (notes.isEmpty()) {
                notes.add("Imported Swift Backup metadata for $pkg (grant Root for /data/data restore)")
            }
            val summary = notes.joinToString(" · ")
            engine.appendAudit("swift-import", pkg, "ok", summary, "ERR_NONE")
            onProgress(100, "restored", pkg)
            Result.success(summary)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private suspend fun restorePhoneDataFile(
        file: File,
        kind: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = runCatching {
        if (!file.exists()) error("File not found: ${file.name}")
        val lower = file.name.lowercase(Locale.US)
        val rawFile = if (lower.endsWith(".zst")) {
            onProgress(35, "decompressing", file.name)
            File(file.parentFile, file.name.removeSuffix(".zst")).also { out ->
                ArchiveCodecEngine.decompressZstFile(file, out).getOrThrow()
            }
        } else file

        onProgress(60, "importing", kind)
        when (kind) {
            "contacts" -> {
                val text = rawFile.readText()
                val arr = parseContactsToJson(text, rawFile.name)
                if (arr.length() == 0) error("No contacts found in ${file.name}")
                val outBackup = createImportSpecialBundle("contacts", mapOf("contacts.json" to arr.toString(2)))
                return@runCatching phoneDataEngine.restoreSpecialLocal(outBackup.absolutePath, listOf("contacts"), "", onProgress).getOrThrow()
            }
            "call_logs" -> {
                val arr = parseCallLogsXmlOrJson(rawFile.readText())
                if (arr.length() == 0) error("No call log records parsed from ${file.name}")
                val outBackup = createImportSpecialBundle("call_logs", mapOf("call_logs.json" to arr.toString(2)))
                return@runCatching phoneDataEngine.restoreSpecialLocal(outBackup.absolutePath, listOf("call_logs"), "", onProgress).getOrThrow()
            }
            "messages" -> {
                val arr = parseSmsXmlOrJson(rawFile.readText())
                if (arr.length() == 0) error("No SMS messages parsed from ${file.name}")
                val outBackup = createImportSpecialBundle("messages", mapOf("messages_sms.json" to arr.toString(2), "messages_sms.xml" to rawFile.readText()))
                onProgress(100, "imported", "${arr.length()} SMS imported to vault")
                "Imported ${arr.length()} SMS from Swift Backup into RevBackup vault (ref: ${outBackup.name})."
            }
            "wallpaper" -> {
                val outBackup = createImportSpecialBundle("wallpaper", emptyMap(), rawWallpaper = rawFile)
                return@runCatching phoneDataEngine.restoreSpecialLocal(outBackup.absolutePath, listOf("wallpaper"), "", onProgress).getOrThrow()
            }
            else -> error("Imported ${file.name}")
        }
    }

    private suspend fun createImportSpecialBundle(
        category: String,
        textFiles: Map<String, String>,
        rawWallpaper: File? = null
    ): File {
        val startMs = System.currentTimeMillis()
        val outDir = engine.unifiedStore.allocateBackupDir(BackupKind.PHONE_DATA, "swift_$category")
        val zipFile = File(outDir, "special.zip")
        java.util.zip.ZipOutputStream(zipFile.outputStream().buffered()).use { zos ->
            textFiles.forEach { (name, content) ->
                zos.putNextEntry(java.util.zip.ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            if (rawWallpaper != null && rawWallpaper.exists()) {
                zos.putNextEntry(java.util.zip.ZipEntry("home_wallpaper.png"))
                rawWallpaper.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        val nowMs = System.currentTimeMillis()
        val created = UnifiedManifestCodec.formatMsToIso(nowMs)
        val sha = engine.sha256Public(zipFile)
        engine.unifiedStore.commitBackup(
            dir = outDir,
            manifest = UnifiedManifest(
                backupId = outDir.name,
                ref = outDir.absolutePath,
                kind = BackupKind.PHONE_DATA,
                scopeId = category,
                title = "Swift Import ($category)",
                createdAt = created,
                createdAtMs = nowMs,
                mode = "swift-import",
                compression = "zip-deflate",
                encrypted = false,
                sizeBytes = zipFile.length(),
                parts = listOf(
                    UnifiedBackupPart(
                        partId = category,
                        archiveFile = zipFile.name,
                        sha256 = sha,
                        sizeBytes = zipFile.length(),
                        status = PartStatus.SUCCESS,
                        durationMs = (nowMs - startMs).coerceAtLeast(1L)
                    )
                ),
                phoneDataMeta = UnifiedPhoneDataMeta(
                    categories = listOf(category),
                    portableJson = true
                )
            ),
            extraRawFields = JSONObject().put("engine", "revbackup-swift-import")
        )
        return outDir
    }

    private fun scanPhoneDataFiles(root: File, out: MutableList<ImportCandidate>) {
        val folders = listOf("sms", "messages", "calls", "call_logs", "contacts", "wallpapers")
        folders.forEach { subName ->
            val sub = File(root, subName)
            if (sub.isDirectory) {
                sub.listFiles()?.filter { it.isFile }?.forEach { f ->
                    val lower = f.name.lowercase(Locale.US)
                    val kind = when {
                        lower.contains("sms") || subName in setOf("sms", "messages") -> "messages"
                        lower.contains("call") || subName in setOf("calls", "call_logs") -> "call_logs"
                        lower.contains("contact") || lower.endsWith(".vcf") -> "contacts"
                        lower.contains("wall") || lower.endsWith(".png") || lower.endsWith(".jpg") -> "wallpaper"
                        else -> return@forEach
                    }
                    out.add(
                        ImportCandidate(
                            ref = f.absolutePath,
                            packageName = f.name,
                            label = "${kind.replace('_', ' ').replaceFirstChar { it.uppercase() }} · ${f.name}",
                            source = ImportSourceType.SWIFT_BACKUP,
                            encrypted = lower.endsWith(".sba"),
                            sizeBytes = f.length(),
                            timestamp = isoFormat.format(Date(f.lastModified())),
                            summary = "Swift ${kind.replace('_', ' ')} backup",
                            kind = kind
                        )
                    )
                }
            }
        }
    }

    private fun parseSwiftAppXml(xmlFile: File?): Pair<String, String> {
        if (xmlFile == null || !xmlFile.exists()) return "" to ""
        return runCatching {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(xmlFile.reader())
            var pkg = ""
            var label = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val attrPkg = parser.getAttributeValue(null, "packageName")
                        ?: parser.getAttributeValue(null, "package")
                    val attrLabel = parser.getAttributeValue(null, "appName")
                        ?: parser.getAttributeValue(null, "label")
                        ?: parser.getAttributeValue(null, "name")
                    if (!attrPkg.isNullOrBlank()) pkg = attrPkg
                    if (!attrLabel.isNullOrBlank()) label = attrLabel
                }
                event = parser.next()
            }
            pkg to label
        }.getOrDefault("" to "")
    }

    private fun parseSmsXmlOrJson(text: String): JSONArray {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) return runCatching { JSONArray(trimmed) }.getOrDefault(JSONArray())
        val arr = JSONArray()
        runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(trimmed.reader())
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.equals("sms", ignoreCase = true)) {
                    val address = parser.getAttributeValue(null, "address").orEmpty()
                    val body = parser.getAttributeValue(null, "body").orEmpty()
                    val date = parser.getAttributeValue(null, "date")?.toLongOrNull() ?: System.currentTimeMillis()
                    val type = parser.getAttributeValue(null, "type")?.toIntOrNull() ?: 1
                    arr.put(JSONObject().apply {
                        put("address", address)
                        put("body", body)
                        put("date", date)
                        put("type", type)
                        put("read", parser.getAttributeValue(null, "read")?.toIntOrNull() ?: 1)
                    })
                }
                event = parser.next()
            }
        }
        return arr
    }

    private fun parseCallLogsXmlOrJson(text: String): JSONArray {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) return runCatching { JSONArray(trimmed) }.getOrDefault(JSONArray())
        val arr = JSONArray()
        runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(trimmed.reader())
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.equals("call", ignoreCase = true)) {
                    arr.put(JSONObject().apply {
                        put("number", parser.getAttributeValue(null, "number").orEmpty())
                        put("cached_name", parser.getAttributeValue(null, "contact_name").orEmpty())
                        put("type", parser.getAttributeValue(null, "type")?.toIntOrNull() ?: 1)
                        put("date", parser.getAttributeValue(null, "date")?.toLongOrNull() ?: 0L)
                        put("duration", parser.getAttributeValue(null, "duration")?.toLongOrNull() ?: 0L)
                    })
                }
                event = parser.next()
            }
        }
        return arr
    }

    private fun parseContactsToJson(text: String, fileName: String): JSONArray {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) return runCatching { JSONArray(trimmed) }.getOrDefault(JSONArray())
        // Basic vCard (.vcf) parser
        val arr = JSONArray()
        var currentName = ""
        var phones = JSONArray()
        var emails = JSONArray()
        trimmed.lines().forEach { line ->
            val l = line.trim()
            when {
                l.equals("BEGIN:VCARD", ignoreCase = true) -> {
                    currentName = ""
                    phones = JSONArray()
                    emails = JSONArray()
                }
                l.startsWith("FN:", ignoreCase = true) -> currentName = l.substringAfter(':').trim()
                l.startsWith("TEL", ignoreCase = true) -> {
                    val num = l.substringAfter(':').trim()
                    if (num.isNotBlank()) phones.put(JSONObject().put("number", num).put("type", 2))
                }
                l.startsWith("EMAIL", ignoreCase = true) -> {
                    val em = l.substringAfter(':').trim()
                    if (em.isNotBlank()) emails.put(JSONObject().put("address", em).put("type", 1))
                }
                l.equals("END:VCARD", ignoreCase = true) -> {
                    if (currentName.isNotBlank() || phones.length() > 0) {
                        arr.put(JSONObject().apply {
                            put("display_name", currentName)
                            put("phones", phones)
                            put("emails", emails)
                        })
                    }
                }
            }
        }
        return arr
    }

    private data class SafChild(
        val docId: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val lastModified: Long
    )

    private fun listSafChildren(treeUri: Uri, docId: String): List<SafChild> {
        val out = mutableListOf<SafChild>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val sz = runCatching { c.getLong(3) }.getOrDefault(0L)
                    val lm = runCatching { c.getLong(4) }.getOrDefault(0L)
                    out.add(SafChild(id, name, mime == DocumentsContract.Document.MIME_TYPE_DIR, sz, lm))
                }
            }
        }
        return out
    }

    private fun isSwiftPayloadFile(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".apk") ||
            lower.endsWith(".tar.zst") ||
            lower.endsWith(".tar.gz") ||
            lower.endsWith(".tgz") ||
            lower.endsWith(".sba") ||
            lower == "app.xml" ||
            lower == "backup.xml"
    }
}
