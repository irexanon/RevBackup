package com.revbackup.core.system

import android.content.Context
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.RcloneBackupEntry
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.revbackup.core.phonedata.RevContactsCalendarWallpaperStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Root phone-data categories (Wi-Fi, Bluetooth, RCS/Messaging, Private DNS, System Settings)
 * and external rclone CLI configuration & sync execution using locked-down daemon methods.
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
            val wifiArchive = File(outDir, "root_wifi.$ext")
            val res = RevDaemonClient.backupSystemPhoneData(
                context = context,
                backend = RevDaemonClient.Backend.ROOT,
                category = "wifi",
                outArchivePath = wifiArchive.absolutePath,
                passphrase = usePass
            )
            val entries = res.optInt("entries", 0)
            val parsedNetworks = runCatching {
                RevContactsCalendarWallpaperStore(context).loadRootWifiNetworks()
            }.getOrDefault(emptyList())
            if (parsedNetworks.isNotEmpty()) {
                val arr = JSONArray()
                parsedNetworks.forEach { net ->
                    arr.put(JSONObject().apply {
                        put("ssid", net.ssid)
                        put("security", net.security)
                        put("psk", net.preSharedKey)
                        put("hidden", net.hidden)
                    })
                }
                File(stagingDir, "wifi_networks.json").writeText(arr.toString(2))
            }
            if ((res.optBoolean("ok", false) && wifiArchive.exists() && entries > 0) || parsedNetworks.isNotEmpty()) {
                backedCats.add("wifi")
                val label = if (parsedNetworks.isNotEmpty()) "${parsedNetworks.size} Wi-Fi network(s)" else "Wi-Fi configs ($entries files)"
                notes.add(label)
            } else {
                wifiArchive.delete()
                val msg = res.optString("message", "").ifBlank { "No saved Wi-Fi config files found" }
                notes.add("wifi failed: $msg")
            }
        }

        if ("bluetooth" in categories) {
            onProgress(82, "archiving", "bluetooth")
            val btArchive = File(outDir, "root_bluetooth.$ext")
            val res = RevDaemonClient.backupSystemPhoneData(
                context = context,
                backend = RevDaemonClient.Backend.ROOT,
                category = "bluetooth",
                outArchivePath = btArchive.absolutePath,
                passphrase = usePass
            )
            val entries = res.optInt("entries", 0)
            if (res.optBoolean("ok", false) && btArchive.exists() && entries > 0) {
                backedCats.add("bluetooth")
                notes.add("Bluetooth pairings ($entries files)")
            } else {
                btArchive.delete()
                val msg = res.optString("message", "").ifBlank { "No Bluetooth pairing database found" }
                notes.add("bluetooth failed: $msg")
            }
        }

        if ("rcs" in categories) {
            onProgress(85, "archiving", "rcs")
            val msgPkg = "com.google.android.apps.messaging"
            RevDaemonClient.forceStop(context, RevDaemonClient.Backend.ROOT, msgPkg)
            val rcsArchive = File(outDir, "root_rcs.$ext")
            val res = RevDaemonClient.backupSystemPhoneData(
                context = context,
                backend = RevDaemonClient.Backend.ROOT,
                category = "rcs",
                outArchivePath = rcsArchive.absolutePath,
                passphrase = usePass
            )
            val entries = res.optInt("entries", 0)
            if (res.optBoolean("ok", false) && rcsArchive.exists() && entries > 0) {
                backedCats.add("rcs")
                notes.add("RCS databases")
            } else {
                rcsArchive.delete()
                val msg = res.optString("message", "").ifBlank { "Google Messages database not found" }
                notes.add("rcs failed: $msg")
            }
        }

        if ("dns" in categories) {
            onProgress(88, "exporting", "dns")
            val modeRes = RevDaemonClient.getSystemSetting(
                context, RevDaemonClient.Backend.ROOT, "global", "private_dns_mode"
            )
            val specRes = RevDaemonClient.getSystemSetting(
                context, RevDaemonClient.Backend.ROOT, "global", "private_dns_specifier"
            )
            val dnsObj = JSONObject()
                .put("mode", modeRes.optString("value").trim().takeIf { it != "null" }.orEmpty())
                .put("specifier", specRes.optString("value").trim().takeIf { it != "null" }.orEmpty())
            File(stagingDir, "private_dns.json").writeText(dnsObj.toString(2))
            backedCats.add("dns")
            notes.add("Private DNS")
        }

        if ("system_settings" in categories) {
            onProgress(90, "exporting", "system_settings")
            val allSettings = JSONObject()
            var totalKeys = 0
            for (ns in listOf("system", "secure", "global")) {
                val res = RevDaemonClient.listSystemSettings(context, RevDaemonClient.Backend.ROOT, ns)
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
            }            else {
                notes.add("System settings could not be read (root service returned nothing)")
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
            onProgress(82, "restoring", "wifi")
            val arc = findRootArchive("root_wifi")
            var fileRestored = false
            var fileErr = ""
            if (arc != null) {
                val res = RevDaemonClient.restoreSystemPhoneData(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    category = "wifi",
                    archivePath = arc.absolutePath,
                    passphrase = usePass
                )
                if (res.optBoolean("ok", false)) {
                    fileRestored = true
                } else {
                    fileErr = res.optString("message", "root service error")
                }
            }

            // Live-inject saved networks via `cmd wifi add-network` so Android 11-15 loads them immediately without reboot
            val networksToAdd = mutableListOf<JSONObject>()
            val wifiJsonFile = File(stagingDir, "wifi_networks.json")
            if (wifiJsonFile.exists()) {
                runCatching {
                    val arr = JSONArray(wifiJsonFile.readText())
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { networksToAdd.add(it) }
                    }
                }
            } else if (fileRestored) {
                runCatching {
                    RevContactsCalendarWallpaperStore(context).loadRootWifiNetworks().forEach { net ->
                        networksToAdd.add(JSONObject().apply {
                            put("ssid", net.ssid)
                            put("security", net.security)
                            put("psk", net.preSharedKey)
                            put("hidden", net.hidden)
                        })
                    }
                }
            }

            var liveAdded = 0
            for (net in networksToAdd) {
                val ssid = net.optString("ssid").trim()
                if (ssid.isBlank()) continue
                val psk = net.optString("psk")
                val secRaw = net.optString("security")
                val hidden = net.optBoolean("hidden", false)
                val secType = when {
                    psk.isBlank() || secRaw.equals("Open", ignoreCase = true) || secRaw.equals("OPEN", ignoreCase = true) -> "open"
                    secRaw.contains("WPA3", ignoreCase = true) || secRaw.contains("SAE", ignoreCase = true) -> "wpa3"
                    else -> "wpa2"
                }
                val args = mutableListOf(ssid, secType)
                val cmd = buildString {
                    append("cmd wifi add-network \"\$1\" \"\$2\"")
                    if (secType != "open" && psk.isNotBlank()) {
                        args.add(psk)
                        append(" \"\$3\"")
                    }
                    if (hidden) append(" -h")
                }
                val addRes = RootShell.execRootArgs(cmd, args, timeoutSec = 8)
                if (addRes.exitCode == 0) {
                    liveAdded++
                } else if (secType == "wpa3" && psk.isNotBlank()) {
                    val retry = RootShell.execRootArgs(
                        "cmd wifi add-network \"\$1\" wpa2 \"\$2\"" + if (hidden) " -h" else "",
                        listOf(ssid, psk),
                        timeoutSec = 8
                    )
                    if (retry.exitCode == 0) liveAdded++
                }
            }

            when {
                liveAdded > 0 -> summary.add("$liveAdded Wi-Fi network(s) restored")
                fileRestored -> summary.add("Wi-Fi configs restored (reboot to reload saved networks)")
                arc == null && networksToAdd.isEmpty() -> summary.add("Wi-Fi restore failed: no Wi-Fi backup data found")
                else -> summary.add("Wi-Fi restore failed: ${fileErr.ifBlank { "could not apply Wi-Fi config" }}")
            }
        }

        if ("bluetooth" in categories) {
            val arc = findRootArchive("root_bluetooth")
            if (arc != null) {
                onProgress(86, "restoring", "bluetooth")
                val res = RevDaemonClient.restoreSystemPhoneData(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    category = "bluetooth",
                    archivePath = arc.absolutePath,
                    passphrase = usePass
                )
                if (res.optBoolean("ok", false)) {
                    summary.add("Bluetooth pairings (reboot recommended)")
                } else {
                    summary.add("Bluetooth restore failed: ${res.optString("message", "root service error")}")
                }
            } else {
                summary.add("Bluetooth archive missing in backup")
            }
        }

        if ("rcs" in categories) {
            findRootArchive("root_rcs")?.let { arc ->
                onProgress(89, "restoring", "rcs")
                val msgPkg = "com.google.android.apps.messaging"
                RevDaemonClient.forceStop(context, RevDaemonClient.Backend.ROOT, msgPkg)
                val uid = runCatching { context.packageManager.getApplicationInfo(msgPkg, 0).uid }.getOrDefault(-1)
                if (uid > 0) {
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
                        cleanRestore = false,
                        passphrase = usePass
                    )
                    if (res.optBoolean("ok", false)) {
                        summary.add("RCS databases")
                    }
                }
            }
        }

        if ("dns" in categories) {
            val dnsFile = File(stagingDir, "private_dns.json")
            if (dnsFile.exists()) {
                val obj = runCatching { JSONObject(dnsFile.readText()) }.getOrNull()
                val mode = obj?.optString("mode").orEmpty()
                val spec = obj?.optString("specifier").orEmpty()
                if (mode.isNotBlank()) {
                    RevDaemonClient.putSystemSetting(context, RevDaemonClient.Backend.ROOT, "global", "private_dns_mode", mode)
                }
                if (spec.isNotBlank()) {
                    RevDaemonClient.putSystemSetting(context, RevDaemonClient.Backend.ROOT, "global", "private_dns_specifier", spec)
                }
                if (mode.isNotBlank() || spec.isNotBlank()) summary.add("Private DNS")
            }
        }

        if ("system_settings" in categories) {
            val settingsFile = File(stagingDir, "system_settings.json")
            if (settingsFile.exists()) {
                val rootObj = runCatching { JSONObject(settingsFile.readText()) }.getOrNull()
                var count = 0
                for (ns in listOf("system", "secure", "global")) {
                    val nsObj = rootObj?.optJSONObject(ns) ?: continue
                    val keys = nsObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (!isSafeSystemSettingKey(key)) continue
                        val value = nsObj.optString(key, "")
                        if (value.isNotEmpty() &&
                            RevDaemonClient.putSystemSetting(context, RevDaemonClient.Backend.ROOT, ns, key, value)
                        ) {
                            count++
                        }
                    }
                }
                if (count > 0) summary.add("$count system settings")
            }
        }
        summary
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
        if (rooted) {
            val res = RevDaemonClient.runRclone(
                context, RevDaemonClient.Backend.ROOT, rcloneConfFile.absolutePath, args, timeoutSec
            )
            return res.optInt("exitCode", -1) to res.optString("output")
        }
        val bin = findRcloneBinary(false) ?: return -1 to "rclone binary not installed on device"
        val fullArgs = listOf(bin, "--config", rcloneConfFile.absolutePath) + args
        return runCatching {
            val p = ProcessBuilder(fullArgs).redirectErrorStream(true).start()
            if (!p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return -1 to "rclone timed out"
            }
            p.exitValue() to p.inputStream.bufferedReader().use { it.readText() }
        }.getOrElse { -1 to (it.message ?: "rclone execution failed") }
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
