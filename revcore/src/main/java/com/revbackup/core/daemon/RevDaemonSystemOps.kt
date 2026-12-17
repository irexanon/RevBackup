package com.revbackup.core.daemon

import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevMirrorEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.archive.RevSnapshotEngine
import com.revbackup.core.ipc.IRevProgressCallback
import com.revbackup.core.phonedata.RevContactsCalendarWallpaperStore
import com.revbackup.core.security.RevSecurityGuards
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Fixed, strictly-parameterized privileged system operations executed inside RevDaemonImpl.
 * No arbitrary shell or generic execArgs is exposed.
 */
internal object RevDaemonSystemOps {
    private const val SYSMOUNT_MODULE_DIR = "/data/adb/modules/revbackup_sysmount"
    private val ALLOWED_PHONE_CATEGORIES = setOf("wifi", "bluetooth", "rcs")
    private val HEX_16_REGEX = Regex("^[0-9a-fA-F]{8,64}$")
    private val LOCALES_CSV_REGEX = Regex("^[A-Za-z0-9,_-]{1,128}$")
    private val RCLONE_SUBCOMMANDS = setOf(
        "version", "lsd", "lsjson", "lsf", "copy", "copyto", "sync", "mkdir", "deletefile", "purge", "about", "check"
    )

    fun runFixedProcess(argv: List<String>, timeoutSec: Int = 20): Pair<Int, String> =
        runFixedProcessWithEnv(argv, emptyMap(), timeoutSec)

    fun runFixedProcessWithEnv(
        argv: List<String>,
        extraEnv: Map<String, String>,
        timeoutSec: Int = 20
    ): Pair<Int, String> {
        return runCatching {
            val pb = ProcessBuilder(argv).redirectErrorStream(true)
            if (extraEnv.isNotEmpty()) {
                pb.environment().putAll(extraEnv)
            }
            val proc = pb.start()
            val outHolder = java.util.concurrent.atomic.AtomicReference("")
            val readerThread = Thread({
                val text = runCatching { proc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
                outHolder.set(text)
            }, "RevDaemonProcReader").apply {
                isDaemon = true
                start()
            }
            val boundedTimeout = timeoutSec.coerceIn(2, 600).toLong()
            val finished = proc.waitFor(boundedTimeout, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { readerThread.join(1_000L) }
                return 124 to "ERR_TIMEOUT: Timed out after ${boundedTimeout}s"
            }
            runCatching { readerThread.join(2_000L) }
            proc.exitValue() to outHolder.get().trim()
        }.getOrElse { -1 to (it.message ?: "Process launch failed") }
    }

    /**
     * Queries installed/hidden state and current UID for [packageName] in [userId].
     * Uses ~0.5ms in-process IPackageManager Binder call first, falling back to `pm list packages`.
     */
    fun queryPackageState(packageName: String, userId: Int): JSONObject {
        val out = JSONObject()
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return out.put("ok", false).put("installed", false).put("hidden", false).put("uid", -1)
        }
        RevDaemonBinderFastOps.queryPackageStateFast(packageName, userId)?.let { return it }

        val activeRes = runFixedProcess(listOf("pm", "list", "packages", "-U", "--user", userId.toString(), packageName), 12)
        val activeUid = parsePmPackageUid(activeRes.second, packageName)
        if (activeUid > 0) {
            return out
                .put("ok", true)
                .put("installed", true)
                .put("hidden", false)
                .put("uid", activeUid)
        }
        val allRes = runFixedProcess(listOf("pm", "list", "packages", "-u", "-U", "--user", userId.toString(), packageName), 12)
        val hiddenUid = parsePmPackageUid(allRes.second, packageName)
        return out
            .put("ok", true)
            .put("installed", false)
            .put("hidden", hiddenUid >= 0)
            .put("uid", hiddenUid)
    }

    internal fun parsePmPackageUid(rawOutput: String, packageName: String): Int {
        val prefix = "package:$packageName"
        for (line in rawOutput.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed == prefix || trimmed.startsWith("$prefix ")) {
                val m = Regex("uid:(\\d+)").find(trimmed)
                return m?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
        }
        return -1
    }

