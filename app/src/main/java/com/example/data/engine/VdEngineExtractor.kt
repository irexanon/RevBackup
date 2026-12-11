package com.example.data.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Unpacks the offline VD-Backup core engine scripts bundled in assets/vdbackup_engine/
 * so the native app can execute every VD-Backup helper.sh / worker.sh verb as root
 * without requiring a separate module flash or any dynamic executable downloads.
 */
class VdEngineExtractor(private val context: Context) {

    val localEngineDir: File
        get() = File(context.filesDir, "vdbackup_engine")

    suspend fun ensureExtracted(): File = withContext(Dispatchers.IO) {
        val rootDir = localEngineDir
        val scriptsDir = File(rootDir, "scripts").apply { mkdirs() }
        val etcDir = File(rootDir, "etc").apply { mkdirs() }

        copyAssetTree("vdbackup_engine/scripts", scriptsDir, executable = true)
        copyAssetTree("vdbackup_engine/etc", etcDir, executable = true)
        copySingleAsset("vdbackup_engine/module.prop", File(rootDir, "module.prop"), executable = false)
        copySingleAsset("vdbackup_engine/LICENSE", File(rootDir, "LICENSE"), executable = false)

        rootDir
    }

    /**
     * Resolves the best MODDIR for root execution:
     * prefers an already-flashed /data/adb/modules/vdbackup if present (which carries
     * any device-local binaries and PROVENANCE.json), otherwise uses the app's bundled
     * offline engine synced into /data/adb/vdbackup_app/engine so root shells always have
     * read+execute permissions across SELinux boundaries.
     */
    suspend fun resolveRootModDir(): String = withContext(Dispatchers.IO) {
        if (RootShell.hasVdBackupModule()) {
            return@withContext "/data/adb/modules/vdbackup"
        }
        val extracted = ensureExtracted()
        val srcPath = extracted.absolutePath
        val primaryTarget = "/data/adb/vdbackup_app/engine"
        val res = RootShell.execRoot(
            "mkdir -p \"$primaryTarget/scripts\" \"$primaryTarget/etc\" && " +
                "cp -f \"$srcPath/scripts/\"* \"$primaryTarget/scripts/\" && " +
                "cp -f \"$srcPath/etc/\"* \"$primaryTarget/etc/\" && " +
                "cp -f \"$srcPath/module.prop\" \"$primaryTarget/module.prop\" && " +
                "chmod 0755 \"$primaryTarget/scripts/\"*.sh \"$primaryTarget/etc/\"*.sh 2>/dev/null || true; " +
                "chmod 0644 \"$primaryTarget/etc/vdbackup_helper.dex\" 2>/dev/null || true",
            timeoutSec = 10
        )
        if (res.exitCode == 0) return@withContext primaryTarget

        val fallbackTarget = "/data/local/tmp/vdbackup_engine"
        RootShell.execRoot(
            "mkdir -p \"$fallbackTarget/scripts\" \"$fallbackTarget/etc\" && " +
                "cp -f \"$srcPath/scripts/\"* \"$fallbackTarget/scripts/\" && " +
                "cp -f \"$srcPath/etc/\"* \"$fallbackTarget/etc/\" && " +
                "cp -f \"$srcPath/module.prop\" \"$fallbackTarget/module.prop\" && " +
                "chmod 0755 \"$fallbackTarget/scripts/\"*.sh \"$fallbackTarget/etc/\"*.sh 2>/dev/null || true; " +
                "chmod 0644 \"$fallbackTarget/etc/vdbackup_helper.dex\" 2>/dev/null || true",
            timeoutSec = 10
        )
        fallbackTarget
    }

    fun readBundledLicense(): String = runCatching {
        context.assets.open("vdbackup_engine/LICENSE").bufferedReader().use { it.readText() }
    }.getOrDefault("GNU Affero General Public License v3.0 or later (AGPL-3.0-or-later) — Copyright (C) 2026 VD171")

    fun readBundledRecoveryGuide(): String = runCatching {
        context.assets.open("vdbackup_engine/etc/RECOVERY.md").bufferedReader().use { it.readText() }
    }.getOrDefault(
        "# RevBackup Recovery\nStandard portable archives: tar + zstd/lz4/gzip + optional age or AES-256 encryption."
    )

    private fun copyAssetTree(assetDir: String, targetDir: File, executable: Boolean) {
        val entries = runCatching { context.assets.list(assetDir) }.getOrNull().orEmpty()
        for (name in entries) {
            copySingleAsset("$assetDir/$name", File(targetDir, name), executable)
        }
    }

    private fun copySingleAsset(assetPath: String, destFile: File, executable: Boolean) {
        runCatching {
            destFile.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (executable) {
                destFile.setExecutable(true, false)
                destFile.setReadable(true, false)
            }
        }
    }
}
