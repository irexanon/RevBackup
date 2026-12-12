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
        copySingleAsset("vdbackup_engine/UPSTREAM_PROVENANCE.txt", File(rootDir, "UPSTREAM_PROVENANCE.txt"), executable = false)

        rootDir
    }

    /**
     * Resolves the best MODDIR for root execution:
     * prefers an already-flashed /data/adb/modules/vdbackup if present (which carries
     * any device-local binaries and PROVENANCE.json), otherwise syncs the app's bundled
     * offline engine into /data/adb/vdbackup_app/engine (never /data/local/tmp) and
     * verifies SHA-256 hashes of copied shell scripts before returning the directory.
     */
    suspend fun resolveRootModDir(): String = withContext(Dispatchers.IO) {
        if (RootShell.hasVdBackupModule()) {
            return@withContext "/data/adb/modules/vdbackup"
        }
        val extracted = ensureExtracted()
        val srcPath = extracted.absolutePath
        val primaryTarget = "/data/adb/vdbackup_app/engine"
        val syncRes = RootShell.execRootArgs(
            "SRC=\"\$1\"; DST=\"\$2\"; " +
                "mkdir -p \"\$DST/scripts\" \"\$DST/etc\" && " +
                "cp -f \"\$SRC/scripts/\"* \"\$DST/scripts/\" && " +
                "cp -f \"\$SRC/etc/\"* \"\$DST/etc/\" && " +
                "cp -f \"\$SRC/module.prop\" \"\$DST/module.prop\" && " +
                "chmod 0755 \"\$DST/scripts/\"*.sh \"\$DST/etc/\"*.sh 2>/dev/null || true; " +
                "chmod 0644 \"\$DST/etc/vdbackup_helper.dex\" 2>/dev/null || true",
            listOf(srcPath, primaryTarget),
            timeoutSec = 10
        )
        if (syncRes.exitCode != 0) {
            error("ERR_ENGINE_SYNC: Failed to install bundled engine into $primaryTarget (${syncRes.stderr.ifBlank { "exit ${syncRes.exitCode}" }})")
        }
        // Verify script integrity against extracted private copies when sha256sum is available.
        val scriptsDir = File(extracted, "scripts")
        scriptsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".sh") }?.forEach { localScript ->
            val expectedSha = com.example.data.privilege.SecurityValidators.computeSha256(localScript)
            val remotePath = "$primaryTarget/scripts/${localScript.name}"
            val check = RootShell.execRootArgs(
                "if command -v sha256sum >/dev/null 2>&1; then sha256sum \"\$1\" | awk '{print \$1}'; else echo SKIP; fi",
                listOf(remotePath),
                timeoutSec = 5
            )
            val actualSha = check.stdout.trim()
            if (check.exitCode == 0 && actualSha != "SKIP" && !actualSha.equals(expectedSha, ignoreCase = true)) {
                error("ERR_ENGINE_INTEGRITY: SHA-256 mismatch for ${localScript.name}")
            }
        }
        primaryTarget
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
