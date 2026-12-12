package com.revbackup.core.adapter

import com.revbackup.core.privilege.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Optional, opt-in adapter for legacy VD-Backup shell scripts (if a user has an older
 * `/data/adb/vd-backup` installation on a rooted device and wants to inspect or migrate from it).
 *
 * The native Kotlin `:revcore` engine ([com.revbackup.core.api.RevEngine]) is ALWAYS the primary engine.
 * This adapter is never invoked automatically.
 */
object VdLegacyScriptAdapter {
    const val LEGACY_MODULE_ROOT = "/data/adb/vd-backup"

    data class LegacyProbeStatus(
        val detected: Boolean,
        val scriptPath: String = "",
        val versionLine: String = ""
    )

    suspend fun probe(isRooted: Boolean): LegacyProbeStatus = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext LegacyProbeStatus(detected = false)
        val candidates = listOf(
            "$LEGACY_MODULE_ROOT/vd-backup.sh",
            "$LEGACY_MODULE_ROOT/bin/vd-backup"
        )
        val found = candidates.firstOrNull { path ->
            RootShell.execRootArgs("[ -f \"\$1\" ] && echo FOUND", listOf(path), timeoutSec = 4)
                .stdout.contains("FOUND")
        } ?: return@withContext LegacyProbeStatus(detected = false)

        val ver = RootShell.execRootArgs("head -n 5 \"\$1\" 2>/dev/null", listOf(found), timeoutSec = 4)
            .stdout.lineSequence().firstOrNull { it.contains("VERSION", ignoreCase = true) }.orEmpty()
        LegacyProbeStatus(detected = true, scriptPath = found, versionLine = ver)
    }

    fun isLegacyVaultDirectory(dir: File): Boolean =
        dir.exists() && dir.isDirectory && (
            File(dir, "vd-manifest.json").exists() ||
                dir.listFiles()?.any { it.name.endsWith(".vdb2") || it.name.endsWith(".vdbenc") } == true
            )
}
