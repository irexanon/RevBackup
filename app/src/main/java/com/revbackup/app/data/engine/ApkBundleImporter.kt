package com.revbackup.app.data.engine

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * Universal APK & Split-Bundle Installer supporting:
 * - Single .apk
 * - Split bundles: .apks, .apkm, .xapk (ZIP containers with base/split APKs + optional Android/obb data)
 */
class ApkBundleImporter(
    private val context: Context,
    private val installer: LocalPackageInstaller
) {
    data class ParsedBundle(
        val displayName: String,
        val packageName: String,
        val apkFiles: List<File>,
        val obbFiles: List<Pair<String, File>>,
        val stageDir: File
    )

    suspend fun installFromUri(
        uri: Uri,
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> }
    ): Result<String> = withContext(Dispatchers.IO) {
        val stageDir = File(context.cacheDir, "apk_bundle_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val fileName = resolveDisplayName(uri) ?: "package.apk"
            onProgress(10, "reading", fileName)
            val stagedFile = File(stageDir, fileName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(stagedFile).use { output ->
                    input.copyTo(output, 64 * 1024)
                }
            } ?: error("Cannot open selected APK / bundle file.")

            installStagedFile(stagedFile, fileName, stageDir, onProgress).getOrThrow().let {
                Result.success(it)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            stageDir.deleteRecursively()
        }
    }

    suspend fun installFromFiles(
        packageNameHint: String,
        apkFiles: List<File>,
        obbSourceDir: File? = null,
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> }
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validApks = apkFiles.filter { it.exists() && it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
            if (validApks.isEmpty()) error("No APK files found to install.")
            val detectedPkg = packageNameHint.ifBlank { resolveApkPackageName(validApks) }.ifBlank { "com.imported.app" }

            onProgress(40, "installing", detectedPkg)
            val installMsg = installer.installApks(detectedPkg, validApks, onProgress).getOrThrow()

            var obbRestored = 0
            if (obbSourceDir != null && obbSourceDir.exists()) {
                val targetObb = File(Environment.getExternalStorageDirectory(), "Android/obb/$detectedPkg")
                runCatching {
                    targetObb.mkdirs()
                    obbSourceDir.walkTopDown().filter { it.isFile }.forEach { f ->
                        val rel = f.relativeTo(obbSourceDir).path
                        val dest = File(targetObb, rel)
                        dest.parentFile?.mkdirs()
                        f.copyTo(dest, overwrite = true)
                        obbRestored++
                    }
                }
            }
            if (obbRestored > 0) "$installMsg · Copied $obbRestored OBB file(s)" else installMsg
        }
    }

    private suspend fun installStagedFile(
        stagedFile: File,
        fileName: String,
        stageDir: File,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<String> = runCatching {
        val lower = fileName.lowercase()
        if (lower.endsWith(".apk")) {
            val pkg = resolveApkPackageName(listOf(stagedFile)).ifBlank {
                stagedFile.nameWithoutExtension
            }
            onProgress(35, "installing", pkg)
            return@runCatching installer.installApks(pkg, listOf(stagedFile), onProgress).getOrThrow()
        }

        if (lower.endsWith(".apks") || lower.endsWith(".apkm") || lower.endsWith(".xapk") || lower.endsWith(".zip")) {
            onProgress(20, "extracting", fileName)
            val extractDir = File(stageDir, "unpacked").apply { mkdirs() }
            val canonicalRoot = extractDir.canonicalPath + File.separator
            val apkFiles = mutableListOf<File>()
            val obbFiles = mutableListOf<File>()

            ZipInputStream(BufferedInputStream(stagedFile.inputStream())).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (!entry.isDirectory && !name.contains("..") && !name.startsWith("/")) {
                        val out = File(extractDir, name)
                        if (out.canonicalPath.startsWith(canonicalRoot)) {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { zis.copyTo(it, 64 * 1024) }
                            when {
                                out.name.endsWith(".apk", ignoreCase = true) -> apkFiles.add(out)
                                out.name.endsWith(".obb", ignoreCase = true) -> obbFiles.add(out)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (apkFiles.isEmpty()) {
                error("No installable .apk payloads found inside '$fileName'.")
            }

            // Sort base.apk first for clean multi-APK session staging
            val orderedApks = apkFiles.sortedWith(
                compareByDescending<File> { it.name.equals("base.apk", ignoreCase = true) }
                    .thenBy { it.name.lowercase() }
            )
            val pkg = resolveApkPackageName(orderedApks)
                .ifBlank { fileName.substringBeforeLast('.') }

            onProgress(45, "staging", "${orderedApks.size} APK split(s)")
            val installMsg = installer.installApks(pkg, orderedApks, onProgress).getOrThrow()

            var obbCopied = 0
            if (obbFiles.isNotEmpty() && pkg.contains('.')) {
                val obbTargetDir = File(Environment.getExternalStorageDirectory(), "Android/obb/$pkg")
                runCatching {
                    obbTargetDir.mkdirs()
                    obbFiles.forEach { obb ->
                        obb.copyTo(File(obbTargetDir, obb.name), overwrite = true)
                        obbCopied++
                    }
                }
            }
            return@runCatching if (obbCopied > 0) "$installMsg (+$obbCopied OBB)" else installMsg
        }

        error("Unsupported file format '$fileName'. Choose .apk, .apks, .apkm, or .xapk.")
    }

    private fun resolveApkPackageName(apks: List<File>): String {
        val pm = context.packageManager
        val prioritized = apks.sortedByDescending { it.name.equals("base.apk", ignoreCase = true) }
        for (apk in prioritized) {
            val info = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(apk.absolutePath, 0)
                }
            }.getOrNull()
            if (info != null && info.packageName.isNotBlank()) {
                return info.packageName
            }
        }
        return ""
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
    }.getOrNull()
}
