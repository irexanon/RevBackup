package com.revbackup.core.system

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Privileged system management: users, AppOps, SSAID, Netpolicy, /data/adb tree,
 * SysMount, install-source spoofing, verifier health, and boot sweep.
 */
class RevSystemManager(
    private val context: Context,
    private val localEngine: RevVaultStore
) {
    val rootPhoneAndRclone = RevRootPhoneAndRcloneManager(context, localEngine)

    private val sysmountModuleDir = "/data/adb/modules/revbackup_sysmount"

    suspend fun listUsers(): List<AndroidUser> = withContext(Dispatchers.IO) {
        val outJson = RevDaemonClient.listUsers(context, RevDaemonClient.Backend.ROOT)
        val output = outJson.optString("output", "")
        val parsed = Regex("UserInfo\\{(\\d+):([^:]+):").findAll(output).map { m ->
            val id = m.groupValues[1].toIntOrNull() ?: 0
            val name = m.groupValues[2].trim().ifBlank { "User $id" }
            AndroidUser(id, "$name (User $id)")
        }.toList()
        parsed.ifEmpty { listOf(AndroidUser(0, "Owner (User 0)")) }
    }

    // ---- AppOps / SSAID / Netpolicy Root App Metadata ----

    suspend fun captureAppOps(
        packageName: String,
        backend: RevDaemonClient.Backend,
        userId: Int = 0
    ): JSONArray = captureAppOpsBundle(packageName, backend, userId).first

    suspend fun captureAppOpsBundle(
        packageName: String,
        backend: RevDaemonClient.Backend,
        userId: Int = 0
    ): Pair<JSONArray, JSONArray> = withContext(Dispatchers.IO) {
        if (!RevSecurityGuards.isValidPackageName(packageName)) {
            return@withContext JSONArray() to JSONArray()
        }
        val res = RevDaemonClient.getAppOps(context, backend, packageName, userId)
        if (!res.optBoolean("ok", res.optInt("exitCode", -1) == 0)) {
            return@withContext JSONArray() to JSONArray()
        }
        val pkgOps = parseAppOpsOutput(res.optString("output"))
        val uidOps = parseAppOpsOutput(res.optString("uidOutput"))
        pkgOps to uidOps
    }

    suspend fun restoreAppOps(
        packageName: String,
        ops: JSONArray?,
        backend: RevDaemonClient.Backend,
        userId: Int = 0,
        uidMode: Boolean = false
    ): Int =
        withContext(Dispatchers.IO) {
            if (ops == null || ops.length() == 0 || !RevSecurityGuards.isValidPackageName(packageName)) return@withContext 0
            var applied = 0
            for (i in 0 until ops.length()) {
                val o = ops.optJSONObject(i) ?: continue
                val op = o.optString("op")
                val mode = o.optString("mode")
                if (op.isNotBlank() && mode.isNotBlank()) {
                    if (RevDaemonClient.setAppOp(context, backend, packageName, op, mode, userId = userId, uidMode = uidMode) == 0) {
                        applied++
                    }
                }
            }
            applied
        }

    suspend fun capturePackageSsaid(packageName: String, userId: Int): String? = withContext(Dispatchers.IO) {
        val res = RevDaemonClient.readPackageSsaid(context, RevDaemonClient.Backend.ROOT, packageName, userId)
        res.optString("ssaid", "").takeIf { res.optBoolean("ok", false) && it.isNotBlank() }
    }

    suspend fun restorePackageSsaid(packageName: String, userId: Int, ssaidValue: String): Boolean =
        withContext(Dispatchers.IO) {
            if (ssaidValue.isBlank()) return@withContext false
            RevDaemonClient.writePackageSsaid(context, RevDaemonClient.Backend.ROOT, packageName, userId, ssaidValue)
        }

    suspend fun captureNetpolicy(uid: Int): JSONObject? = withContext(Dispatchers.IO) {
        if (uid <= 0) return@withContext null
        val res = RevDaemonClient.getNetpolicy(context, RevDaemonClient.Backend.ROOT, uid)
        if (res.optBoolean("ok", false)) res else null
    }

    suspend fun restoreNetpolicy(uid: Int, policy: JSONObject?): Boolean = withContext(Dispatchers.IO) {
        if (uid <= 0 || policy == null) return@withContext false
        val policyMask = policy.optInt("uid_policy_mask", -1)
        if (policyMask >= 0) {
            if (RevDaemonClient.setUidNetpolicyMask(context, RevDaemonClient.Backend.ROOT, uid, policyMask)) {
                return@withContext true
            }
        }
        val restrictBg = policy.optBoolean(
            "restrict_background",
            policy.optBoolean("restrict_background_blacklist", false)
        )
        val whitelist = policy.optBoolean(
            "whitelist",
            policy.optBoolean("restrict_background_whitelist", false)
        )
        RevDaemonClient.setNetpolicy(
            context,
            RevDaemonClient.Backend.ROOT,
            uid,
            restrictBg,
            whitelist
        )
    }

    suspend fun captureBatteryWhitelist(packageName: String, backend: RevDaemonClient.Backend): Boolean =
        withContext(Dispatchers.IO) {
            RevDaemonClient.getBatteryWhitelist(context, backend, packageName)
        }

    suspend fun restoreBatteryWhitelist(
        packageName: String,
        whitelisted: Boolean,
        backend: RevDaemonClient.Backend
    ): Boolean = withContext(Dispatchers.IO) {
        RevDaemonClient.setBatteryWhitelist(context, backend, packageName, whitelisted)
    }

    suspend fun captureNotificationPolicy(packageName: String, backend: RevDaemonClient.Backend): JSONObject? =
        withContext(Dispatchers.IO) {
            val res = RevDaemonClient.getNotificationPolicy(context, backend, packageName)
            if (res.optBoolean("ok", false)) res else null
        }

    suspend fun restoreNotificationPolicy(
        packageName: String,
        allowed: Boolean,
        backend: RevDaemonClient.Backend
    ): Boolean = withContext(Dispatchers.IO) {
        RevDaemonClient.setNotificationPolicy(context, backend, packageName, allowed)
    }

    suspend fun captureNotificationPolicyXml(
        packageName: String,
        backend: RevDaemonClient.Backend = RevDaemonClient.Backend.ROOT
    ): String? = withContext(Dispatchers.IO) {
        if (backend != RevDaemonClient.Backend.ROOT) return@withContext null
        // readNotificationPolicyPackage already reads & slices notification_policy.xml in daemon;
        // blank simply means this package has no custom policy block (avoid redundant full-XML IPC).
        RevDaemonClient.readNotificationPolicyPackage(context, backend, packageName)
            .takeIf { it.isNotBlank() }
    }

    suspend fun restoreNotificationPolicyXml(
        packageName: String,
        packageBlockXml: String,
        backend: RevDaemonClient.Backend = RevDaemonClient.Backend.ROOT
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (packageBlockXml.isBlank() || !RevSecurityGuards.isValidPackageName(packageName)) return@withContext false
            RevDaemonClient.writeNotificationPolicyPackage(context, backend, packageName, packageBlockXml)
        }

    suspend fun captureAppLocales(packageName: String, userId: Int, backend: RevDaemonClient.Backend): String? =
        withContext(Dispatchers.IO) {
            val res = RevDaemonClient.getAppLocales(context, backend, packageName, userId)
            res.optString("locales", "").takeIf { res.optBoolean("ok", false) && it.isNotBlank() }
        }

    suspend fun restoreAppLocales(
        packageName: String,
        userId: Int,
        localesCsv: String,
        backend: RevDaemonClient.Backend
    ): Boolean = withContext(Dispatchers.IO) {
        if (localesCsv.isBlank()) return@withContext false
        RevDaemonClient.setAppLocales(context, backend, packageName, userId, localesCsv)
    }

    suspend fun captureNotificationChannelState(
        packageName: String,
        userId: Int,
        backend: RevDaemonClient.Backend
    ): JSONObject? = withContext(Dispatchers.IO) {
        val res = RevDaemonClient.getNotificationChannelState(context, backend, packageName, userId)
        if (res.optBoolean("ok", false)) res else null
    }

    suspend fun restoreNotificationBubblePreference(
        packageName: String,
        userId: Int,
        bubblePref: Int,
        backend: RevDaemonClient.Backend
    ): Boolean = withContext(Dispatchers.IO) {
        if (bubblePref !in 0..2) return@withContext false
        RevDaemonClient.setNotificationBubblePreference(context, backend, packageName, userId, bubblePref)
    }

    suspend fun capturePackageComponentSetting(
        packageName: String,
        settingKey: String,
        backend: RevDaemonClient.Backend
    ): List<String> = withContext(Dispatchers.IO) {
        // Settings.Secure is readable in-process (~0.1ms) without spawning a daemon IPC/subprocess.
        val directVal = runCatching {
            android.provider.Settings.Secure.getString(context.contentResolver, settingKey)
        }.getOrNull()
        val raw = directVal
            ?: RevDaemonClient.getSystemSetting(context, backend, "secure", settingKey).optString("value", "")
        filterComponentEntriesForPackage(raw, packageName)
    }

    suspend fun restorePackageComponentSetting(
        settingKey: String,
        entriesToAdd: List<String>,
        backend: RevDaemonClient.Backend
    ): Boolean = withContext(Dispatchers.IO) {
        if (entriesToAdd.isEmpty()) return@withContext true
        val currentRes = RevDaemonClient.getSystemSetting(context, backend, "secure", settingKey)
        if (!currentRes.optBoolean("ok", false)) return@withContext false
        val current = currentRes.optString("value", "")
        val merged = mergeComponentEntries(current, entriesToAdd)
        if (merged.isBlank()) return@withContext false
        val wrote = if (merged == current) {
            true
        } else {
            RevDaemonClient.putSystemSetting(context, backend, "secure", settingKey, merged)
        }
        if (wrote && settingKey == "enabled_accessibility_services") {
            runCatching {
                RevDaemonClient.putSystemSetting(context, backend, "secure", "accessibility_enabled", "1")
            }
        }
        wrote
    }

    /**
     * Captures Magisk Hide / DenyList entries for [packageName] (`magisk --denylist ls`).
     */
    suspend fun captureMagiskDenyList(packageName: String): List<String> = withContext(Dispatchers.IO) {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return@withContext emptyList()
        val res = RootShell.execRoot("magisk --denylist ls 2>/dev/null || true", timeoutSec = 6)
        if (!res.ok || res.stdout.isBlank()) return@withContext emptyList()
        res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("$packageName|") || it == packageName }
            .distinct()
            .toList()
    }

    /**
     * Restores Magisk Hide / DenyList entries for [packageName] (`magisk --denylist add <pkg> [proc]`).
     */
    suspend fun restoreMagiskDenyList(packageName: String, entries: List<String>): Int = withContext(Dispatchers.IO) {
        if (entries.isEmpty() || !RevSecurityGuards.isValidPackageName(packageName)) return@withContext 0
        var applied = 0
        for (raw in entries) {
            val parts = raw.split('|', limit = 2)
            val pkg = parts.getOrNull(0)?.trim().orEmpty()
            val proc = parts.getOrNull(1)?.trim().orEmpty()
            if (pkg != packageName) continue
            val qPkg = RootShell.shellSingleQuote(pkg)
            val cmd = if (proc.isNotBlank()) {
                "magisk --denylist add $qPkg ${RootShell.shellSingleQuote(proc)} 2>/dev/null"
            } else {
                "magisk --denylist add $qPkg 2>/dev/null"
            }
            if (RootShell.execRoot(cmd, timeoutSec = 5).ok) applied++
        }
        applied
    }

    /**
     * Grants `READ_RESTRICTED_MESSAGES` AppOp via Root or Shizuku daemon so RevBackup can access
     * restricted/encrypted SMS/RCS provider rows without failing silently.
     */
    suspend fun grantReadRestrictedMessagesAppOp(backend: RevDaemonClient.Backend): Boolean = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        val userId = android.os.Process.myUid() / 100_000
        if (RevDaemonClient.setAppOp(context, backend, pkg, "READ_RESTRICTED_MESSAGES", "allow", userId = userId, uidMode = true) == 0) {
            return@withContext true
        }
        if (backend == RevDaemonClient.Backend.ROOT) {
            val qPkg = RootShell.shellSingleQuote(pkg)
            val res = RootShell.execRoot(
                "cmd appops set --user $userId --uid $qPkg READ_RESTRICTED_MESSAGES allow 2>/dev/null || appops set --user $userId --uid $qPkg READ_RESTRICTED_MESSAGES allow 2>/dev/null",
                timeoutSec = 6
            )
            return@withContext res.ok
        }
        false
    }

    // ---- Root Phone Data (Wi-Fi / Bluetooth / RCS / Private DNS / System Settings) ----


    suspend fun backupRootSpecialCategories(
        categories: List<String>,
        outDir: File,
        stagingDir: File,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit = { _, _, _ -> },
        backend: RevDaemonClient.Backend = RevDaemonClient.Backend.ROOT
    ): Pair<List<String>, List<String>> =
        rootPhoneAndRclone.backupRootSpecialCategories(categories, outDir, stagingDir, passphrase, onProgress, backend)

    suspend fun restoreRootSpecialCategories(
        categories: List<String>,
        backupDir: File,
        stagingDir: File,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit = { _, _, _ -> },
        backend: RevDaemonClient.Backend = RevDaemonClient.Backend.ROOT
    ): List<String> =
        rootPhoneAndRclone.restoreRootSpecialCategories(categories, backupDir, stagingDir, passphrase, onProgress, backend)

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

    suspend fun loadAdbBackups(): List<AdbBackupRecord> =
        localEngine.unifiedStore.listAdbBackups()

    suspend fun loadAdbBackupIndex(ref: String): List<String> = withContext(Dispatchers.IO) {
        val dir = File(ref)
        localEngine.unifiedStore.inspectBackupWithStoredKeys(dir, BackupKind.ADB)?.adbPaths
            ?.takeIf { it.isNotEmpty() }
            ?.let { return@withContext it }
        val mf = File(dir, "manifest.json")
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
            val outDir = localEngine.unifiedStore.allocateBackupDir(BackupKind.ADB, "adb")
            val effectivePass = if (encrypt) password.ifBlank { localEngine.resolvePassphrase("") } else ""
            val useEnc = encrypt && effectivePass.isNotBlank()
            var totalSize = 0L
            val packedItems = JSONArray()
            val parts = mutableListOf<UnifiedBackupPart>()
            val validPaths = paths.map { it.trim() }.filter { it.startsWith("/data/adb") }

            validPaths.forEachIndexed { idx, cleanSrc ->
                val t0 = System.currentTimeMillis()
                val slug = cleanSrc.removePrefix("/data/adb").trim('/').replace('/', '_').ifBlank { "adb_root" }
                val archiveName = if (useEnc) "$slug.rvb2" else "$slug.tar.zst"
                val outFile = File(outDir, archiveName)
                val res = RevDaemonClient.backupAdbSubtree(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    adbSourcePath = cleanSrc,
                    outArchivePath = outFile.absolutePath,
                    passphrase = effectivePass
                ) { pct, _, item, _, _ ->
                    val overall = ((idx * 100) + pct) / validPaths.size.coerceAtLeast(1)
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
                    parts.add(
                        UnifiedBackupPart(
                            partId = slug,
                            archiveFile = archiveName,
                            sha256 = localEngine.sha256Public(outFile),
                            sizeBytes = outFile.length(),
                            status = PartStatus.SUCCESS,
                            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                            sourcePath = cleanSrc
                        )
                    )
                } else {
                    parts.add(
                        UnifiedBackupPart(
                            partId = slug,
                            status = PartStatus.FAILED,
                            errorCode = "ERR_ADB_PART",
                            errorMessage = res.optString("message", "Failed to archive $cleanSrc"),
                            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                            sourcePath = cleanSrc
                        )
                    )
                }
            }

            if (parts.none { it.status == PartStatus.SUCCESS }) {
                runCatching { outDir.deleteRecursively() }
                val firstErr = parts.firstOrNull { it.status == PartStatus.FAILED }?.errorMessage.orEmpty()
                error(firstErr.ifBlank { "ERR_ADB_BACKUP: No /data/adb subtrees could be archived." })
            }

            val nowMs = System.currentTimeMillis()
            val createdAt = UnifiedManifestCodec.formatMsToIso(nowMs)
            val committed = localEngine.unifiedStore.commitBackup(
                dir = outDir,
                manifest = UnifiedManifest(
                    backupId = outDir.name,
                    ref = outDir.absolutePath,
                    kind = BackupKind.ADB,
                    scopeId = "adb",
                    title = "/data/adb (${validPaths.size} paths)",
                    createdAt = createdAt,
                    createdAtMs = nowMs,
                    mode = "revcore-zstd",
                    compression = "zstd",
                    encrypted = useEnc,
                    sizeBytes = totalSize,
                    parts = parts,
                    adbPaths = validPaths
                ),
                extraRawFields = JSONObject().put("items", packedItems),
                passphrase = if (useEnc) effectivePass else ""
            )
            committed.toAdbBackupRecord()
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
            val candidatePasses = localEngine.resolveCandidatePasswords("adb", password)
            val unifiedMf = localEngine.unifiedStore.inspectBackupWithStoredKeys(dir, BackupKind.ADB, password)
            val rawMf = JSONObject(File(dir, "manifest.json").readText())
            val encrypted = unifiedMf?.encrypted ?: rawMf.optBoolean("encrypted", false)
            val defaultPass = if (encrypted) candidatePasses.firstOrNull().orEmpty() else ""

            val targets: List<Pair<String, File>> = if (unifiedMf != null && unifiedMf.parts.any { it.sourcePath.isNotBlank() && it.archiveFile.isNotBlank() }) {
                unifiedMf.parts
                    .filter { it.status == PartStatus.SUCCESS && it.archiveFile.isNotBlank() && it.sourcePath.isNotBlank() }
                    .map { it.sourcePath to File(dir, it.archiveFile) }
            } else {
                val items = rawMf.optJSONArray("items") ?: JSONArray()
                buildList {
                    for (i in 0 until items.length()) {
                        val item = items.getJSONObject(i)
                        add(item.optString("source_path") to File(dir, item.optString("archive")))
                    }
                }
            }

            var restored = 0
            val errors = mutableListOf<String>()
            targets.forEach { (srcPath, arc) ->
                if (paths.isNotEmpty() && srcPath !in paths) return@forEach
                if (!arc.exists()) {
                    errors += "$srcPath: archive missing"
                    return@forEach
                }
                val resolvedPass = if (encrypted || com.revbackup.core.crypto.RevVaultCrypto.isEncryptedContainer(arc)) {
                    com.revbackup.core.crypto.RevPasswordKeyring.resolveWorkingPassphrase(arc, candidatePasses)?.first
                        ?: defaultPass
                } else {
                    ""
                }
                val res = RevDaemonClient.restoreAdbSubtree(
                    context = context,
                    backend = RevDaemonClient.Backend.ROOT,
                    archivePath = arc.absolutePath,
                    adbTargetPath = srcPath,
                    passphrase = resolvedPass
                ) { pct, _, cur, _, _ ->
                    onProgress(pct, "restoring", cur)
                }
                if (res.optBoolean("ok", false)) restored++
                else errors += "$srcPath: ${res.optString("message", "restore failed")}"
            }
            if (restored == 0 && errors.isNotEmpty()) {
                error("ERR_ADB_RESTORE: ${errors.joinToString("; ")}")
            }
            val issueSuffix = if (errors.isNotEmpty()) " (${errors.size} failed: ${errors.first()})" else ""
            "Restored $restored /data/adb subtree(s) via RevCore$issueSuffix"
        }
    }

    // ---- SysMount, Install Source, Verifier & Maintenance ----

    suspend fun loadSysMountInfo(): Pair<SysMountStatus, List<SysMountEntry>> = withContext(Dispatchers.IO) {
        val res = RevDaemonClient.listSysMountEntries(context, RevDaemonClient.Backend.ROOT)
        val isKsu = res.optBoolean("ksu", false)
        val status = SysMountStatus(nomount = false, ksu = isKsu, liveCapable = isKsu)
        val entries = mutableListOf<SysMountEntry>()
        val arr = res.optJSONArray("entries")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val pkg = o.optString("package")
                val sub = if (o.optBoolean("privApp", false)) "priv-app" else "app"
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
        val res = RevDaemonClient.mountSystemApp(
            context, RevDaemonClient.Backend.ROOT, packageName, apkPath, splits, privApp
        )
        if (res.optBoolean("ok", false)) {
            res.optString("message", "Staged $packageName (reboot to activate system mount)")
        } else {
            res.optString("message", "Failed to mount $packageName")
        }
    }

    suspend fun unmountSystemApp(packageName: String): String = withContext(Dispatchers.IO) {
        val removed = RevDaemonClient.unmountSystemApp(context, RevDaemonClient.Backend.ROOT, packageName)
        if (removed) "Removed system mount for $packageName (reboot to finalize)"
        else "No system mount found for $packageName"
    }

    suspend fun runSysMountMaintenance(): String = withContext(Dispatchers.IO) {
        val res = RevDaemonClient.runSysMountMaintenance(context, RevDaemonClient.Backend.ROOT)
        res.optString("message", "Verified SELinux labels on $sysmountModuleDir")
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
            val res = RevDaemonClient.getSystemSetting(context, RevDaemonClient.Backend.ROOT, "global", key)
            return res.optString("value").trim().ifBlank { "null" }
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
        RevDaemonClient.deleteSystemSetting(context, RevDaemonClient.Backend.ROOT, "global", "package_verifier_enable")
        RevDaemonClient.deleteSystemSetting(context, RevDaemonClient.Backend.ROOT, "global", "verifier_verify_adb_installs")
        "Reset package verifier flags to Android defaults."
    }

    suspend fun bootSweep() = withContext(Dispatchers.IO) {
        localEngine.backupsRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".tmp") }
            .forEach { runCatching { it.delete() } }
        runCatching { localEngine.unifiedStore.cleanupIncompleteBackups() }
        runCatching { RevDaemonClient.restoreVerifierGuardIfNeeded(context, RevDaemonClient.Backend.ROOT) }
        localEngine.pruneAuditLog(200)
    }

    fun readProvenanceJson(abi: String): String = JSONObject()
        .put("engine", "RevCore 1.0")
        .put("archive_codec", "zstd-jni 1.5.6-8 + POSIX PAX TAR")
        .put("crypto", "RevVaultCrypto RVB2 (AES-256-GCM 1MiB chunks, Argon2id + 600k PBKDF2-HMAC-SHA256)")
        .put("privilege_ipc", "libsu RootService + Shizuku UserService (IRevDaemon AIDL)")
        .put("abi", abi)
        .toString(2)

    companion object {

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

        fun patchSsaidInXml(xml: String, packageName: String, newValue: String, appUid: Int = -1): String? {
            if (xml.isBlank() || !RevSecurityGuards.isValidPackageName(packageName)) return null
            val cleanHex = newValue.trim()
            if (!cleanHex.matches(Regex("^[0-9a-fA-F]{8,64}$"))) return null
            val escapedPkg = Regex.escape(packageName)
            val tagRegex = Regex("<setting\\b[^>]*package=\"$escapedPkg\"[^>]*>")
            val match = tagRegex.find(xml)
            if (match != null) {
                var updatedTag = match.value.replace(Regex("value=\"[^\"]*\""), "value=\"$cleanHex\"")
                updatedTag = updatedTag.replace(Regex("defaultValue=\"[^\"]*\""), "defaultValue=\"$cleanHex\"")
                if (appUid > 0) {
                    updatedTag = updatedTag.replace(Regex("""\bname="\d+""""), """name="$appUid"""")
                }
                return xml.replaceRange(match.range, updatedTag)
            }
            // Swift SsaidHelper.addSsaid parity: freshly installed apps have no <setting> entry
            // until first launch. Insert a well-formed entry with id = maxId + 1 and name = currentUid.
            if (appUid <= 0) return null
            val closeIdx = xml.lastIndexOf("</settings>")
            if (closeIdx <= 0) return null
            val maxId = Regex("""<setting\b[^>]*\bid="(\d+)"""")
                .findAll(xml)
                .mapNotNull { it.groupValues[1].toLongOrNull() }
                .maxOrNull() ?: 0L
            val nextId = maxId + 1L
            val newTag = """  <setting id="$nextId" name="$appUid" value="$cleanHex" package="$packageName" defaultValue="$cleanHex" defaultSysSet="false" tag="null" />"""
            return buildString(xml.length + newTag.length + 8) {
                append(xml, 0, closeIdx)
                if (closeIdx > 0 && xml[closeIdx - 1] != '\n') append('\n')
                append(newTag)
                append('\n')
                append(xml, closeIdx, xml.length)
            }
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


        fun parseSettingsList(raw: String): Map<String, String> =
            RevRootPhoneAndRcloneManager.parseSettingsList(raw)

        fun isSafeSystemSettingKey(key: String): Boolean =
            RevRootPhoneAndRcloneManager.isSafeSystemSettingKey(key)

        fun filterSafeSystemSettings(raw: Map<String, String>): Map<String, String> =
            RevRootPhoneAndRcloneManager.filterSafeSystemSettings(raw)

        fun buildRcloneIniSection(remoteSlug: String, backend: String, params: Map<String, String>): String =
            RevRootPhoneAndRcloneManager.buildRcloneIniSection(remoteSlug, backend, params)

        fun removeRcloneIniSection(iniContent: String, remoteSlug: String): String =
            RevRootPhoneAndRcloneManager.removeRcloneIniSection(iniContent, remoteSlug)

        fun extractNotificationPolicyPackageBlock(fullXml: String, packageName: String): String? =
            com.revbackup.core.daemon.RevDaemonSystemOps.extractNotificationPolicyPackageBlock(fullXml, packageName)

        fun mergeNotificationPolicyPackageBlock(
            fullXml: String,
            packageName: String,
            packageBlockXml: String
        ): String? = com.revbackup.core.daemon.RevDaemonSystemOps.mergeNotificationPolicyPackageBlock(
            fullXml, packageName, packageBlockXml
        )

        fun filterComponentEntriesForPackage(settingValue: String, packageName: String): List<String> {
            if (settingValue.isBlank() || settingValue.equals("null", ignoreCase = true)) return emptyList()
            val prefix = "$packageName/"
            return settingValue.split(':')
                .map { it.trim() }
                .filter { it.startsWith(prefix) && !it.contains(' ') }
                .distinct()
        }

        fun mergeComponentEntries(existingSettingValue: String, entriesToAdd: List<String>): String {
            val base = if (existingSettingValue.isBlank() || existingSettingValue.equals("null", ignoreCase = true)) {
                emptyList()
            } else {
                existingSettingValue.split(':').map { it.trim() }.filter { it.isNotBlank() }
            }
            return (base + entriesToAdd.map { it.trim() }.filter { it.isNotBlank() && !it.contains(' ') })
                .distinct()
                .joinToString(":")
        }

    }
}
