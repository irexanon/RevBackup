package com.revbackup.core.system

import android.content.Context
import com.revbackup.core.crypto.RevSecretBox
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.RcloneBackupEntry
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Root phone-data categories (Wi-Fi, Bluetooth, RCS/Messaging, Private DNS, System Settings)
 * and external rclone CLI configuration & sync execution using locked-down daemon methods.
 */
class RevRootPhoneAndRcloneManager(
    private val context: Context,
    private val localEngine: RevVaultStore
) {
    private val rcloneConfFile: File get() = File(localEngine.stateDir, "rclone.conf")
    private val localRcloneBin: File get() = File(context.filesDir, "bin/rclone")
    private val activeOAuthProc = AtomicReference<Process?>(null)
    private val oauthCapturedToken = AtomicReference<String>("")
    private val oauthErrorMessage = AtomicReference<String>("")

    suspend fun backupRootSpecialCategories(
        categories: List<String>,
        outDir: File,
        stagingDir: File,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit,
        backend: RevDaemonClient.Backend = RevDaemonClient.Backend.ROOT
    ): Pair<List<String>, List<String>> = withContext(Dispatchers.IO) {
        val backedCats = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val usePass = passphrase.trim()
        val ext = if (usePass.isNotBlank()) "rvb2" else "tar.zst"
        val daemonIsRoot = runCatching { RevDaemonClient.isDaemonRootUid(context, backend) }.getOrDefault(backend == RevDaemonClient.Backend.ROOT)

        if ("wifi" in categories) {
            onProgress(78, "archiving", "wifi")
            val wifiArchive = File(outDir, "root_wifi.$ext")
            val res = RevDaemonClient.backupSystemPhoneData(
                context = context,
                backend = backend,
                category = "wifi",
                outArchivePath = wifiArchive.absolutePath,
                passphrase = usePass
            )
            val entries = res.optInt("entries", 0)
            if (res.optBoolean("ok", false) && wifiArchive.exists() && entries > 0) {
                backedCats.add("wifi")
                notes.add("Wi-Fi configs ($entries entries)")
            } else {
                wifiArchive.delete()
                val msg = res.optString("message", "").ifBlank { "No saved Wi-Fi networks found" }
                notes.add("wifi failed: $msg")
            }
        }

        if ("bluetooth" in categories) {
            if (!daemonIsRoot) {
                notes.add("bluetooth failed: ERR_ROOT_REQUIRED: bluetooth requires root access")
            } else {
                onProgress(82, "archiving", "bluetooth")
                val btArchive = File(outDir, "root_bluetooth.$ext")
                val res = RevDaemonClient.backupSystemPhoneData(
                    context = context,
                    backend = backend,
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
        }

        if ("rcs" in categories) {
            if (!daemonIsRoot) {
                notes.add("rcs failed: ERR_ROOT_REQUIRED: rcs requires root access")
            } else {
                onProgress(85, "archiving", "rcs")
                val msgPkg = "com.google.android.apps.messaging"
                RevDaemonClient.forceStop(context, backend, msgPkg)
                val rcsArchive = File(outDir, "root_rcs.$ext")
                val res = RevDaemonClient.backupSystemPhoneData(
                    context = context,
                    backend = backend,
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
        }

        if ("dns" in categories) {
            if (!daemonIsRoot) {
                notes.add("dns failed: ERR_ROOT_REQUIRED: dns requires root access")
            } else {
                onProgress(88, "exporting", "dns")
                val modeRes = RevDaemonClient.getSystemSetting(
                    context, backend, "global", "private_dns_mode"
                )
                val specRes = RevDaemonClient.getSystemSetting(
                    context, backend, "global", "private_dns_specifier"
                )
                val dnsObj = JSONObject()
                    .put("mode", modeRes.optString("value").trim().takeIf { it != "null" }.orEmpty())
                    .put("specifier", specRes.optString("value").trim().takeIf { it != "null" }.orEmpty())
                File(stagingDir, "private_dns.json").writeText(dnsObj.toString(2))
                backedCats.add("dns")
                notes.add("Private DNS")
            }
        }

        if ("system_settings" in categories) {
            if (!daemonIsRoot) {
                notes.add("system_settings failed: ERR_ROOT_REQUIRED: system_settings requires root access")
            } else {
                onProgress(90, "exporting", "system_settings")
                val allSettings = JSONObject()
                var totalKeys = 0
                for (ns in listOf("system", "secure", "global")) {
                    val res = RevDaemonClient.listSystemSettings(context, backend, ns)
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
                } else {
                    notes.add("system_settings failed: System settings could not be read (root service returned nothing)")
                }
            }
        }
        backedCats to notes
    }

    suspend fun restoreRootSpecialCategories(
        categories: List<String>,
        backupDir: File,
        stagingDir: File,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit,
        backend: RevDaemonClient.Backend = RevDaemonClient.Backend.ROOT
    ): List<String> = withContext(Dispatchers.IO) {
        val summary = mutableListOf<String>()
        val usePass = passphrase.trim()
        val daemonIsRoot = runCatching { RevDaemonClient.isDaemonRootUid(context, backend) }.getOrDefault(backend == RevDaemonClient.Backend.ROOT)
        fun findRootArchive(prefix: String): File? =
            listOf("$prefix.rvb2", "$prefix.tar.zst")
                .map { File(backupDir, it) }
                .firstOrNull { it.exists() && it.isFile }

        if ("wifi" in categories) {
            val arc = findRootArchive("root_wifi")
            if (arc != null) {
                onProgress(82, "restoring", "wifi")
                val res = RevDaemonClient.restoreSystemPhoneData(
                    context = context,
                    backend = backend,
                    category = "wifi",
                    archivePath = arc.absolutePath,
                    passphrase = usePass
                )
                if (res.optBoolean("ok", false)) {
                    val fallbackAdded = res.optInt("wifiFallbackAdded", 0)
                    val entCount = res.optInt("wifiEnterpriseCount", 0)
                    val visibleCount = res.optInt("wifiVisibleCount", -1)
                    val extra = buildList {
                        if (fallbackAdded > 0) add("+$fallbackAdded restored via Wi-Fi service")
                        if (visibleCount >= 0) add("$visibleCount verified active")
                        if (entCount > 0) add("$entCount Enterprise EAP (re-check CA cert if needed)")
                    }
                    summary.add(
                        if (extra.isEmpty()) "Wi-Fi networks (toggle Wi-Fi or reboot to reload)"
                        else "Wi-Fi networks (${extra.joinToString("; ")})"
                    )
                } else {
                    val code = res.optString("code", "").takeIf { it.isNotBlank() }
                    val msg = res.optString("message", "daemon error")
                    summary.add("Wi-Fi restore failed: ${if (code != null && !msg.startsWith(code)) "$code: $msg" else msg}")
                }
            } else {
                summary.add("Wi-Fi restore failed: ERR_ARCHIVE_MISSING: Wi-Fi archive missing in backup")
            }
        }

        if ("bluetooth" in categories) {
            if (!daemonIsRoot) {
                summary.add("Bluetooth restore failed: ERR_ROOT_REQUIRED: bluetooth requires root access")
            } else {
                val arc = findRootArchive("root_bluetooth")
                if (arc != null) {
                    onProgress(86, "restoring", "bluetooth")
                    val res = RevDaemonClient.restoreSystemPhoneData(
                        context = context,
                        backend = backend,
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
                    summary.add("Bluetooth restore failed: ERR_ARCHIVE_MISSING: Bluetooth archive missing in backup")
                }
            }
        }

        if ("rcs" in categories) {
            if (!daemonIsRoot) {
                summary.add("RCS restore failed: ERR_ROOT_REQUIRED: rcs requires root access")
            } else {
                val arc = findRootArchive("root_rcs")
                if (arc != null) {
                    onProgress(89, "restoring", "rcs")
                    val msgPkg = "com.google.android.apps.messaging"
                    RevDaemonClient.forceStop(context, backend, msgPkg)
                    val res = RevDaemonClient.restoreSystemPhoneData(
                        context = context,
                        backend = backend,
                        category = "rcs",
                        archivePath = arc.absolutePath,
                        passphrase = usePass
                    )
                    if (res.optBoolean("ok", false)) {
                        summary.add("RCS databases (${res.optInt("entries", 0)} files)")
                    } else {
                        summary.add("RCS restore failed: ${res.optString("message", "root service error")}")
                    }
                } else {
                    summary.add("RCS restore failed: ERR_ARCHIVE_MISSING: RCS archive missing in backup")
                }
            }
        }

        if ("dns" in categories) {
            if (!daemonIsRoot) {
                summary.add("Private DNS restore failed: ERR_ROOT_REQUIRED: dns requires root access")
            } else {
                val dnsFile = File(stagingDir, "private_dns.json")
                if (dnsFile.exists()) {
                    val obj = runCatching { JSONObject(dnsFile.readText()) }.getOrNull()
                    val mode = obj?.optString("mode").orEmpty()
                    val spec = obj?.optString("specifier").orEmpty()
                    if (mode.isNotBlank()) {
                        RevDaemonClient.putSystemSetting(context, backend, "global", "private_dns_mode", mode)
                    }
                    if (spec.isNotBlank()) {
                        RevDaemonClient.putSystemSetting(context, backend, "global", "private_dns_specifier", spec)
                    }
                    if (mode.isNotBlank() || spec.isNotBlank()) summary.add("Private DNS")
                    else summary.add("Private DNS (no custom setting saved)")
                } else {
                    summary.add("Private DNS restore failed: ERR_ARCHIVE_MISSING: private_dns.json missing in backup")
                }
            }
        }

        if ("system_settings" in categories) {
            if (!daemonIsRoot) {
                summary.add("System settings restore failed: ERR_ROOT_REQUIRED: system_settings requires root access")
            } else {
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
                                RevDaemonClient.putSystemSetting(context, backend, ns, key, value)
                            ) {
                                count++
                            }
                        }
                    }
                    if (count > 0) summary.add("$count system settings")
                    else summary.add("System settings (0 keys changed)")
                } else {
                    summary.add("System settings restore failed: ERR_ARCHIVE_MISSING: system_settings.json missing in backup")
                }
            }
        }
        summary
    }

    // ---- External rclone CLI Cloud Sync (when rclone binary is available) ----

    private fun readRcloneConfigPlaintext(): String {
        if (!rcloneConfFile.exists()) return ""
        return RevSecretBox.readSecretFile(
            target = rcloneConfFile,
            fallbackRootDir = localEngine.stateDir,
            aad = RCLONE_CONF_AAD,
            autoMigratePlaintext = true
        )
    }

    private fun writeRcloneConfigPlaintext(content: String) {
        if (content.isBlank()) {
            RevSecretBox.secureZeroAndDelete(rcloneConfFile)
            return
        }
        RevSecretBox.writeSecretFile(
            target = rcloneConfFile,
            plaintext = content,
            fallbackRootDir = localEngine.stateDir,
            aad = RCLONE_CONF_AAD
        )
    }

    fun writeRcloneConfig(remoteSlug: String, backend: String, params: Map<String, String>) {
        val section = buildRcloneIniSection(remoteSlug, backend, params)
        val existing = readRcloneConfigPlaintext()
        val stripped = removeRcloneIniSection(existing, remoteSlug)
        val combined = buildString {
            if (stripped.isNotBlank()) append(stripped.trimEnd()).append("\n\n")
            append(section).append("\n")
        }
        writeRcloneConfigPlaintext(combined)
    }

    fun deleteRcloneConfigSection(remoteSlug: String) {
        if (!rcloneConfFile.exists()) return
        val stripped = removeRcloneIniSection(readRcloneConfigPlaintext(), remoteSlug)
        writeRcloneConfigPlaintext(stripped)
    }

    suspend fun findRcloneBinary(rooted: Boolean): String? {
        if (rooted) {
            val rootBin = "/data/adb/revbackup/bin/rclone"
            val check = RootShell.execRoot("test -x $rootBin && echo OK || true", 4)
            if (check.stdout.trim() == "OK") return rootBin
            val discoveredRoot = RootShell.discoverTools(true)
                .firstOrNull { it.name == "rclone" && it.available }
                ?.resolvedPath
                ?.takeIf { RootShell.isTrustedRootBinaryPath(it) }
            // Never return an app-writable binary when executing as root!
            return discoveredRoot
        }
        val discovered = RootShell.discoverTools(false)
            .firstOrNull { it.name == "rclone" && it.available }
            ?.resolvedPath
        if (!discovered.isNullOrBlank()) return discovered
        if (localRcloneBin.exists() && localRcloneBin.canExecute()) {
            return localRcloneBin.absolutePath
        }
        return null
    }

    suspend fun startOAuth(backend: String, rooted: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val cleanBackend = backend.trim().lowercase()
        if (!cleanBackend.matches(Regex("^[a-z0-9_-]{2,32}$"))) {
            return@withContext Result.failure(IllegalArgumentException("Invalid rclone backend name"))
        }
        cancelOAuth()
        val bin = findRcloneBinary(rooted)
            ?: return@withContext Result.failure(IllegalStateException("Install rclone first using the Install button above."))
        if (rooted && !RootShell.isTrustedRootBinaryPath(bin)) {
            return@withContext Result.failure(
                SecurityException("ERR_UNTRUSTED_RCLONE: Refusing to execute untrusted rclone path as root: $bin")
            )
        }

        val argv = if (rooted) {
            val suBin = RootShell.resolvedSuPath.ifBlank { "su" }
            val cmd = "HOME=/data/adb/revbackup SSL_CERT_DIR=/system/etc/security/cacerts " +
                "${RootShell.shellSingleQuote(bin)} authorize ${RootShell.shellSingleQuote(cleanBackend)} --auth-no-open-browser"
            listOf(suBin, "-c", cmd)
        } else {
            listOf(bin, "authorize", cleanBackend, "--auth-no-open-browser")
        }

        val pb = ProcessBuilder(argv).redirectErrorStream(true)
        pb.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
        pb.environment()["HOME"] = context.filesDir.absolutePath

        val proc = runCatching { pb.start() }.getOrElse { err ->
            return@withContext Result.failure(Exception("Cannot run rclone authorize: ${err.message}"))
        }
        activeOAuthProc.set(proc)
        oauthCapturedToken.set("")
        oauthErrorMessage.set("")

        val urlHolder = AtomicReference<String>("")
        val urlRegex = Regex("""https?://(?:127\.0\.0\.1|localhost):\d+/[^\s"']+""")
        val linesBuffer = mutableListOf<String>()

        Thread({
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    var insidePaste = false
                    val tokenBuf = StringBuilder()
                    lines.forEach { rawLine ->
                        val line = rawLine.trim()
                        synchronized(linesBuffer) {
                            if (linesBuffer.size < 40) linesBuffer.add(line)
                        }
                        if (urlHolder.get().isEmpty()) {
                            urlRegex.find(line)?.value?.let { urlHolder.compareAndSet("", it) }
                        }
                        if (line.contains("Paste the following", ignoreCase = true) || line.endsWith("--->")) {
                            insidePaste = true
                            tokenBuf.clear()
                        } else if (line.startsWith("<---") || line.contains("End paste", ignoreCase = true)) {
                            insidePaste = false
                            val candidate = tokenBuf.toString().trim()
                            if (candidate.startsWith("{") && candidate.endsWith("}")) {
                                oauthCapturedToken.set(candidate)
                            }
                        } else if (insidePaste) {
                            tokenBuf.append(line)
                        } else if (line.startsWith("{") && line.endsWith("}") && line.contains("\"access_token\"")) {
                            oauthCapturedToken.set(line)
                        }
                    }
                }
                val code = proc.waitFor()
                if (code != 0 && oauthCapturedToken.get().isBlank()) {
                    val lastLines = synchronized(linesBuffer) { linesBuffer.takeLast(4).joinToString(" | ") }
                    oauthErrorMessage.set(lastLines.ifBlank { "rclone authorize exited ($code)" })
                }
            }
        }, "RevRcloneOAuthReader").apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + 12_000L
        while (System.currentTimeMillis() < deadline) {
            val found = urlHolder.get()
            if (found.isNotBlank()) return@withContext Result.success(found)
            val err = oauthErrorMessage.get()
            if (err.isNotBlank()) {
                cancelOAuth()
                return@withContext Result.failure(Exception(err))
            }
            if (!proc.isAlive) break
            Thread.sleep(120L)
        }
        val err = oauthErrorMessage.get()
        cancelOAuth()
        Result.failure(
            Exception(
                err.ifBlank {
                    "Timed out waiting for rclone OAuth link. You can paste an rclone token JSON manually below."
                }
            )
        )
    }

    fun pollOAuth(): Result<Pair<Boolean, String>> {
        val token = oauthCapturedToken.get()
        if (token.isNotBlank()) {
            cancelOAuth()
            return Result.success(true to token)
        }
        val err = oauthErrorMessage.get()
        if (err.isNotBlank()) {
            cancelOAuth()
            return Result.failure(Exception(err))
        }
        return Result.success(false to "")
    }

    fun cancelOAuth() {
        activeOAuthProc.getAndSet(null)?.let { proc ->
            runCatching { proc.destroyForcibly() }
        }
    }

    private suspend fun runRcloneCommand(args: List<String>, rooted: Boolean, timeoutSec: Int = 60): Pair<Int, String> {
        localEngine.stateDir.mkdirs()
        RevSecretBox.enforceOwnerOnlyDir(localEngine.stateDir)
        val plainConf = readRcloneConfigPlaintext()
        val tempConf = File(localEngine.stateDir, ".rclone_run_${System.nanoTime()}.conf")
        try {
            tempConf.writeText(plainConf, Charsets.UTF_8)
            RevSecretBox.enforceOwnerOnlyFile(tempConf)

            val result: Pair<Int, String> = if (rooted) {
                val res = RevDaemonClient.runRclone(
                    context, RevDaemonClient.Backend.ROOT, tempConf.absolutePath, args, timeoutSec
                )
                res.optInt("exitCode", -1) to res.optString("output")
            } else {
                val bin = findRcloneBinary(false) ?: return -1 to "rclone binary not installed on device"
                val fullArgs = listOf(bin, "--config", tempConf.absolutePath) + args
                runCatching {
                    val pb = ProcessBuilder(fullArgs).redirectErrorStream(true)
                    pb.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
                    pb.environment()["HOME"] = context.filesDir.absolutePath
                    val p = pb.start()
                    val outHolder = AtomicReference("")
                    val reader = Thread({
                        outHolder.set(runCatching { p.inputStream.bufferedReader().use { it.readText() } }.getOrDefault(""))
                    }, "RevRcloneCmdReader").apply {
                        isDaemon = true
                        start()
                    }
                    if (!p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)) {
                        p.destroyForcibly()
                        runCatching { p.inputStream.close() }
                        runCatching { reader.join(1_000L) }
                        -1 to "rclone timed out"
                    } else {
                        runCatching { reader.join(2_000L) }
                        p.exitValue() to outHolder.get()
                    }
                }.getOrElse { -1 to (it.message ?: "rclone execution failed") }
            }

            // Re-seal refreshed OAuth tokens if rclone updated the transient config during execution
            if (tempConf.exists()) {
                val updatedConf = runCatching { tempConf.readText(Charsets.UTF_8) }.getOrDefault(plainConf)
                if (updatedConf.isNotBlank() && updatedConf != plainConf) {
                    writeRcloneConfigPlaintext(updatedConf)
                }
            }
            return result
        } finally {
            RevSecretBox.secureZeroAndDelete(tempConf)
        }
    }

    suspend fun testRcloneRemote(remoteSpec: String, rooted: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val (code, out) = runRcloneCommand(listOf("lsd", remoteSpec), rooted, timeoutSec = 30)
        if (code == 0) Result.success("Connected rclone remote: $remoteSpec")
        else Result.failure(Exception(out.ifBlank { "rclone lsd failed ($code)" }))
    }

    suspend fun pushRcloneBackup(localDir: File, remoteSpec: String, pkg: String, rooted: Boolean): Result<String> =
        withContext(Dispatchers.IO) {
            val safePkg = RevSecurityGuards.sanitizeArchiveEntry(pkg)
                ?: return@withContext Result.failure(IllegalArgumentException("Invalid package name: $pkg"))
            val dirBytes = localEngine.calculateDirectorySize(localDir)
            val timeoutSec = computeTransferTimeoutSec(dirBytes)
            val destPath = "${remoteSpec.trimEnd('/')}/$safePkg/${localDir.name}"
            val (code, out) = runRcloneCommand(
                listOf("copy", localDir.absolutePath, destPath),
                rooted,
                timeoutSec = timeoutSec
            )
            if (code == 0) Result.success(destPath)
            else Result.failure(Exception(out.ifBlank { "rclone upload failed ($code)" }))
        }

    suspend fun listRcloneRemote(destId: String, remoteSpec: String, rooted: Boolean): List<RcloneBackupEntry> =
        withContext(Dispatchers.IO) {
            val (code, out) = runRcloneCommand(listOf("lsf", "--dirs-only", "-R", remoteSpec), rooted, timeoutSec = 45)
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
            val canonicalOutRoot = outRoot.canonicalFile
            val target = runCatching {
                RevSecurityGuards.requirePathUnderTarget(canonicalOutRoot, cleanRel)
            }.getOrElse { err ->
                return@withContext Result.failure(err)
            }
            val src = "${remoteSpec.trimEnd('/')}/$cleanRel"
            target.parentFile?.mkdirs()
            val stageDir = File(
                target.parentFile ?: canonicalOutRoot,
                ".${target.name}.rclone_pull_${System.nanoTime()}"
            ).apply { mkdirs() }
            try {
                val (code, out) = runRcloneCommand(
                    listOf("copy", src, stageDir.absolutePath),
                    rooted,
                    timeoutSec = 1800
                )
                if (code != 0) {
                    return@withContext Result.failure(Exception(out.ifBlank { "rclone download failed ($code)" }))
                }
                if (!File(stageDir, "manifest.json").isFile) {
                    return@withContext Result.failure(
                        IllegalStateException("Downloaded rclone snapshot '$cleanRel' is incomplete (manifest.json missing)")
                    )
                }
                val oldBackup = if (target.exists()) {
                    File(target.parentFile, ".${target.name}.old_${System.nanoTime()}").also { bak ->
                        if (!target.renameTo(bak)) target.deleteRecursively()
                    }
                } else null
                if (!stageDir.renameTo(target)) {
                    stageDir.copyRecursively(target, overwrite = true)
                    stageDir.deleteRecursively()
                }
                oldBackup?.takeIf { it.exists() }?.deleteRecursively()
                Result.success("Downloaded $cleanRel")
            } finally {
                if (stageDir.exists()) {
                    runCatching { stageDir.deleteRecursively() }
                }
            }
        }

    suspend fun deleteRcloneRemoteEntry(remoteSpec: String, rref: String, rooted: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val cleanRel = RevSecurityGuards.sanitizeArchiveEntry(rref) ?: return@withContext false
            val target = "${remoteSpec.trimEnd('/')}/$cleanRel"
            runRcloneCommand(listOf("purge", target), rooted, timeoutSec = 45).first == 0
        }

    companion object {
        private const val RCLONE_CONF_AAD = "rclone_conf_v1"

        fun computeTransferTimeoutSec(bytes: Long): Int =
            (120L + (bytes.coerceAtLeast(0L) / (256L * 1024L))).coerceIn(180L, 3600L).toInt()

        private val UNSAFE_SYSTEM_SETTING_KEYS = setOf(
            "android_id",
            "boot_count",
            "adb_enabled",
            "adb_wifi_enabled",
            "development_settings_enabled",
            "device_provisioned",
            "user_setup_complete",
            "install_non_market_apps",
            "bluetooth_address",
            "bluetooth_name",
            "default_input_method",
            "enabled_input_methods",
            "selected_input_method_subtype",
            "enabled_accessibility_services",
            "accessibility_enabled",
            "touch_exploration_enabled",
            "enabled_notification_listeners",
            "enabled_notification_assistant",
            "enabled_vr_listeners",
            "mock_location",
            "airplane_mode_radios",
            "airplane_mode_on",
            "mobile_data",
            "network_watchlist_enabled",
            "always_on_vpn_app",
            "always_on_vpn_lockdown",
            "always_on_vpn_lockdown_whitelist",
            "package_verifier_enable",
            "package_verifier_user_consent",
            "verifier_verify_adb_installs",
            "zen_mode_config_etag"
        )

        private val UNSAFE_SYSTEM_SETTING_PREFIXES = listOf(
            "verifier_",
            "package_verifier_",
            "hidden_api_",
            "lockscreen",
            "lock_pattern",
            "biometric",
            "fingerprint",
            "face_",
            "trust_agent",
            "telephony",
            "preferred_network_mode",
            "mobile_data",
            "multi_sim_",
            "sim_",
            "euicc_",
            "selinux",
            "sys_uidcpupower",
            "settings_config_",
            "secure_frp_",
            "adb_"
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

        fun isSafeSystemSettingKey(key: String): Boolean {
            if (!key.matches(Regex("^[a-zA-Z0-9_.:-]+$"))) return false
            val lower = key.lowercase()
            if (lower in UNSAFE_SYSTEM_SETTING_KEYS) return false
            if (UNSAFE_SYSTEM_SETTING_PREFIXES.any { lower.startsWith(it) }) return false
            return true
        }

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
