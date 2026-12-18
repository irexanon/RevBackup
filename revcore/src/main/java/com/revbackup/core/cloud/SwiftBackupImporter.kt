package com.revbackup.core.cloud

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import com.revbackup.core.archive.ArchiveCodecEngine
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.ApkBundleImporter
import com.revbackup.core.model.ImportCandidate
import com.revbackup.core.model.ImportSourceType
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.SecurityValidators
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import com.revbackup.core.store.UnifiedPhoneDataMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Multi-format scanner and importer/restorer for:
 * - Swift Backup v4/v5 (`org.swiftapps.swiftbackup`: `.apk`, `.app`, `.splits`, `.tar.zst`, `.tar.gz`, `.dat`, `.extdat`, `.exp`, `.med`, `app.xml`)
 * - Neo-Backup (`com.machiav3lli.backup`: `properties.json`, `base.apk`, `user.tar.zst`, `user_de.tar.zst`, `data.tar.zst`, `obb.tar.zst`, `media.tar.zst`)
 * - Android-DataBackup (`com.xayah.databackup`: `config.json`, `apk.tar*`, `user.tar*`, `user_de.tar*`, `data.tar*`, `obb.tar*`, `media.tar*`)
 *
 * Supports:
 * - Direct local directories and SAF Document Tree URIs
 * - Multi-user (`targetUserId`) APK installation, per-user UID lookup, CE + DE data restore,
 *   cache GID (`uid + 10_000`) & FUSE external/OBB/media GIDs (`1078`/`1079`/`1023`), SELinux `restorecon -RF`,
 *   and optional SSAID restoration.
 */