    fun setInstallSource(packageName: String, installerPackage: String): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) ||
            !RevSecurityGuards.isValidPackageName(installerPackage)
        ) {
            return JSONObject().put("ok", false).put("message", "Invalid package name")
        }
        if (RevDaemonBinderFastOps.setInstallerPackageNameFast(packageName, installerPackage)) {
            return JSONObject().put("ok", true).put("exitCode", 0).put("output", "fast-binder")
        }
        val (code, out) = runFixedProcess(listOf("pm", "set-installer", packageName, installerPackage), 10)
        return JSONObject().put("ok", code == 0).put("exitCode", code).put("output", out)
    }

    fun listUsers(): JSONObject {
        val (code, out) = runFixedProcess(listOf("pm", "list", "users"), 10)
        return JSONObject().put("ok", code == 0).put("exitCode", code).put("output", out)
    }

    fun getAppOps(packageName: String): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return JSONObject().put("ok", false).put("output", "")
        }
        val (code, out) = runFixedProcess(listOf("appops", "get", packageName), 10)
        return JSONObject().put("ok", code == 0).put("exitCode", code).put("output", out)
    }

    fun readPackageSsaid(packageName: String, userId: Int): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false).put("ssaid", "")
        }
        val ssaidPath = "/data/system/users/$userId/settings_ssaid.xml"
        val file = File(ssaidPath)
        if (!file.exists()) {
            return JSONObject().put("ok", false).put("message", "settings_ssaid.xml not found")
        }
        val abxRes = runFixedProcess(listOf("abx2xml", ssaidPath, "-"), 10)
        val xmlText = if (abxRes.first == 0 && abxRes.second.contains("<settings")) {
            abxRes.second
        } else {
            runCatching { file.readText() }.getOrDefault("")
        }
        val escaped = Regex.escape(packageName)
        val tag = Regex("<setting\\b[^>]*package=\"$escaped\"[^>]*>").find(xmlText)?.value
        val value = tag?.let { Regex("value=\"([^\"]+)\"").find(it)?.groupValues?.get(1) }.orEmpty()
        return JSONObject()
            .put("ok", value.isNotBlank())
            .put("ssaid", value)
            .put("abx", abxRes.first == 0)
    }

    fun writePackageSsaid(packageName: String, userId: Int, ssaidHex: String): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        if (!HEX_16_REGEX.matches(ssaidHex.trim())) return false
        val ssaidPath = "/data/system/users/$userId/settings_ssaid.xml"
        val file = File(ssaidPath)
        if (!file.exists()) return false
        val abxRes = runFixedProcess(listOf("abx2xml", ssaidPath, "-"), 10)
        val isAbx = abxRes.first == 0 && abxRes.second.contains("<settings")
        val xmlText = if (isAbx) abxRes.second else runCatching { file.readText() }.getOrNull() ?: return false

        val escaped = Regex.escape(packageName)
        val match = Regex("<setting\\b[^>]*package=\"$escaped\"[^>]*>").find(xmlText) ?: return false
        val updatedTag = match.value.replace(Regex("value=\"[^\"]+\""), "value=\"${ssaidHex.trim()}\"")
            .replace(Regex("defaultValue=\"[^\"]+\""), "defaultValue=\"${ssaidHex.trim()}\"")
        val patchedXml = xmlText.substring(0, match.range.first) + updatedTag + xmlText.substring(match.range.last + 1)

        val tmpXml = File.createTempFile("rev_ssaid_", ".xml")
        return try {
            tmpXml.writeText(patchedXml)
            if (isAbx) {
                val (code, _) = runFixedProcess(listOf("xml2abx", tmpXml.absolutePath, ssaidPath), 10)
                code == 0
            } else {
                file.writeText(patchedXml)
                true
            }
        } finally {
            tmpXml.delete()
        }
    }

    fun getNetpolicy(uid: Int): JSONObject {
        if (uid <= 0) return JSONObject().put("ok", false)
        val bl = runFixedProcess(listOf("cmd", "netpolicy", "list", "restrict-background-blacklist"), 8)
        val wl = runFixedProcess(listOf("cmd", "netpolicy", "list", "restrict-background-whitelist"), 8)
        val uidStr = uid.toString()
        val blSet = Regex("\\b\\d+\\b").findAll(bl.second).map { it.value }.toSet()
        val wlSet = Regex("\\b\\d+\\b").findAll(wl.second).map { it.value }.toSet()
        return JSONObject()
            .put("ok", bl.first == 0 || wl.first == 0)
            .put("restrict_background", uidStr in blSet)
            .put("whitelist", uidStr in wlSet)
    }

    fun setNetpolicy(uid: Int, restrictBackground: Boolean, whitelist: Boolean): Boolean {
        if (uid <= 0) return false
        var ok = true
        val blAction = if (restrictBackground) "add" else "remove"
        val r1 = runFixedProcess(listOf("cmd", "netpolicy", blAction, "restrict-background-blacklist", uid.toString()), 8)
        if (r1.first != 0) ok = false
        val wlAction = if (whitelist) "add" else "remove"
        val r2 = runFixedProcess(listOf("cmd", "netpolicy", wlAction, "restrict-background-whitelist", uid.toString()), 8)
        if (r2.first != 0) ok = false
        return ok
    }

    fun getBatteryWhitelist(packageName: String): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        val (code, out) = runFixedProcess(listOf("dumpsys", "deviceidle", "whitelist"), 8)
        if (code != 0) return false
        return out.lineSequence().any { line ->
            val parts = line.split(',')
            parts.size >= 2 && parts[1].trim() == packageName
        }
    }

    fun setBatteryWhitelist(packageName: String, whitelisted: Boolean): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        val arg = if (whitelisted) "+$packageName" else "-$packageName"
        val (code, _) = runFixedProcess(listOf("dumpsys", "deviceidle", "whitelist", arg), 8)
        return code == 0
    }

    fun getNotificationPolicy(packageName: String): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return JSONObject().put("ok", false)
        val (code, out) = runFixedProcess(listOf("appops", "get", packageName, "POST_NOTIFICATION"), 8)
        val allowed = !out.contains("ignore", ignoreCase = true) && !out.contains("deny", ignoreCase = true)
        return JSONObject().put("ok", code == 0).put("allowed", allowed).put("raw", out)
    }

    fun setNotificationPolicy(packageName: String, allowed: Boolean): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        val mode = if (allowed) "allow" else "ignore"
        if (RevDaemonBinderFastOps.setAppOpModeFast(packageName, "POST_NOTIFICATION", mode)) {
            return true
        }
        val (code, _) = runFixedProcess(listOf("appops", "set", packageName, "POST_NOTIFICATION", mode), 8)
        return code == 0
    }

    fun getSystemSetting(namespace: String, key: String): JSONObject {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace) || !RevSecurityGuards.isValidSettingKey(key)) {
            return JSONObject().put("ok", false).put("value", "")
        }
        val (code, out) = runFixedProcess(listOf("settings", "get", namespace, key), 6)
        return JSONObject().put("ok", code == 0).put("value", out)
    }

    fun listSystemSettings(namespace: String): JSONObject {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace)) {
            return JSONObject().put("ok", false).put("output", "")
        }
        val (code, out) = runFixedProcess(listOf("settings", "list", namespace), 10)
        return JSONObject().put("ok", code == 0).put("output", out)
    }

    fun putSystemSetting(namespace: String, key: String, value: String): Boolean {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace) || !RevSecurityGuards.isValidSettingKey(key)) {
            return false
        }
        if (value.length > 1024 || value.indexOf('\u0000') >= 0) return false
        val (code, _) = runFixedProcess(listOf("settings", "put", namespace, key, value), 6)
        return code == 0
    }

    fun deleteSystemSetting(namespace: String, key: String): Boolean {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace) || !RevSecurityGuards.isValidSettingKey(key)) {
            return false
        }
        val (code, _) = runFixedProcess(listOf("settings", "delete", namespace, key), 6)
        return code == 0
    }

    fun getDeviceConfig(namespace: String, key: String): JSONObject {
        if (!RevSecurityGuards.isValidDeviceConfigNamespace(namespace) || !RevSecurityGuards.isValidDeviceConfigKey(key)) {
            return JSONObject().put("ok", false).put("value", "")
        }
        val (code, out) = runFixedProcess(listOf("device_config", "get", namespace, key), 6)
        return JSONObject().put("ok", code == 0).put("value", out.trim())
    }

    fun putDeviceConfig(namespace: String, key: String, value: String): Boolean {
        if (!RevSecurityGuards.isValidDeviceConfigNamespace(namespace) || !RevSecurityGuards.isValidDeviceConfigKey(key)) {
            return false
        }
        if (value.isBlank() || value.length > 256 || value.indexOf('\u0000') >= 0) return false
        val (code, _) = runFixedProcess(listOf("device_config", "put", namespace, key, value), 6)
        return code == 0
    }

    fun deleteDeviceConfig(namespace: String, key: String): Boolean {
        if (!RevSecurityGuards.isValidDeviceConfigNamespace(namespace) || !RevSecurityGuards.isValidDeviceConfigKey(key)) {
            return false
        }
        val (code, _) = runFixedProcess(listOf("device_config", "delete", namespace, key), 6)
        return code == 0
    }

    fun backupSystemPhoneData(
        category: String,
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): JSONObject {
        if (category !in ALLOWED_PHONE_CATEGORIES) {
            return JSONObject().put("ok", false).put("code", "ERR_INVALID_CATEGORY").put("message", "Unsupported category: $category")
        }
        if (!RevSecurityGuards.isAllowedWritePath(outArchivePath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Invalid output archive path")
        }
        val srcDir = resolvePhoneCategoryDir(category)
            ?: return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("message", "Source directory not found for $category")
        return runCatching {
            val outFile = File(outArchivePath)
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(srcDir, category, excludeCache = true)),
                outArchiveFile = outFile,
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "packing-$category", item, done, total) }
                }
            )
            if (stats.entriesProcessed <= 0) {
                outFile.delete()
                return@runCatching JSONObject()
                    .put("ok", false)
                    .put("code", "ERR_EMPTY")
                    .put("message", "No readable files found in ${srcDir.absolutePath}")
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("source_dir", srcDir.absolutePath)
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_PACK").put("message", err.message ?: "Pack failed")
        }
    }

    fun getAppLocales(packageName: String, userId: Int): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false).put("locales", "")
        }
        val (code, out) = runFixedProcess(
            listOf("cmd", "locale", "get-app-locales", packageName, "--user", userId.toString()),
            8
        )
        if (code != 0) {
            return JSONObject().put("ok", false).put("locales", "")
        }
        val bracket = Regex("\\[([^\\]]*)\\]").find(out)?.groupValues?.get(1).orEmpty()
        val cleaned = bracket.split(',').map { it.trim() }.filter { it.isNotBlank() }.joinToString(",")
        return JSONObject().put("ok", true).put("locales", cleaned)
    }

    fun setAppLocales(packageName: String, userId: Int, localesCsv: String): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        val clean = localesCsv.split(',').map { it.trim() }.filter { it.isNotBlank() }.joinToString(",")
        if (clean.isBlank() || !LOCALES_CSV_REGEX.matches(clean)) return false
        val (code, _) = runFixedProcess(
            listOf("cmd", "locale", "set-app-locales", packageName, "--user", userId.toString(), "--locales", clean),
            8
        )
        return code == 0
    }

    fun getNotificationChannelState(packageName: String, userId: Int): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false)
        }
        var (code, out) = runFixedProcess(listOf("dumpsys", "notification", "--noredact"), 12)
        if (code != 0 || out.isBlank()) {
            val fb = runFixedProcess(listOf("dumpsys", "notification"), 12)
            code = fb.first
            out = fb.second
        }
        if (code != 0 || out.isBlank()) {
            return JSONObject().put("ok", false)
        }
        val channels = JSONArray()
        val muted = JSONArray()
        var bubbles = -1
        var inPkg = false
        val pkgMarker = "AppSettings: $packageName "
        out.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("AppSettings: ")) {
                inPkg = line.startsWith(pkgMarker)
                if (inPkg) {
                    Regex("(?:bubblePreference|bubbles)=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()?.let {
                        bubbles = it
                    }
                }
            } else if (inPkg) {
                if (line.startsWith("NotificationChannel{")) {
                    val id = Regex("mId='([^']*)'").find(line)?.groupValues?.get(1).orEmpty()
                    val name = Regex("mName=([^,}]*)").find(line)?.groupValues?.get(1).orEmpty().trim()
                    val imp = Regex("mImportance=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                    if (id.isNotBlank()) {
                        channels.put(JSONObject().put("id", id).put("name", name).put("importance", imp))
                        if (imp == 0) muted.put(id)
                    }
                } else if (line.startsWith("NotificationChannelGroup{") || line.startsWith("AggregatedStats") || line.startsWith("Notification History")) {
                    inPkg = false
                }
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("bubbles", bubbles)
            .put("channels", channels)
            .put("muted_channels", muted)
    }

    fun setNotificationBubblePreference(packageName: String, userId: Int, bubblePref: Int): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        if (bubblePref !in 0..2) return false
        val (code, _) = runFixedProcess(
            listOf("cmd", "notification", "set_bubbles", packageName, bubblePref.toString(), userId.toString()),
            8
        )
        return code == 0
    }

    fun restoreSystemPhoneData(
        category: String,
        archivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): JSONObject {
        if (category !in ALLOWED_PHONE_CATEGORIES) {
            return JSONObject().put("ok", false).put("code", "ERR_INVALID_CATEGORY").put("message", "Unsupported category: $category")
        }
        if (!RevSecurityGuards.isAllowedReadPath(archivePath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Invalid archive path")
        }
        val targetDir = resolvePhoneCategoryDir(category, forRestore = true)
            ?: return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("message", "Target directory not found for $category")
        return runCatching {
            val rcsUid = if (category == "rcs") {
                queryPackageState("com.google.android.apps.messaging", 0).optInt("uid", -1)
            } else -1
            if (category == "rcs" && !targetDir.exists()) {
                targetDir.mkdirs()
            }
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(archivePath),
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = category,
                        targetDir = targetDir,
                        targetUid = rcsUid,
                        targetGid = rcsUid,
                        restoreSelinux = true,
                        requireExplicitOwnership = false
                    )
                ),
                passphrase = passphrase,
                cleanRestore = false,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "restoring-$category", item, done, total) }
                }
            )
            RevPosixFs.restoreconRecursive(targetDir)
            var wifiFallbackAdded = 0
            var wifiEnterpriseCount = 0
            if (category == "wifi") {
                runCatching {
                    runFixedProcess(listOf("cmd", "wifi", "set-wifi-enabled", "disabled"), 5)
                    Thread.sleep(600L)
                    runFixedProcess(listOf("cmd", "wifi", "set-wifi-enabled", "enabled"), 5)
                    Thread.sleep(800L)
                }
                val configFile = File(targetDir, "WifiConfigStore.xml")
                if (configFile.exists()) {
                    val parsed = RevContactsCalendarWallpaperStore.parseWifiConfigStoreXml(
                        runCatching { configFile.readText() }.getOrDefault("")
                    )
                    wifiEnterpriseCount = parsed.count { it.isEnterprise }
                    val existingOut = runFixedProcess(listOf("cmd", "wifi", "list-networks"), 6).second
                    parsed.filter { !it.isEnterprise }.forEach { net ->
                        if (net.ssid.isNotBlank() && !existingOut.contains(net.ssid)) {
                            val args = mutableListOf("cmd", "wifi", "add-network", net.ssid)
                            when {
                                net.security.contains("SAE", ignoreCase = true) && net.preSharedKey.isNotBlank() -> {
                                    args += listOf("wpa3", net.preSharedKey)
                                }
                                net.preSharedKey.isNotBlank() -> {
                                    args += listOf("wpa2", net.preSharedKey)
                                }
                                else -> args += "open"
                            }
                            if (net.hidden) args += "-h"
                            if (runFixedProcess(args, 5).first == 0) {
                                wifiFallbackAdded++
                            }
                        }
                    }
                }
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("wifiFallbackAdded", wifiFallbackAdded)
                .put("wifiEnterpriseCount", wifiEnterpriseCount)
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_UNPACK").put("message", err.message ?: "Restore failed")
        }
    }

    private fun resolvePhoneCategoryDir(category: String, forRestore: Boolean = false): File? = when (category) {
        "wifi" -> listOf(
            File("/data/misc/apexdata/com.android.wifi"),
            File("/data/misc/wifi")
        ).firstOrNull { it.exists() && it.isDirectory }
        "bluetooth" -> File("/data/misc/bluedroid").takeIf { it.exists() || forRestore }
        "rcs" -> File("/data/user/0/com.google.android.apps.messaging/databases").takeIf { it.exists() || forRestore }
        else -> null
    }

    fun listSysMountEntries(): JSONObject {
        val ksuProbe = runFixedProcess(listOf("uname", "-r"), 5)
        val isKsu = ksuProbe.second.contains("KSU", ignoreCase = true) || File("/data/adb/ksu").exists()
        val entries = JSONArray()
        for (sub in listOf("app", "priv-app")) {
            val dir = File("$SYSMOUNT_MODULE_DIR/system/$sub")
            dir.listFiles()?.filter { it.isDirectory }?.forEach { child ->
                entries.put(
                    JSONObject()
                        .put("package", child.name)
                        .put("privApp", sub == "priv-app")
                        .put("path", child.absolutePath)
                )
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("ksu", isKsu)
            .put("entries", entries)
    }

    fun mountSystemApp(packageName: String, apkPath: String, splitPaths: List<String>, privApp: Boolean): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return JSONObject().put("ok", false).put("message", "Invalid package name")
        }
        if (!RevSecurityGuards.isAllowedReadPath(apkPath)) {
            return JSONObject().put("ok", false).put("message", "Invalid APK path")
        }
        val sub = if (privApp) "priv-app" else "app"
        val modRoot = File(SYSMOUNT_MODULE_DIR)
        val targetDir = File(modRoot, "system/$sub/$packageName")
        return runCatching {
            targetDir.mkdirs()
            val moduleProp = File(modRoot, "module.prop")
            if (!moduleProp.exists()) {
                moduleProp.writeText(
                    "id=revbackup_sysmount\nname=RevBackup SysMount\nversion=v1\nversionCode=1\nauthor=RevBackup\ndescription=System app mount entries managed by RevBackup\n"
                )
            }
            File(apkPath).copyTo(File(targetDir, "base.apk"), overwrite = true)
            for (split in splitPaths) {
                if (RevSecurityGuards.isAllowedReadPath(split)) {
                    val f = File(split)
                    if (f.exists() && f.isFile) {
                        f.copyTo(File(targetDir, f.name), overwrite = true)
                    }
                }
            }
            RevPosixFs.restoreconRecursive(targetDir)
            JSONObject().put("ok", true).put("message", "Mounted $packageName under system/$sub")
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("message", err.message ?: "Mount failed")
        }
    }

    fun unmountSystemApp(packageName: String): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        var deleted = false
        for (sub in listOf("app", "priv-app")) {
            val dir = File("$SYSMOUNT_MODULE_DIR/system/$sub/$packageName")
            if (dir.exists()) {
                if (RevPosixFs.deleteRecursivelyNoFollow(dir)) deleted = true
            }
        }
        return deleted
    }

    fun runSysMountMaintenance(): JSONObject {
        val modRoot = File(SYSMOUNT_MODULE_DIR)
        if (!modRoot.exists()) {
            return JSONObject().put("ok", true).put("message", "SysMount module not present")
        }
        val ok = RevPosixFs.restoreconRecursive(modRoot)
        return JSONObject().put("ok", ok).put("message", if (ok) "SELinux labels refreshed" else "restorecon returned non-zero")
    }

    fun runRclone(configPath: String, args: List<String>, timeoutSec: Int): JSONObject {
        if (args.isEmpty() || args.first() !in RCLONE_SUBCOMMANDS) {
            return JSONObject().put("exitCode", -1).put("output", "ERR_RCLONE_ARG: Unsupported rclone subcommand")
        }
        if (configPath.isNotBlank() && !RevSecurityGuards.isAllowedReadPath(configPath)) {
            return JSONObject().put("exitCode", -1).put("output", "ERR_PATH_REJECTED: Unsafe rclone config path")
        }
        if (args.any { it.indexOf('\u0000') >= 0 }) {
            return JSONObject().put("exitCode", -1).put("output", "ERR_RCLONE_ARG: Invalid null byte in argument")
        }
        val bin = listOf(
            "/data/adb/revbackup/bin/rclone",
            "/data/adb/ksu/bin/rclone",
            "/data/adb/ap/bin/rclone",
            "/data/adb/magisk/rclone",
            "/data/adb/modules/rclone/system/bin/rclone",
            "/data/data/com.termux/files/usr/bin/rclone",
            "/data/local/tmp/revbackup/bin/rclone",
            "/system/bin/rclone",
            "/system/xbin/rclone"
        ).firstOrNull { File(it).canExecute() } ?: "rclone"

        val argv = buildList {
            add(bin)
            if (configPath.isNotBlank()) {
                add("--config")
                add(configPath)
            }
            addAll(args)
        }
        val rcloneHome = File("/data/adb/revbackup").apply { runCatching { mkdirs() } }.absolutePath
        val env = mapOf(
            "SSL_CERT_DIR" to "/system/etc/security/cacerts",
            "HOME" to rcloneHome
        )
        val (code, out) = runFixedProcessWithEnv(argv, env, timeoutSec.coerceIn(5, 600))
        return JSONObject().put("exitCode", code).put("output", out)
    }

    private const val NOTIFICATION_POLICY_PATH = "/data/system/notification_policy.xml"
    private const val ADB_ROOT_PREFIX = "/data/adb"

    private fun isAllowedAdbPath(rawPath: String): Boolean =
        RevSecurityGuards.isUnderAllowedRoots(rawPath, listOf(ADB_ROOT_PREFIX))

    fun backupAdbSubtree(
        adbSourcePath: String,
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): JSONObject {
        if (!isAllowedAdbPath(adbSourcePath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Source must be inside /data/adb")
        }
        if (!RevSecurityGuards.isAllowedWritePath(outArchivePath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Archive output outside allowed storage roots")
        }
        val src = File(adbSourcePath)
        if (!src.exists() || !src.isDirectory) {
            return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("message", "/data/adb subtree not found: $adbSourcePath")
        }
        return runCatching {
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(src, "", excludeCache = false)),
                outArchiveFile = File(outArchivePath),
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "packing-adb", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_PACK").put("message", err.message ?: "/data/adb backup failed")
        }
    }

    fun restoreAdbSubtree(
        archivePath: String,
        adbTargetPath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): JSONObject {
        if (!RevSecurityGuards.isAllowedReadPath(archivePath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Invalid archive path")
        }
        if (!isAllowedAdbPath(adbTargetPath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Target must be inside /data/adb")
        }
        val targetDir = File(adbTargetPath)
        return runCatching {
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(archivePath),
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "",
                        targetDir = targetDir,
                        restoreSelinux = true,
                        requireExplicitOwnership = false
                    )
                ),
                passphrase = passphrase,
                cleanRestore = false,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "restoring-adb", item, done, total) }
                }
            )
            RevPosixFs.restoreconRecursive(targetDir)
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("warnings", JSONArray(stats.warnings))
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_UNPACK").put("message", err.message ?: "/data/adb restore failed")
        }
    }

    @Volatile private var cachedNotifXmlText: String = ""
    @Volatile private var cachedNotifXmlMtime: Long = -1L
    @Volatile private var cachedNotifXmlLen: Long = -1L
    @Volatile private var cachedNotifXmlReadAtMs: Long = 0L

    fun readNotificationPolicyXml(): String {
        val file = File(NOTIFICATION_POLICY_PATH)
        if (!file.exists()) return ""
        val now = System.currentTimeMillis()
        val mtime = file.lastModified()
        val len = file.length()
        if (cachedNotifXmlText.isNotEmpty() &&
            mtime == cachedNotifXmlMtime &&
            len == cachedNotifXmlLen &&
            (now - cachedNotifXmlReadAtMs) < 15_000L
        ) {
            return cachedNotifXmlText
        }
        val abxRes = runFixedProcess(listOf("abx2xml", NOTIFICATION_POLICY_PATH, "-"), 10)
        val xml = if (abxRes.first == 0 && abxRes.second.contains("<notification-policy")) {
            abxRes.second
        } else {
            runCatching { file.readText() }.getOrDefault("")
        }
        if (xml.isNotEmpty()) {
            cachedNotifXmlText = xml
            cachedNotifXmlMtime = mtime
            cachedNotifXmlLen = len
            cachedNotifXmlReadAtMs = now
        }
        return xml
    }

    /**
     * Daemon-side package slice extraction: avoids transferring the entire 1+ MiB
     * `/data/system/notification_policy.xml` across Android's 1 MiB Binder IPC buffer.
     */
    fun readNotificationPolicyPackage(packageName: String): String {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return ""
        val fullXml = readNotificationPolicyXml()
        if (fullXml.isBlank()) return ""
        return extractNotificationPolicyPackageBlock(fullXml, packageName).orEmpty()
    }

    fun writeNotificationPolicyPackage(packageName: String, packageBlockXml: String, userId: Int = 0): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || packageBlockXml.isBlank()) return false
        if (packageBlockXml.length > com.revbackup.core.system.NotificationPolicySlicer.MAX_PACKAGE_BLOCK_CHARS ||
            packageBlockXml.indexOf('\u0000') >= 0
        ) return false
        val file = File(NOTIFICATION_POLICY_PATH)
        if (!file.exists()) return false
        val abxRes = runFixedProcess(listOf("abx2xml", NOTIFICATION_POLICY_PATH, "-"), 10)
        val isAbx = abxRes.first == 0 && abxRes.second.contains("<notification-policy")
        val fullXml = if (isAbx) abxRes.second else runCatching { file.readText() }.getOrNull() ?: return false

        val targetUid = RevDaemonBinderFastOps.resolvePackageUidFast(packageName, userId)
            .let { if (it > 0) it else queryPackageState(packageName, userId).optInt("uid", -1) }
        val merged = com.revbackup.core.system.NotificationPolicySlicer.mergePackageBlock(
            fullXml = fullXml,
            packageName = packageName,
            packageBlockXml = packageBlockXml,
            targetUid = targetUid
        ) ?: return false

        // Keep atomic .xml.bak safety backup before mutating system notification policy
        runCatching { file.copyTo(File("$NOTIFICATION_POLICY_PATH.bak"), overwrite = true) }

        val tmpXml = File.createTempFile("rev_notif_", ".xml")
        return try {
            tmpXml.writeText(merged)
            val ok = if (isAbx) {
                val (code, _) = runFixedProcess(listOf("xml2abx", tmpXml.absolutePath, NOTIFICATION_POLICY_PATH), 10)
                code == 0
            } else {
                file.writeText(merged)
                true
            }
            if (ok) {
                cachedNotifXmlText = ""
                cachedNotifXmlReadAtMs = 0L
                RevPosixFs.restoreconRecursive(file)
            }
            ok
        } finally {
            tmpXml.delete()
        }
    }

    fun extractNotificationPolicyPackageBlock(fullXml: String, packageName: String): String? =
        com.revbackup.core.system.NotificationPolicySlicer.extractPackageBlock(fullXml, packageName)

    fun mergeNotificationPolicyPackageBlock(
        fullXml: String,
        packageName: String,
        packageBlockXml: String
    ): String? = com.revbackup.core.system.NotificationPolicySlicer.mergePackageBlock(
        fullXml = fullXml,
        packageName = packageName,
        packageBlockXml = packageBlockXml,
        targetUid = -1
    )

    /**
     * Parameterized ART Dex Profile backup (`/data/misc/profiles/cur/<userId>/<pkg>` and
     * `/data/misc/profiles/ref/<pkg>`) so restored apps launch immediately without JIT warmup lag.
     */
    fun backupArtProfiles(
        packageName: String,
        userId: Int,
        outArchivePath: String,
        passphrase: String
    ): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false).put("code", "ERR_INVALID_PACKAGE").put("message", "Invalid package/user")
        }
        if (!RevSecurityGuards.isAllowedWritePath(outArchivePath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Invalid archive path")
        }
        val curDir = File("/data/misc/profiles/cur/$userId/$packageName")
        val refDir = File("/data/misc/profiles/ref/$packageName")
        val sources = buildList {
            if (curDir.exists() && curDir.isDirectory && curDir.listFiles()?.isNotEmpty() == true) {
                add(RevArchiveEngine.TreeSource(curDir, "cur", excludeCache = false))
            }
            if (refDir.exists() && refDir.isDirectory && refDir.listFiles()?.isNotEmpty() == true) {
                add(RevArchiveEngine.TreeSource(refDir, "ref", excludeCache = false))
            }
        }
        if (sources.isEmpty()) {
            return JSONObject().put("ok", false).put("empty", true).put("code", "ERR_EMPTY").put("message", "No ART profiles present")
        }
        return runCatching {
            val outFile = File(outArchivePath)
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = sources,
                outArchiveFile = outFile,
                passphrase = passphrase
            )
            if (stats.entriesProcessed <= 0) {
                outFile.delete()
                return@runCatching JSONObject().put("ok", false).put("empty", true).put("code", "ERR_EMPTY")
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("archiveSize", outFile.length())
                .put("sha256", stats.archiveSha256)
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_PACK").put("message", err.message ?: "ART profile backup failed")
        }
    }

    /**
     * Restores ART Dex Profiles into `/data/misc/profiles/cur/<userId>/<pkg>` (owned by [targetUid])
     * and `/data/misc/profiles/ref/<pkg>` (owned by `system`/1000:targetUid, mode 0640) + triggers
     * `cmd package compile -m speed-profile <pkg>` asynchronously/fast so ART compiles native oat code.
     */
    fun restoreArtProfiles(
        packageName: String,
        userId: Int,
        targetUid: Int,
        archivePath: String,
        passphrase: String
    ): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false).put("code", "ERR_INVALID_PACKAGE").put("message", "Invalid package/user")
        }
        if (!RevSecurityGuards.isAllowedReadPath(archivePath)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Invalid archive path")
        }
        val effUid = if (targetUid > 0) targetUid else queryPackageState(packageName, userId).optInt("uid", -1)
        if (effUid <= 0) {
            return JSONObject().put("ok", false).put("code", "ERR_UID_NOT_FOUND").put("message", "Target package UID not found")
        }
        val curDir = File("/data/misc/profiles/cur/$userId/$packageName").apply { mkdirs() }
        val refDir = File("/data/misc/profiles/ref/$packageName").apply { mkdirs() }
        return runCatching {
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(archivePath),
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "cur",
                        targetDir = curDir,
                        targetUid = effUid,
                        targetGid = effUid,
                        restoreSelinux = true,
                        requireExplicitOwnership = true
                    ),
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "ref",
                        targetDir = refDir,
                        targetUid = 1000, // system
                        targetGid = effUid,
                        restoreSelinux = true,
                        requireExplicitOwnership = false
                    )
                ),
                passphrase = passphrase,
                cleanRestore = false
            )
            RevPosixFs.restoreconRecursive(curDir)
            RevPosixFs.restoreconRecursive(refDir)
            // Trigger profile-guided dexopt compilation (non-fatal if skipped by ROM)
            val (compileCode, _) = runFixedProcess(
                listOf("cmd", "package", "compile", "-m", "speed-profile", packageName),
                25
            )
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("compiled", compileCode == 0)
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_UNPACK").put("message", err.message ?: "ART profile restore failed")
        }
    }

    fun createDaemonSnapshot(
        sourceDir: String,
        repoDir: String,
        excludeCache: Boolean,
        includeGlobs: List<String>,
        excludeGlobs: List<String>,
        passphrase: String,
        dryRun: Boolean,
        callback: IRevProgressCallback?
    ): JSONObject {
        if (!RevSecurityGuards.isAllowedReadPath(sourceDir) || !RevSecurityGuards.isAllowedWritePath(repoDir)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Snapshot path outside allowed roots")
        }
        val src = File(sourceDir)
        if (!src.exists() || !src.isDirectory) {
            return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("message", "Snapshot source not found: $sourceDir")
        }
        return runCatching {
            val isAppDataSrc = sourceDir.startsWith("/data/user/") ||
                sourceDir.startsWith("/data/user_de/") ||
                sourceDir.startsWith("/data/data/")
            val res = RevSnapshotEngine.createSnapshot(
                sourceDir = src,
                repoDir = File(repoDir),
                passphrase = passphrase,
                excludeCache = excludeCache,
                includeGlobs = includeGlobs,
                excludeGlobs = excludeGlobs,
                dryRun = dryRun,
                isAppData = isAppDataSrc,
                onProgress = { pct, item ->
                    runCatching { callback?.onProgress(pct, "snapshot", item, 0L, 0L) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("snapshotId", res.snapshotId)
                .put("filesProcessed", res.filesProcessed)
                .put("bytes", res.totalBytes)
                .put("newChunks", res.newChunksWritten)
                .put("reusedChunks", res.reusedChunks)
                .put("skippedSpecial", res.skippedSpecial)
                .put("dryRun", res.dryRun)
                .put("warnings", JSONArray(res.warnings))
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_SNAPSHOT").put("message", err.message ?: "Snapshot failed")
        }
    }

    fun restoreDaemonSnapshot(
        repoDir: String,
        snapshotId: String,
        targetDir: String,
        targetUid: Int,
        targetGid: Int,
        restoreSelinux: Boolean,
        cleanRestore: Boolean,
        passphrase: String
    ): JSONObject {
        if (!RevSecurityGuards.isAllowedReadPath(repoDir) || !RevSecurityGuards.isAllowedWritePath(targetDir)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Restore path outside allowed roots")
        }
        val isPrivateApp = targetDir.startsWith("/data/user/") || targetDir.startsWith("/data/user_de/") || targetDir.startsWith("/data/data/")
        if (isPrivateApp && targetUid <= 0) {
            return JSONObject().put("ok", false).put("code", "ERR_UID_NOT_FOUND").put("message", "ERR_UID_NOT_FOUND: Explicit current UID required")
        }
        val dst = File(targetDir)
        return runCatching {
            val count = RevSnapshotEngine.restoreSnapshot(
                repoDir = File(repoDir),
                snapshotId = snapshotId,
                targetDir = dst,
                passphrase = passphrase,
                cleanRestore = cleanRestore
            )
            if (isPrivateApp && targetUid > 0) {
                val uidStr = "$targetUid:${if (targetGid > 0) targetGid else targetUid}"
                runFixedProcess(listOf("chown", "-R", uidStr, dst.absolutePath), 30)
            }
            if (restoreSelinux) {
                RevPosixFs.restoreconRecursive(dst)
            }
            JSONObject().put("ok", true).put("entries", count)
        }.getOrElse { err ->
            val msg = err.message ?: "Snapshot restore failed"
            val code = if (msg.contains("ERR_WRONG_PASSWORD") || err is javax.crypto.AEADBadTagException) "ERR_WRONG_PASSWORD" else "ERR_SNAPSHOT_RESTORE"
            JSONObject().put("ok", false).put("code", code).put("message", msg)
        }
    }

    fun syncDaemonMirror(
        sourceDir: String,
        mirrorDir: String,
        excludeCache: Boolean,
        includeGlobs: List<String>,
        excludeGlobs: List<String>,
        deleteExtraneous: Boolean,
        dryRun: Boolean,
        targetUid: Int,
        targetGid: Int,
        restoreSelinux: Boolean
    ): JSONObject {
        if (!RevSecurityGuards.isAllowedReadPath(sourceDir) || !RevSecurityGuards.isAllowedWritePath(mirrorDir)) {
            return JSONObject().put("ok", false).put("code", "ERR_PATH_REJECTED").put("message", "Mirror path outside allowed roots")
        }
        val src = File(sourceDir)
        if (!src.exists() || !src.isDirectory) {
            return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("message", "Mirror source not found: $sourceDir")
        }
        val dst = File(mirrorDir)
        return runCatching {
            val isAppDataSrc = sourceDir.startsWith("/data/user/") ||
                sourceDir.startsWith("/data/user_de/") ||
                sourceDir.startsWith("/data/data/")
            val stats = RevMirrorEngine.syncTree(
                sourceDir = src,
                mirrorDir = dst,
                excludeCache = excludeCache,
                includeGlobs = includeGlobs,
                excludeGlobs = excludeGlobs,
                deleteExtraneous = deleteExtraneous,
                dryRun = dryRun,
                isAppData = isAppDataSrc
            )
            if (!dryRun && targetUid > 0) {
                val existingGid = if (!mirrorDir.startsWith("/data/user/") && !mirrorDir.startsWith("/data/user_de/") && !mirrorDir.startsWith("/data/data/")) {
                    runCatching { android.system.Os.stat(dst.absolutePath).st_gid }.getOrDefault(-1)
                } else -1
                val effGid = when {
                    existingGid > 0 -> existingGid
                    targetGid > 0 -> targetGid
                    else -> targetUid
                }
                RevPosixFs.chownRecursive(dst, targetUid, effGid)
            }
            if (!dryRun && restoreSelinux) {
                RevPosixFs.restoreconRecursive(dst)
            }
            JSONObject()
                .put("ok", true)
                .put("copiedFiles", stats.copiedFiles)
                .put("skippedUnchanged", stats.skippedUnchanged)
                .put("deletedFiles", stats.deletedFiles)
                .put("skippedSpecial", stats.skippedSpecial)
                .put("bytes", stats.bytesCopied)
                .put("dryRun", stats.dryRun)
                .put("warnings", JSONArray(stats.warnings))
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_MIRROR").put("message", err.message ?: "Mirror sync failed")
        }
    }
}
