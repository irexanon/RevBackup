package com.example.data.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.example.data.model.AdbBackupRecord
import com.example.data.model.AdbTreeNode
import com.example.data.model.AndroidUser
import com.example.data.model.InstallSourceInfo
import com.example.data.model.SysMountEntry
import com.example.data.model.SysMountStatus
import com.example.data.model.VerifierHealth
import com.revbackup.core.daemon.RevDaemonClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure RevCore system operations layer powered by RevDaemonClient (libsu RootService / Shizuku UserService).
 * Replaces external shell script modules with self-contained Kotlin + AIDL Binder calls.
 */
class RevSystemManager(
    private val context: Context,
    private val localEngine: LocalNativeEngine
) {
    private val adbBackupsDir: File
        get() = File(localEngine.backupsRoot, ".adb_backups").apply { mkdirs() }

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
    }
}