class SwiftBackupImporter(
    private val context: Context,
    private val engine: com.revbackup.core.engine.RevVaultStore,
    private val installer: com.revbackup.core.installer.LocalPackageInstaller,
    private val phoneDataEngine: com.revbackup.core.phonedata.RevPhoneDataEngine
) {
    private val isoFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)

    private data class ParsedImportMeta(
        val packageName: String = "",
        val label: String = "",
        val ssaid: String = ""
    )

    suspend fun scanDirectory(
        path: String,
        preferredSource: ImportSourceType = ImportSourceType.SWIFT_BACKUP
    ): List<ImportCandidate> = withContext(Dispatchers.IO) {
        val root = File(path)
        if (!root.exists() || !root.isDirectory) return@withContext emptyList()
        val out = mutableListOf<ImportCandidate>()

        val accountBackupDirs = File(root, "accounts").takeIf { it.isDirectory }
            ?.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.flatMap { acc ->
                listOfNotNull(
                    File(acc, "backups/apps/local").takeIf { it.isDirectory },
                    File(acc, "backups/apps").takeIf { it.isDirectory },
                    File(acc, "apps").takeIf { it.isDirectory },
                    File(acc, "backups").takeIf { it.isDirectory },
                    acc
                )
            }.orEmpty()

        val searchDirs = (
            accountBackupDirs + listOfNotNull(
                File(root, "backups/apps/local").takeIf { it.isDirectory },
                File(root, "backups/apps").takeIf { it.isDirectory },
                File(root, "apps").takeIf { it.isDirectory },
                File(root, "Apps").takeIf { it.isDirectory },
                File(root, "backups").takeIf { it.isDirectory },
                File(root, "project").takeIf { it.isDirectory },
                File(root, "data").takeIf { it.isDirectory },
                root
            )
            ).distinctBy { it.absolutePath }

        fun collectLeafDirs(dir: File, depth: Int, maxDepth: Int = 5, acc: MutableList<File>) {
            if (!dir.isDirectory || dir.name.startsWith(".")) return
            val entries = dir.listFiles().orEmpty()
            val hasPayload = entries.any { it.isFile && isImportPayloadFile(it.name) }
            if (hasPayload) {
                acc.add(dir)
                return
            }
            if (depth >= maxDepth) return
            for (child in entries) {
                if (child.isDirectory && !child.name.startsWith(".")) {
                    collectLeafDirs(child, depth + 1, maxDepth, acc)
                }
            }
        }

        val seenRefs = HashSet<String>()
        for (appsParent in searchDirs) {
            val subDirs = appsParent.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
            for (pkgDir in subDirs) {
                val leafCandidates = mutableListOf<File>().also { collectLeafDirs(pkgDir, depth = 0, maxDepth = 5, acc = it) }
                for (dir in leafCandidates) {
                    if (!seenRefs.add(dir.absolutePath)) continue
                    val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
                    if (files.isEmpty()) continue
                    if (files.none { isArchiveOrApkPayload(it.name) }) continue

                    val detectedSource = detectSourceType(files, preferredSource)
                    val hasClearPayload = files.any {
                        val l = it.name.lowercase(Locale.US)
                        l.endsWith(".apk") || l.endsWith(".app") || l.endsWith(".splits") ||
                            ((l.endsWith(".tar.zst") || l.endsWith(".tar.gz") || l.endsWith(".tar.lz4") ||
                                l.endsWith(".tgz") || l.endsWith(".dat") || l.endsWith(".extdat") ||
                                l.endsWith(".exp") || l.endsWith(".med")) && !l.endsWith(".enc"))
                    }
                    val isEnc = files.any {
                        val l = it.name.lowercase(Locale.US)
                        l.endsWith(".sba") || l.endsWith(".enc") || l.endsWith(".rvb2")
                    } && !hasClearPayload

                    val meta = parseMetadataFromFiles(files)
                    val pkg = meta.packageName.ifBlank {
                        when {
                            dir.name.contains('.') -> dir.name
                            dir.parentFile?.name?.contains('.') == true -> dir.parentFile!!.name
                            else -> pkgDir.name
                        }
                    }
                    val label = meta.label.ifBlank { pkg }
                    val parts = summarizePayloadParts(files)
                    out.add(
                        ImportCandidate(
                            ref = dir.absolutePath,
                            packageName = pkg,
                            label = label,
                            source = detectedSource,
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

        // Detect SMS / Calls / Contacts / Wallpapers exports
        scanPhoneDataFiles(root, out, preferredSource)

        out.sortedWith(compareBy<ImportCandidate> { it.kind != "app" }.thenBy { it.label.lowercase(Locale.US) })
    }

    suspend fun scanSafTree(treeUri: Uri): List<ImportCandidate> = withContext(Dispatchers.IO) {
        val out = mutableListOf<ImportCandidate>()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val topChildren = listSafChildren(treeUri, rootDocId)

        val appRoots = topChildren.filter {
            it.isDir && it.name.lowercase(Locale.US) in setOf("apps", "backups", "app", "data")
        }.ifEmpty {
            listOf(SafChild(rootDocId, "Root", true, 0L, 0L))
        }

        for (appRoot in appRoots) {
            val entries = listSafChildren(treeUri, appRoot.docId).filter { it.isDir }
            for (pkgChild in entries.take(120)) {
                val childFiles = listSafChildren(treeUri, pkgChild.docId)
                val targetDirs = if (childFiles.any { !it.isDir && isImportPayloadFile(it.name) }) {
                    listOf(pkgChild to childFiles)
                } else {
                    childFiles.filter { it.isDir }.map { sub -> sub to listSafChildren(treeUri, sub.docId) }
                }
                for ((dirNode, files) in targetDirs) {
                    val payloadFiles = files.filter { !it.isDir && isImportPayloadFile(it.name) }
                    if (payloadFiles.none { isArchiveOrApkPayload(it.name) }) continue
                    val isEnc = payloadFiles.any {
                        it.name.endsWith(".sba", true) || it.name.endsWith(".enc", true) || it.name.endsWith(".rvb2", true)
                    } && payloadFiles.none { it.name.endsWith(".apk", true) || it.name.endsWith(".app", true) }
                    val parts = buildList {
                        val apks = payloadFiles.count {
                            it.name.endsWith(".apk", true) || it.name.endsWith(".app", true) ||
                                it.name.endsWith(".splits", true) || it.name.startsWith("apk.tar", true)
                        }
                        if (apks > 0) add("$apks APK")
                        if (payloadFiles.any { isPrivateDataArchiveName(it.name) }) add("Data")
                        if (payloadFiles.any { isExternalDataArchiveName(it.name) }) add("External")
                        if (payloadFiles.any { isObbArchiveName(it.name) }) add("OBB")
                        if (payloadFiles.any { isMediaArchiveName(it.name) }) add("Media")
                        if (payloadFiles.any { it.name.endsWith(".sba", true) }) add("SBA encrypted")
                    }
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
        password: String = "",
        includeSsaid: Boolean = false,
        targetUserId: Int = 0,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val stageDir = File(context.cacheDir, "swift_import_${System.nanoTime()}").apply { mkdirs() }
        val effectiveUserId = if (targetUserId >= 0) targetUserId else 0
        try {
            if (candidate.ref.startsWith("saf-file::")) {
                val parts = candidate.ref.split("::", limit = 4)
                val treeUri = Uri.parse(parts[1])
                val docId = parts[2]
                val fileName = RevSecurityGuards.sanitizeArchiveEntry(parts.getOrElse(3) { "export.xml" }) ?: "export.xml"
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val localFile = RevSecurityGuards.requirePathUnderTarget(stageDir.canonicalFile, fileName)
                context.contentResolver.openInputStream(docUri)?.use { inp ->
                    FileOutputStream(localFile).use { out -> inp.copyTo(out, 64 * 1024) }
                } ?: error("Cannot read SAF file $fileName")
                return@withContext restorePhoneDataFile(localFile, candidate.kind, onProgress)
            }

            if (candidate.kind != "app") {
                return@withContext restorePhoneDataFile(File(candidate.ref), candidate.kind, onProgress)
            }

            val workDir = File(stageDir, "payload").apply { mkdirs() }
            val canonicalWork = workDir.canonicalFile
            if (candidate.ref.startsWith("saf::")) {
                val parts = candidate.ref.split("::", limit = 3)
                val treeUri = Uri.parse(parts[1])
                val dirDocId = parts[2]
                val children = listSafChildren(treeUri, dirDocId).filter { !it.isDir }
                onProgress(15, "copying", candidate.label)
                children.forEachIndexed { idx, child ->
                    val safeName = RevSecurityGuards.sanitizeArchiveEntry(child.name) ?: return@forEachIndexed
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.docId)
                    val dest = RevSecurityGuards.requirePathUnderTarget(canonicalWork, safeName)
                    dest.parentFile?.mkdirs()
                    context.contentResolver.openInputStream(docUri)?.use { inp ->
                        FileOutputStream(dest).use { out -> inp.copyTo(out, 64 * 1024) }
                    }
                    onProgress(15 + ((idx + 1) * 20 / children.size.coerceAtLeast(1)), "staging", safeName)
                }
            } else {
                val srcDir = File(candidate.ref)
                if (!srcDir.exists()) error("Import folder missing: ${candidate.ref}")
                onProgress(20, "reading", srcDir.name)
                srcDir.listFiles()?.filter { it.isFile }?.forEach { f ->
                    val safeName = RevSecurityGuards.sanitizeArchiveEntry(f.name) ?: return@forEach
                    val dest = RevSecurityGuards.requirePathUnderTarget(canonicalWork, safeName)
                    f.copyTo(dest, overwrite = true)
                }
            }

            val rawFiles = workDir.listFiles()?.filter { it.isFile }.orEmpty()
            val hasOnlySba = rawFiles.any { it.name.endsWith(".sba", true) } &&
                rawFiles.none {
                    val l = it.name.lowercase(Locale.US)
                    l.endsWith(".apk") || l.endsWith(".app") || l.endsWith(".tar.zst") ||
                        l.endsWith(".tar.gz") || l.endsWith(".tar.lz4") || l.endsWith(".dat") || l.endsWith(".rvb2")
                }
            if (hasOnlySba) {
                error(
                    "This Swift Backup item uses proprietary encrypted '.sba' format. " +
                        "Disable cloud/file encryption in Swift Backup (or export unencrypted) to migrate & restore cleanly."
                )
            }

            // Unwrap any .rvb2 encrypted archives if password was provided
            val preparedFiles = mutableListOf<File>()
            for (f in rawFiles) {
                if (f.name.endsWith(".rvb2", true)) {
                    if (password.isBlank()) {
                        error("ERR_PASSPHRASE_REQUIRED: Enter backup password to decrypt '${f.name}'.")
                    }
                    val plainOut = File(workDir, f.name.removeSuffix(".rvb2").removeSuffix(".RVB2"))
                    RevVaultCrypto.openDecryptingStream(f, password).use { decIn ->
                        BufferedOutputStream(FileOutputStream(plainOut)).use { out ->
                            decIn.copyTo(out, 64 * 1024)
                        }
                    }
                    preparedFiles.add(plainOut)
                } else if (f.name.endsWith(".enc", true) && rawFiles.none { !it.name.endsWith(".enc", true) && isArchiveOrApkPayload(it.name) }) {
                    error("Encrypted third-party archive '${f.name}' detected. Export an unencrypted backup from ${candidate.source.label} to migrate.")
                } else {
                    preparedFiles.add(f)
                }
            }

            val parsedMeta = parseMetadataFromFiles(preparedFiles)
            val pkg = parsedMeta.packageName.ifBlank { candidate.packageName }
            val safePkg = SecurityValidators.requireValidPackageName(pkg)
            if (RevSecurityGuards.isProtectedDaemonTarget(safePkg, if (isRooted) "root" else "standard", context.packageName)) {
                error("Refusing to overwrite protected package '$safePkg'")
            }

            // Collect APKs: direct *.apk, Swift *.app (base APK) / *.splits (zip of split APKs), and DataBackup apk.tar*
            val apkStageDir = File(stageDir, "apks").apply { mkdirs() }
            preparedFiles.forEach { f ->
                val lower = f.name.lowercase(Locale.US)
                when {
                    lower.endsWith(".apk") -> {
                        f.copyTo(File(apkStageDir, f.name), overwrite = true)
                    }
                    lower.endsWith(".app") -> {
                        f.copyTo(File(apkStageDir, "base.apk"), overwrite = true)
                    }
                    lower.endsWith(".splits") -> {
                        unzipApksSafely(f, apkStageDir)
                    }
                    lower.startsWith("apk.tar") -> {
                        val tmpApkExtract = File(stageDir, "apk_tar_out").apply { mkdirs() }
                        ArchiveCodecEngine.extractArchiveAuto(f, tmpApkExtract)
                        tmpApkExtract.walkTopDown()
                            .filter { it.isFile && it.name.endsWith(".apk", true) }
                            .forEach { extracted ->
                                extracted.copyTo(File(apkStageDir, extracted.name), overwrite = true)
                            }
                    }
                }
            }

            val apkFiles = apkStageDir.listFiles()?.filter { it.isFile && it.name.endsWith(".apk", true) }
                .orEmpty()
                .sortedWith(compareByDescending<File> { it.name.equals("base.apk", true) }.thenBy { it.name })

            val dataArchives = preparedFiles.filter { isExtractableDataArchive(it.name) }
            val notes = mutableListOf<String>()

            if (apkFiles.isNotEmpty()) {
                onProgress(40, "installing-apk", safePkg)
                val installedViaDaemon = if (isRooted) {
                    val res = RevDaemonClient.installApks(
                        context = context,
                        backend = RevDaemonClient.Backend.ROOT,
                        packageName = safePkg,
                        apkPaths = apkFiles.map { it.absolutePath },
                        userId = effectiveUserId,
                        allowDowngrade = true
                    )
                    res.optBoolean("ok", false)
                } else false

                if (installedViaDaemon) {
                    notes.add("Installed ${apkFiles.size} APK(s) (user $effectiveUserId)")
                } else {
                    val bundleImporter = ApkBundleImporter(context, installer)
                    val msg = bundleImporter.installFromFiles(safePkg, apkFiles, null) { pct, ph, itm ->
                        onProgress(40 + (pct / 3), ph, itm)
                    }.getOrThrow()
                    notes.add(msg)
                }
            }

            var resolvedUid = -1
            if (isRooted && dataArchives.isNotEmpty()) {
                RevDaemonClient.forceStop(context, RevDaemonClient.Backend.ROOT, safePkg, effectiveUserId)
                resolvedUid = resolveUidForUser(safePkg, effectiveUserId)
            }

            val extBaseRoot = if (isRooted) {
                File("/storage/emulated/$effectiveUserId")
            } else {
                Environment.getExternalStorageDirectory()
            }

            for (arc in dataArchives) {
                val lower = arc.name.lowercase(Locale.US)
                onProgress(78, "extracting", arc.name)
                when {
                    isObbArchiveName(lower) -> {
                        if (isRooted) {
                            val tmpObb = File(stageDir, "obb_${System.nanoTime()}").apply { mkdirs() }
                            val cnt = extractArchiveFlexible(arc, tmpObb)
                            if (cnt > 0) {
                                copyRootExternalTree(
                                    tmpObb,
                                    "/storage/emulated/$effectiveUserId/Android/obb/$safePkg",
                                    resolvedUid,
                                    fuseGid = 1079
                                )
                                notes.add("$cnt OBB file(s)")
                            }
                        } else {
                            val dest = File(extBaseRoot, "Android/obb/$safePkg")
                            val cnt = extractArchiveFlexible(arc, dest)
                            if (cnt > 0) notes.add("$cnt OBB file(s)")
                        }
                    }
                    isMediaArchiveName(lower) -> {
                        if (isRooted) {
                            val tmpMed = File(stageDir, "med_${System.nanoTime()}").apply { mkdirs() }
                            val cnt = extractArchiveFlexible(arc, tmpMed)
                            if (cnt > 0) {
                                copyRootExternalTree(
                                    tmpMed,
                                    "/storage/emulated/$effectiveUserId/Android/media/$safePkg",
                                    resolvedUid,
                                    fuseGid = 1023
                                )
                                notes.add("$cnt media file(s)")
                            }
                        } else {
                            val dest = File(extBaseRoot, "Android/media/$safePkg")
                            val cnt = extractArchiveFlexible(arc, dest)
                            if (cnt > 0) notes.add("$cnt media file(s)")
                        }
                    }
                    isExternalDataArchiveName(lower) && isRooted -> {
                        val tmpExt = File(stageDir, "ext_${System.nanoTime()}").apply { mkdirs() }
                        val cnt = extractArchiveFlexible(arc, tmpExt)
                        if (cnt > 0) {
                            copyRootExternalTree(
                                tmpExt,
                                "/storage/emulated/$effectiveUserId/Android/data/$safePkg",
                                resolvedUid,
                                fuseGid = 1078
                            )
                            notes.add("$cnt external data file(s)")
                        }
                    }
                    isDeDataArchiveName(lower) && isRooted -> {
                        val tmpDe = File(stageDir, "de_${System.nanoTime()}").apply { mkdirs() }
                        val cnt = extractArchiveFlexible(arc, tmpDe)
                        if (cnt > 0) {
                            val payloadRoot = unwrapPackageSubdir(tmpDe, safePkg)
                            if (restoreRootPrivateTree(payloadRoot, "/data/user_de/$effectiveUserId/$safePkg", resolvedUid)) {
                                notes.add("$cnt DE data file(s)")
                            }
                        }
                    }
                    isPrivateDataArchiveName(lower) && isRooted -> {
                        val tmpCe = File(stageDir, "ce_${System.nanoTime()}").apply { mkdirs() }
                        val cnt = extractArchiveFlexible(arc, tmpCe)
                        if (cnt > 0) {
                            val payloadRoot = unwrapPackageSubdir(tmpCe, safePkg)
                            val targetCe = if (effectiveUserId == 0 && !File("/data/user/0").exists()) {
                                "/data/data/$safePkg"
                            } else {
                                "/data/user/$effectiveUserId/$safePkg"
                            }
                            if (restoreRootPrivateTree(payloadRoot, targetCe, resolvedUid)) {
                                notes.add("$cnt app data file(s) restored")
                            }
                        }
                    }
                }
            }

            if (includeSsaid && isRooted && parsedMeta.ssaid.matches(Regex("^[0-9a-fA-F]{16,64}$"))) {
                val ok = RevDaemonClient.writePackageSsaid(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    packageName = safePkg,
                    userId = effectiveUserId,
                    ssaidHex = parsedMeta.ssaid.lowercase(Locale.US)
                )
                if (ok) notes.add("SSAID restored")
            }

            if (notes.isEmpty()) {
                notes.add("Imported ${candidate.source.label} metadata for $safePkg (grant Root for /data/user/$effectiveUserId restore)")
            }
            val summary = notes.joinToString(" · ")
            engine.appendAudit("external-import", safePkg, "ok", summary, "ERR_NONE")
            onProgress(100, "restored", safePkg)
            Result.success(summary)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private suspend fun resolveUidForUser(safePkg: String, userId: Int): Int {
        val state = RevDaemonClient.queryPackageState(context, RevDaemonClient.Backend.ROOT, safePkg, userId)
        val daemonUid = state.optInt("uid", -1)
        if (daemonUid > 0) return daemonUid
        val res = RootShell.execRootArgs(
            "cmd package list packages -U --user \"\$1\" \"\$2\" 2>/dev/null",
            listOf(userId.toString(), safePkg),
            timeoutSec = 10
        )
        val match = Regex("""package:${Regex.escape(safePkg)}\s+uid:(\d+)""").find(res.stdout)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    private fun unwrapPackageSubdir(extractedDir: File, safePkg: String): File {
        val directChild = File(extractedDir, safePkg)
        if (directChild.isDirectory) return directChild
        val children = extractedDir.listFiles().orEmpty()
        if (children.size == 1 && children[0].isDirectory && children[0].name == safePkg) {
            return children[0]
        }
        return extractedDir
    }

    private suspend fun restoreRootPrivateTree(sourceDir: File, destPath: String, uid: Int): Boolean {
        val cacheGid = if (uid >= 10_000) uid + 10_000 else uid
        val res = RootShell.execRootArgs(
            "DEST=\"\$1\"; SRC=\"\$2\"; TUID=\"\$3\"; CGID=\"\$4\"; " +
                "mkdir -p \"\$DEST\" && cp -a \"\$SRC/.\" \"\$DEST/\" && " +
                "rm -rf \"\$DEST/lib\" 2>/dev/null || true; " +
                "if [ \"\$TUID\" -gt 0 ] 2>/dev/null; then " +
                "  chown -R \"\$TUID:\$TUID\" \"\$DEST\" && " +
                "  for cdir in \"\$DEST/cache\" \"\$DEST/code_cache\"; do " +
                "    if [ -d \"\$cdir\" ]; then chown -R \"\$TUID:\$CGID\" \"\$cdir\"; chmod 2771 \"\$cdir\" 2>/dev/null || true; fi; " +
                "  done; " +
                "fi && " +
                "chmod 700 \"\$DEST\" 2>/dev/null || true && " +
                "restorecon -RF \"\$DEST\" 2>/dev/null || true",
            listOf(destPath, sourceDir.absolutePath, uid.toString(), cacheGid.toString()),
            timeoutSec = 120
        )
        return res.exitCode == 0
    }

    private suspend fun copyRootExternalTree(sourceDir: File, destPath: String, uid: Int, fuseGid: Int) {
        val payloadRoot = sourceDir
        RootShell.execRootArgs(
            "DEST=\"\$1\"; SRC=\"\$2\"; TUID=\"\$3\"; FGID=\"\$4\"; " +
                "mkdir -p \"\$DEST\" && cp -a \"\$SRC/.\" \"\$DEST/\" && " +
                "if [ \"\$TUID\" -gt 0 ] 2>/dev/null; then chown -R \"\$TUID:\$FGID\" \"\$DEST\" 2>/dev/null || true; fi && " +
                "restorecon -RF \"\$DEST\" 2>/dev/null || true",
            listOf(destPath, payloadRoot.absolutePath, uid.toString(), fuseGid.toString()),
            timeoutSec = 120
        )
    }

    private suspend fun extractArchiveFlexible(arc: File, dest: File): Int {
        dest.mkdirs()
        val auto = ArchiveCodecEngine.extractArchiveAuto(arc, dest)
        if (auto.isSuccess) return auto.getOrDefault(0)
        // Swift v5 custom extensions (.dat / .extdat / .exp / .med) are standard zstd or gzip tarballs
        val aliasZst = File(arc.parentFile, "${arc.name}.tar.zst")
        return try {
            arc.copyTo(aliasZst, overwrite = true)
            try {
                val zstRes = ArchiveCodecEngine.extractArchiveAuto(aliasZst, dest)
                if (zstRes.isSuccess) {
                    zstRes.getOrDefault(0)
                } else {
                    val aliasGz = File(arc.parentFile, "${arc.name}.tar.gz")
                    arc.copyTo(aliasGz, overwrite = true)
                    try {
                        ArchiveCodecEngine.extractArchiveAuto(aliasGz, dest).getOrDefault(0)
                    } finally {
                        aliasGz.delete()
                    }
                }
            } finally {
                aliasZst.delete()
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun unzipApksSafely(zipFile: File, destDir: File) {
        val canonicalRoot = destDir.canonicalFile
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                    val leafName = File(entry.name).name
                    val safeLeaf = RevSecurityGuards.sanitizeArchiveEntry(leafName)
                    if (safeLeaf != null) {
                        val outFile = RevSecurityGuards.requirePathUnderTarget(canonicalRoot, safeLeaf)
                        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                            zis.copyTo(out, 64 * 1024)
                        }
                    }
                }
                zis.closeEntry()
            }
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
                val arr = parseContactsToJson(text)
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
                "Imported ${arr.length()} SMS into RevBackup vault (ref: ${outBackup.name})."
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

    private fun scanPhoneDataFiles(
        root: File,
        out: MutableList<ImportCandidate>,
        preferredSource: ImportSourceType
    ) {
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
                            source = preferredSource,
                            encrypted = lower.endsWith(".sba"),
                            sizeBytes = f.length(),
                            timestamp = isoFormat.format(Date(f.lastModified())),
                            summary = "${preferredSource.label} ${kind.replace('_', ' ')} backup",
                            kind = kind
                        )
                    )
                }
            }
        }
    }

    private fun detectSourceType(files: List<File>, fallback: ImportSourceType): ImportSourceType {
        val names = files.map { it.name.lowercase(Locale.US) }
        return when {
            "properties.json" in names -> ImportSourceType.NEO_BACKUP
            "config.json" in names || names.any { it.startsWith("apk.tar") } -> ImportSourceType.ANDROID_DATABACKUP
            names.any { it.endsWith(".sba") || it.endsWith(".app") || it.endsWith(".splits") || it == "app.xml" } ->
                ImportSourceType.SWIFT_BACKUP
            else -> fallback
        }
    }

    private fun summarizePayloadParts(files: List<File>): List<String> = buildList {
        val apks = files.count {
            val l = it.name.lowercase(Locale.US)
            l.endsWith(".apk") || l.endsWith(".app") || l.endsWith(".splits") || l.startsWith("apk.tar")
        }
        if (apks > 0) add("$apks APK")
        if (files.any { isPrivateDataArchiveName(it.name) || isDeDataArchiveName(it.name) }) add("Data")
        if (files.any { isExternalDataArchiveName(it.name) }) add("External")
        if (files.any { isObbArchiveName(it.name) }) add("OBB")
        if (files.any { isMediaArchiveName(it.name) }) add("Media")
        if (files.any { it.name.endsWith(".sba", true) }) add("SBA encrypted")
    }

    private fun parseMetadataFromFiles(files: List<File>): ParsedImportMeta {
        val xmlMeta = parseSwiftAppXml(files.firstOrNull { it.name.endsWith(".xml", true) })
        if (xmlMeta.packageName.isNotBlank() || xmlMeta.label.isNotBlank() || xmlMeta.ssaid.isNotBlank()) {
            return xmlMeta
        }
        val jsonFile = files.firstOrNull {
            it.name.equals("properties.json", true) || it.name.equals("config.json", true)
        }
        if (jsonFile != null && jsonFile.isFile) {
            return runCatching {
                val obj = JSONObject(jsonFile.readText(Charsets.UTF_8))
                val pkg = obj.optString("packageName")
                    .ifBlank { obj.optString("package_name") }
                    .ifBlank { obj.optString("package") }
                val lbl = obj.optString("label")
                    .ifBlank { obj.optString("appName") }
                    .ifBlank { obj.optString("name") }
                val ssaid = obj.optString("ssaid").trim()
                ParsedImportMeta(pkg, lbl, ssaid)
            }.getOrDefault(ParsedImportMeta())
        }
        return ParsedImportMeta()
    }

    private fun parseSwiftAppXml(xmlFile: File?): ParsedImportMeta {
        if (xmlFile == null || !xmlFile.exists()) return ParsedImportMeta()
        return runCatching {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(xmlFile.reader())
            var pkg = ""
            var label = ""
            var ssaid = ""
            var currentTag = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        currentTag = parser.name.orEmpty().lowercase(Locale.US)
                        val attrPkg = parser.getAttributeValue(null, "packageName")
                            ?: parser.getAttributeValue(null, "package")
                        val attrLabel = parser.getAttributeValue(null, "appName")
                            ?: parser.getAttributeValue(null, "label")
                            ?: parser.getAttributeValue(null, "name")
                        val attrSsaid = parser.getAttributeValue(null, "ssaid")
                            ?: parser.getAttributeValue(null, "android_id")
                        if (!attrPkg.isNullOrBlank()) pkg = attrPkg
                        if (!attrLabel.isNullOrBlank()) label = attrLabel
                        if (!attrSsaid.isNullOrBlank()) ssaid = attrSsaid.trim()
                    }
                    XmlPullParser.TEXT -> {
                        val txt = parser.text?.trim().orEmpty()
                        if (txt.isNotBlank()) {
                            when (currentTag) {
                                "package_name", "packagename" -> if (pkg.isBlank()) pkg = txt
                                "app_name", "label" -> if (label.isBlank()) label = txt
                                "ssaid" -> if (ssaid.isBlank()) ssaid = txt
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> currentTag = ""
                }
                event = parser.next()
            }
            ParsedImportMeta(pkg, label, ssaid)
        }.getOrDefault(ParsedImportMeta())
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

    private fun parseContactsToJson(text: String): JSONArray {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) return runCatching { JSONArray(trimmed) }.getOrDefault(JSONArray())
        return phoneDataEngine.contactsWallpaperStore.parseVcfToJson(trimmed)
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

    private fun isArchiveOrApkPayload(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".apk") ||
            lower.endsWith(".app") ||
            lower.endsWith(".splits") ||
            lower.endsWith(".tar.zst") ||
            lower.endsWith(".tar.gz") ||
            lower.endsWith(".tar.lz4") ||
            lower.endsWith(".tgz") ||
            lower.endsWith(".dat") ||
            lower.endsWith(".extdat") ||
            lower.endsWith(".exp") ||
            lower.endsWith(".med") ||
            lower.endsWith(".sba") ||
            lower.endsWith(".enc") ||
            lower.endsWith(".rvb2")
    }

    private fun isImportPayloadFile(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return isArchiveOrApkPayload(lower) ||
            lower == "app.xml" ||
            lower == "backup.xml" ||
            lower == "properties.json" ||
            lower == "config.json"
    }

    private fun isExtractableDataArchive(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (lower.startsWith("apk.tar")) return false
        return lower.endsWith(".tar.zst") ||
            lower.endsWith(".tar.gz") ||
            lower.endsWith(".tar.lz4") ||
            lower.endsWith(".tgz") ||
            lower.endsWith(".dat") ||
            lower.endsWith(".extdat") ||
            lower.endsWith(".exp") ||
            lower.endsWith(".med")
    }

    private fun isObbArchiveName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.contains("obb") || lower.endsWith(".exp")
    }

    private fun isMediaArchiveName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.contains("media") || lower.endsWith(".med")
    }

    private fun isExternalDataArchiveName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.contains("ext") || lower.endsWith(".extdat") ||
            lower.startsWith("data.tar") && !lower.contains("int") // Neo-Backup uses data.tar.zst for /sdcard/Android/data when user.tar.zst exists
    }

    private fun isDeDataArchiveName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.contains("user_de") || lower.contains("de_data")
    }

    private fun isPrivateDataArchiveName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (isObbArchiveName(lower) || isMediaArchiveName(lower) || isDeDataArchiveName(lower)) return false
        if (lower.contains("ext") || lower.endsWith(".extdat")) return false
        return lower.endsWith(".dat") ||
            lower.startsWith("user.") ||
            lower.contains("int") ||
            (lower.contains("data") && !lower.startsWith("apk"))
    }
}
