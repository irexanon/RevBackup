package com.revbackup.core.daemon

import android.net.wifi.WifiConfiguration
import android.os.Build
import android.os.Bundle
import android.os.Process
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevMirrorEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.archive.RevSnapshotEngine
import com.revbackup.core.ipc.IRevProgressCallback
import com.revbackup.core.model.WifiNetworkEntry
import com.revbackup.core.phonedata.RevContactsCalendarWallpaperStore
import com.revbackup.core.security.RevSecurityGuards
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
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
            val boundedTimeout = timeoutSec.coerceIn(2, 3600).toLong()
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
                .put("enabled", true)
                .put("uid", activeUid)
        }
        val allRes = runFixedProcess(listOf("pm", "list", "packages", "-u", "-U", "--user", userId.toString(), packageName), 12)
        val hiddenUid = parsePmPackageUid(allRes.second, packageName)
        return out
            .put("ok", true)
            .put("installed", false)
            .put("hidden", hiddenUid >= 0)
            .put("enabled", false)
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

    fun installExistingForUser(packageName: String, userId: Int): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false).put("message", "Invalid package or user")
        }
        val (cmdCode, cmdOut) = runFixedProcess(
            listOf("cmd", "package", "install-existing", "--user", userId.toString(), packageName),
            20
        )
        if (cmdCode == 0 && (cmdOut.contains("installed for user", ignoreCase = true) || !cmdOut.contains("Failure", ignoreCase = true))) {
            val state = queryPackageState(packageName, userId)
            if (state.optBoolean("installed", false)) {
                return JSONObject().put("ok", true).put("output", cmdOut)
            }
        }
        val (pmCode, pmOut) = runFixedProcess(
            listOf("pm", "install-existing", "--user", userId.toString(), packageName),
            20
        )
        val nowInstalled = queryPackageState(packageName, userId).optBoolean("installed", false)
        return JSONObject()
            .put("ok", pmCode == 0 && nowInstalled)
            .put("output", pmOut.ifBlank { cmdOut })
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

    fun getAppOps(packageName: String): JSONObject = getAppOpsForUser(packageName, 0)

    fun getAppOpsForUser(packageName: String, userId: Int): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false).put("output", "").put("uidOutput", "")
        }
        RevDaemonBinderFastOps.getAppOpsForPackageFast(packageName, userId)?.let { (pkgOut, uidOut) ->
            return JSONObject()
                .put("ok", true)
                .put("exitCode", 0)
                .put("output", pkgOut)
                .put("uidOutput", uidOut)
        }
        val pkgArgs = if (userId > 0) {
            listOf("cmd", "appops", "get", "--user", userId.toString(), packageName)
        } else {
            listOf("cmd", "appops", "get", packageName)
        }
        var (code, out) = runFixedProcess(pkgArgs, 10)
        if (code != 0) {
            val fb = runFixedProcess(pkgArgs.drop(1), 10)
            code = fb.first; out = fb.second
        }
        val uidArgs = listOf("cmd", "appops", "get", "--user", userId.toString(), "--uid", packageName)
        var (uidCode, uidOut) = runFixedProcess(uidArgs, 10)
        if (uidCode != 0) {
            val fb = runFixedProcess(uidArgs.drop(1), 10)
            uidCode = fb.first; uidOut = fb.second
        }
        return JSONObject()
            .put("ok", code == 0 || uidCode == 0)
            .put("exitCode", if (code == 0) 0 else uidCode)
            .put("output", out)
            .put("uidOutput", if (uidCode == 0) uidOut else "")
    }

    fun setPackageEnabledState(packageName: String, userId: Int, enabledState: Int): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName)) return false
        val isDisabling = enabledState == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            enabledState == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
        var applied = RevDaemonBinderFastOps.setApplicationEnabledSettingFast(packageName, userId, enabledState)
        if (!applied) {
            val cmd = if (isDisabling) {
                listOf("pm", "disable-user", "--user", userId.toString(), packageName)
            } else {
                listOf("pm", "enable", "--user", userId.toString(), packageName)
            }
            applied = runFixedProcess(cmd, 10).first == 0
        }
        if (!isDisabling) {
            val postState = queryPackageState(packageName, userId)
            if (postState.has("enabled") && !postState.optBoolean("enabled", true)) {
                android.util.Log.w(
                    "RevDaemon",
                    "Failed to enable $packageName due to manufacturer restrictions. Executing a workaround..."
                )
                RevDaemonBinderFastOps.setApplicationEnabledSettingFast(
                    packageName,
                    userId,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                )
                runFixedProcess(listOf("cmd", "package", "default-state", "--user", userId.toString(), packageName), 10)
                val enableRes = runFixedProcess(listOf("cmd", "package", "enable", "--user", userId.toString(), packageName), 10)
                val verifyAfter = queryPackageState(packageName, userId)
                return verifyAfter.optBoolean("enabled", enableRes.first == 0)
            }
        }
        return applied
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
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName)) return false
        if (!HEX_16_REGEX.matches(ssaidHex.trim())) return false
        val ssaidPath = "/data/system/users/$userId/settings_ssaid.xml"
        val file = File(ssaidPath)
        if (!file.exists()) return false
        val parentDir = file.parentFile ?: return false
        val abxRes = runFixedProcess(listOf("abx2xml", ssaidPath, "-"), 10)
        val isAbx = abxRes.first == 0 && abxRes.second.contains("<settings")
        val xmlText = if (isAbx) abxRes.second else runCatching { file.readText() }.getOrNull() ?: return false

        val cleanHex = ssaidHex.trim()
        val appUid = RevDaemonBinderFastOps.resolvePackageUidFast(packageName, userId)
            .let { if (it > 0) it else queryPackageState(packageName, userId).optInt("uid", -1) }
        val patchedXml = com.revbackup.core.system.RevSystemManager.patchSsaidInXml(
            xml = xmlText,
            packageName = packageName,
            newValue = cleanHex,
            appUid = appUid
        ) ?: return false

        // Preserve crash-safe .bak copy before mutating SSAID registry
        runCatching { file.copyTo(File("$ssaidPath.bak"), overwrite = true) }

        val stamp = System.nanoTime()
        val tmpXml = File(parentDir, ".settings_ssaid.$stamp.xml.tmp")
        val tmpOut = File(parentDir, ".settings_ssaid.$stamp.out.tmp")
        return try {
            tmpXml.writeText(patchedXml)
            val stagedFile = if (isAbx) {
                val (code, _) = runFixedProcess(listOf("xml2abx", tmpXml.absolutePath, tmpOut.absolutePath), 10)
                if (code != 0 || !tmpOut.exists() || tmpOut.length() <= 0L) return false
                val verify = runFixedProcess(listOf("abx2xml", tmpOut.absolutePath, "-"), 10)
                if (verify.first != 0 || !verify.second.contains("<settings") || !verify.second.contains(cleanHex)) {
                    return false
                }
                tmpOut
            } else {
                tmpXml
            }
            runCatching {
                android.system.Os.chown(stagedFile.absolutePath, 1000, 1000)
                android.system.Os.chmod(stagedFile.absolutePath, 0b110_000_000) // 0600
            }
            RevPosixFs.atomicReplaceFile(stagedFile, file)
            RevPosixFs.restoreconRecursive(file)
            // Post-commit verification (matching Swift SsaidHelper)
            val postRead = readPackageSsaid(packageName, userId).optString("ssaid", "")
            postRead.equals(cleanHex, ignoreCase = true)
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { if (tmpXml.exists()) tmpXml.delete() }
            runCatching { if (tmpOut.exists()) tmpOut.delete() }
        }
    }

    fun getNetpolicy(uid: Int): JSONObject {
        if (uid <= 0) return JSONObject().put("ok", false)
        val mask = RevDaemonBinderFastOps.getUidNetPolicyMaskFast(uid)
        if (mask >= 0) {
            // Live INetworkPolicyManager.getUidPolicy(uid) already contains restrict-background (bit 0)
            // and allow-background-whitelist (bit 2) — skip spawning two `cmd netpolicy` subprocesses!
            return JSONObject()
                .put("ok", true)
                .put("restrict_background", (mask and 1) != 0)
                .put("whitelist", (mask and 4) != 0)
                .put("uid_policy_mask", mask)
        }
        val bl = runFixedProcess(listOf("cmd", "netpolicy", "list", "restrict-background-blacklist"), 8)
        val wl = runFixedProcess(listOf("cmd", "netpolicy", "list", "restrict-background-whitelist"), 8)
        val uidStr = uid.toString()
        val blSet = Regex("\\b\\d+\\b").findAll(bl.second).map { it.value }.toSet()
        val wlSet = Regex("\\b\\d+\\b").findAll(wl.second).map { it.value }.toSet()
        return JSONObject()
            .put("ok", bl.first == 0 || wl.first == 0)
            .put("restrict_background", uidStr in blSet)
            .put("whitelist", uidStr in wlSet)
            .put("uid_policy_mask", -1)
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

    fun setUidNetpolicyMask(uid: Int, policyMask: Int): Boolean {
        if (uid <= 0 || policyMask < 0) return false
        if (RevDaemonBinderFastOps.setUidNetPolicyMaskFast(uid, policyMask)) return true
        val restrictBg = (policyMask and 1) != 0
        val whitelist = (policyMask and 4) != 0
        return setNetpolicy(uid, restrictBg, whitelist)
    }

    @Volatile private var batteryWhitelistCacheSet: Set<String>? = null
    @Volatile private var batteryWhitelistCacheTs: Long = 0L

    fun getBatteryWhitelist(packageName: String): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        RevDaemonBinderFastOps.isBatteryWhitelistedFast(packageName)?.let { return it }
        val now = System.currentTimeMillis()
        val cached = batteryWhitelistCacheSet
        if (cached != null && (now - batteryWhitelistCacheTs) < 15_000L) {
            return packageName in cached
        }
        val (code, out) = runFixedProcess(listOf("dumpsys", "deviceidle", "whitelist"), 8)
        if (code != 0) return false
        val set = out.lineSequence().mapNotNull { line ->
            val parts = line.split(',')
            if (parts.size >= 2) parts[1].trim() else null
        }.toHashSet()
        batteryWhitelistCacheSet = set
        batteryWhitelistCacheTs = now
        return packageName in set
    }

    fun setBatteryWhitelist(packageName: String, whitelisted: Boolean): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        batteryWhitelistCacheSet = null
        if (RevDaemonBinderFastOps.setBatteryWhitelistFast(packageName, whitelisted)) {
            return true
        }
        val arg = if (whitelisted) "+$packageName" else "-$packageName"
        val (code, _) = runFixedProcess(listOf("dumpsys", "deviceidle", "whitelist", arg), 8)
        return code == 0
    }

    fun getNotificationPolicy(packageName: String): JSONObject {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return JSONObject().put("ok", false)
        RevDaemonBinderFastOps.areNotificationsEnabledFast(packageName)?.let { allowed ->
            return JSONObject().put("ok", true).put("allowed", allowed).put("raw", if (allowed) "allow" else "ignore")
        }
        var (code, out) = runFixedProcess(listOf("cmd", "appops", "get", packageName, "POST_NOTIFICATION"), 8)
        if (code != 0) {
            val fb = runFixedProcess(listOf("appops", "get", packageName, "POST_NOTIFICATION"), 8)
            code = fb.first; out = fb.second
        }
        val allowed = !out.contains("ignore", ignoreCase = true) && !out.contains("deny", ignoreCase = true)
        return JSONObject().put("ok", code == 0).put("allowed", allowed).put("raw", out)
    }

    fun setNotificationPolicy(packageName: String, allowed: Boolean): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        val mode = if (allowed) "allow" else "ignore"
        if (RevDaemonBinderFastOps.setAppOpModeFast(packageName, "POST_NOTIFICATION", mode)) {
            return true
        }
        val (code, _) = runFixedProcess(listOf("cmd", "appops", "set", packageName, "POST_NOTIFICATION", mode), 8)
        if (code == 0) return true
        return runFixedProcess(listOf("appops", "set", packageName, "POST_NOTIFICATION", mode), 8).first == 0
    }

    fun getSystemSetting(namespace: String, key: String): JSONObject {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace) || !RevSecurityGuards.isValidSettingKey(key)) {
            return JSONObject().put("ok", false).put("value", "")
        }
        // Native C++ `cmd settings` is ~20x faster than `/system/bin/settings` (app_process JVM script)
        val (cmdCode, cmdOut) = runFixedProcess(listOf("cmd", "settings", "get", namespace, key), 6)
        if (cmdCode == 0) {
            return JSONObject().put("ok", true).put("value", cmdOut)
        }
        val (code, out) = runFixedProcess(listOf("settings", "get", namespace, key), 6)
        return JSONObject().put("ok", code == 0).put("value", out)
    }

    fun listSystemSettings(namespace: String): JSONObject {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace)) {
            return JSONObject().put("ok", false).put("output", "")
        }
        val (cmdCode, cmdOut) = runFixedProcess(listOf("cmd", "settings", "list", namespace), 10)
        if (cmdCode == 0) {
            return JSONObject().put("ok", true).put("output", cmdOut)
        }
        val (code, out) = runFixedProcess(listOf("settings", "list", namespace), 10)
        return JSONObject().put("ok", code == 0).put("output", out)
    }

    fun putSystemSetting(namespace: String, key: String, value: String): Boolean {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace) || !RevSecurityGuards.isValidSettingKey(key)) {
            return false
        }
        if (value.length > 1024 || value.indexOf('\u0000') >= 0) return false
        if (runFixedProcess(listOf("cmd", "settings", "put", namespace, key, value), 6).first == 0) {
            return true
        }
        val (code, _) = runFixedProcess(listOf("settings", "put", namespace, key, value), 6)
        return code == 0
    }

    fun deleteSystemSetting(namespace: String, key: String): Boolean {
        if (!RevSecurityGuards.isValidSettingNamespace(namespace) || !RevSecurityGuards.isValidSettingKey(key)) {
            return false
        }
        if (runFixedProcess(listOf("cmd", "settings", "delete", namespace, key), 6).first == 0) {
            return true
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
        val isRoot = Process.myUid() == 0
        if (category == "wifi" && !isRoot) {
            // Shizuku (uid 2000): read saved Wi-Fi networks via IWifiManager.getPrivilegedConfiguredNetworks
            return backupShizukuWifiNetworks(outArchivePath, passphrase, callback)
        }
        val srcDir = resolvePhoneCategoryDir(category)
            ?: if (category == "wifi") {
                return backupShizukuWifiNetworks(outArchivePath, passphrase, callback)
            } else {
                return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("message", "Source directory not found for $category")
            }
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
        RevDaemonBinderFastOps.getAppLocalesFast(packageName, userId)?.let { fast ->
            return JSONObject().put("ok", true).put("locales", fast)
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
        val isRoot = Process.myUid() == 0
        if (category == "wifi" && !isRoot) {
            return restoreShizukuWifiNetworks(archivePath, passphrase, callback)
        }
        val targetDir = resolvePhoneCategoryDir(category, forRestore = true)
            ?: return JSONObject().put("ok", false).put("code", "ERR_NOT_FOUND").put("message", "Target directory not found for $category")
        return runCatching {
            val (targetUid, targetGid) = when (category) {
                "wifi" -> 1000 to 1000      // AID_SYSTEM
                "bluetooth" -> 1002 to 1002 // AID_BLUETOOTH
                "rcs" -> {
                    val u = queryPackageState("com.google.android.apps.messaging", 0).optInt("uid", -1)
                    u to u
                }
                else -> -1 to -1
            }
            if (!targetDir.exists()) {
                targetDir.mkdirs()
                if (targetUid > 0) {
                    runCatching { android.system.Os.chown(targetDir.absolutePath, targetUid, targetGid) }
                }
            }
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = File(archivePath),
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = category,
                        targetDir = targetDir,
                        targetUid = targetUid,
                        targetGid = targetGid,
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
            val shizukuJsonInTarget = File(targetDir, "wifi_networks.json")
            val parsedFromJson = if (category == "wifi" && shizukuJsonInTarget.exists()) {
                val list = parseWifiEntriesJson(runCatching { shizukuJsonInTarget.readText() }.getOrDefault(""))
                runCatching { shizukuJsonInTarget.delete() }
                list
            } else emptyList()

            if (targetUid > 0) {
                RevPosixFs.chownRecursive(targetDir, targetUid, targetGid)
            }
            RevPosixFs.restoreconRecursive(targetDir)
            var wifiFallbackAdded = 0
            var wifiEnterpriseCount = 0
            var allConfigsVisible = true
            if (category == "wifi") {
                runCatching {
                    runFixedProcess(listOf("cmd", "wifi", "set-wifi-enabled", "disabled"), 5)
                    Thread.sleep(600L)
                    runFixedProcess(listOf("cmd", "wifi", "set-wifi-enabled", "enabled"), 5)
                    Thread.sleep(800L)
                }
                val configFile = File(targetDir, "WifiConfigStore.xml")
                val parsed = when {
                    parsedFromJson.isNotEmpty() -> parsedFromJson
                    configFile.exists() -> RevContactsCalendarWallpaperStore.parseWifiConfigStoreXml(
                        runCatching { configFile.readText() }.getOrDefault("")
                    )
                    else -> emptyList()
                }
                wifiEnterpriseCount = parsed.count { it.isEnterprise }
                val applyStats = submitAndWaitWifiNetworks(parsed)
                wifiFallbackAdded = applyStats.first
                allConfigsVisible = applyStats.second
            }
            JSONObject()
                .put("ok", true)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("wifiFallbackAdded", wifiFallbackAdded)
                .put("wifiEnterpriseCount", wifiEnterpriseCount)
                .put("allConfigsVisible", allConfigsVisible)
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("code", "ERR_UNPACK").put("message", err.message ?: "Restore failed")
        }
    }

    fun setDefaultSmsRoleHolder(packageName: String, userId: Int = 0): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        val (code, _) = runFixedProcess(
            listOf("cmd", "role", "add-role-holder", "--user", userId.toString(), "android.app.role.SMS", packageName),
            8
        )
        return code == 0
    }

    fun exportSystemWallpapersToDir(userId: Int, destDir: String, callerUid: Int): JSONObject {
        if (userId < 0 || userId > 9999) {
            return JSONObject().put("ok", false).put("code", "ERR_BAD_USER")
        }
        val outRoot = File(destDir).apply { mkdirs() }
        val userWallDir = File("/data/system/users/$userId")
        var copied = 0
        var hasHome = false
        var hasLock = false
        val homeSrc = listOf(File(userWallDir, "wallpaper_orig"), File(userWallDir, "wallpaper"))
            .firstOrNull { it.isFile && it.length() > 0L }
        if (homeSrc != null) {
            val homeDst = File(outRoot, "home_wallpaper.png")
            if (runCatching {
                    homeSrc.copyTo(homeDst, overwrite = true)
                    android.system.Os.chmod(homeDst.absolutePath, 384) // 0600
                    if (callerUid > 0) android.system.Os.chown(homeDst.absolutePath, callerUid, callerUid)
                    true
                }.getOrDefault(false) && homeDst.length() > 0L
            ) {
                copied++
                hasHome = true
            }
        }
        val lockSrc = listOf(File(userWallDir, "wallpaper_lock_orig"), File(userWallDir, "wallpaper_lock"))
            .firstOrNull { it.isFile && it.length() > 0L }
        if (lockSrc != null) {
            val lockDst = File(outRoot, "lock_wallpaper.png")
            if (runCatching {
                    lockSrc.copyTo(lockDst, overwrite = true)
                    android.system.Os.chmod(lockDst.absolutePath, 384) // 0600
                    if (callerUid > 0) android.system.Os.chown(lockDst.absolutePath, callerUid, callerUid)
                    true
                }.getOrDefault(false) && lockDst.length() > 0L
            ) {
                copied++
                hasLock = true
            }
        }
        return JSONObject()
            .put("ok", copied > 0)
            .put("count", copied)
            .put("hasHome", hasHome)
            .put("hasLock", hasLock)
    }

    fun readPrivilegedWifiNetworks(): JSONObject {
        return runCatching {
            val entries = readDeviceWifiEntries()
            val arr = serializeWifiEntriesJson(entries)
            JSONObject()
                .put("ok", true)
                .put("count", entries.size)
                .put("networks", arr)
        }.getOrElse { err ->
            JSONObject()
                .put("ok", false)
                .put("code", "ERR_WIFI_READ")
                .put("message", err.message ?: "Unable to read privileged Wi-Fi networks")
        }
    }

    private fun readDeviceWifiEntries(): List<WifiNetworkEntry> {
        if (Process.myUid() == 0) {
            val xmlCandidates = listOf(
                File("/data/misc_ce/0/apexdata/com.android.wifi/WifiConfigStore.xml"),
                File("/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml"),
                File("/data/misc/wifi/WifiConfigStore.xml")
            )
            val xmlFile = xmlCandidates.firstOrNull { it.isFile && it.length() > 0L }
            if (xmlFile != null) {
                val parsed = RevContactsCalendarWallpaperStore.parseWifiConfigStoreXml(
                    runCatching { xmlFile.readText() }.getOrDefault("")
                )
                if (parsed.isNotEmpty()) return parsed
            }
        }
        val viaBinder = readWifiEntriesViaBinder()
        if (viaBinder.isNotEmpty()) return viaBinder
        return emptyList()
    }

    @Suppress("DEPRECATION")
    private fun readWifiEntriesViaBinder(): List<WifiNetworkEntry> {
        val configs = runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "wifi") ?: return emptyList()
            val stub = Class.forName("android.net.wifi.IWifiManager\$Stub")
            val service = stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
                ?: return emptyList()
            val callerPkg = if (Process.myUid() == 2000) "com.android.shell" else "android"
            val m = service.javaClass.methods.firstOrNull { it.name == "getPrivilegedConfiguredNetworks" }
                ?: service.javaClass.methods.firstOrNull { it.name == "getConfiguredNetworks" }
                ?: return emptyList()
            val rawRes = when (m.parameterTypes.size) {
                1 -> m.invoke(service, callerPkg)
                2 -> {
                    val p1: Any? = if (m.parameterTypes[1] == Bundle::class.java) Bundle() else null
                    m.invoke(service, callerPkg, p1)
                }
                3 -> {
                    val p1: Any? = if (m.parameterTypes[1] == String::class.java) null else Bundle()
                    val p2: Any? = if (m.parameterTypes[2] == Bundle::class.java) Bundle() else null
                    m.invoke(service, callerPkg, p1, p2)
                }
                else -> return emptyList()
            } ?: return emptyList()
            when (rawRes) {
                is List<*> -> rawRes.filterIsInstance<WifiConfiguration>()
                else -> {
                    val getList = rawRes.javaClass.methods.firstOrNull { it.name == "getList" && it.parameterCount == 0 }
                    (getList?.invoke(rawRes) as? List<*>)?.filterIsInstance<WifiConfiguration>().orEmpty()
                }
            }
        }.getOrDefault(emptyList())

        return configs.mapNotNull { cfg ->
            val ssid = cfg.SSID?.trim()?.trim('"').orEmpty()
            if (ssid.isBlank()) return@mapNotNull null
            val psk = cfg.preSharedKey?.trim()?.trim('"').orEmpty()
            val isSae = cfg.allowedKeyManagement.get(8) // KeyMgmt.SAE = 8
            val isEap = cfg.allowedKeyManagement.get(2) || cfg.allowedKeyManagement.get(3) || cfg.allowedKeyManagement.get(10)
            val sec = when {
                isEap -> "WPA2/WPA3 Enterprise"
                isSae -> "WPA3 SAE"
                psk.isNotBlank() -> "WPA2/WPA3 PSK"
                else -> "Open"
            }
            WifiNetworkEntry(
                ssid = ssid,
                security = sec,
                preSharedKey = if (psk == "*") "" else psk,
                hidden = cfg.hiddenSSID,
                isEnterprise = isEap
            )
        }.distinctBy { it.ssid }.sortedBy { it.ssid.lowercase(Locale.US) }
    }

    @Suppress("DEPRECATION")
    private fun addWifiNetworkViaBinder(entry: WifiNetworkEntry): Boolean = runCatching {
        if (entry.isEnterprise || entry.ssid.isBlank()) return@runCatching false
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "wifi") ?: return@runCatching false
        val stub = Class.forName("android.net.wifi.IWifiManager\$Stub")
        val service = stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
            ?: return@runCatching false
        val callerPkg = if (Process.myUid() == 2000) "com.android.shell" else "android"
        val cfg = WifiConfiguration().apply {
            SSID = "\"${entry.ssid}\""
            hiddenSSID = entry.hidden
            when {
                entry.security.contains("SAE", ignoreCase = true) && entry.preSharedKey.isNotBlank() -> {
                    preSharedKey = "\"${entry.preSharedKey}\""
                    allowedKeyManagement.set(8) // KeyMgmt.SAE
                }
                entry.preSharedKey.isNotBlank() -> {
                    preSharedKey = "\"${entry.preSharedKey}\""
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                }
                else -> {
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                }
            }
        }
        val privMethod = service.javaClass.methods.firstOrNull {
            it.name == "addOrUpdateNetworkPrivileged" && it.parameterCount == 2
        }
        if (privMethod != null) {
            val res = privMethod.invoke(service, cfg, callerPkg)
            val netId = when (res) {
                is Int -> res
                null -> -1
                else -> runCatching { res.javaClass.getField("networkId").getInt(res) }.getOrDefault(-1)
            }
            if (netId >= 0) return@runCatching true
        }
        val stdMethod = service.javaClass.methods.firstOrNull {
            it.name == "addOrUpdateNetwork" && (it.parameterCount == 2 || it.parameterCount == 3)
        } ?: return@runCatching false
        val netId = when (stdMethod.parameterCount) {
            2 -> (stdMethod.invoke(service, cfg, callerPkg) as? Int) ?: -1
            3 -> (stdMethod.invoke(service, cfg, callerPkg, Bundle()) as? Int) ?: -1
            else -> -1
        }
        netId >= 0
    }.getOrDefault(false)

    private fun queryConfiguredWifiSsids(): Set<String> {
        val ssids = LinkedHashSet<String>()
        readWifiEntriesViaBinder().forEach { if (it.ssid.isNotBlank()) ssids.add(it.ssid) }
        val (code, out) = runFixedProcess(listOf("cmd", "wifi", "list-networks"), 6)
        if (code == 0 && out.isNotBlank()) {
            out.lineSequence().drop(1).forEach { raw ->
                val trimmed = raw.trim()
                // Format: "<Network Id>   <SSID>   <Security type>"
                val match = Regex("^\\d+\\s+(.+?)\\s{2,}\\S+.*$").find(trimmed)
                val ssid = match?.groupValues?.get(1)?.trim()?.trim('"').orEmpty()
                if (ssid.isNotBlank()) ssids.add(ssid)
            }
        }
        return ssids
    }

    /**
     * Swift v5.1.1 RHelper/SHelper + PostRestorePoller (`Lx49;`/`Ly59;`):
     * Submits missing non-enterprise Wi-Fi networks and polls up to 10 times until visible.
     */
    private fun submitAndWaitWifiNetworks(networks: List<WifiNetworkEntry>): Pair<Int, Boolean> {
        val restorable = networks.filter { !it.isEnterprise && it.ssid.isNotBlank() }
        if (restorable.isEmpty()) return 0 to true
        var existingSsids = queryConfiguredWifiSsids()
        var added = 0
        for (net in restorable) {
            if (net.ssid in existingSsids) continue
            var ok = addWifiNetworkViaBinder(net)
            if (!ok) {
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
                ok = runFixedProcess(args, 6).first == 0
            }
            if (ok) added++
        }
        // Poll up to 10 attempts (Swift Lx49; maxPolls = 10) for WifiService persistence visibility
        val wantedSsids = restorable.map { it.ssid }.toSet()
        var allVisible = false
        for (poll in 0 until 10) {
            existingSsids = queryConfiguredWifiSsids()
            if (existingSsids.containsAll(wantedSsids)) {
                allVisible = true
                break
            }
            runCatching { Thread.sleep(250L) }
        }
        return added to allVisible
    }

    private fun serializeWifiEntriesJson(entries: List<WifiNetworkEntry>): JSONArray {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("ssid", e.ssid)
                    .put("security", e.security)
                    .put("psk", e.preSharedKey)
                    .put("hidden", e.hidden)
                    .put("isEnterprise", e.isEnterprise)
                    .put("eapMethod", e.eapMethod)
                    .put("phase2Method", e.phase2Method)
                    .put("identity", e.identity)
                    .put("domainSuffixMatch", e.domainSuffixMatch)
                    .put("caCertAlias", e.caCertAlias)
            )
        }
        return arr
    }

    private fun parseWifiEntriesJson(jsonText: String): List<WifiNetworkEntry> = runCatching {
        if (jsonText.isBlank()) return emptyList()
        val arr = if (jsonText.trimStart().startsWith("[")) {
            JSONArray(jsonText)
        } else {
            JSONObject(jsonText).optJSONArray("networks") ?: JSONArray()
        }
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val ssid = o.optString("ssid").trim()
                if (ssid.isBlank()) continue
                add(
                    WifiNetworkEntry(
                        ssid = ssid,
                        security = o.optString("security", "Open"),
                        preSharedKey = o.optString("psk"),
                        hidden = o.optBoolean("hidden", false),
                        isEnterprise = o.optBoolean("isEnterprise", false),
                        eapMethod = o.optString("eapMethod"),
                        phase2Method = o.optString("phase2Method"),
                        identity = o.optString("identity"),
                        domainSuffixMatch = o.optString("domainSuffixMatch"),
                        caCertAlias = o.optString("caCertAlias")
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun backupShizukuWifiNetworks(
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): JSONObject {
        val outFile = File(outArchivePath)
        val stageDir = File(outFile.parentFile ?: File("/data/local/tmp"), ".wifi_stage_${System.nanoTime()}").apply { mkdirs() }
        return try {
            val entries = readDeviceWifiEntries()
            if (entries.isEmpty()) {
                return JSONObject()
                    .put("ok", false)
                    .put("code", "ERR_EMPTY")
                    .put("message", "No saved Wi-Fi networks returned by privileged WifiManager")
            }
            val jsonFile = File(stageDir, "wifi_networks.json")
            jsonFile.writeText(serializeWifiEntriesJson(entries).toString(2))
            val stats = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(stageDir, "wifi", excludeCache = false)),
                outArchiveFile = outFile,
                passphrase = passphrase,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "packing-wifi", item, done, total) }
                }
            )
            JSONObject()
                .put("ok", true)
                .put("entries", entries.size)
                .put("bytes", stats.bytesProcessed)
                .put("source_dir", "IWifiManager")
        } catch (err: Throwable) {
            outFile.delete()
            JSONObject().put("ok", false).put("code", "ERR_PACK").put("message", err.message ?: "Wi-Fi pack failed")
        } finally {
            runCatching { stageDir.deleteRecursively() }
        }
    }

    private fun restoreShizukuWifiNetworks(
        archivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): JSONObject {
        val arcFile = File(archivePath)
        val stageDir = File(arcFile.parentFile ?: File("/data/local/tmp"), ".wifi_unp_${System.nanoTime()}").apply { mkdirs() }
        return try {
            val stats = RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = arcFile,
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "wifi",
                        targetDir = stageDir,
                        targetUid = -1,
                        targetGid = -1,
                        restoreSelinux = false,
                        requireExplicitOwnership = false
                    )
                ),
                passphrase = passphrase,
                cleanRestore = false,
                onProgress = { pct, item, done, total ->
                    runCatching { callback?.onProgress(pct, "restoring-wifi", item, done, total) }
                }
            )
            val jsonFile = File(stageDir, "wifi_networks.json")
            val xmlFile = File(stageDir, "WifiConfigStore.xml")
            val parsed = when {
                jsonFile.exists() -> parseWifiEntriesJson(runCatching { jsonFile.readText() }.getOrDefault(""))
                xmlFile.exists() -> RevContactsCalendarWallpaperStore.parseWifiConfigStoreXml(
                    runCatching { xmlFile.readText() }.getOrDefault("")
                )
                else -> emptyList()
            }
            if (parsed.isEmpty()) {
                return JSONObject()
                    .put("ok", false)
                    .put("code", "ERR_WIFI_EMPTY")
                    .put("message", "No Wi-Fi configurations found in backup archive")
            }
            // Swift QHelper (Le49;): Android 10 (API 29) has no non-root batch Wi-Fi restore!
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && parsed.size > 1) {
                return JSONObject()
                    .put("ok", false)
                    .put("code", "ERR_ANDROID_Q_NO_BATCH_WIFI")
                    .put("message", "Android 10 does not support batch Wi-Fi restore without root (${parsed.size} networks).")
            }
            val enterpriseCount = parsed.count { it.isEnterprise }
            val (added, allVisible) = submitAndWaitWifiNetworks(parsed)
            JSONObject()
                .put("ok", added > 0 || allVisible)
                .put("entries", stats.entriesProcessed)
                .put("bytes", stats.bytesProcessed)
                .put("wifiFallbackAdded", added)
                .put("wifiEnterpriseCount", enterpriseCount)
                .put("allConfigsVisible", allVisible)
        } catch (err: Throwable) {
            JSONObject().put("ok", false).put("code", "ERR_UNPACK").put("message", err.message ?: "Wi-Fi restore failed")
        } finally {
            runCatching { stageDir.deleteRecursively() }
        }
    }

    private fun resolvePhoneCategoryDir(category: String, forRestore: Boolean = false): File? = when (category) {
        "wifi" -> {
            val candidates = listOf(
                File("/data/misc_ce/0/apexdata/com.android.wifi"),
                File("/data/misc/apexdata/com.android.wifi"),
                File("/data/misc/wifi")
            )
            candidates.firstOrNull { File(it, "WifiConfigStore.xml").exists() }
                ?: candidates.firstOrNull { it.exists() && it.isDirectory }
        }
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
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName)) {
            return JSONObject().put("ok", false).put("message", "Refusing to system-mount protected package $packageName")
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
            val copiedApks = mutableListOf<File>()
            val baseDst = File(targetDir, "base.apk")
            File(apkPath).copyTo(baseDst, overwrite = true)
            copiedApks.add(baseDst)
            for (split in splitPaths) {
                if (RevSecurityGuards.isAllowedReadPath(split)) {
                    val f = File(split)
                    if (f.exists() && f.isFile) {
                        val splitDst = File(targetDir, f.name)
                        f.copyTo(splitDst, overwrite = true)
                        copiedApks.add(splitDst)
                    }
                }
            }
            extractNativeLibsForSysMount(copiedApks, targetDir)
            enforceSysMountPermissions(modRoot)
            RevPosixFs.restoreconRecursive(modRoot)
            JSONObject().put("ok", true).put("message", "Mounted $packageName under system/$sub")
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("message", err.message ?: "Mount failed")
        }
    }

    private fun extractNativeLibsForSysMount(apks: List<File>, targetDir: File) {
        val supportedAbis = android.os.Build.SUPPORTED_ABIS.orEmpty().toList()
        if (supportedAbis.isEmpty()) return
        val abiToSysDir = mapOf(
            "arm64-v8a" to "arm64",
            "armeabi-v7a" to "arm",
            "armeabi" to "arm",
            "x86_64" to "x86_64",
            "x86" to "x86"
        )
        // Prefer primary device ABI that actually exists across the APK bundle
        for (abi in supportedAbis) {
            val sysAbiDir = abiToSysDir[abi] ?: continue
            var extractedAny = false
            val prefix = "lib/$abi/"
            for (apk in apks) {
                runCatching {
                    java.util.zip.ZipFile(apk).use { zf ->
                        val entries = zf.entries()
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            if (entry.isDirectory || !entry.name.startsWith(prefix) || !entry.name.endsWith(".so")) continue
                            val soName = entry.name.removePrefix(prefix)
                            if (soName.contains('/') || soName.contains("..")) continue
                            val outSo = File(File(targetDir, "lib/$sysAbiDir").apply { mkdirs() }, soName)
                            zf.getInputStream(entry).use { inp ->
                                outSo.outputStream().use { out -> inp.copyTo(out, 128 * 1024) }
                            }
                            extractedAny = true
                        }
                    }
                }
            }
            if (extractedAny) break
        }
    }

    private fun enforceSysMountPermissions(root: File) {
        fun walk(f: File) {
            if (RevPosixFs.isSymlink(f)) return
            val isDir = f.isDirectory
            runCatching {
                android.system.Os.chown(f.absolutePath, 0, 0)
                android.system.Os.chmod(f.absolutePath, if (isDir) 0b111_101_101 else 0b110_100_100) // 0755 / 0644
            }
            if (isDir) {
                f.listFiles()?.forEach { walk(it) }
            }
        }
        if (root.exists()) walk(root)
    }

    fun unmountSystemApp(packageName: String): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        if (RevSecurityGuards.isProtectedDaemonTarget(packageName)) return false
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
        enforceSysMountPermissions(modRoot)
        val ok = RevPosixFs.restoreconRecursive(modRoot)
        return JSONObject().put("ok", ok).put("message", if (ok) "SELinux labels refreshed" else "restorecon returned non-zero")
    }

    private const val VERIFIER_GUARD_FILE_ROOT = "/data/adb/revbackup/.verifier_guard.json"
    private const val VERIFIER_GUARD_FILE_SHELL = "/data/local/tmp/.revbackup_verifier_guard.json"
    private val verifierGuardLock = Any()
    private var batchVerifierDepth = 0
    private var batchVerifierToggled = false

    private fun resolveVerifierGuardFile(): File? = when (android.os.Process.myUid()) {
        0 -> File(VERIFIER_GUARD_FILE_ROOT)
        2000 -> File(VERIFIER_GUARD_FILE_SHELL)
        else -> null
    }

    internal fun isBmgrCurrentlyEnabledOutput(output: String): Boolean =
        output.contains("currently enabled", ignoreCase = true)

    /**
     * Ported from Swift Backup's batch install verifier & Auto-Backup guard (`bw.java`):
     * Works under BOTH Root (`uid 0`) and Shizuku (`uid 2000`).
     * Temporarily disables:
     * 1. `package_verifier_enable` (if currently `1`)
     * 2. `verifier_verify_adb_installs` (if currently `1`)
     * 3. Android BackupManagerService (`bmgr enable false` if currently enabled) — prevents
     *    Google Cloud Auto-Backup from racing and overwriting local App Data right after install!
     */
    private fun acquireVerifierGuardLocked(): Boolean {
        val guardFile = resolveVerifierGuardFile() ?: return false
        return runCatching {
            val prevVerifierEnable = getSystemSetting("global", "package_verifier_enable").optString("value", "").trim()
            val prevVerifyAdb = getSystemSetting("global", "verifier_verify_adb_installs").optString("value", "").trim()
            val prevConsent = getSystemSetting("global", "package_verifier_user_consent").optString("value", "").trim()
            val bmgrProbe = runFixedProcess(listOf("bmgr", "enabled"), 6)
            val bmgrWasEnabled = bmgrProbe.first == 0 && isBmgrCurrentlyEnabledOutput(bmgrProbe.second)

            val needToggleVerifier = prevVerifierEnable == "1"
            val needToggleAdb = prevVerifyAdb == "1"
            if (!needToggleVerifier && !needToggleAdb && !bmgrWasEnabled) {
                return false
            }

            guardFile.parentFile?.mkdirs()
            val payload = JSONObject()
                .put("toggled_package_verifier_enable", needToggleVerifier)
                .put("package_verifier_enable", prevVerifierEnable)
                .put("toggled_verifier_verify_adb_installs", needToggleAdb)
                .put("verifier_verify_adb_installs", prevVerifyAdb)
                .put("package_verifier_user_consent", prevConsent)
                .put("bmgr_was_enabled", bmgrWasEnabled)
                .put("ts", System.currentTimeMillis())
                .toString()
            guardFile.writeText(payload)
            runCatching { android.system.Os.chmod(guardFile.absolutePath, 0b110_000_000) }

            var anyChanged = false
            if (needToggleVerifier && putSystemSetting("global", "package_verifier_enable", "0")) {
                anyChanged = true
            }
            if (needToggleAdb && putSystemSetting("global", "verifier_verify_adb_installs", "0")) {
                anyChanged = true
            }
            if (bmgrWasEnabled && runFixedProcess(listOf("bmgr", "enable", "false"), 6).first == 0) {
                anyChanged = true
            }
            if (!anyChanged) {
                guardFile.delete()
            }
            anyChanged
        }.getOrDefault(false)
    }

    fun beginBatchVerifierGuard(): Boolean = synchronized(verifierGuardLock) {
        if (resolveVerifierGuardFile() == null) return false
        if (batchVerifierDepth == 0) {
            batchVerifierToggled = acquireVerifierGuardLocked()
        }
        batchVerifierDepth++
        batchVerifierToggled
    }

    fun endBatchVerifierGuard(): Boolean = synchronized(verifierGuardLock) {
        if (resolveVerifierGuardFile() == null) return false
        if (batchVerifierDepth > 0) {
            batchVerifierDepth--
        }
        if (batchVerifierDepth == 0 && batchVerifierToggled) {
            batchVerifierToggled = false
            return restoreVerifierGuardIfNeeded()
        }
        false
    }

    fun restoreVerifierGuardIfNeeded(): Boolean = synchronized(verifierGuardLock) {
        val guardFile = resolveVerifierGuardFile() ?: return false
        batchVerifierDepth = 0
        batchVerifierToggled = false
        if (!guardFile.exists()) return false
        return runCatching {
            val json = JSONObject(guardFile.readText())
            if (json.optBoolean("toggled_package_verifier_enable", false)) {
                val prev = json.optString("package_verifier_enable", "1")
                if (prev.isNotBlank() && prev != "null") {
                    putSystemSetting("global", "package_verifier_enable", prev)
                }
            }
            val toggledAdb = json.optBoolean("toggled_verifier_verify_adb_installs", true)
            if (toggledAdb) {
                val prevVerifyAdb = json.optString("verifier_verify_adb_installs", "")
                if (prevVerifyAdb.isNotBlank() && prevVerifyAdb != "null") {
                    putSystemSetting("global", "verifier_verify_adb_installs", prevVerifyAdb)
                } else if (!json.has("toggled_verifier_verify_adb_installs")) {
                    deleteSystemSetting("global", "verifier_verify_adb_installs")
                }
            }
            val prevConsent = json.optString("package_verifier_user_consent", "")
            if (prevConsent.isNotBlank() && prevConsent != "null") {
                putSystemSetting("global", "package_verifier_user_consent", prevConsent)
            }
            if (json.optBoolean("bmgr_was_enabled", false)) {
                runFixedProcess(listOf("bmgr", "enable", "true"), 6)
            }
            guardFile.delete()
            true
        }.getOrDefault(false)
    }

    fun <T> withInstallVerifierGuard(block: () -> T): T {
        if (resolveVerifierGuardFile() == null) return block()
        var toggledSingle = false
        synchronized(verifierGuardLock) {
            if (batchVerifierDepth > 0) {
                // Already guarded once for the entire batch — skip per-app spawns!
            } else {
                toggledSingle = acquireVerifierGuardLocked()
            }
        }
        return try {
            block()
        } finally {
            if (toggledSingle) {
                restoreVerifierGuardIfNeeded()
            }
        }
    }

    private fun isTrustedRootOwnedExecutable(path: String): Boolean {
        val f = File(path)
        if (!f.exists() || !f.isFile || !f.canExecute()) return false
        if (!com.revbackup.core.privilege.RootShell.isTrustedRootBinaryPath(path)) return false
        if (android.os.Process.myUid() == 0) {
            val st = RevPosixFs.fastStat(f)
            if (!st.isRegularFile || st.isSymlink) return false
            if (st.uid != 0) return false
            // Reject group-writable or world-writable root binaries (022)
            if ((st.mode and 0b000_010_010) != 0) return false
        }
        return true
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
            "/system/bin/rclone",
            "/system/xbin/rclone",
            "/vendor/bin/rclone"
        ).firstOrNull { isTrustedRootOwnedExecutable(it) }
            ?: return JSONObject()
                .put("exitCode", 127)
                .put("output", "ERR_RCLONE_NOT_INSTALLED: Trusted root-owned rclone binary not found under /data/adb/revbackup/bin/rclone")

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
        val (code, out) = runFixedProcessWithEnv(argv, env, timeoutSec.coerceIn(5, 3600))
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

    fun readNotificationPolicyXml(userId: Int = 0): String {
        val now = System.currentTimeMillis()
        // 1. Live Binder fast-path (Swift NotificationPolicyProxy parity): reads current in-RAM channels
        val liveXml = RevDaemonBinderFastOps.getNotificationBackupPayloadFast(userId)
        if (!liveXml.isNullOrBlank()) {
            return liveXml
        }
        // 2. Disk fallback (`/data/system/notification_policy.xml`, ABX or plain XML)
        val file = File(NOTIFICATION_POLICY_PATH)
        if (!file.exists()) return ""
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
     * `/data/system/notification_policy.xml` across Android's 1 MiB Binder IPC buffer,
     * and sanitizes app-private `content://` channel sound URIs for cross-ROM restore safety.
     */
    fun readNotificationPolicyPackage(packageName: String, userId: Int = 0): String {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return ""
        val fullXml = readNotificationPolicyXml(userId)
        if (fullXml.isBlank()) return ""
        val slice = extractNotificationPolicyPackageBlock(fullXml, packageName).orEmpty()
        return com.revbackup.core.system.NotificationPolicySlicer.sanitizeNotificationSounds(slice)
    }

    fun writeNotificationPolicyPackage(packageName: String, packageBlockXml: String, userId: Int = 0): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || packageBlockXml.isBlank()) return false
        if (packageBlockXml.length > com.revbackup.core.system.NotificationPolicySlicer.MAX_PACKAGE_BLOCK_CHARS ||
            packageBlockXml.indexOf('\u0000') >= 0
        ) return false

        val targetUid = RevDaemonBinderFastOps.resolvePackageUidFast(packageName, userId)
            .let { if (it > 0) it else queryPackageState(packageName, userId).optInt("uid", -1) }

        // 1. Live Binder fast-path (Swift NotificationPolicyProxy.applyRestore parity):
        // Updates NotificationManagerService immediately in RAM without needing a reboot or risking
        // disk edits being overwritten by system_server.
        val livePayload = com.revbackup.core.system.NotificationPolicySlicer.wrapAsNotificationPolicyPayload(
            packageBlockXml = packageBlockXml,
            packageName = packageName,
            targetUid = targetUid
        )
        if (!livePayload.isNullOrBlank() &&
            RevDaemonBinderFastOps.applyNotificationRestoreFast(livePayload, userId)
        ) {
            cachedNotifXmlText = ""
            cachedNotifXmlReadAtMs = 0L
            return true
        }

        // 2. Fallback: atomic merge into `/data/system/notification_policy.xml` (root only)
        val file = File(NOTIFICATION_POLICY_PATH)
        if (!file.exists()) return false
        val abxRes = runFixedProcess(listOf("abx2xml", NOTIFICATION_POLICY_PATH, "-"), 10)
        val isAbx = abxRes.first == 0 && abxRes.second.contains("<notification-policy")
        val fullXml = if (isAbx) abxRes.second else runCatching { file.readText() }.getOrNull() ?: return false

        val sanitizedBlock = com.revbackup.core.system.NotificationPolicySlicer.sanitizeNotificationSounds(packageBlockXml)
        val merged = com.revbackup.core.system.NotificationPolicySlicer.mergePackageBlock(
            fullXml = fullXml,
            packageName = packageName,
            packageBlockXml = sanitizedBlock,
            targetUid = targetUid
        ) ?: return false

        // Keep atomic .xml.bak safety backup before mutating system notification policy
        runCatching { file.copyTo(File("$NOTIFICATION_POLICY_PATH.bak"), overwrite = true) }

        val parentDir = file.parentFile ?: return false
        val stamp = System.nanoTime()
        val tmpXml = File(parentDir, ".notification_policy.$stamp.xml.tmp")
        val tmpOut = File(parentDir, ".notification_policy.$stamp.out.tmp")
        return try {
            tmpXml.writeText(merged)
            val stagedFile = if (isAbx) {
                val (code, _) = runFixedProcess(listOf("xml2abx", tmpXml.absolutePath, tmpOut.absolutePath), 10)
                if (code != 0 || !tmpOut.exists() || tmpOut.length() <= 0L) return false
                val verify = runFixedProcess(listOf("abx2xml", tmpOut.absolutePath, "-"), 10)
                if (verify.first != 0 || !verify.second.contains("<notification-policy")) {
                    return false
                }
                tmpOut
            } else {
                tmpXml
            }
            runCatching {
                android.system.Os.chown(stagedFile.absolutePath, 1000, 1000)
                android.system.Os.chmod(stagedFile.absolutePath, 0b110_000_000) // 0600
            }
            RevPosixFs.atomicReplaceFile(stagedFile, file)
            cachedNotifXmlText = ""
            cachedNotifXmlReadAtMs = 0L
            RevPosixFs.restoreconRecursive(file)
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { if (tmpXml.exists()) tmpXml.delete() }
            runCatching { if (tmpOut.exists()) tmpOut.delete() }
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
        passphrase: String,
        expectedSha256: String = ""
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
                cleanRestore = false,
                expectedSha256 = expectedSha256
            )
            RevPosixFs.restoreconBatch(listOf(curDir, refDir))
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
            val msg = err.message ?: "ART profile restore failed"
            val code = when {
                msg.contains("ERR_VERIFY") || msg.contains("ERR_CHECKSUM_MISMATCH") -> "ERR_VERIFY"
                com.revbackup.core.crypto.RevPasswordKeyring.isWrongPasswordError(err) -> "ERR_WRONG_PASSWORD"
                else -> "ERR_UNPACK"
            }
            JSONObject().put("ok", false).put("code", code).put("message", msg)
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
            val effGid = if (targetGid > 0) targetGid else targetUid
            val count = RevSnapshotEngine.restoreSnapshot(
                repoDir = File(repoDir),
                snapshotId = snapshotId,
                targetDir = dst,
                passphrase = passphrase,
                cleanRestore = cleanRestore,
                targetUid = if (isPrivateApp) targetUid else -1,
                targetGid = if (isPrivateApp) effGid else -1
            )
            if (restoreSelinux) {
                RevPosixFs.restoreconRecursive(dst)
            }
            JSONObject().put("ok", true).put("entries", count)
        }.getOrElse { err ->
            val msg = err.message ?: "Snapshot restore failed"
            val code = if (com.revbackup.core.crypto.RevPasswordKeyring.isWrongPasswordError(err)) "ERR_WRONG_PASSWORD" else "ERR_SNAPSHOT_RESTORE"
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
            if (!dryRun) {
                if (RevPosixFs.isDirectMediaBackingPath(dst)) {
                    RevPosixFs.alignMediaOwnershipRecursive(dst, preferredGid = targetGid)
                } else if (targetUid > 0) {
                    val effGid = if (targetGid > 0) targetGid else targetUid
                    val cacheGid = if (RevPosixFs.isPrivateAppDataRoot(dst)) RevPosixFs.computeCacheGidForUid(targetUid) else -1
                    RevPosixFs.chownRecursive(dst, targetUid, effGid, cacheGid)
                    if (RevPosixFs.isPrivateAppDataRoot(dst)) {
                        RevPosixFs.chownTargetRootAndTopCacheDirs(dst, targetUid, effGid, cacheGid)
                    }
                }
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
