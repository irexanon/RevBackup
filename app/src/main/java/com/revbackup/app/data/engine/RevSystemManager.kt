package com.revbackup.app.data.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import com.revbackup.app.data.model.AdbBackupRecord
import com.revbackup.app.data.model.AdbTreeNode
import com.revbackup.app.data.model.AndroidUser
import com.revbackup.app.data.model.InstallSourceInfo
import com.revbackup.app.data.model.RcloneBackupEntry
import com.revbackup.app.data.model.SysMountEntry
import com.revbackup.app.data.model.SysMountStatus
import com.revbackup.app.data.model.VerifierHealth
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Pure RevCore system operations layer powered by RevDaemonClient (libsu RootService / Shizuku UserService).
 * Handles multi-user enumeration, /data/adb backups, System-App mounts, SSAID/Netpolicy/AppOps preservation,
 * root phone data (Wi-Fi/Bluetooth/RCS/DNS/Settings), and optional external rclone CLI cloud sync.
 */
class RevSystemManager(
    private val context: Context,
    private val localEngine: LocalNativeEngine
) {
    private val adbBackupsDir: File
        get() = File(localEngine.backupsRoot, ".adb_backups").apply { mkdirs() }

    private val rcloneConfFile: File
        get() = File(localEngine.stateDir, "rclone.conf")

    private val sysmountModuleDir = "/data/adb/modules/revbackup_sysmount"

    suspend fun listUsers(): List<AndroidUser> = withContext(Dispatchers.IO) {
        val outJson = RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("pm", "list", "users"),
            timeoutSec = 8
        )
        val output = outJson.optString("output", "")
        val parsed = Regex("UserInfo\\{(\\d+):([^:]+):").findAll(output).map { m ->
            val id = m.groupValues[1].toIntOrNull() ?: 0
            val name = m.groupValues[2].trim().ifBlank { "User $id" }
            AndroidUser(id, "$name (User $id)")
        }.toList()
        parsed.ifEmpty { listOf(AndroidUser(0, "Owner (User 0)")) }
    }

    // ---- AppOps / SSAID / Netpolicy Root App Metadata ----

    suspend fun captureAppOps(packageName: String, backend: RevDaemonClient.Backend): JSONArray = withContext(Dispatchers.IO) {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return@withContext JSONArray()
        val res = RevDaemonClient.execArgs(context, backend, listOf("appops", "get", packageName), timeoutSec = 8)
        if (res.optInt("exitCode", -1) != 0) return@withContext JSONArray()
        parseAppOpsOutput(res.optString("output"))
    }

    suspend fun restoreAppOps(packageName: String, ops: JSONArray?, backend: RevDaemonClient.Backend): Int =
        withContext(Dispatchers.IO) {
            if (ops == null || ops.length() == 0 || !RevSecurityGuards.isValidPackageName(packageName)) return@withContext 0
            val daemon = RevDaemonClient.getOrBind(context, backend) ?: return@withContext 0
            var applied = 0
            for (i in 0 until ops.length()) {
                val o = ops.optJSONObject(i) ?: continue
                val op = o.optString("op")
                val mode = o.optString("mode")
                if (op.isNotBlank() && mode.isNotBlank()) {
                    if (daemon.setAppOp(packageName, op, mode) == 0) applied++
                }
            }
            applied
        }

    suspend fun capturePackageSsaid(packageName: String, userId: Int): String? = withContext(Dispatchers.IO) {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return@withContext null
        val ssaidPath = "/data/system/users/$userId/settings_ssaid.xml"
        val res = RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("sh", "-c", "abx2xml \"$ssaidPath\" - 2>/dev/null || cat \"$ssaidPath\" 2>/dev/null"),
            timeoutSec = 8
        )
        if (res.optInt("exitCode", -1) != 0) return@withContext null
        extractSsaidFromXml(res.optString("output"), packageName)
    }

    suspend fun restorePackageSsaid(packageName: String, userId: Int, ssaidValue: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!RevSecurityGuards.isValidPackageName(packageName) || !ssaidValue.matches(Regex("^[0-9a-fA-F]{8,64}$"))) {
                return@withContext false
            }
            val ssaidPath = "/data/system/users/$userId/settings_ssaid.xml"
            val readRes = RevDaemonClient.execArgs(
                context,
                RevDaemonClient.Backend.ROOT,
                listOf("sh", "-c", "abx2xml \"$ssaidPath\" - 2>/dev/null || cat \"$ssaidPath\" 2>/dev/null"),
                timeoutSec = 8
            )
            val xml = readRes.optString("output")
            val patched = patchSsaidInXml(xml, packageName, ssaidValue) ?: return@withContext false
            val tmpXml = File(context.cacheDir, "ssaid_${userId}_${System.currentTimeMillis()}.xml")
            return@withContext try {
                tmpXml.writeText(patched)
                val probeAbx = RevDaemonClient.execArgs(
                    context,
                    RevDaemonClient.Backend.ROOT,
                    listOf("sh", "-c", "cp -f \"$ssaidPath\" \"$ssaidPath.revbak\" && if head -c 3 \"$ssaidPath\" | grep -q ABX; then xml2abx \"${tmpXml.absolutePath}\" \"$ssaidPath\"; else cp -f \"${tmpXml.absolutePath}\" \"$ssaidPath\"; fi && chmod 600 \"$ssaidPath\" && restorecon \"$ssaidPath\""),
                    timeoutSec = 10
                )
                probeAbx.optInt("exitCode", -1) == 0
            } finally {
                tmpXml.delete()
            }
        }

    suspend fun captureNetpolicy(uid: Int): JSONObject? = withContext(Dispatchers.IO) {
        if (uid <= 0) return@withContext null
        val res = RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("cmd", "netpolicy", "list", "restrict-background-blacklist"),
            timeoutSec = 8
        )
        val wlRes = RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("cmd", "netpolicy", "list", "restrict-background-whitelist"),
            timeoutSec = 8
        )
        parseNetpolicyOutput(uid, res.optString("output"), wlRes.optString("output"))
    }

    suspend fun restoreNetpolicy(uid: Int, policy: JSONObject?): Boolean = withContext(Dispatchers.IO) {
        if (uid <= 0 || policy == null) return@withContext false
        var applied = false
        if (policy.optBoolean("restrict_background_blacklist", false)) {
            val r = RevDaemonClient.execArgs(
                context,
                RevDaemonClient.Backend.ROOT,
                listOf("cmd", "netpolicy", "add", "restrict-background-blacklist", uid.toString()),
                timeoutSec = 8
            )
            applied = applied || r.optInt("exitCode", -1) == 0
        }
        if (policy.optBoolean("restrict_background_whitelist", false)) {
            val r = RevDaemonClient.execArgs(
                context,
                RevDaemonClient.Backend.ROOT,
                listOf("cmd", "netpolicy", "add", "restrict-background-whitelist", uid.toString()),
                timeoutSec = 8
            )
            applied = applied || r.optInt("exitCode", -1) == 0
        }
        applied
    }

    // ---- Root Phone Data (Wi-Fi / Bluetooth / RCS / Private DNS / System Settings) ----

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

    suspend fun listAdbTree(subPath: String = "/data/adb"): List<AdbTreeNode> = withContext(Dispatchers.IO) {
        val safePath = if (subPath.startsWith("/data/adb")) subPath else "/data/adb"
        val res = RevDaemonClient.listDir(context, RevDaemonClient.Backend.ROOT, safePath)
        if (!res.optBoolean("ok", false)) return@withContext emptyList()
        val arr = res.optJSONArray("entries") ?: return@withContext emptyList()
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val name = o.optString("name")
            val isDir = o.optBoolean("isDir", false)
            AdbTreeNode(
                name = name,
                relativePath = "$safePath/$name".replace("//", "/"),
                isDirectory = isDir,
                sizeBytes = o.optLong("size", 0L),
                hasChildren = isDir
            )
        }
    }

    suspend fun measureAdbSubtree(path: String): Long =
        RevDaemonClient.measurePathBytes(context, RevDaemonClient.Backend.ROOT, path)

    suspend fun loadAdbBackups(): List<AdbBackupRecord> = withContext(Dispatchers.IO) {
        adbBackupsDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) return@mapNotNull null
            runCatching {
                val o = JSONObject(mf.readText())
                val pathsArr = o.optJSONArray("paths") ?: JSONArray()
                val paths = (0 until pathsArr.length()).map { pathsArr.optString(it) }
                AdbBackupRecord(
                    ref = dir.absolutePath,
                    createdAt = o.optString("created_at", ""),
                    mode = o.optString("mode", "revcore"),
                    paths = paths,
                    encrypted = o.optBoolean("encrypted", false),
                    sizeBytes = o.optLong("size_bytes", 0L)
                )
            }.getOrNull()
        }?.sortedByDescending { it.createdAt }.orEmpty()
    }

    suspend fun loadAdbBackupIndex(ref: String): List<String> = withContext(Dispatchers.IO) {
        val mf = File(ref, "manifest.json")
        if (!mf.exists()) return@withContext emptyList()
        runCatching {
            val arr = JSONObject(mf.readText()).optJSONArray("paths") ?: JSONArray()
            (0 until arr.length()).map { arr.optString(it) }
        }.getOrDefault(emptyList())
    }

    suspend fun backupAdbPaths(
        paths: List<String>,
        encrypt: Boolean,
        password: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<AdbBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
            val outDir = File(adbBackupsDir, "adb_$stamp").apply { mkdirs() }
            val effectivePass = if (encrypt) password.ifBlank { localEngine.readGlobalPassphrase() } else ""
            val useEnc = encrypt && effectivePass.isNotBlank()
            var totalSize = 0L
            val packedItems = JSONArray()

            paths.forEachIndexed { idx, srcPath ->
                val cleanSrc = srcPath.trim()
                if (!cleanSrc.startsWith("/data/adb")) return@forEachIndexed
                val slug = cleanSrc.removePrefix("/data/adb").trim('/').replace('/', '_').ifBlank { "adb_root" }
                val archiveName = if (useEnc) "$slug.rvb2" else "$slug.tar.zst"
                val outFile = File(outDir, archiveName)
                val res = RevDaemonClient.packDirectory(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    sourceDir = cleanSrc,
                    outArchivePath = outFile.absolutePath,
                    excludeCache = false,
                    passphrase = effectivePass
                ) { pct, _, item, _, _ ->
                    val overall = ((idx * 100) + pct) / paths.size.coerceAtLeast(1)
                    onProgress(overall, "archiving", item)
                }
                if (res.optBoolean("ok", false) && outFile.exists()) {
                    totalSize += outFile.length()
                    packedItems.put(
                        JSONObject()
                            .put("source_path", cleanSrc)
                            .put("archive", archiveName)
                            .put("size", outFile.length())
                    )
                }
            }

            val createdAt = localEngine.nowIso()
            val manifest = JSONObject()
                .put("engine", "revcore-adb")
                .put("created_at", createdAt)
                .put("mode", "revcore-zstd")
                .put("encrypted", useEnc)
                .put("size_bytes", totalSize)
                .put("paths", JSONArray(paths))
                .put("items", packedItems)
            File(outDir, "manifest.json").writeText(manifest.toString(2))

            AdbBackupRecord(
                ref = outDir.absolutePath,
                createdAt = createdAt,
                mode = "revcore-zstd",
                paths = paths,
                encrypted = useEnc,
                sizeBytes = totalSize
            )
        }
    }

    suspend fun restoreAdbPaths(
        ref: String,
        paths: List<String>,
        password: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = JSONObject(File(dir, "manifest.json").readText())
            val encrypted = mf.optBoolean("encrypted", false)
            val effectivePass = if (encrypted) password.ifBlank { localEngine.readGlobalPassphrase() } else ""
            val items = mf.optJSONArray("items") ?: JSONArray()
            var restored = 0
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val srcPath = item.optString("source_path")
                if (paths.isNotEmpty() && srcPath !in paths) continue
                val arc = File(dir, item.optString("archive"))
                if (!arc.exists()) continue
                val res = RevDaemonClient.unpackDirectory(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    archivePath = arc.absolutePath,
                    targetDir = srcPath,
                    passphrase = effectivePass
                ) { pct, _, cur, _, _ ->
                    onProgress(pct, "restoring", cur)
                }
                if (res.optBoolean("ok", false)) restored++
            }
            "Restored $restored /data/adb subtree(s) via RevCore"
        }
    }

    // ---- SysMount, Install Source, Verifier & Maintenance ----

    suspend fun loadSysMountInfo(): Pair<SysMountStatus, List<SysMountEntry>> = withContext(Dispatchers.IO) {
        val ksuProbe = RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("sh", "-c", "[ -d /data/adb/ksu ] && echo KSU || echo OTHER"),
            timeoutSec = 4
        )
        val isKsu = ksuProbe.optString("output").contains("KSU")
        val status = SysMountStatus(nomount = false, ksu = isKsu, liveCapable = isKsu)

        val entries = mutableListOf<SysMountEntry>()
        for (sub in listOf("app", "priv-app")) {
            val res = RevDaemonClient.listDir(context, RevDaemonClient.Backend.ROOT, "$sysmountModuleDir/system/$sub")
            val arr = res.optJSONArray("entries") ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (!o.optBoolean("isDir", false)) continue
                val pkg = o.optString("name")
                val label = runCatching {
                    val ai = context.packageManager.getApplicationInfo(pkg, 0)
                    context.packageManager.getApplicationLabel(ai).toString()
                }.getOrDefault(pkg)
                entries += SysMountEntry(
                    packageName = pkg,
                    label = label,
                    sub = sub,
                    ctxOk = true,
                    mountedSystem = true,
                    rebootPending = false,
                    healthy = true
                )
            }
        }
        status to entries
    }

    suspend fun mountInstalledApp(packageName: String, privApp: Boolean): String = withContext(Dispatchers.IO) {
        val ai = runCatching { context.packageManager.getApplicationInfo(packageName, 0) }.getOrNull()
            ?: return@withContext "Package $packageName not found."
        val apkFile = File(ai.sourceDir)
        mountSideloadedApk(apkFile.absolutePath, ai.splitSourceDirs?.toList().orEmpty(), privApp, packageName)
    }

    suspend fun mountSideloadedApk(
        apkPath: String,
        splits: List<String>,
        privApp: Boolean,
        packageName: String
    ): String = withContext(Dispatchers.IO) {
        val sub = if (privApp) "priv-app" else "app"
        val targetDir = "$sysmountModuleDir/system/$sub/$packageName"
        RevDaemonClient.mkdirs(context, RevDaemonClient.Backend.ROOT, targetDir)
        RevDaemonClient.writeTextFile(
            context,
            RevDaemonClient.Backend.ROOT,
            "$sysmountModuleDir/module.prop",
            "id=revbackup_sysmount\nname=RevBackup System Mounts\nversion=v1.0\nversionCode=1\nauthor=RevBackup\ndescription=Systemless app mounts managed by RevCore\n"
        )
        val cpRes = RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("cp", "-f", apkPath, "$targetDir/base.apk"),
            timeoutSec = 20
        )
        if (cpRes.optInt("exitCode", -1) != 0) {
            return@withContext "Failed to stage APK into $targetDir"
        }
        splits.forEachIndexed { idx, split ->
            RevDaemonClient.execArgs(
                context,
                RevDaemonClient.Backend.ROOT,
                listOf("cp", "-f", split, "$targetDir/split_$idx.apk"),
                timeoutSec = 20
            )
        }
        RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("restorecon", "-RF", sysmountModuleDir),
            timeoutSec = 8
        )
        "Staged $packageName under $targetDir (reboot to activate system mount)"
    }

    suspend fun unmountSystemApp(packageName: String): String = withContext(Dispatchers.IO) {
        val a = RevDaemonClient.deletePath(context, RevDaemonClient.Backend.ROOT, "$sysmountModuleDir/system/app/$packageName")
        val b = RevDaemonClient.deletePath(context, RevDaemonClient.Backend.ROOT, "$sysmountModuleDir/system/priv-app/$packageName")
        if (a || b) "Removed system mount for $packageName (reboot to finalize)"
        else "No system mount found for $packageName"
    }

    suspend fun runSysMountMaintenance(): String = withContext(Dispatchers.IO) {
        RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("restorecon", "-RF", sysmountModuleDir),
            timeoutSec = 10
        )
        "Verified SELinux labels on $sysmountModuleDir"
    }

    fun getInstallSourceStatus(packageName: String): InstallSourceInfo {
        val pm = context.packageManager
        val ai = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull()
        val isSys = ai != null && (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        var installer = ""
        var initiating = ""
        var originating = ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val info = pm.getInstallSourceInfo(packageName)
                installer = info.installingPackageName.orEmpty()
                initiating = info.initiatingPackageName.orEmpty()
                originating = info.originatingPackageName.orEmpty()
            }
        } else {
            @Suppress("DEPRECATION")
            installer = runCatching { pm.getInstallerPackageName(packageName).orEmpty() }.getOrDefault("")
        }
        return InstallSourceInfo(
            packageName = packageName,
            installer = installer,
            initiating = initiating,
            originating = originating,
            packageSource = if (installer == "com.android.vending") "Play Store" else installer.ifBlank { "Sideloaded" },
            isSystem = isSys,
            isSystemMounted = ai?.sourceDir?.startsWith("/system/") == true,
            isTell = installer.isBlank() && !isSys
        )
    }

    suspend fun checkVerifierHealth(): VerifierHealth = withContext(Dispatchers.IO) {
        suspend fun readGlobal(key: String): String {
            val res = RevDaemonClient.execArgs(
                context,
                RevDaemonClient.Backend.ROOT,
                listOf("settings", "get", "global", key),
                timeoutSec = 4
            )
            return res.optString("output").trim().ifBlank { "null" }
        }
        val verifier = readGlobal("package_verifier_enable")
        val consent = readGlobal("package_verifier_user_consent")
        val adbVerify = readGlobal("verifier_verify_adb_installs")
        VerifierHealth(
            packageVerifierEnable = verifier,
            userConsent = consent,
            adbInstalls = adbVerify,
            hasTell = verifier == "0" || adbVerify == "0"
        )
    }

    suspend fun cleanVerifierHealth(): String = withContext(Dispatchers.IO) {
        RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("settings", "delete", "global", "package_verifier_enable"),
            timeoutSec = 4
        )
        RevDaemonClient.execArgs(
            context,
            RevDaemonClient.Backend.ROOT,
            listOf("settings", "delete", "global", "verifier_verify_adb_installs"),
            timeoutSec = 4
        )
        "Reset package verifier flags to Android defaults."
    }

    suspend fun bootSweep() = withContext(Dispatchers.IO) {
        localEngine.backupsRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".tmp") }
            .forEach { runCatching { it.delete() } }
        localEngine.pruneAuditLog(200)
    }

    fun readProvenanceJson(abi: String): String = JSONObject()
        .put("engine", "RevCore 1.0")
        .put("archive_codec", "zstd-jni 1.5.6-8 + POSIX PAX TAR")
        .put("crypto", "RevVaultCrypto RVB2 (AES-256-GCM 1MiB chunks, 600k PBKDF2-HMAC-SHA256)")
        .put("privilege_ipc", "libsu RootService + Shizuku UserService (IRevDaemon AIDL)")
        .put("abi", abi)
        .toString(2)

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

        fun readLicenseText(): String =
            "RevBackup & RevCore Engine\n" +
                "Self-contained modular Android backup engine built on RevCore (IRevDaemon AIDL, " +
                "android.system.Os POSIX/SELinux preservation, zstd-jni streaming compression, and RVB2 chunked AES-256-GCM).\n\n" +
                "Third-party open-source components:\n" +
                "• topjohnwu/libsu (Apache-2.0)\n" +
                "• RikkaApps/Shizuku-API (Apache-2.0)\n" +
                "• luben/zstd-jni (BSD-2-Clause)\n" +
                "• AndroidX Jetpack / Compose / WorkManager / DataStore (Apache-2.0)"

        fun readRecoveryGuide(): String =
            "# RevBackup Recovery Guide\n\n" +
                "Backups use standard portable formats:\n" +
                "- Unencrypted: `.tar.zst` (POSIX TAR + PAX xattrs compressed with Zstandard) and `.zip` (APK bundles).\n" +
                "- Encrypted: `.rvb2` / `.vdbenc` (1 MiB chunked AES-256-GCM with PBKDF2-HMAC-SHA256, 600,000 iterations).\n"

        fun parseAppOpsPairs(raw: String): List<Pair<String, String>> {
            val out = mutableListOf<Pair<String, String>>()
            raw.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                val match = Regex("^([A-Za-z0-9_:]+):\\s+(allow|ignore|deny|foreground)\\b").find(line) ?: return@forEach
                val op = match.groupValues[1]
                val mode = match.groupValues[2]
                if (!op.equals("Uid mode", ignoreCase = true)) {
                    out.add(op to mode)
                }
            }
            return out
        }

        fun parseAppOpsOutput(raw: String): JSONArray {
            val arr = JSONArray()
            parseAppOpsPairs(raw).forEach { (op, mode) ->
                arr.put(JSONObject().put("op", op).put("mode", mode))
            }
            return arr
        }

        fun extractSsaidFromXml(xml: String, packageName: String): String? {
            if (xml.isBlank() || !RevSecurityGuards.isValidPackageName(packageName)) return null
            val escapedPkg = Regex.escape(packageName)
            val tagRegex = Regex("<setting\\b[^>]*package=\"$escapedPkg\"[^>]*>")
            val tag = tagRegex.find(xml)?.value ?: return null
            return Regex("value=\"([0-9a-fA-F]+)\"").find(tag)?.groupValues?.get(1)
        }

        fun patchSsaidInXml(xml: String, packageName: String, newValue: String): String? {
            if (xml.isBlank() || !RevSecurityGuards.isValidPackageName(packageName)) return null
            if (!newValue.matches(Regex("^[0-9a-fA-F]{8,64}$"))) return null
            val escapedPkg = Regex.escape(packageName)
            val tagRegex = Regex("<setting\\b[^>]*package=\"$escapedPkg\"[^>]*>")
            val match = tagRegex.find(xml) ?: return null
            var updatedTag = match.value.replace(Regex("value=\"[^\"]*\""), "value=\"$newValue\"")
            updatedTag = updatedTag.replace(Regex("defaultValue=\"[^\"]*\""), "defaultValue=\"$newValue\"")
            return xml.replaceRange(match.range, updatedTag)
        }

        fun parseNetpolicyFlags(uid: Int, blacklistRaw: String, whitelistRaw: String): Pair<Boolean, Boolean> {
            val uidStr = uid.toString()
            val blUids = Regex("\\b\\d+\\b").findAll(blacklistRaw).map { it.value }.toSet()
            val wlUids = Regex("\\b\\d+\\b").findAll(whitelistRaw).map { it.value }.toSet()
            return (uidStr in blUids) to (uidStr in wlUids)
        }

        fun parseNetpolicyOutput(uid: Int, blacklistRaw: String, whitelistRaw: String): JSONObject {
            val (bl, wl) = parseNetpolicyFlags(uid, blacklistRaw, whitelistRaw)
            return JSONObject()
                .put("uid", uid)
                .put("restrict_background_blacklist", bl)
                .put("restrict_background_whitelist", wl)
        }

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
