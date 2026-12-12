package com.revbackup.core.system

import android.content.Context
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.RcloneBackupEntry
import com.revbackup.core.privilege.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import com.revbackup.core.security.RevSecurityGuards
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Root phone-data categories (Wi-Fi, Bluetooth, RCS/Messaging, Private DNS, System Settings)
 * and external rclone CLI configuration & sync execution.
 */
class RevRootPhoneAndRcloneManager(
    private val context: Context,
    private val localEngine: RevVaultStore
) {
    private val rcloneConfFile: File get() = File(localEngine.stateDir, "rclone.conf")

    suspend fun backupRootSpecialCategories(
        categories: List<String>,
        outDir: File,
        stagingDir: File,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit
    ): Pair<List<String>, List<String>> = withContext(Dispatchers.IO) {
        val backedCats = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val usePass = passphrase.trim()
        val ext = if (usePass.isNotBlank()) "rvb2" else "tar.zst"

        if ("wifi" in categories) {
            onProgress(78, "archiving", "wifi")
            val wifiSrc = resolveLiveWifiDir()
            val wifiArchive = File(outDir, "root_wifi.$ext")
            val res = RevDaemonClient.packDirectory(
                context = context,
                backend = RevDaemonClient.Backend.ROOT,
                sourceDir = wifiSrc,
                outArchivePath = wifiArchive.absolutePath,
                excludeCache = false,
                passphrase = usePass
            )
            if (res.optBoolean("ok", false) && wifiArchive.exists()) {
                backedCats.add("wifi")
                notes.add("Wi-Fi configs (${res.optInt("entries")} files)")
            } else {
                wifiArchive.delete()
            }
        }

        if ("bluetooth" in categories) {
            onProgress(82, "archiving", "bluetooth")
            val btArchive = File(outDir, "root_bluetooth.$ext")
            val res = RevDaemonClient.packDirectory(
                context = context,
                backend = RevDaemonClient.Backend.ROOT,
                sourceDir = "/data/misc/bluedroid",
                outArchivePath = btArchive.absolutePath,
                excludeCache = false,
                passphrase = usePass
            )
            if (res.optBoolean("ok", false) && btArchive.exists()) {
                backedCats.add("bluetooth")
                notes.add("Bluetooth pairings (${res.optInt("entries")} files)")
            } else {
                btArchive.delete()
            }
        }

        if ("rcs" in categories) {
            onProgress(85, "archiving", "rcs")
            val msgPkg = "com.google.android.apps.messaging"
            RevDaemonClient.forceStop(context, RevDaemonClient.Backend.ROOT, msgPkg)
            val rcsArchive = File(outDir, "root_rcs.$ext")
            val res = RevDaemonClient.packDirectory(
                context = context,
                backend = RevDaemonClient.Backend.ROOT,
                sourceDir = "/data/user/0/$msgPkg/databases",
                outArchivePath = rcsArchive.absolutePath,
                excludeCache = false,
                passphrase = usePass
            )
            if (res.optBoolean("ok", false) && rcsArchive.exists()) {
                backedCats.add("rcs")
                notes.add("RCS databases")
            } else {
                rcsArchive.delete()
            }
        }

        if ("dns" in categories) {
            onProgress(88, "exporting", "dns")
            val modeRes = RevDaemonClient.execArgs(
                context, RevDaemonClient.Backend.ROOT,
                listOf("settings", "get", "global", "private_dns_mode"), timeoutSec = 5
            )
            val specRes = RevDaemonClient.execArgs(
                context, RevDaemonClient.Backend.ROOT,
                listOf("settings", "get", "global", "private_dns_specifier"), timeoutSec = 5
            )
            val dnsObj = JSONObject()
                .put("mode", modeRes.optString("output").trim().takeIf { it != "null" }.orEmpty())
                .put("specifier", specRes.optString("output").trim().takeIf { it != "null" }.orEmpty())
            File(stagingDir, "private_dns.json").writeText(dnsObj.toString(2))
            backedCats.add("dns")
            notes.add("Private DNS")
        }

        if ("system_settings" in categories) {
            onProgress(90, "exporting", "system_settings")
            val allSettings = JSONObject()
            var totalKeys = 0
            for (ns in listOf("system", "secure", "global")) {
                val res = RevDaemonClient.execArgs(
                    context, RevDaemonClient.Backend.ROOT,
                    listOf("settings", "list", ns), timeoutSec = 10
                )
                val map = parseSettingsList(res.optString("output"))
                val filtered = filterSafeSystemSettings(map)
                val nsObj = JSONObject()
                filtered.forEach { (k, v) -> nsObj.put(k, v) }
                allSettings.put(ns, nsObj)
                totalKeys += filtered.size
            }
            if (totalKeys > 0) {
                File(stagingDir, "system_settings.json").writeText(allSettings.toString(2))
                backedCats.add("system_settings")
                notes.add("$totalKeys system settings")
            }
        }

        backedCats to notes
    }

    suspend fun restoreRootSpecialCategories(
        categories: List<String>,
        backupDir: File,
        stagingDir: File,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit
    ): List<String> = withContext(Dispatchers.IO) {
        val summary = mutableListOf<String>()
        val usePass = passphrase.trim()

        fun findRootArchive(prefix: String): File? =
            listOf("$prefix.rvb2", "$prefix.tar.zst")
                .map { File(backupDir, it) }
                .firstOrNull { it.exists() && it.isFile }

        if ("wifi" in categories) {
            findRootArchive("root_wifi")?.let { arc ->
                onProgress(82, "restoring", "wifi")
                val targetDir = resolveLiveWifiDir()
                val res = RevDaemonClient.unpackDirectory(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    archivePath = arc.absolutePath,
                    targetDir = targetDir,
                    passphrase = usePass
                )
                if (res.optBoolean("ok", false)) {
                    RevDaemonClient.execArgs(context, RevDaemonClient.Backend.ROOT, listOf("restorecon", "-RF", targetDir), 8)
                    summary.add("Wi-Fi networks (reboot to reload)")
                }
            }
        }

        if ("bluetooth" in categories) {
            findRootArchive("root_bluetooth")?.let { arc ->
                onProgress(86, "restoring", "bluetooth")
                val res = RevDaemonClient.unpackDirectory(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    archivePath = arc.absolutePath,
                    targetDir = "/data/misc/bluedroid",
                    passphrase = usePass
                )
                if (res.optBoolean("ok", false)) {
                    RevDaemonClient.execArgs(context, RevDaemonClient.Backend.ROOT, listOf("restorecon", "-RF", "/data/misc/bluedroid"), 8)
                    summary.add("Bluetooth pairings (reboot recommended)")
                }
            }
        }

        if ("rcs" in categories) {
            findRootArchive("root_rcs")?.let { arc ->
                onProgress(89, "restoring", "rcs")
                val msgPkg = "com.google.android.apps.messaging"
                val uid = runCatching { context.packageManager.getApplicationInfo(msgPkg, 0).uid }.getOrDefault(-1)
                RevDaemonClient.forceStop(context, RevDaemonClient.Backend.ROOT, msgPkg)
                val res = RevDaemonClient.restoreAppDataTree(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    packageName = msgPkg,
                    archivePath = arc.absolutePath,
                    targetDataDir = "/data/user/0/$msgPkg/databases",
                    targetDeDataDir = "",
                    targetUid = uid,
                    targetGid = uid,
                    restoreSelinux = true,
                    passphrase = usePass
                )
                if (res.optBoolean("ok", false)) {
                    summary.add("RCS chat databases")
                }
            }
        }

        if ("dns" in categories) {
            val dnsFile = File(stagingDir, "private_dns.json")
            if (dnsFile.exists()) {
                onProgress(92, "restoring", "dns")
                val o = JSONObject(dnsFile.readText())
                val mode = o.optString("mode")
                val spec = o.optString("specifier")
                if (mode.isNotBlank()) {
                    RevDaemonClient.execArgs(context, RevDaemonClient.Backend.ROOT, listOf("settings", "put", "global", "private_dns_mode", mode), 5)
                }
                if (spec.isNotBlank()) {
                    RevDaemonClient.execArgs(context, RevDaemonClient.Backend.ROOT, listOf("settings", "put", "global", "private_dns_specifier", spec), 5)
                }
                summary.add("Private DNS")
            }
        }

        if ("system_settings" in categories) {
            val sysFile = File(stagingDir, "system_settings.json")
            if (sysFile.exists()) {
                onProgress(95, "restoring", "system_settings")
                val root = JSONObject(sysFile.readText())
                var count = 0
                for (ns in listOf("system", "secure", "global")) {
                    val nsObj = root.optJSONObject(ns) ?: continue
                    nsObj.keys().forEach { k ->
                        val v = nsObj.optString(k)
                        if (isSafeSystemSettingKey(k) && v.isNotBlank() && v.length < 512) {
                            val r = RevDaemonClient.execArgs(
                                context, RevDaemonClient.Backend.ROOT,
                                listOf("settings", "put", ns, k, v), timeoutSec = 4
                            )
                            if (r.optInt("exitCode", -1) == 0) count++
                        }
                    }
                }
                if (count > 0) summary.add("$count system settings")
            }
        }

        summary
    }

    private suspend fun resolveLiveWifiDir(): String {
        val check = RevDaemonClient.execArgs(
            context, RevDaemonClient.Backend.ROOT,
            listOf("sh", "-c", "[ -d /data/misc/apexdata/com.android.wifi ] && echo /data/misc/apexdata/com.android.wifi || echo /data/misc/wifi"),
            timeoutSec = 4
        )
        return check.optString("output").trim().ifBlank { "/data/misc/wifi" }
    }

    // ---- External rclone CLI Cloud Sync (when rclone binary is available) ----

    fun writeRcloneConfig(remoteSlug: String, backend: String, params: Map<String, String>) {
        val section = buildRcloneIniSection(remoteSlug, backend, params)
        val existing = if (rcloneConfFile.exists()) rcloneConfFile.readText() else ""
        val stripped = removeRcloneIniSection(existing, remoteSlug)
        val combined = buildString {
            if (stripped.isNotBlank()) append(stripped.trimEnd()).append("\n\n")
            append(section).append("\n")
        }
        rcloneConfFile.writeText(combined)
    }

    fun deleteRcloneConfigSection(remoteSlug: String) {
        if (!rcloneConfFile.exists()) return
        val stripped = removeRcloneIniSection(rcloneConfFile.readText(), remoteSlug)
        rcloneConfFile.writeText(stripped)
    }

    suspend fun findRcloneBinary(rooted: Boolean): String? =
        RootShell.discoverTools(rooted).firstOrNull { it.name == "rclone" && it.available }?.resolvedPath

    private suspend fun runRcloneCommand(args: List<String>, rooted: Boolean, timeoutSec: Int = 60): Pair<Int, String> {
        val bin = findRcloneBinary(rooted) ?: return -1 to "rclone binary not installed on device"
        val fullArgs = listOf(bin, "--config", rcloneConfFile.absolutePath) + args
        return if (rooted) {
            val res = RevDaemonClient.execArgs(context, RevDaemonClient.Backend.ROOT, fullArgs, timeoutSec)
            res.optInt("exitCode", -1) to res.optString("output")
        } else {
            runCatching {
                val p = ProcessBuilder(fullArgs).redirectErrorStream(true).start()
                if (!p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    return -1 to "rclone timed out"
                }
                p.exitValue() to p.inputStream.bufferedReader().use { it.readText() }
            }.getOrElse { -1 to (it.message ?: "rclone execution failed") }
        }
    }

    suspend fun testRcloneRemote(remoteSpec: String, rooted: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val (code, out) = runRcloneCommand(listOf("lsd", remoteSpec), rooted, timeoutSec = 20)
        if (code == 0) Result.success("Connected rclone remote: $remoteSpec")
        else Result.failure(Exception(out.ifBlank { "rclone lsd failed ($code)" }))
    }

    suspend fun pushRcloneBackup(localDir: File, remoteSpec: String, pkg: String, rooted: Boolean): Result<String> =
        withContext(Dispatchers.IO) {
            val destPath = "${remoteSpec.trimEnd('/')}/$pkg/${localDir.name}"
            val (code, out) = runRcloneCommand(listOf("copy", localDir.absolutePath, destPath), rooted, timeoutSec = 180)
            if (code == 0) Result.success(destPath)
            else Result.failure(Exception(out.ifBlank { "rclone upload failed ($code)" }))
        }

    suspend fun listRcloneRemote(destId: String, remoteSpec: String, rooted: Boolean): List<RcloneBackupEntry> =
        withContext(Dispatchers.IO) {
            val (code, out) = runRcloneCommand(listOf("lsf", "--dirs-only", "-R", remoteSpec), rooted, timeoutSec = 30)
            if (code != 0) return@withContext emptyList()
            out.lineSequence()
                .map { it.trim().trimEnd('/') }
                .filter { it.contains('/') }
                .map { rel ->
                    val pkg = rel.substringBefore('/')
                    val ts = rel.substringAfter('/')
                    RcloneBackupEntry(destId = destId, rref = rel, packageName = pkg, timestampVersion = ts)
                }
                .toList()
        }

    suspend fun pullRcloneRemote(remoteSpec: String, rref: String, outRoot: File, rooted: Boolean): Result<String> =
        withContext(Dispatchers.IO) {
            val cleanRel = RevSecurityGuards.sanitizeArchiveEntry(rref)
                ?: return@withContext Result.failure(IllegalArgumentException("Invalid remote path"))
            val src = "${remoteSpec.trimEnd('/')}/$cleanRel"
            val target = File(outRoot, cleanRel).apply { mkdirs() }
            val (code, out) = runRcloneCommand(listOf("copy", src, target.absolutePath), rooted, timeoutSec = 180)
            if (code == 0) Result.success("Downloaded $cleanRel")
            else Result.failure(Exception(out.ifBlank { "rclone download failed ($code)" }))
        }

    suspend fun deleteRcloneRemoteEntry(remoteSpec: String, rref: String, rooted: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val cleanRel = RevSecurityGuards.sanitizeArchiveEntry(rref) ?: return@withContext false
            val target = "${remoteSpec.trimEnd('/')}/$cleanRel"
            runRcloneCommand(listOf("purge", target), rooted, timeoutSec = 30).first == 0
        }

    // ---- /data/adb Tree & Root Backups ----


    companion object {
        private val UNSAFE_SYSTEM_SETTING_KEYS = setOf(
            "android_id",
            "boot_count",
            "adb_enabled",
            "development_settings_enabled",
            "device_provisioned",
            "user_setup_complete",
            "verifier_verify_adb_installs"
        )

        fun parseSettingsList(raw: String): Map<String, String> {
            val out = linkedMapOf<String, String>()
            raw.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    val valStr = line.substring(idx + 1).trim()
                    if (key.isNotEmpty() && valStr != "null") {
                        out[key] = valStr
                    }
                }
            }
            return out
        }

        fun isSafeSystemSettingKey(key: String): Boolean =
            key.matches(Regex("^[a-zA-Z0-9_.:-]+$")) && key !in UNSAFE_SYSTEM_SETTING_KEYS

        fun filterSafeSystemSettings(raw: Map<String, String>): Map<String, String> =
            raw.filterKeys { isSafeSystemSettingKey(it) }

        fun buildRcloneIniSection(remoteSlug: String, backend: String, params: Map<String, String>): String {
            val cleanSection = remoteSlug.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "remote" }
            val cleanType = backend.replace(Regex("[^A-Za-z0-9_-]"), "").ifBlank { "webdav" }
            return buildString {
                append("[").append(cleanSection).append("]\n")
                append("type = ").append(cleanType).append("\n")
                params.forEach { (k, v) ->
                    val cleanKey = k.trim().replace(Regex("[^A-Za-z0-9_-]"), "")
                    val cleanVal = v.replace("\r", "").replace("\n", "")
                    if (cleanKey.isNotBlank() && cleanKey != "type" && cleanVal.isNotBlank()) {
                        append(cleanKey).append(" = ").append(cleanVal).append("\n")
                    }
                }
            }.trimEnd()
        }

        fun removeRcloneIniSection(iniContent: String, remoteSlug: String): String {
            val cleanSection = remoteSlug.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val lines = iniContent.lines()
            val out = mutableListOf<String>()
            var skipping = false
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    val secName = trimmed.substring(1, trimmed.length - 1).trim()
                    skipping = secName == cleanSection
                }
                if (!skipping) out.add(line)
            }
            return out.joinToString("\n").trim()
        }
    }
}
