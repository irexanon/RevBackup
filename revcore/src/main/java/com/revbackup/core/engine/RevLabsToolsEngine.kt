package com.revbackup.core.engine

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.OpenableColumns
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * Labs & Power-User backend tools:
 * - Root GMS FCM/IID token cleanup (`deleteGmsFilesForApps`)
 * - Raw PackageManager visibility diagnostics + MIUI `GET_INSTALLED_APPS` check
 * - Standalone APK/bundle saver (`<Vault>/saved_apks/`) with SHA-256 dedup
 * - Portable Settings Export / Import (JSON)
 * - Offline SMS/MMS conversation & message reader from local phone-data backups
 */
class RevLabsToolsEngine(
    private val store: RevVaultStore
) {
    private val context: Context get() = store.context
    val savedApksDir: File get() = File(store.backupsRoot, "saved_apks").apply { store.ensureNoMedia(this) }

    /**
     * Deletes app-local Google Play Services / Firebase Instance ID & FCM registration token files
     * inside `/data/user/<userId>/<pkg>` so restored apps re-register cleanly for push notifications.
     */
    suspend fun deleteGmsFilesForApps(
        packages: List<String>,
        userId: Int = 0
    ): Result<GmsCleanupResult> = withContext(Dispatchers.IO) {
        runCatching {
            var processed = 0
            var filesDeleted = 0
            val failed = mutableListOf<String>()
            require(userId >= 0) { "ERR_BAD_ARG: Invalid userId $userId" }
            val validPkgs = packages.filter { RevSecurityGuards.isValidPackageName(it) }
            if (validPkgs.isEmpty()) {
                return@runCatching GmsCleanupResult(0, 0)
            }

            for (pkg in validPkgs) {
                runCatching {
                    RevDaemonClient.forceStop(context, RevDaemonClient.Backend.ROOT, pkg)
                }.onFailure { if (it is CancellationException) throw it }
                val base = "/data/user/$userId/$pkg"
                val qBase = RootShell.shellSingleQuote(base)
                val cmd = buildString {
                    append("if [ -d $qBase ]; then ")
                    append("COUNT=0; ")
                    append("for f in ")
                    append("$qBase/shared_prefs/com.google.android.gms.appid.xml ")
                    append("$qBase/shared_prefs/com.google.android.gms.measurement.prefs.xml ")
                    append("$qBase/shared_prefs/com.google.firebase.messaging*.xml ")
                    append("$qBase/shared_prefs/*fcm*.xml ")
                    append("$qBase/no_backup/com.google.android.gms.appid-no-backup ")
                    append("$qBase/no_backup/com.google.InstanceId* ")
                    append("$qBase/files/PersistedInstallation* ")
                    append("$qBase/files/generatefid.lock ")
                    append("$qBase/databases/*fcm*; ")
                    append("do if [ -e \"\$f\" ]; then rm -rf \"\$f\" && COUNT=\$((COUNT+1)); fi; done; ")
                    append("echo \$COUNT; ")
                    append("else echo -1; fi")
                }
                val res = RootShell.execRoot(cmd, timeoutSec = 10)
                val count = res.stdout.trim().lines().lastOrNull()?.toIntOrNull() ?: -1
                if (res.ok && count >= 0) {
                    processed++
                    filesDeleted += count
                } else {
                    failed.add(pkg)
                }
            }
            store.appendAudit(
                op = "labs-gms-clean",
                target = "${validPkgs.size} app(s)",
                status = if (failed.isEmpty()) "ok" else "partial",
                detail = "Removed $filesDeleted GMS/FCM token file(s) across $processed app(s)",
                code = "ERR_NONE"
            )
            GmsCleanupResult(processed, filesDeleted, failed)
        }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Collects raw `PackageManager` visibility diagnostics and checks MIUI/HyperOS `GET_INSTALLED_APPS`
     * restriction status, producing a shareable diagnostic report.
     */
    suspend fun collectRawPackageVisibility(): RawPackageVisibilityReport = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_UNINSTALLED_PACKAGES
        }
        val pkgs = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(flags)
            }
        }.getOrDefault(emptyList())

        val entries = pkgs.map { pi ->
            val ai = pi.applicationInfo
            val isSys = ai != null && (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val enabled = ai?.enabled ?: true
            val label = runCatching { ai?.let { pm.getApplicationLabel(it).toString() } }.getOrNull().orEmpty().ifBlank { pi.packageName }
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(pi.packageName).installingPackageName.orEmpty()
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(pi.packageName).orEmpty()
                }
            }.getOrDefault("")
            RawPackageVisibilityEntry(
                packageName = pi.packageName,
                label = label,
                versionName = pi.versionName.orEmpty(),
                versionCode = vc,
                isSystem = isSys,
                isEnabled = enabled,
                installerPackage = installer
            )
        }.sortedBy { it.label.lowercase() }

        val miuiStatus = probeMiuiGetInstalledAppsStatus()
        val userCount = entries.count { !it.isSystem }
        val sysCount = entries.count { it.isSystem }
        val disabledCount = entries.count { !it.isEnabled }
        val nowIso = store.nowIso()

        val shareText = buildString {
            appendLine("=== RevBackup App Visibility Diagnostics ===")
            appendLine("Generated: $nowIso")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Total visible packages: ${entries.size} (User: $userCount, System: $sysCount, Disabled: $disabledCount)")
            appendLine("MIUI GET_INSTALLED_APPS status: $miuiStatus")
            appendLine("============================================")
            entries.forEach { e ->
                val tag = buildList {
                    add(if (e.isSystem) "SYS" else "USR")
                    if (!e.isEnabled) add("DIS")
                }.joinToString(",")
                appendLine("[$tag] ${e.packageName} | ${e.label} (${e.versionName}/${e.versionCode}) installer=${e.installerPackage.ifBlank { "none" }}")
            }
        }

        RawPackageVisibilityReport(
            generatedAtIso = nowIso,
            totalVisible = entries.size,
            userAppsCount = userCount,
            systemAppsCount = sysCount,
            disabledCount = disabledCount,
            miuiGetInstalledAppsStatus = miuiStatus,
            entries = entries,
            shareableText = shareText
        )
    }

    private fun probeMiuiGetInstalledAppsStatus(): String {
        val isXiaomi = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("Redmi", ignoreCase = true) ||
            Build.BRAND.equals("POCO", ignoreCase = true)
        return runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            val opCheck = if (appOps != null) {
                runCatching {
                    val m = AppOpsManager::class.java.getMethod(
                        "checkOpNoThrow",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        String::class.java
                    )
                    // MIUI OP_GET_INSTALLED_APPS = 10022
                    val mode = m.invoke(appOps, 10022, Process.myUid(), context.packageName) as Int
                    when (mode) {
                        AppOpsManager.MODE_ALLOWED -> "ALLOWED"
                        AppOpsManager.MODE_IGNORED -> "IGNORED (Restricted — enable 'Get installed apps' in MIUI Settings)"
                        AppOpsManager.MODE_ERRORED -> "DENIED"
                        else -> "MODE_$mode"
                    }
                }.getOrNull()
            } else null
            opCheck ?: if (isXiaomi) "Xiaomi/MIUI device (check App Info -> Other permissions -> Get installed apps)" else "Not applicable (standard Android QUERY_ALL_PACKAGES)"
        }.getOrDefault(if (isXiaomi) "Check MIUI App Permissions" else "Standard Android")
    }

    /**
     * Saves an imported `.apk`/`.apks`/`.apkm`/`.xapk` bundle into `<Vault>/saved_apks/` with SHA-256 dedup
     * without installing it.
     */
    suspend fun saveImportedApkBundle(uri: Uri): Result<SavedApkEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val displayName = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: uri.lastPathSegment?.substringAfterLast('/')
            }.getOrNull()?.trim()?.ifBlank { "imported_${System.currentTimeMillis()}.apk" }
                ?: "imported_${System.currentTimeMillis()}.apk"

            val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val tmpFile = File(context.cacheDir, ".save_apk_${System.currentTimeMillis()}_$safeName")
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmpFile).use { output -> input.copyTo(output, 128 * 1024) }
                } ?: error("Cannot read selected APK bundle.")

                val sha = store.sha256Public(tmpFile)
                // Deduplicate against existing saved APKs by SHA-256
                val existing = listSavedApks().firstOrNull { it.sha256.equals(sha, ignoreCase = true) }
                if (existing != null) {
                    return@runCatching existing
                }

                val targetDir = savedApksDir
                var dest = File(targetDir, safeName)
                var idx = 1
                while (dest.exists()) {
                    val base = safeName.substringBeforeLast('.')
                    val ext = safeName.substringAfterLast('.', "apk")
                    dest = File(targetDir, "${base}_$idx.$ext")
                    idx++
                }
                if (!tmpFile.renameTo(dest)) {
                    tmpFile.copyTo(dest, overwrite = true)
                    tmpFile.delete()
                }

                val (pkg, ver) = inspectApkMetadata(dest)
                val entry = SavedApkEntry(
                    fileName = dest.name,
                    absolutePath = dest.absolutePath,
                    packageName = pkg,
                    versionName = ver,
                    sizeBytes = dest.length(),
                    sha256 = sha,
                    savedAtMs = dest.lastModified()
                )
                store.appendAudit("save-apk", dest.name, "ok", "Saved standalone APK (${RevVaultStore.formatBytes(dest.length())})", "ERR_NONE")
                entry
            } finally {
                if (tmpFile.exists()) tmpFile.delete()
            }
        }
    }

    suspend fun listSavedApks(): List<SavedApkEntry> = withContext(Dispatchers.IO) {
        val dir = savedApksDir
        val files = dir.listFiles()?.filter {
            it.isFile && (it.name.endsWith(".apk", true) ||
                it.name.endsWith(".apks", true) ||
                it.name.endsWith(".xapk", true) ||
                it.name.endsWith(".apkm", true))
        }.orEmpty()
        files.sortedByDescending { it.lastModified() }.map { f ->
            val (pkg, ver) = inspectApkMetadata(f)
            SavedApkEntry(
                fileName = f.name,
                absolutePath = f.absolutePath,
                packageName = pkg,
                versionName = ver,
                sizeBytes = f.length(),
                sha256 = store.sha256Public(f),
                savedAtMs = f.lastModified()
            )
        }
    }

    suspend fun deleteSavedApk(absolutePath: String): Boolean = withContext(Dispatchers.IO) {
        val f = File(absolutePath)
        val ok = f.exists() && f.canonicalPath.startsWith(savedApksDir.canonicalPath) && f.delete()
        if (ok) store.appendAudit("delete-saved-apk", f.name, "ok", "Deleted saved APK ${f.name}", "ERR_NONE")
        ok
    }

    private fun inspectApkMetadata(file: File): Pair<String, String> {
        if (!file.name.endsWith(".apk", ignoreCase = true)) {
            return file.nameWithoutExtension to ""
        }
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(file.absolutePath, 0)
            }
            (info?.packageName ?: file.nameWithoutExtension) to (info?.versionName.orEmpty())
        }.getOrDefault(file.nameWithoutExtension to "")
    }

    /**
     * Portable plain JSON Settings Export containing engine config, per-label configs,
     * favorites, blacklist, schedules, and optional host UI preference map.
     */
    suspend fun exportPortableSettingsJson(hostPrefsJson: JSONObject = JSONObject()): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val bundle = JSONObject().apply {
                    put("format", "revbackup-settings-v2")
                    put("exported_at", store.nowIso())
                    if (store.configFile.exists()) {
                        put("engine_config", JSONObject(store.configFile.readText()))
                    }
                    if (store.schedulesFile.exists()) {
                        put("schedules", JSONArray(store.schedulesFile.readText()))
                    }
                    put("device_creds", store.exportCredentialsBundleSync(includeCustomSecrets = false))
                    put("host_prefs", hostPrefsJson)
                }
                val outFile = File(store.configExportsDir, "revbackup-settings-${store.stampNow}.json")
                RevPosixFs.writeTextAtomic(outFile, bundle.toString(2))
                store.appendAudit("settings-export", outFile.name, "ok", "Exported portable settings JSON", "ERR_NONE")
                outFile
            }.onFailure { if (it is CancellationException) throw it }
        }

    /**
     * Imports a portable JSON Settings bundle (from a [File] or [Uri]) and returns the restored `host_prefs` JSONObject.
     */
    suspend fun importPortableSettingsJson(rawJsonText: String): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val root = JSONObject(rawJsonText)
                val fmt = root.optString("format", "")
                if (!fmt.startsWith("revbackup-settings")) {
                    error("ERR_BAD_FORMAT: Not a valid RevBackup settings JSON bundle")
                }
                root.optJSONObject("engine_config")?.let { engObj ->
                    RevPosixFs.writeTextAtomic(store.configFile, engObj.toString(2))
                }
                root.optJSONArray("schedules")?.let { schedArr ->
                    RevPosixFs.writeTextAtomic(store.schedulesFile, schedArr.toString(2))
                }
                store.importCredentialsBundleSync(root.optJSONObject("device_creds"))
                store.appendAudit("settings-import", "vault", "ok", "Imported portable settings JSON", "ERR_NONE")
                root.optJSONObject("host_prefs") ?: JSONObject()
            }.onFailure { if (it is CancellationException) throw it }
        }

    /**
     * Reads backed-up SMS/MMS conversations from a local phone_data backup directory
     * (supporting both unencrypted `.zip` and `.zip.rvb2` encrypted with active or historical passwords).
     */
    suspend fun loadOfflineMessagesFromBackup(
        backupRef: String,
        passphrase: String = ""
    ): Result<Pair<List<OfflineConversationSummary>, Map<String, List<OfflineChatMessage>>>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(backupRef)
                if (!dir.exists() || !dir.isDirectory) error("ERR_NOT_FOUND: Backup directory missing")

                val allMessages = mutableListOf<OfflineChatMessage>()
                val byThread = linkedMapOf<String, MutableList<OfflineChatMessage>>()

                fun ingestSmsJsonArray(arr: JSONArray, fallbackThread: String = "") {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val addr = o.optString("address", "Unknown").ifBlank { "Unknown" }
                        val body = o.optString("body", "")
                        val date = o.optLong("date", 0L)
                        val type = o.optInt("type", 1)
                        val tid = o.optLong("thread_id", 0L).let {
                            when {
                                it > 0L -> it.toString()
                                fallbackThread.isNotBlank() -> fallbackThread
                                else -> addr
                            }
                        }
                        val msg = OfflineChatMessage(
                            address = addr,
                            body = body,
                            dateMs = date,
                            isSent = type == 2 || type == 4 || type == 5,
                            typeCode = type,
                            subject = o.optString("subject", ""),
                            rawJson = o.toString(2)
                        )
                        allMessages.add(msg)
                        byThread.getOrPut(tid) { mutableListOf() }.add(msg)
                    }
                }

                // 1) Check loose unpacked files if present
                val looseSms = File(dir, "sms.json")
                if (looseSms.exists()) {
                    runCatching { ingestSmsJsonArray(JSONArray(looseSms.readText())) }
                }

                // 2) Check special.zip / special.zip.rvb2 / messages.zip / messages.zip.rvb2
                val candidates = listOf(
                    File(dir, "special.zip.rvb2"),
                    File(dir, "special.zip"),
                    File(dir, "messages.zip.rvb2"),
                    File(dir, "messages.zip")
                ).firstOrNull { it.exists() }

                if (candidates != null && allMessages.isEmpty()) {
                    val isEnc = RevVaultCrypto.isEncryptedContainer(candidates)
                    val stream = if (isEnc) {
                        val cands = store.resolveCandidatePasswords("", passphrase)
                        val primary = cands.firstOrNull().orEmpty()
                        val olds = cands.drop(1)
                        RevPasswordKeyring.openDecryptingStreamWithFallback(candidates, primary, olds).stream
                    } else {
                        BufferedInputStream(FileInputStream(candidates), 128 * 1024)
                    }
                    stream.use { decOrRaw ->
                        val nonClosing = object : java.io.FilterInputStream(decOrRaw) {
                            override fun close() { /* Keep outer stream open so final AEAD GCM tag is verified */ }
                        }
                        ZipInputStream(nonClosing).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                val name = entry.name
                                if (!entry.isDirectory) {
                                    if (name.endsWith("sms.json", ignoreCase = true) || name.endsWith("messages.json", ignoreCase = true)) {
                                        val text = zis.readBytes().toString(Charsets.UTF_8)
                                        runCatching {
                                            if (text.trimStart().startsWith("[")) {
                                                ingestSmsJsonArray(JSONArray(text))
                                            } else {
                                                val obj = JSONObject(text)
                                                obj.optJSONArray("sms")?.let { ingestSmsJsonArray(it) }
                                                obj.optJSONArray("smsItemList")?.let { ingestSmsJsonArray(it, obj.optString("id")) }
                                            }
                                        }
                                    } else if (name.contains("messages_backup/conversations/") && name.endsWith(".json", true)) {
                                        val text = zis.readBytes().toString(Charsets.UTF_8)
                                        runCatching {
                                            val obj = JSONObject(text)
                                            val tid = obj.optString("id", name.substringAfterLast('/').removeSuffix(".json"))
                                            obj.optJSONArray("smsItemList")?.let { ingestSmsJsonArray(it, tid) }
                                        }
                                    }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                        if (isEnc) {
                            val drainBuf = ByteArray(16 * 1024)
                            while (decOrRaw.read(drainBuf) >= 0) { /* verify final AEAD GCM tag */ }
                        }
                    }
                }

                val normalizedMap = byThread.mapValues { (_, list) ->
                    list.distinctBy { "${it.dateMs}|${it.address}|${it.body}" }.sortedBy { it.dateMs }
                }
                val summaries = normalizedMap.entries.mapNotNull { (tid, msgs) ->
                    val latest = msgs.lastOrNull() ?: return@mapNotNull null
                    OfflineConversationSummary(
                        threadId = tid,
                        address = latest.address,
                        displayName = latest.address,
                        snippet = latest.body.take(120),
                        messageCount = msgs.size,
                        lastDateMs = latest.dateMs
                    )
                }.sortedByDescending { it.lastDateMs }

                summaries to normalizedMap
            }.onFailure { if (it is CancellationException) throw it }
        }

    /**
     * Scans `<Vault>/apps/` (and legacy `<Vault>/backups/`) for local app backup folders,
     * diagnosing missing manifests, encrypted metadata that cannot be unlocked with active/old keys,
     * empty directories, or incomplete archives.
     */
    suspend fun scanLocalAppBackupsDiagnostic(): String = withContext(Dispatchers.IO) {
        val roots = buildList {
            add(File(store.backupsRoot, "apps"))
            val legacy = File(store.backupsRoot, "backups")
            if (legacy.exists()) add(legacy)
        }
        var pkgFolders = 0
        var snapshotFolders = 0
        var validBackups = 0
        var lockedBackups = 0
        var emptyDirs = 0
        var missingManifestDirs = 0
        var badManifestDirs = 0
        val issues = mutableListOf<String>()
        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { pkgDir ->
                pkgFolders++
                val snapshots = pkgDir.listFiles()?.filter { it.isDirectory }.orEmpty()
                if (snapshots.isEmpty()) {
                    emptyDirs++
                    issues.add("EMPTY_PKG_DIR: ${pkgDir.name} (contains 0 snapshot folders)")
                } else {
                    snapshots.sortedBy { it.name }.forEach { snapDir ->
                        snapshotFolders++
                        val files = snapDir.listFiles().orEmpty()
                        if (files.isEmpty()) {
                            emptyDirs++
                            issues.add("EMPTY_SNAPSHOT: ${pkgDir.name}/${snapDir.name}")
                            return@forEach
                        }
                        val mf = File(snapDir, "manifest.json")
                        if (!mf.exists()) {
                            missingManifestDirs++
                            issues.add("MISSING_MANIFEST: ${pkgDir.name}/${snapDir.name} (${files.size} files)")
                            return@forEach
                        }
                        runCatching {
                            val raw = JSONObject(mf.readText())
                            val candidatePasses = store.resolveCandidatePasswords(pkgDir.name, "")
                            val primary = candidatePasses.firstOrNull().orEmpty()
                            val olds = candidatePasses.drop(1)
                            RevPasswordKeyring.unsealManifestWithFallback(snapDir, raw, primary, olds, strict = false)
                            validBackups++
                        }.onFailure { err ->
                            val msg = err.message.orEmpty()
                            if (msg.contains("password", ignoreCase = true) || msg.contains("AEAD", ignoreCase = true) || msg.contains("decrypt", ignoreCase = true)) {
                                lockedBackups++
                                issues.add("WRONG_PASSWORD: ${pkgDir.name}/${snapDir.name} (Add old encryption password in Encryption settings)")
                            } else {
                                badManifestDirs++
                                issues.add("CORRUPT_MANIFEST: ${pkgDir.name}/${snapDir.name} (${msg.take(90)})")
                            }
                        }
                    }
                }
            }
        }
        buildString {
            appendLine("=== RevBackup Local App Backups Scan ===")
            appendLine("Storage root: ${store.backupsRoot.absolutePath}")
            appendLine("Generated: ${store.nowIso()}")
            appendLine("Package folders: $pkgFolders | Snapshot folders: $snapshotFolders")
            appendLine("Valid backups: $validBackups | Password-locked: $lockedBackups | Missing manifest: $missingManifestDirs | Corrupt: $badManifestDirs | Empty dirs: $emptyDirs")
            appendLine("========================================")
            if (issues.isEmpty()) {
                appendLine("All scanned local app backup folders look healthy.")
            } else {
                issues.take(120).forEach { appendLine("• $it") }
                if (issues.size > 120) appendLine("...and ${issues.size - 120} more issue(s)")
            }
        }
    }
}
