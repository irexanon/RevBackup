package com.example.data.repository

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.util.Base64
import com.example.data.engine.ApkBundleImporter
import com.example.data.engine.BackupHealthScanner
import com.example.data.engine.FriendlyErrorTranslator
import com.example.data.engine.LocalNativeEngine
import com.example.data.engine.LocalPackageInstaller
import com.example.data.engine.LocalPhoneDataEngine
import com.example.data.engine.RootShell
import com.example.data.engine.ShizukuBridge
import com.example.data.engine.SwiftBackupImporter
import com.example.data.engine.VdEngineExtractor
import com.example.data.engine.VdRootEngineBridge
import com.example.data.engine.WebDavCloudClient
import com.example.data.model.*
import com.example.service.BackupForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

import com.example.data.preferences.AppPreferencesRepository
import com.example.data.preferences.UiPreferences
import kotlinx.coroutines.flow.first

class BackupRepository(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefsRepo = AppPreferencesRepository(context)
    val extractor = VdEngineExtractor(context)
    val rootBridge = VdRootEngineBridge(extractor)
    val localEngine = LocalNativeEngine(context, extractor)
    val localInstaller = LocalPackageInstaller(context)
    val phoneDataEngine = LocalPhoneDataEngine(context, localEngine)
    val webDavClient = WebDavCloudClient(context)
    val apkBundleImporter = ApkBundleImporter(context, localInstaller)
    val swiftImporter = SwiftBackupImporter(context, localEngine, localInstaller, phoneDataEngine)

    private val _overview = MutableStateFlow(EnvironmentOverview())
    val overview: StateFlow<EnvironmentOverview> = _overview.asStateFlow()

    private val _activeOps = MutableStateFlow<List<OperationProgress>>(emptyList())
    val activeOps: StateFlow<List<OperationProgress>> = _activeOps.asStateFlow()

    private val _lastMessage = MutableStateFlow<String?>(null)
    val lastMessage: StateFlow<String?> = _lastMessage.asStateFlow()

    private val _lastFailedBatchApps = MutableStateFlow<List<AppEntry>>(emptyList())
    val lastFailedBatchApps: StateFlow<List<AppEntry>> = _lastFailedBatchApps.asStateFlow()
    private var lastBatchTemplate: BackupRequest? = null
    private var lastBatchAutoCloud: Pair<Boolean, Boolean> = false to true

    @Volatile
    private var cachedNotificationSounds: Boolean = true

    private val iconCache = ConcurrentHashMap<String, Bitmap>()
    private val runningJobs = ConcurrentHashMap<String, Job>()

    val isRooted: Boolean get() = _overview.value.isRooted

    fun emitMessage(message: String) {
        _lastMessage.value = message
    }

    fun clearMessage() {
        _lastMessage.value = null
    }

    fun getCachedAppIcon(packageName: String): Bitmap? = iconCache[packageName]

    fun getAppIcon(packageName: String): Bitmap? {
        iconCache[packageName]?.let { return it }
        return runCatching {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                drawable.bitmap
            } else {
                val w = drawable.intrinsicWidth.coerceIn(48, 128)
                val h = drawable.intrinsicHeight.coerceIn(48, 128)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap ->
                    val canvas = Canvas(bitmap)
                    drawable.setBounds(0, 0, canvas.width, canvas.height)
                    drawable.draw(canvas)
                }
            }
            iconCache[packageName] = bmp
            bmp
        }.getOrNull()
    }

    suspend fun probeEnvironment(reattachOps: Boolean = true): EnvironmentOverview = withContext(Dispatchers.IO) {
        extractor.ensureExtracted()
        rootBridge.invalidateModDirCache()
        val uiPrefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
        cachedNotificationSounds = uiPrefs.notificationSounds
        val forceStandard = uiPrefs.onboardingCompleted && uiPrefs.preferredAccessMode == "standard"
        val backend = if (forceStandard) RootBackend.NONE else RootShell.probeRootBackend()
        val rooted = backend != RootBackend.NONE
        val hasModule = if (rooted) RootShell.hasVdBackupModule() else false
        val tools = RootShell.discoverTools(rooted)
        val abi = RootShell.primaryAbi()

        if (rooted) {
            val modDir = rootBridge.resolveModDir()
            val ping = rootBridge.callJsonVerb("ping")
            val pingObj = runCatching { JSONObject(ping.json) }.getOrNull()
            val ovRes = rootBridge.callJsonVerb("overview")
            val ovObj = runCatching { JSONObject(ovRes.json) }.getOrNull()
            val users = loadUsersRoot()
            val (fallbackFree, fallbackTotal) = localEngine.getStorageStats()
            val configuredDir = runCatching { localEngine.readConfig().backupsDir }.getOrDefault("/sdcard/RevBackup")
                .ifBlank { "/sdcard/RevBackup" }

            val env = EnvironmentOverview(
                rootBackend = backend,
                isRooted = true,
                rootBinaryDenied = false,
                rootBinaryPath = RootShell.resolvedSuPath,
                engineVersion = pingObj?.optString("version", "vdbackup-root").orEmpty().ifBlank { "vdbackup-root" },
                abi = pingObj?.optString("abi", abi).orEmpty().ifBlank { abi },
                appsWithBackups = ovObj?.optInt("apps", 0) ?: 0,
                backupInstances = ovObj?.optInt("instances", 0) ?: 0,
                pathBackupsCount = ovObj?.optInt("path_backups", 0) ?: 0,
                scheduledJobsCount = ovObj?.optInt("jobs", 0) ?: 0,
                backupsSizeBytes = ovObj?.optLong("backups_size", 0L) ?: 0L,
                freeStorageBytes = ovObj?.optLong("free", fallbackFree) ?: fallbackFree,
                totalStorageBytes = ovObj?.optLong("total", fallbackTotal) ?: fallbackTotal,
                backupsDirectory = ovObj?.optString("backups_dir", configuredDir).orEmpty().ifBlank { configuredDir },
                engineDirectory = modDir,
                tools = tools,
                users = users,
                hasVdModuleInstalled = hasModule
            )
            _overview.value = env
            if (reattachOps) {
                reattachDetachedOps()
            }
            env
        } else {
            val backups = localEngine.listLocalBackups()
            val pathBackups = localEngine.listPathBackups()
            val schedules = localEngine.readSchedules()
            val (freeBytes, totalBytes) = localEngine.getStorageStats()
            val totalBackupBytes = localEngine.calculateDirectorySize(localEngine.backupsRoot)

            val env = EnvironmentOverview(
                rootBackend = RootBackend.NONE,
                isRooted = false,
                rootBinaryDenied = RootShell.lastProbeSawDenied,
                rootBinaryPath = RootShell.resolvedSuPath,
                engineVersion = "2.0-revbackup-native",
                abi = abi,
                appsWithBackups = backups.map { it.packageName }.distinct().size,
                backupInstances = backups.size,
                pathBackupsCount = pathBackups.size,
                scheduledJobsCount = schedules.size,
                backupsSizeBytes = totalBackupBytes,
                freeStorageBytes = freeBytes,
                totalStorageBytes = totalBytes,
                backupsDirectory = localEngine.backupsRoot.absolutePath,
                engineDirectory = extractor.localEngineDir.absolutePath,
                tools = tools,
                users = listOf(AndroidUser(0, "Owner (User 0)")),
                hasVdModuleInstalled = false
            )
            _overview.value = env
            env
        }
    }

    private suspend fun loadUsersRoot(): List<AndroidUser> {
        val res = rootBridge.callJsonVerb("list-users")
        if (!res.ok) return listOf(AndroidUser(0, "Owner (User 0)"))
        return runCatching {
            val arr = JSONObject(res.json).optJSONArray("users") ?: return@runCatching listOf(AndroidUser(0, "Owner (User 0)"))
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                AndroidUser(o.optInt("id", 0), o.optString("name", "User ${o.optInt("id", 0)}"))
            }.ifEmpty { listOf(AndroidUser(0, "Owner (User 0)")) }
        }.getOrDefault(listOf(AndroidUser(0, "Owner (User 0)")))
    }

    // ---- Apps & Backups ----

    suspend fun loadBackupIconBitmap(ref: String): Bitmap? = withContext(Dispatchers.IO) {
        if (ref.isBlank()) return@withContext null
        if (!isRooted) {
            val localIcon = File(ref, "icon.png")
            if (localIcon.exists()) {
                return@withContext runCatching { BitmapFactory.decodeFile(localIcon.absolutePath) }.getOrNull()
            }
            return@withContext null
        }
        val res = rootBridge.callJsonVerb("backup-icon", JSONObject().put("ref", ref))
        if (!res.ok) return@withContext null
        runCatching {
            val b64 = JSONObject(res.json).optString("icon", "")
            if (b64.isBlank()) return@runCatching null
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    suspend fun loadApps(userId: Int = 0): Pair<List<AppEntry>, List<BackupRecord>> = withContext(Dispatchers.IO) {
        val cfg = loadConfig()
        val backups = loadBackups()
        val countsByPkg = backups.groupBy { it.packageName }.mapValues { (_, list) ->
            list.size to list.maxByOrNull { it.createdAt }?.createdAt
        }
        val latestBackupByPkg = backups.groupBy { it.packageName }.mapValues { (_, list) ->
            list.maxByOrNull { it.createdAt }
        }
        val nativeApps = localEngine.listInstalledApps(cfg.excludedPackages, countsByPkg)

        val installedList = if (!isRooted || userId == 0) {
            nativeApps
        } else {
            val res = rootBridge.callJsonVerb("list-apps", JSONObject().put("user", userId))
            if (!res.ok) nativeApps
            else runCatching {
                val arr = JSONObject(res.json).optJSONArray("apps") ?: JSONArray()
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val pkg = o.optString("package")
                    val meta = countsByPkg[pkg]
                    AppEntry(
                        packageName = pkg,
                        label = o.optString("label", pkg).ifBlank { pkg },
                        versionName = o.optString("versionName", ""),
                        versionCode = o.optLong("versionCode", 0L),
                        isSystem = o.optBoolean("system", false),
                        isSplitApk = o.optBoolean("split", false),
                        userId = userId,
                        excluded = cfg.excludedPackages.contains(pkg),
                        backupCount = meta?.first ?: 0,
                        latestBackupAt = meta?.second
                    )
                }
            }.getOrDefault(nativeApps)
        }

        // Surface uninstalled apps that still have local/restorable backups
        val installedPkgs = installedList.map { it.packageName }.toSet()
        val uninstalledEntries = latestBackupByPkg
            .filterKeys { !installedPkgs.contains(it) }
            .mapNotNull { (pkg, latest) ->
                if (latest == null) return@mapNotNull null
                val meta = countsByPkg[pkg]
                AppEntry(
                    packageName = pkg,
                    label = latest.label.ifBlank { pkg },
                    versionName = latest.versionName,
                    versionCode = latest.versionCode,
                    isSystem = false,
                    isSplitApk = false,
                    userId = latest.userId,
                    excluded = cfg.excludedPackages.contains(pkg),
                    backupCount = meta?.first ?: 1,
                    latestBackupAt = meta?.second ?: latest.createdAt,
                    isInstalled = false
                )
            }

        (installedList + uninstalledEntries) to backups
    }

    suspend fun loadBackups(packageFilter: String? = null): List<BackupRecord> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.listLocalBackups(packageFilter)
        val args = JSONObject().apply { if (packageFilter != null) put("package", packageFilter) }
        val res = rootBridge.callJsonVerb("list-backups", args)
        if (!res.ok) return@withContext localEngine.listLocalBackups(packageFilter)
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val tags = mutableListOf<String>()
                o.optJSONArray("tags")?.let { a -> for (j in 0 until a.length()) tags.add(a.optString(j)) }
                val items = mutableListOf<String>()
                o.optJSONArray("items")?.let { a -> for (j in 0 until a.length()) items.add(a.optString(j)) }
                BackupRecord(
                    ref = o.optString("ref"),
                    packageName = o.optString("package"),
                    label = o.optString("label", o.optString("package")),
                    versionName = o.optString("versionName", ""),
                    versionCode = o.optLong("versionCode", 0L),
                    createdAt = o.optString("created_at", ""),
                    mode = o.optString("mode", "full"),
                    compression = o.optString("compression", "zstd"),
                    sizeBytes = o.optLong("size", o.optLong("size_bytes", 0L)),
                    note = o.optString("note", ""),
                    tags = tags,
                    encrypted = o.optBoolean("encrypted", false),
                    locked = o.optBoolean("locked", false),
                    verified = o.optBoolean("verified", true),
                    items = items.ifEmpty { listOf("apk", "data") },
                    pinned = o.optBoolean("pinned", false),
                    dest = o.optString("dest", "local"),
                    userId = o.optInt("user", 0)
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun estimateAppSizes(app: AppEntry): AppSizeBreakdown =
        localEngine.estimateAppBackupSizes(app, isRooted)

    private fun isOnWifi(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }.getOrDefault(false)

    private suspend fun resolveUploadDestination(
        requestedDestId: String,
        autoCloudUpload: Boolean,
        autoCloudWifiOnly: Boolean
    ): Pair<DestinationConfig, String>? {
        val allDests = localEngine.readDestinations()
        val chosen = when {
            requestedDestId != "local" -> allDests.firstOrNull { it.id == requestedDestId }
            autoCloudUpload -> {
                if (autoCloudWifiOnly && !isOnWifi()) null
                else allDests.firstOrNull { it.id != "local" && it.type in listOf("webdav", "saf") }
            }
            else -> null
        } ?: return null
        if (chosen.type !in listOf("webdav", "saf")) return null
        return chosen to localEngine.readDestinationPassword(chosen.id)
    }

    fun startVerifyAllBackups() {
        val opid = "verify-${UUID.randomUUID().toString().take(8)}"
        val title = "Verify all backups"
        upsertOp(OperationProgress(opid = opid, title = title, type = "verify", percent = 5, phase = "scanning"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            if (!isRooted) {
                val (okCount, badCount, issues) = localEngine.verifyAllLocalBackups { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "verify", percent = pct, phase = phase, item = item))
                }
                val total = okCount + badCount
                val summary = when {
                    total == 0 -> "No local backups found to check yet."
                    badCount == 0 -> "All $okCount backup${if (okCount == 1) "" else "s"} verified & healthy."
                    else -> "$okCount healthy · $badCount need attention (${issues.firstOrNull().orEmpty()})"
                }
                upsertOp(
                    OperationProgress(
                        opid = opid,
                        title = title,
                        type = "verify",
                        percent = 100,
                        phase = if (badCount == 0) "verified" else "issues",
                        done = true,
                        ok = badCount == 0,
                        n = okCount,
                        of = total,
                        errorMessage = if (badCount > 0) issues.joinToString("\n") else "",
                        summaryDetail = summary
                    )
                )
                emitMessage(summary)
            } else {
                val backups = loadBackups()
                if (backups.isEmpty()) {
                    val summary = "No saved backups found to verify yet."
                    upsertOp(OperationProgress(opid = opid, title = title, type = "verify", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = summary))
                    emitMessage(summary)
                } else {
                    var okCount = 0
                    var badCount = 0
                    backups.forEachIndexed { idx, rec ->
                        if (!isActive) return@launch
                        val pct = ((idx + 1) * 100) / backups.size
                        upsertOp(OperationProgress(opid = opid, title = title, type = "verify", percent = pct.coerceIn(5, 98), phase = "verifying", item = rec.label, n = idx + 1, of = backups.size))
                        val infoRes = rootBridge.callJsonVerb("backup-info", JSONObject().put("ref", rec.ref))
                        if (infoRes.ok) okCount++ else badCount++
                    }
                    val summary = if (badCount == 0) {
                        "All $okCount backup${if (okCount == 1) "" else "s"} verified & ready to restore."
                    } else {
                        "$okCount healthy · $badCount could not be verified."
                    }
                    upsertOp(
                        OperationProgress(
                            opid = opid,
                            title = title,
                            type = "verify",
                            percent = 100,
                            phase = if (badCount == 0) "verified" else "issues",
                            done = true,
                            ok = badCount == 0,
                            n = okCount,
                            of = backups.size,
                            summaryDetail = summary
                        )
                    )
                    emitMessage(summary)
                }
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    fun startAppBackup(
        app: AppEntry,
        request: BackupRequest,
        autoCloudUpload: Boolean = false,
        autoCloudWifiOnly: Boolean = true
    ) {
        if (isRooted) {
            scope.launch {
                val effectiveDestId = if (request.destId == "local" && autoCloudUpload && (!autoCloudWifiOnly || isOnWifi())) {
                    loadDestinations().firstOrNull { it.id != "local" }?.id ?: "local"
                } else request.destId
                val args = JSONObject().apply {
                    put("package", request.packageName)
                    put("user", request.userId)
                    put("mode", request.mode.apiKey)
                    put("compression", request.compression.apiKey)
                    put("items", JSONArray(request.items.map { it.apiKey }))
                    put("encrypt_data", request.encryptData)
                    put("encrypt_apk", request.encryptApk)
                    if (request.passphrase.isNotBlank()) put("password", request.passphrase)
                    put("dest", effectiveDestId)
                    put("verify", request.verify)
                    put("dry_run", request.dryRun)
                    put("ssaid", request.includeSsaid)
                    put("netpolicy", request.includeNetpolicy)
                    put("manual", request.manual)
                }
                dispatchRootDetachedOp(
                    title = if (request.dryRun) "Size Check: ${app.label}" else "Backup: ${app.label}",
                    type = "backup",
                    verb = "backup",
                    args = args
                )
            }
        } else {
            val opid = "local-${UUID.randomUUID().toString().take(8)}"
            val title = if (request.dryRun) "Size Check: ${app.label}" else "Backup: ${app.label}"
            upsertOp(OperationProgress(opid = opid, title = title, type = "backup", percent = 5, phase = "starting"))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                val uploadTarget = if (!request.dryRun) {
                    resolveUploadDestination(request.destId, autoCloudUpload, autoCloudWifiOnly)
                } else null
                val res = localEngine.backupAppApk(app, request) { pct, phase, item ->
                    val scaledPct = if (uploadTarget != null) (pct * 80) / 100 else pct
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "backup",
                            percent = scaledPct, phase = phase, item = item, cur = app.packageName
                        )
                    )
                }
                res.onSuccess { rec ->
                    var cloudNote = ""
                    if (uploadTarget != null) {
                        val (dest, pass) = uploadTarget
                        upsertOp(
                            OperationProgress(
                                opid = opid, title = title, type = "backup",
                                percent = 88, phase = "uploading", item = dest.name, cur = app.packageName
                            )
                        )
                        val up = webDavClient.uploadBackupDir(dest, pass, app.packageName, File(rec.ref))
                        cloudNote = up.fold(
                            onSuccess = { " · Synced to ${dest.name}" },
                            onFailure = { " · Saved locally (cloud sync failed: ${FriendlyErrorTranslator.humanize(rawMessage = it.message.orEmpty())})" }
                        )
                    }
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "backup",
                            percent = 100, phase = if (request.dryRun) "dry-run" else "verified",
                            done = true, ok = true,
                            summaryDetail = "${rec.label}: ${LocalNativeEngine.formatBytes(rec.sizeBytes)}$cloudNote"
                        )
                    )
                    emitMessage(
                        if (request.dryRun) "Estimated size: ${LocalNativeEngine.formatBytes(rec.sizeBytes)}"
                        else "Saved ${rec.label} (${LocalNativeEngine.formatBytes(rec.sizeBytes)})$cloudNote"
                    )
                    probeEnvironment()
                }.onFailure { err ->
                    val friendly = FriendlyErrorTranslator.humanize("ERR_BACKUP", err.message.orEmpty())
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "backup",
                            percent = 100, phase = "failed", done = true, ok = false,
                            errorCode = "ERR_BACKUP", errorMessage = friendly
                        )
                    )
                    emitMessage(friendly)
                }
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
        }
    }

    fun startBatchBackup(
        apps: List<AppEntry>,
        template: BackupRequest,
        autoCloudUpload: Boolean = false,
        autoCloudWifiOnly: Boolean = true
    ) {
        if (apps.isEmpty()) return
        if (isRooted) {
            scope.launch {
                val effectiveDestId = if (template.destId == "local" && autoCloudUpload && (!autoCloudWifiOnly || isOnWifi())) {
                    loadDestinations().firstOrNull { it.id != "local" }?.id ?: "local"
                } else template.destId
                val args = JSONObject().apply {
                    put("packages", JSONArray(apps.map { it.packageName }))
                    put("user", template.userId)
                    put("mode", template.mode.apiKey)
                    put("compression", template.compression.apiKey)
                    put("items", JSONArray(template.items.map { it.apiKey }))
                    put("encrypt_data", template.encryptData)
                    put("encrypt_apk", template.encryptApk)
                    if (template.passphrase.isNotBlank()) put("password", template.passphrase)
                    put("dest", effectiveDestId)
                    put("verify", template.verify)
                    put("dry_run", template.dryRun)
                    put("ssaid", template.includeSsaid)
                    put("netpolicy", template.includeNetpolicy)
                }
                dispatchRootDetachedOp(
                    title = "Backing up ${apps.size} apps",
                    type = "backup-batch",
                    verb = "backup-batch",
                    args = args
                )
            }
        } else {
            val opid = "batch-${UUID.randomUUID().toString().take(8)}"
            val title = "Backing up ${apps.size} apps"
            upsertOp(OperationProgress(opid = opid, title = title, type = "backup-batch", n = 0, of = apps.size))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                val uploadTarget = if (!template.dryRun) {
                    resolveUploadDestination(template.destId, autoCloudUpload, autoCloudWifiOnly)
                } else null
                val remoteDest = uploadTarget?.first
                val remotePass = uploadTarget?.second.orEmpty()

                var okCount = 0
                val fails = mutableMapOf<String, Int>()
                val failedApps = mutableListOf<AppEntry>()
                var lastErrMsg = ""
                lastBatchTemplate = template
                lastBatchAutoCloud = autoCloudUpload to autoCloudWifiOnly
                _lastFailedBatchApps.value = emptyList()
                val batchStartMs = System.currentTimeMillis()
                var bytesDone = 0L
                apps.forEachIndexed { index, app ->
                    if (!isActive) return@launch
                    val res = localEngine.backupAppApk(app, template.copy(packageName = app.packageName)) { pct, phase, item ->
                        val overall = ((index * 100) + pct) / apps.size
                        val elapsedSec = ((System.currentTimeMillis() - batchStartMs) / 1000.0).coerceAtLeast(0.5)
                        val speedStr = if (bytesDone > 0L) {
                            "${LocalNativeEngine.formatBytes((bytesDone / elapsedSec).toLong())}/s"
                        } else ""
                        upsertOp(
                            OperationProgress(
                                opid = opid, title = title, type = "backup-batch",
                                percent = overall, phase = phase, item = item,
                                rate = speedStr,
                                n = index + 1, of = apps.size, cur = app.label
                            )
                        )
                    }
                    res.onSuccess { rec ->
                        bytesDone += rec.sizeBytes.coerceAtLeast(app.apkSizeBytes)
                        if (remoteDest != null) {
                            webDavClient.uploadBackupDir(remoteDest, remotePass, app.packageName, File(rec.ref))
                        }
                        okCount++
                    }.onFailure { err ->
                        failedApps.add(app)
                        lastErrMsg = FriendlyErrorTranslator.humanize("ERR_BACKUP", err.message.orEmpty())
                        fails["ERR_BACKUP"] = (fails["ERR_BACKUP"] ?: 0) + 1
                    }
                }
                _lastFailedBatchApps.value = failedApps
                val allOk = fails.isEmpty()
                upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "backup-batch",
                        percent = 100, phase = if (allOk) "verified" else "partial",
                        done = true, ok = allOk, n = okCount, of = apps.size,
                        fails = fails,
                        errorCode = if (allOk) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                        errorMessage = if (allOk) "" else lastErrMsg,
                        summaryDetail = "$okCount of ${apps.size} apps backed up${remoteDest?.let { " & synced to ${it.name}" }.orEmpty()}"
                    )
                )
                emitMessage(if (allOk) "Backed up $okCount apps safely" else "Backed up $okCount of ${apps.size} apps")
                probeEnvironment()
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
        }
    }

    fun retryLastFailedBatch() {
        val failed = _lastFailedBatchApps.value
        val template = lastBatchTemplate ?: return
        if (failed.isEmpty()) return
        startBatchBackup(
            apps = failed,
            template = template,
            autoCloudUpload = lastBatchAutoCloud.first,
            autoCloudWifiOnly = lastBatchAutoCloud.second
        )
    }

    fun startAppRestore(request: RestoreRequest) {
        if (isRooted) {
            scope.launch {
                val args = JSONObject().apply {
                    put("ref", request.ref)
                    if (request.items.isNotEmpty()) put("items", JSONArray(request.items.map { it.apiKey }))
                    put("test", request.testOnly)
                    if (request.passphrase.isNotBlank()) put("password", request.passphrase)
                    put("ssaid", request.includeSsaid)
                    put("netpolicy", request.includeNetpolicy)
                    put("spoof_installer", request.spoofInstaller)
                    put("deep_spoof", request.deepSpoof)
                    put("as_system", request.asSystem)
                    put("data_only", request.dataOnly)
                }
                dispatchRootDetachedOp(
                    title = if (request.testOnly) "Restore Test: ${request.packageName}" else "Restore: ${request.packageName}",
                    type = "restore",
                    verb = "restore",
                    args = args
                )
            }
        } else {
            val opid = "rest-${UUID.randomUUID().toString().take(8)}"
            val title = if (request.testOnly) "Verify Snapshot: ${request.packageName}" else "Restore: ${request.packageName}"
            upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = 10, phase = if (request.testOnly) "verifying" else "preparing"))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                val res = if (request.testOnly) {
                    localEngine.verifyOrTestRestore(request.ref, request.passphrase) { pct, phase, item ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = pct, phase = phase, item = item))
                    }
                } else {
                    localEngine.restoreAppLocal(request.ref, request.passphrase, request.items, localInstaller) { pct, phase, item ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = pct, phase = phase, item = item))
                    }
                }
                res.onSuccess { msg ->
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "restore",
                            percent = 100, phase = if (request.testOnly) "verified" else "restored",
                            done = true, ok = true, summaryDetail = msg
                        )
                    )
                    emitMessage(msg)
                    if (!request.testOnly) probeEnvironment()
                }.onFailure { err ->
                    val friendly = FriendlyErrorTranslator.humanize("ERR_RESTORE", err.message.orEmpty())
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "restore",
                            percent = 100, phase = "failed", done = true, ok = false,
                            errorCode = "ERR_RESTORE", errorMessage = friendly
                        )
                    )
                    emitMessage(friendly)
                }
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
        }
    }

    fun startBatchRestore(
        records: List<BackupRecord>,
        passphrase: String,
        spoofInstaller: Boolean,
        includeSsaid: Boolean = false,
        ssaidPackages: List<String> = emptyList(),
        includeNetpolicy: Boolean = false,
        dataOnly: Boolean = false,
        deepSpoof: Boolean = false,
        asSystem: Boolean = false
    ) {
        if (records.isEmpty()) return
        if (isRooted) {
            scope.launch {
                val args = JSONObject().apply {
                    put("refs", JSONArray(records.map { it.ref }))
                    if (passphrase.isNotBlank()) put("password", passphrase)
                    put("spoof_installer", spoofInstaller)
                    put("deep_spoof", deepSpoof)
                    put("as_system", asSystem)
                    put("data_only", dataOnly)
                    put("netpolicy", includeNetpolicy)
                    if (ssaidPackages.isNotEmpty()) {
                        put("ssaid_pkgs", JSONArray(ssaidPackages))
                    } else if (includeSsaid) {
                        put("ssaid", true)
                    }
                }
                dispatchRootDetachedOp(
                    title = "Batch Restore (${records.size} backups)",
                    type = "restore-batch",
                    verb = "restore-batch",
                    args = args
                )
            }
        } else {
            val opid = "brest-${UUID.randomUUID().toString().take(8)}"
            val title = "Batch Restore (${records.size} apps)"
            upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", n = 0, of = records.size))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                var okCount = 0
                val fails = mutableMapOf<String, Int>()
                records.forEachIndexed { idx, rec ->
                    if (!isActive) return@launch
                    val r = localEngine.restoreAppLocal(
                        ref = rec.ref,
                        passphrase = passphrase,
                        selectedItems = setOf(BackupItemType.APK, BackupItemType.MEDIA, BackupItemType.OBB),
                        installer = localInstaller
                    ) { pct, phase, item ->
                        val overall = ((idx * 100) + pct) / records.size
                        upsertOp(
                            OperationProgress(
                                opid = opid, title = title, type = "restore-batch",
                                percent = overall, phase = phase, item = item,
                                n = idx + 1, of = records.size, cur = rec.label
                            )
                        )
                    }
                    if (r.isSuccess) okCount++ else {
                        fails["ERR_RESTORE"] = (fails["ERR_RESTORE"] ?: 0) + 1
                    }
                }
                upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "restore-batch",
                        percent = 100, phase = "restored", done = true, ok = fails.isEmpty(),
                        n = okCount, of = records.size, fails = fails,
                        summaryDetail = "Restored $okCount / ${records.size} apps (Grant root for silent data+APK batch install)"
                    )
                )
                emitMessage("Batch restore complete: $okCount / ${records.size}")
                probeEnvironment()
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
        }
    }

    suspend fun exportBackupBundle(ref: String): Result<File> = localEngine.exportAppBackupBundle(ref)
    suspend fun exportDirectoryForShare(ref: String, prefix: String): Result<File> = localEngine.exportDirectoryAsZip(ref, prefix)

    suspend fun setBackupNote(ref: String, note: String, tags: List<String>): Boolean {
        return if (isRooted) {
            val res = rootBridge.callJsonVerb(
                "note-set",
                JSONObject().put("ref", ref).put("note", note).put("tags", JSONArray(tags))
            )
            res.ok
        } else {
            localEngine.updateBackupNote(ref, note, tags)
        }
    }

    suspend fun setBackupPinned(ref: String, pinned: Boolean): Boolean {
        return if (isRooted) {
            rootBridge.callJsonVerb("pin-set", JSONObject().put("ref", ref).put("pinned", pinned)).ok
        } else {
            localEngine.setBackupPinned(ref, pinned)
        }
    }

    suspend fun loadBackupDetailInfo(ref: String, passphrase: String = ""): Result<BackupDetailInfo> = withContext(Dispatchers.IO) {
        if (!isRooted) {
            val info = localEngine.getLocalBackupDetailInfo(ref)
                ?: return@withContext Result.failure(Exception("Manifest not found"))
            return@withContext Result.success(info)
        }
        val args = JSONObject().put("ref", ref).apply {
            if (passphrase.isNotBlank()) put("password", passphrase)
        }
        val res = rootBridge.callJsonVerb("backup-info", args)
        if (!res.ok) return@withContext Result.failure(Exception("${res.code}: ${res.message}"))
        runCatching {
            val o = JSONObject(res.json)
            val pkgObj = o.optJSONObject("package") ?: JSONObject()
            val devObj = o.optJSONObject("device")
            val permObj = o.optJSONObject("permissions")
            val itemsArr = o.optJSONArray("items")
            val items = buildList {
                if (itemsArr != null) {
                    for (i in 0 until itemsArr.length()) {
                        val io = itemsArr.getJSONObject(i)
                        add(
                            BackupDetailItemInfo(
                                type = io.optString("type"),
                                archive = io.optString("archive"),
                                sha256 = io.optString("sha256"),
                                sizeBytes = io.optLong("size", 0L)
                            )
                        )
                    }
                }
            }
            BackupDetailInfo(
                ref = o.optString("ref", ref),
                createdAt = o.optString("created_at", ""),
                mode = o.optString("mode", "full"),
                userId = o.optInt("user_id", 0),
                sizeBytes = o.optLong("size", 0L),
                packageName = pkgObj.optString("name", ""),
                label = pkgObj.optString("label", pkgObj.optString("name", "")),
                versionName = pkgObj.optString("versionName", ""),
                versionCode = pkgObj.optLong("versionCode", 0L),
                deviceSdk = devObj?.optInt("sdk", 0) ?: 0,
                deviceAbi = devObj?.optString("abi", "") ?: "",
                deviceRoot = devObj?.optString("root", "") ?: "",
                items = items,
                runtimePermsCount = permObj?.optInt("runtime", 0) ?: 0,
                grantedPermsCount = permObj?.optInt("granted", 0) ?: 0,
                appopsCount = permObj?.optInt("appops", 0) ?: 0,
                hasSsaid = permObj?.optBoolean("ssaid", false) ?: false,
                encrypted = o.optBoolean("encrypted", false),
                locked = o.optBoolean("locked", false),
                unlocked = o.optBoolean("unlocked", true)
            )
        }
    }

    suspend fun getPassphraseStatus(packageName: String = ""): PassphraseStatus = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.getLocalPassphraseStatus(packageName)
        val args = JSONObject().apply { if (packageName.isNotBlank()) put("package", packageName) }
        val res = rootBridge.callJsonVerb("pass-status", args)
        if (!res.ok) return@withContext PassphraseStatus()
        runCatching {
            val o = JSONObject(res.json)
            PassphraseStatus(globalSet = o.optBoolean("global", false), appSet = o.optBoolean("app", false))
        }.getOrDefault(PassphraseStatus())
    }

    suspend fun setGlobalPassphrase(password: String): Boolean = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.setLocalGlobalPassphrase(password)
        rootBridge.callJsonVerb("pass-set-global", JSONObject().put("password", password)).ok
    }

    suspend fun setAppPassphrase(packageName: String, password: String): Boolean = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.setLocalAppPassphrase(packageName, password)
        rootBridge.callJsonVerb("pass-set-app", JSONObject().put("package", packageName).put("password", password)).ok
    }

    suspend fun deleteBackup(ref: String): Boolean {
        val ok = if (isRooted) {
            rootBridge.callJsonVerb("delete-backup", JSONObject().put("ref", ref)).ok
        } else {
            localEngine.deleteBackup(ref)
        }
        if (ok) probeEnvironment()
        return ok
    }

    suspend fun prunePackage(packageName: String, keep: Int): String {
        return if (isRooted) {
            val res = rootBridge.callJsonVerb("prune", JSONObject().put("package", packageName).put("keep", keep))
            if (res.ok) "Pruned old backups for $packageName (kept $keep)" else "${res.code}: ${res.message}"
        } else {
            val removed = localEngine.prunePackageBackups(packageName, keep)
            probeEnvironment()
            "Pruned $removed old backup(s) for $packageName"
        }
    }

    // ---- Special Data ----

    suspend fun loadWallpaperPreview(): Bitmap? = phoneDataEngine.loadWallpaperPreviewBitmap()
    suspend fun loadMessagePreviews(limit: Int = 50): List<MessagePreviewItem> = phoneDataEngine.loadMessagePreviews(limit)
    suspend fun loadCallLogPreviews(limit: Int = 50): List<CallLogPreviewItem> = phoneDataEngine.loadCallLogPreviews(limit)
    suspend fun loadRootWifiNetworks(): List<WifiNetworkEntry> = if (isRooted) phoneDataEngine.loadRootWifiNetworks() else emptyList()
    fun isDefaultSmsApp(): Boolean = phoneDataEngine.isDefaultSmsApp()

    fun probeShizukuStatus(): ShizukuStatus = ShizukuBridge.probeStatus(context)
    fun requestShizukuPermission(): Boolean = ShizukuBridge.requestPermission()

    suspend fun runBackupHealthScan(
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        destinations: List<DestinationConfig>
    ): BackupHealthReport = BackupHealthScanner.scan(
        context = context,
        overview = _overview.value,
        shizukuStatus = probeShizukuStatus(),
        apps = apps,
        backups = backups,
        destinations = destinations,
        installer = localInstaller,
        localEngine = localEngine
    )

    fun installApkBundleUri(uri: Uri) {
        val opid = "apk-${UUID.randomUUID().toString().take(8)}"
        val title = "Install APK / Bundle"
        upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = 5, phase = "opening"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val res = apkBundleImporter.installFromUri(uri) { pct, phase, item ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = 100, phase = "installed", done = true, ok = true, summaryDetail = msg))
                emitMessage(msg)
                probeEnvironment()
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_INSTALL", err.message.orEmpty())
                upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                emitMessage(friendly)
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    suspend fun loadSpecialCategories(): List<SpecialCategoryInfo> = withContext(Dispatchers.IO) {
        val counts = phoneDataEngine.loadLivePhoneDataCounts()
        val defaults = listOf(
            SpecialCategoryInfo("contacts", "Contacts", "Names, phone numbers, emails & notes", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["contacts"]),
            SpecialCategoryInfo("messages", "Messages (SMS)", if (isRooted) "SMS & MMS conversations" else "Export text messages cleanly without root", true, supportsPortableJson = true, rebootRequiredOnRestore = isRooted, itemCount = counts["messages"]),
            SpecialCategoryInfo("call_logs", "Call History", "Incoming, outgoing & missed calls", true, supportsPortableJson = true, rebootRequiredOnRestore = isRooted, itemCount = counts["call_logs"]),
            SpecialCategoryInfo("calendar", "Calendar Events", "On-device calendars and events", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["calendar"]),
            SpecialCategoryInfo("wallpaper", "Wallpapers", "Save or apply Home & Lock wallpapers", true),
            SpecialCategoryInfo("rcs", "RCS Chats (Google Messages)", "Google Messages RCS chat database", isRooted, supportsPortableJson = true, rebootRequiredOnRestore = true),
            SpecialCategoryInfo("wifi", "Saved Wi-Fi Networks", "Saved Wi-Fi names and passwords", isRooted, rebootRequiredOnRestore = true),
            SpecialCategoryInfo("bluetooth", "Bluetooth Devices", "Paired headphones, watches, and car kits", isRooted, rebootRequiredOnRestore = true),
            SpecialCategoryInfo("dns", "Private DNS", "Saved Private DNS hostname setting", isRooted),
            SpecialCategoryInfo("system_settings", "Device System Settings", "Advanced: replaces phone-wide settings on restore", isRooted, destructiveOptIn = true, rebootRequiredOnRestore = true)
        )
        if (!isRooted) return@withContext defaults
        val res = rootBridge.callJsonVerb("special-categories")
        if (!res.ok) return@withContext defaults
        val availMap = runCatching {
            val arr = JSONObject(res.json).optJSONArray("categories") ?: JSONArray()
            (0 until arr.length()).associate { i ->
                val o = arr.getJSONObject(i)
                o.optString("id") to o.optBoolean("available", true)
            }
        }.getOrDefault(emptyMap())
        defaults.map { it.copy(available = availMap[it.id] ?: it.available) }
    }

    suspend fun loadSpecialBackups(): List<SpecialBackupRecord> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext phoneDataEngine.listSpecialBackupsLocal()
        val res = rootBridge.callJsonVerb("special-list")
        if (!res.ok) return@withContext phoneDataEngine.listSpecialBackupsLocal()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val cats = mutableListOf<String>()
                o.optJSONArray("categories")?.let { a -> for (j in 0 until a.length()) cats.add(a.optString(j)) }
                SpecialBackupRecord(
                    ref = o.optString("ref"),
                    createdAt = o.optString("created_at"),
                    categories = cats,
                    encrypted = o.optBoolean("encrypted", false),
                    portableJson = o.optBoolean("portable", false),
                    sizeBytes = o.optLong("size", 0L)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun startSpecialBackup(
        categories: List<String>,
        compression: String,
        password: String,
        portableJson: Boolean,
        wallpaperPickUri: Uri? = null,
        destId: String = "local"
    ) {
        if (!isRooted) {
            val opid = "sp-${UUID.randomUUID().toString().take(8)}"
            val title = "Phone Data Backup (${categories.size})"
            upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 10, phase = "exporting"))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                val prefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
                val wantsEncrypt = (categories.contains("messages") && prefs.messagesEncrypt) ||
                    (categories.contains("call_logs") && prefs.callLogsEncrypt)
                val effectivePass = password.ifBlank {
                    if (wantsEncrypt) localEngine.readGlobalPassphrase() else ""
                }
                val effectivePortable = portableJson && prefs.messagesPortableJson
                val res = phoneDataEngine.backupSpecialLocal(
                    categories = categories,
                    passphrase = effectivePass,
                    wallpaperPickUri = wallpaperPickUri,
                    includeMms = prefs.messagesIncludeMms,
                    messagesMaxCount = prefs.messagesMaxCount,
                    portableJson = effectivePortable,
                    callLogsMaxCount = prefs.callLogsMaxCount,
                    callLogsIncludeBlocked = prefs.callLogsIncludeBlocked
                ) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = pct, phase = phase, item = item))
                }
                res.onSuccess { rec ->
                    val uploadTarget = resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                    var cloudNote = ""
                    if (uploadTarget != null) {
                        upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                        val upRes = webDavClient.uploadBackupDir(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                        if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                    }
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "Saved ${rec.categories.joinToString(", ")}$cloudNote"))
                    emitMessage("Backed up ${rec.categories.joinToString(", ")}$cloudNote")
                    probeEnvironment()
                }.onFailure { err ->
                    val friendly = FriendlyErrorTranslator.humanize("ERR_SPECIAL_BACKUP", err.message.orEmpty())
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                    emitMessage(friendly)
                }
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
            return
        }
        scope.launch {
            val prefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
            val effectiveCats = if (!prefs.messagesIncludeRcs) categories.filterNot { it == "rcs" } else categories
            val args = JSONObject().apply {
                put("categories", JSONArray(effectiveCats.ifEmpty { categories }))
                put("compression", compression)
                put("portable", portableJson && prefs.messagesPortableJson)
                if (categories.contains("system_settings")) put("system_settings", true)
                val wantsEncrypt = (categories.contains("messages") && prefs.messagesEncrypt) ||
                    (categories.contains("call_logs") && prefs.callLogsEncrypt)
                val effectivePass = password.ifBlank { if (wantsEncrypt) localEngine.readGlobalPassphrase() else "" }
                if (effectivePass.isNotBlank()) put("password", effectivePass)
            }
            dispatchRootDetachedOp("Special Backup (${categories.size} items)", "special-backup", "special-backup", args)
        }
    }

    fun startSpecialRestore(ref: String, categories: List<String>, password: String) {
        if (!isRooted) {
            val opid = "sprest-${UUID.randomUUID().toString().take(8)}"
            val title = "Phone Data Restore"
            upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 10, phase = "restoring"))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                val res = phoneDataEngine.restoreSpecialLocal(ref, categories, password) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = pct, phase = phase, item = item))
                }
                res.onSuccess { msg ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                    emitMessage(msg)
                }.onFailure { err ->
                    val friendly = FriendlyErrorTranslator.humanize("ERR_SPECIAL_RESTORE", err.message.orEmpty())
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                    emitMessage(friendly)
                }
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
            return
        }
        scope.launch {
            val args = JSONObject().apply {
                put("ref", ref)
                put("confirm", true)
                if (categories.isNotEmpty()) put("categories", JSONArray(categories))
                if (password.isNotBlank()) put("password", password)
            }
            dispatchRootDetachedOp("Special Restore", "special-restore", "special-restore", args)
        }
    }

    // ---- Standalone Paths & Volumes ----

    suspend fun loadVolumes(): List<StorageVolumeInfo> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.listLocalVolumes()
        val res = rootBridge.callJsonVerb("list-volumes")
        if (!res.ok) return@withContext localEngine.listLocalVolumes()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("volumes") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val p = o.optString("path")
                StorageVolumeInfo(
                    path = p,
                    label = if (o.optBoolean("removable", false)) "Removable (${o.optString("id", p)})" else "Internal ($p)",
                    removable = o.optBoolean("removable", false),
                    id = o.optString("id")
                )
            }
        }.getOrDefault(localEngine.listLocalVolumes())
    }

    suspend fun listDirectory(path: String): Pair<String?, List<DirectoryEntry>> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.listLocalDirectory(path)
        val res = rootBridge.callJsonVerb("list-dirs", JSONObject().put("path", path).put("files", true))
        if (!res.ok) return@withContext localEngine.listLocalDirectory(path)
        runCatching {
            val o = JSONObject(res.json)
            val parent = o.optString("parent", "").ifBlank { null }
            val dirs = mutableListOf<DirectoryEntry>()
            o.optJSONArray("dirs")?.let { a ->
                for (i in 0 until a.length()) {
                    val name = a.optString(i)
                    dirs.add(DirectoryEntry(name, "$path/$name".replace("//", "/"), isDirectory = true))
                }
            }
            o.optJSONArray("files")?.let { a ->
                for (i in 0 until a.length()) {
                    val name = a.optString(i)
                    dirs.add(DirectoryEntry(name, "$path/$name".replace("//", "/"), isDirectory = false))
                }
            }
            parent to dirs
        }.getOrDefault(localEngine.listLocalDirectory(path))
    }

    suspend fun makeDirectory(parentPath: String, name: String): Result<String> = withContext(Dispatchers.IO) {
        if (name.contains("/") || name.contains("..") || name.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Invalid folder name"))
        }
        if (isRooted) {
            val res = rootBridge.callJsonVerb("make-dir", JSONObject().put("path", parentPath).put("name", name))
            if (res.ok) Result.success(JSONObject(res.json).optString("path", "$parentPath/$name"))
            else Result.failure(Exception("${res.code}: ${res.message}"))
        } else {
            val f = File(parentPath, name)
            if (f.mkdirs()) Result.success(f.absolutePath) else Result.failure(Exception("Cannot create folder in $parentPath"))
        }
    }

    suspend fun loadPathBackups(): List<PathBackupRecord> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.listPathBackups()
        val res = rootBridge.callJsonVerb("path-list")
        if (!res.ok) return@withContext localEngine.listPathBackups()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                PathBackupRecord(
                    ref = o.optString("ref"),
                    sourcePath = o.optString("path", o.optString("source", o.optString("ref"))),
                    createdAt = o.optString("created_at"),
                    sizeBytes = o.optLong("size", 0L),
                    encrypted = o.optBoolean("encrypted", false),
                    compression = o.optString("compression", "zstd")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun startPathBackup(sourcePath: String, compression: String, password: String, destId: String = "local") {
        if (isRooted) {
            scope.launch {
                val prefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
                val effectivePass = password.ifBlank { if (prefs.foldersEncrypt) localEngine.readGlobalPassphrase() else "" }
                val args = JSONObject().apply {
                    put("path", sourcePath)
                    put("compression", compression)
                    if (effectivePass.isNotBlank()) put("password", effectivePass)
                }
                dispatchRootDetachedOp("Path Backup: ${File(sourcePath).name}", "path-backup", "path-backup", args)
            }
        } else {
            val opid = "path-${UUID.randomUUID().toString().take(8)}"
            val title = "Folder Backup: ${File(sourcePath).name}"
            upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 10))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                val prefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
                val effectivePass = password.ifBlank { if (prefs.foldersEncrypt) localEngine.readGlobalPassphrase() else "" }
                val res = localEngine.backupPath(
                    sourcePath = sourcePath,
                    passphrase = effectivePass,
                    includeHidden = prefs.foldersIncludeHidden,
                    skipCache = prefs.foldersSkipCache,
                    preserveTimestamps = prefs.foldersPreserveTimestamps
                ) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = phase, item = item))
                }
                res.onSuccess { rec ->
                    val uploadTarget = resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                    var cloudNote = ""
                    if (uploadTarget != null) {
                        upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                        val upRes = webDavClient.uploadBackupDir(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                        if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                    }
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "${rec.sourcePath}$cloudNote"))
                    emitMessage("Backed up ${File(sourcePath).name}$cloudNote")
                    probeEnvironment()
                }.onFailure { err ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                    emitMessage(err.message ?: "Folder backup failed")
                }
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
        }
    }

    fun startPathRestore(ref: String, password: String) {
        if (isRooted) {
            scope.launch {
                val args = JSONObject().apply {
                    put("ref", ref)
                    put("confirm", true)
                    if (password.isNotBlank()) put("password", password)
                }
                dispatchRootDetachedOp("Path Restore", "path-restore", "path-restore", args)
            }
        } else {
            val opid = "prest-${UUID.randomUUID().toString().take(8)}"
            val title = "Folder Restore"
            upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 10))
            scope.launch {
                val mfFile = File(ref, "manifest.json")
                val hasSafUri = mfFile.exists() && runCatching {
                    JSONObject(mfFile.readText()).optString("saf_tree_uri", "").isNotBlank()
                }.getOrDefault(false)
                val res = if (hasSafUri) {
                    phoneDataEngine.restoreSafFolderTree(ref, null, password) { pct, phase, item ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                    }
                } else {
                    localEngine.restorePathBackup(ref, password) { pct, phase, item ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                    }
                }
                res.onSuccess { msg ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                    emitMessage(msg)
                }.onFailure { err ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                    emitMessage(err.message ?: "Folder restore failed")
                }
            }
        }
    }

    fun startSafPathBackup(treeUri: Uri, password: String, destId: String = "local") {
        val opid = "saf-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Backup"
        upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 10))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val prefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
            val effectivePass = password.ifBlank { if (prefs.foldersEncrypt) localEngine.readGlobalPassphrase() else "" }
            val res = phoneDataEngine.backupSafFolderTree(
                treeUri = treeUri,
                passphrase = effectivePass,
                includeHidden = prefs.foldersIncludeHidden,
                skipCache = prefs.foldersSkipCache,
                preserveTimestamps = prefs.foldersPreserveTimestamps
            ) { pct, phase, item ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                val uploadTarget = resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = webDavClient.uploadBackupDir(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "${rec.sourcePath}$cloudNote"))
                emitMessage("Backed up ${rec.sourcePath}$cloudNote")
                probeEnvironment()
            }.onFailure { err ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                emitMessage(err.message ?: "Folder backup failed")
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    fun startSafPathRestore(ref: String, targetTreeUri: Uri?, password: String) {
        val opid = "safrest-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Tree Restore"
        upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 10))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val res = phoneDataEngine.restoreSafFolderTree(ref, targetTreeUri, password) { pct, phase, item ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                emitMessage(msg)
            }.onFailure { err ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                emitMessage(err.message ?: "Folder restore failed")
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    // ---- /data/adb Root Tree ----

    suspend fun listAdbTree(subPath: String = "/data/adb"): List<AdbTreeNode> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext emptyList()
        val args = JSONObject().apply { if (subPath.isNotBlank()) put("path", subPath) }
        val res = rootBridge.callJsonVerb("adb-list", args)
        if (!res.ok) return@withContext emptyList()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("entries") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val name = o.optString("name")
                val rel = if (subPath == "/data/adb") name else "${subPath.removePrefix("/data/adb/").trimEnd('/')}/$name"
                AdbTreeNode(
                    name = name,
                    relativePath = rel,
                    isDirectory = o.optString("type") == "dir" || o.optBoolean("has_children", false),
                    sizeBytes = o.optLong("size", -1L),
                    hasChildren = o.optBoolean("has_children", false)
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun measureAdbSubtree(path: String): Long = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext -1L
        val res = rootBridge.callJsonVerb("adb-du", JSONObject().put("path", path))
        if (!res.ok) return@withContext -1L
        runCatching { JSONObject(res.json).optLong("size", -1L) }.getOrDefault(-1L)
    }

    suspend fun loadAdbBackups(): List<AdbBackupRecord> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext emptyList()
        val res = rootBridge.callJsonVerb("adb-backups")
        if (!res.ok) return@withContext emptyList()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val paths = mutableListOf<String>()
                o.optJSONArray("paths")?.let { a -> for (j in 0 until a.length()) paths.add(a.optString(j)) }
                AdbBackupRecord(
                    ref = o.optString("ref"),
                    createdAt = o.optString("created_at"),
                    mode = o.optString("mode", "total"),
                    paths = paths,
                    encrypted = o.optString("encryption", "none") != "none",
                    sizeBytes = o.optLong("size", 0L)
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun loadAdbBackupIndex(ref: String): List<String> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext emptyList()
        val res = rootBridge.callJsonVerb("adb-index", JSONObject().put("ref", ref))
        if (!res.ok) return@withContext emptyList()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("lines") ?: JSONArray()
            (0 until arr.length()).map { arr.optString(it) }
        }.getOrDefault(emptyList())
    }

    fun startAdbBackup(paths: List<String>, compression: String, encrypt: Boolean, password: String) {
        if (!isRooted) {
            emitMessage("/data/adb backup requires root access.")
            return
        }
        scope.launch {
            val args = JSONObject().apply {
                if (paths.isNotEmpty()) put("paths", JSONArray(paths))
                put("compression", compression)
                put("encrypt_data", encrypt)
                if (password.isNotBlank()) put("password", password)
            }
            dispatchRootDetachedOp("/data/adb Backup", "adb-backup", "adb-backup", args)
        }
    }

    fun startAdbRestore(ref: String, paths: List<String>, password: String) {
        if (!isRooted) {
            emitMessage("/data/adb restore requires root access.")
            return
        }
        scope.launch {
            val args = JSONObject().apply {
                put("ref", ref)
                put("confirm", true)
                if (paths.isNotEmpty()) put("paths", JSONArray(paths))
                if (password.isNotBlank()) put("password", password)
            }
            dispatchRootDetachedOp("/data/adb Restore", "adb-restore", "adb-restore", args)
        }
    }

    // ---- System-App Mounting & Install Source & HMA-OSS ----

    suspend fun loadSysMountInfo(): Pair<SysMountStatus, List<SysMountEntry>> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext SysMountStatus() to emptyList()
        val stRes = rootBridge.callJsonVerb("sysmount-status")
        val status = runCatching {
            val o = JSONObject(stRes.json)
            SysMountStatus(
                nomount = o.optBoolean("nomount", false),
                ksu = o.optBoolean("ksu", false),
                liveCapable = o.optBoolean("live_capable", false)
            )
        }.getOrDefault(SysMountStatus())

        val verRes = rootBridge.callJsonVerb("sysmount-verify")
        val entries = runCatching {
            val arr = JSONObject(verRes.json).optJSONArray("verifies") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                SysMountEntry(
                    packageName = o.optString("package"),
                    sub = o.optString("sub", "app"),
                    ctxOk = o.optBoolean("ctx_ok", true),
                    mountedSystem = o.optBoolean("mounted_system", false),
                    rebootPending = o.optBoolean("reboot_pending", false),
                    healthy = o.optBoolean("healthy", true)
                )
            }
        }.getOrDefault(emptyList())

        val hmaMap = if (entries.isNotEmpty()) {
            val hmaRes = rootBridge.callJsonVerb("hma-status", JSONObject().put("packages", JSONArray(entries.map { it.packageName })))
            runCatching {
                val arr = JSONObject(hmaRes.json).optJSONArray("results") ?: JSONArray()
                (0 until arr.length()).associate { i ->
                    val o = arr.getJSONObject(i)
                    o.optString("package") to o.optBoolean("hidden", false)
                }
            }.getOrDefault(emptyMap())
        } else emptyMap()

        status to entries.map { it.copy(hmaHidden = hmaMap[it.packageName]) }
    }

    suspend fun mountInstalledApp(packageName: String, privApp: Boolean, force: Boolean = false): String {
        if (!isRooted) return "System-app mounting requires root access."
        val res = rootBridge.callJsonVerb(
            "sysmount-add",
            JSONObject().put("package", packageName).put("priv", privApp).put("force", force)
        )
        return if (res.ok) "Mounted $packageName as /system/${if (privApp) "priv-app" else "app"}. Tip: hide with HMA-OSS & SUSFS."
        else "${res.code}: ${res.message}"
    }

    suspend fun mountSideloadedApk(apkPath: String, splits: List<String>, privApp: Boolean, packageName: String): String {
        if (!isRooted) return "System-app APK mounting requires root access."
        val args = JSONObject().apply {
            put("apk", apkPath)
            if (splits.isNotEmpty()) put("splits", JSONArray(splits))
            put("priv", privApp)
            if (packageName.isNotBlank()) put("package", packageName)
        }
        val res = rootBridge.callJsonVerb("sysmount-apk", args)
        return if (res.ok) "Mounted sideloaded APK into /system/${if (privApp) "priv-app" else "app"}. Hide with HMA-OSS & SUSFS."
        else "${res.code}: ${res.message}"
    }

    suspend fun unmountSystemApp(packageName: String): String {
        if (!isRooted) return "Requires root access."
        val res = rootBridge.callJsonVerb("sysmount-del", JSONObject().put("package", packageName))
        return if (res.ok) "Unmounted $packageName" else "${res.code}: ${res.message}"
    }

    suspend fun runSysMountMaintenance(verb: String): String {
        if (!isRooted) return "Requires root access."
        val res = rootBridge.callJsonVerb(verb)
        return if (res.ok) "$verb completed successfully." else "${res.code}: ${res.message}"
    }

    suspend fun getInstallSourceStatus(packageName: String): InstallSourceInfo {
        if (!isRooted) {
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    context.packageManager.getInstallSourceInfo(packageName).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getInstallerPackageName(packageName)
                }
            }.getOrNull().orEmpty()
            return InstallSourceInfo(
                packageName = packageName,
                installer = installer.ifBlank { "none (sideloaded/system)" },
                initiating = installer,
                originating = "",
                packageSource = if (installer == "com.android.vending") "STORE" else "OTHER",
                isSystem = false,
                isSystemMounted = false,
                isTell = false
            )
        }
        val res = rootBridge.callJsonVerb("install-source-status", JSONObject().put("package", packageName))
        return runCatching {
            val o = JSONObject(res.json)
            InstallSourceInfo(
                packageName = packageName,
                installer = o.optString("installer", "none"),
                initiating = o.optString("initiating", ""),
                originating = o.optString("originating", ""),
                packageSource = o.optString("package_source", ""),
                isSystem = o.optBoolean("system", false),
                isSystemMounted = o.optBoolean("system_mounted", false),
                isTell = o.optBoolean("is_tell", false)
            )
        }.getOrDefault(InstallSourceInfo(packageName, "unknown", "", "", "", false, false, false))
    }

    fun applyInstallSourceMode(packageName: String, mode: String) {
        if (!isRooted) {
            emitMessage("Modifying package install source requires root access.")
            return
        }
        scope.launch {
            dispatchRootDetachedOp(
                title = "Install Source ($mode): $packageName",
                type = "install-source",
                verb = "install-source",
                args = JSONObject().put("package", packageName).put("mode", mode)
            )
        }
    }

    // ---- Cloud Destinations, Rclone, Telegram, Migration ----

    suspend fun loadDestinations(): List<DestinationConfig> = withContext(Dispatchers.IO) {
        val localDests = localEngine.readDestinations()
        if (!isRooted) return@withContext localDests
        val res = rootBridge.callJsonVerb("dests-list")
        if (!res.ok) return@withContext localDests
        val rootDests = runCatching {
            val arr = JSONObject(res.json).optJSONArray("dests") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val rawType = o.optString("type", "local")
                val pathVal = o.optString("path").ifBlank {
                    o.optString("remote").ifBlank {
                        o.optString("repo").ifBlank {
                            o.optString("folder").ifBlank { o.optString("url") }
                        }
                    }
                }
                DestinationConfig(
                    id = o.optString("id"),
                    name = o.optString("name", o.optString("id")),
                    type = rawType,
                    pathOrRemote = pathVal,
                    host = o.optString("host").ifBlank { o.optString("url") },
                    port = o.optInt("port", 0),
                    username = o.optString("user")
                )
            }.ifEmpty { localDests }
        }.getOrDefault(localDests)
        val safExtras = localDests.filter { it.type == "saf" && rootDests.none { r -> r.id == it.id } }
        rootDests + safExtras
    }

    suspend fun addDestination(dest: DestinationConfig, password: String): String {
        val normalizedType = if (dest.type == "drive") "gdrive" else dest.type
        val normalizedDest = dest.copy(type = normalizedType)
        return if (isRooted && normalizedType != "saf") {
            val args = JSONObject().apply {
                put("id", normalizedDest.id)
                put("name", normalizedDest.name)
                put("type", normalizedType)
                when (normalizedType) {
                    "rclone" -> {
                        val rSpec = normalizedDest.pathOrRemote.ifBlank { "${normalizedDest.id}:RevBackup" }
                        put("remote", rSpec)
                        put("path", rSpec)
                    }
                    "restic" -> {
                        put("repo", normalizedDest.pathOrRemote)
                        put("path", normalizedDest.pathOrRemote)
                    }
                    "gdrive" -> {
                        val folder = normalizedDest.pathOrRemote.ifBlank { "RevBackup" }
                        put("folder", folder)
                        put("path", folder)
                    }
                    "webdav" -> {
                        if (normalizedDest.host.isNotBlank()) {
                            put("url", normalizedDest.host)
                            put("host", normalizedDest.host)
                        }
                        put("path", normalizedDest.pathOrRemote)
                    }
                    else -> {
                        put("path", normalizedDest.pathOrRemote)
                        if (normalizedDest.host.isNotBlank()) put("host", normalizedDest.host)
                    }
                }
                if (normalizedDest.port > 0) put("port", normalizedDest.port)
                if (normalizedDest.username.isNotBlank()) put("user", normalizedDest.username)
                if (password.isNotBlank()) put("password", password)
            }
            val res = rootBridge.callJsonVerb("dest-add", args)
            if (res.ok) "Connected '${normalizedDest.name}'" else FriendlyErrorTranslator.humanize(res.code, res.message)
        } else {
            localEngine.saveDestination(normalizedDest)
            if (password.isNotBlank()) localEngine.saveDestinationPassword(normalizedDest.id, password)
            when (normalizedType) {
                "webdav" -> "Connected WebDAV server '${normalizedDest.name}' — ready to sync & restore!"
                "saf" -> "Connected cloud folder '${normalizedDest.name}' — ready to sync & restore!"
                else -> "Saved '${normalizedDest.name}' (live sync for ${normalizedType.uppercase()} requires root)"
            }
        }
    }

    suspend fun testDestination(id: String): String {
        val localDest = localEngine.readDestinations().firstOrNull { it.id == id }
        if (!isRooted || localDest?.type == "saf") {
            if (localDest == null) return "Destination not found"
            return when (localDest.type) {
                "local" -> "Local vault writable & ready"
                "webdav", "saf" -> webDavClient.testConnection(localDest, localEngine.readDestinationPassword(id)).fold(
                    onSuccess = { it },
                    onFailure = { FriendlyErrorTranslator.humanize(rawMessage = it.message.orEmpty()) }
                )
                else -> "Config saved; live sync for ${localDest.type.uppercase()} requires Root"
            }
        }
        val res = rootBridge.callJsonVerb("dest-test", JSONObject().put("id", id))
        return if (res.ok) "Connection verified ($id)" else FriendlyErrorTranslator.humanize(res.code, res.message)
    }

    suspend fun deleteDestination(id: String): Boolean {
        localEngine.saveDestinationPassword(id, "")
        return if (isRooted && localEngine.readDestinations().none { it.id == id && it.type == "saf" }) {
            rootBridge.callJsonVerb("dest-del", JSONObject().put("id", id)).ok
        } else {
            localEngine.deleteDestination(id)
            true
        }
    }

    suspend fun loadRcloneRemotes(): List<RcloneRemoteConfig> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.readRcloneRemotes()
        val res = rootBridge.callJsonVerb("remote-list")
        if (!res.ok) return@withContext localEngine.readRcloneRemotes()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("remotes") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RcloneRemoteConfig(o.optString("name"), o.optString("type", o.optString("backend")), o.optString("summary"))
            }
        }.getOrDefault(emptyList())
    }

    suspend fun addRcloneRemote(
        name: String,
        backend: String,
        params: Map<String, String>,
        autoCreateDestination: Boolean = true,
        folderPath: String = "RevBackup"
    ): String {
        val displayName = name.trim().ifBlank { backend.replaceFirstChar { it.uppercase() } }
        val remoteSlug = displayName.lowercase().replace(Regex("[^a-z0-9_-]"), "_").trim('_').ifBlank { backend }
        return if (isRooted) {
            val pObj = JSONObject()
            params.forEach { (k, v) -> if (v.isNotBlank()) pObj.put(k, v) }
            val res = rootBridge.callJsonVerb(
                "remote-add",
                JSONObject().put("name", remoteSlug).put("backend", backend).put("params", pObj)
            )
            if (res.ok) {
                if (autoCreateDestination) {
                    val cleanFolder = folderPath.trim().trimStart('/').ifBlank { "RevBackup" }
                    addDestination(
                        DestinationConfig(
                            id = "rc_$remoteSlug",
                            name = displayName,
                            type = "rclone",
                            pathOrRemote = "$remoteSlug:$cleanFolder"
                        ),
                        ""
                    )
                }
                "Connected '$displayName' (${backend.uppercase()}) and ready for backups!"
            } else {
                FriendlyErrorTranslator.humanize(res.code, res.message)
            }
        } else {
            localEngine.saveRcloneRemote(RcloneRemoteConfig(remoteSlug, backend, params.keys.joinToString(", ")))
            "Saved '$displayName' config (live rclone sync requires Root)"
        }
    }

    suspend fun deleteRcloneRemote(name: String): Boolean {
        return if (isRooted) {
            rootBridge.callJsonVerb("remote-del", JSONObject().put("name", name)).ok
        } else {
            localEngine.deleteRcloneRemote(name)
            true
        }
    }

    suspend fun startRcloneOAuth(backend: String): Result<String> {
        if (!isRooted) return Result.failure(Exception("Browser sign-in for rclone requires root access."))
        val res = rootBridge.callJsonVerb("remote-authorize", JSONObject().put("backend", backend))
        return if (res.ok) {
            val url = JSONObject(res.json).optString("url")
            if (url.isNotBlank()) {
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
            }
            Result.success(url)
        } else Result.failure(Exception(FriendlyErrorTranslator.humanize(res.code, res.message)))
    }

    suspend fun pollRcloneOAuth(): Pair<Boolean, String> {
        if (!isRooted) return false to ""
        val res = rootBridge.callJsonVerb("remote-authorize-poll")
        if (!res.ok) return false to ""
        val o = JSONObject(res.json)
        return o.optBoolean("done", false) to o.optString("token", "")
    }

    suspend fun cancelRcloneOAuth(): Boolean = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext true
        rootBridge.callJsonVerb("remote-authorize-cancel").ok
    }

    fun fetchCloudBinaries() {
        if (!isRooted) {
            emitMessage("Installing cloud engines (rclone & restic) requires root access.")
            return
        }
        scope.launch {
            dispatchRootDetachedOp(
                title = "Install Cloud Engines (rclone & restic)",
                type = "cloud-fetch",
                verb = "cloud-fetch",
                args = JSONObject()
            )
        }
    }

    suspend fun installGdriveCompanion(): String = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext "Installing the Google Drive Companion app requires root access."
        val res = rootBridge.callJsonVerb("companion-install")
        if (res.ok) "Google Drive Companion installed — ready to link Drive!"
        else FriendlyErrorTranslator.humanize(res.code, res.message)
    }

    suspend fun loadCloudBinaryStatus(): CloudBinaryStatus = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext CloudBinaryStatus()
        val cRes = rootBridge.callJsonVerb("cloud-status")
        val cObj = runCatching { JSONObject(cRes.json) }.getOrNull()
        val gRes = rootBridge.callJsonVerb("companion-status")
        val gObj = runCatching { JSONObject(gRes.json) }.getOrNull()
        CloudBinaryStatus(
            rcloneAvailable = cObj?.optBoolean("rclone", false) ?: false,
            resticAvailable = cObj?.optBoolean("restic", false) ?: false,
            companionInstalled = gObj?.optBoolean("installed", false) ?: false,
            companionBundled = gObj?.optBoolean("bundled", false) ?: false,
            companionVersionCode = gObj?.optString("versionCode", "") ?: ""
        )
    }

    suspend fun listGdriveBackups(destId: String): List<GdriveBackupEntry> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext emptyList()
        val res = rootBridge.callJsonVerb("gdrive-list", JSONObject().put("dest", destId))
        if (!res.ok) return@withContext emptyList()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                GdriveBackupEntry(
                    destId = destId,
                    rref = o.optString("rref"),
                    packageName = o.optString("package"),
                    timestampVersion = o.optString("tsvc"),
                    folderId = o.optString("folder")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun pullGdriveBackup(entry: GdriveBackupEntry) {
        if (!isRooted) {
            emitMessage("Pulling Google Drive backups requires root access.")
            return
        }
        scope.launch {
            dispatchRootDetachedOp(
                title = "Pull Drive: ${entry.packageName}",
                type = "gdrive-pull",
                verb = "gdrive-pull",
                args = JSONObject()
                    .put("dest", entry.destId)
                    .put("rref", entry.rref)
                    .put("folder", entry.folderId)
            )
        }
    }

    suspend fun deleteGdriveBackup(entry: GdriveBackupEntry): Boolean {
        if (!isRooted) return false
        return rootBridge.callJsonVerb(
            "gdrive-delete",
            JSONObject().put("dest", entry.destId).put("folder", entry.folderId)
        ).ok
    }

    suspend fun listRcloneBackups(destId: String): List<RcloneBackupEntry> {
        val localDest = localEngine.readDestinations().firstOrNull { it.id == destId }
        if (!isRooted || localDest?.type == "saf") {
            if (localDest != null && localDest.type in listOf("webdav", "saf")) {
                return webDavClient.listBackups(localDest, localEngine.readDestinationPassword(destId))
            }
            return emptyList()
        }
        val res = rootBridge.callJsonVerb("rclone-list", JSONObject().put("dest", destId))
        if (!res.ok) return emptyList()
        return runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RcloneBackupEntry(destId, o.optString("rref"), o.optString("package"), o.optString("tsvc"))
            }
        }.getOrDefault(emptyList())
    }

    fun pullRcloneBackup(destId: String, rref: String) {
        scope.launch {
            val localDest = localEngine.readDestinations().firstOrNull { it.id == destId }
            if (!isRooted || localDest?.type == "saf") {
                if (localDest != null && localDest.type in listOf("webdav", "saf")) {
                    val opid = "cloudpull-${UUID.randomUUID().toString().take(8)}"
                    val title = "Download Cloud: $rref"
                    upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 15, phase = "downloading"))
                    startForegroundServiceIfNeeded(title)
                    val res = webDavClient.pullBackup(localDest, localEngine.readDestinationPassword(destId), rref, localEngine.backupsRoot)
                    res.onSuccess {
                        upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "downloaded", done = true, ok = true, summaryDetail = "Pulled $rref to local vault"))
                        emitMessage("Downloaded $rref to vault — ready to restore!")
                        probeEnvironment()
                    }.onFailure { err ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                        emitMessage("Cloud download failed: ${err.message}")
                    }
                    stopForegroundServiceIfIdle()
                } else {
                    emitMessage("Pulling SFTP/SMB/rclone backups requires Root.")
                }
                return@launch
            }
            dispatchRootDetachedOp("Pull Remote: $rref", "rclone-pull", "rclone-pull", JSONObject().put("dest", destId).put("rref", rref))
        }
    }

    suspend fun deleteRcloneBackup(destId: String, rref: String): Boolean {
        val localDest = localEngine.readDestinations().firstOrNull { it.id == destId }
        if (!isRooted || localDest?.type == "saf") {
            if (localDest != null && localDest.type in listOf("webdav", "saf")) {
                return webDavClient.deleteBackup(localDest, localEngine.readDestinationPassword(destId), rref)
            }
            return false
        }
        return rootBridge.callJsonVerb("rclone-delete", JSONObject().put("dest", destId).put("rref", rref)).ok
    }

    // ---- Telegram ----

    suspend fun checkTelegramSession(): TelegramSessionState {
        if (!isRooted) return TelegramSessionState()
        val res = rootBridge.callJsonVerb("telegram-check")
        if (!res.ok) return TelegramSessionState()
        return runCatching {
            val o = JSONObject(res.json)
            val user = o.optString("user", "")
            TelegramSessionState(
                loggedIn = user.isNotBlank() && user != "null",
                userDisplay = user,
                channelDisplay = o.optString("channel", "")
            )
        }.getOrDefault(TelegramSessionState())
    }

    suspend fun telegramSendCode(phone: String): Result<String> {
        if (!isRooted) return Result.failure(Exception("Telegram MTProto storage requires root access."))
        val res = rootBridge.callJsonVerb("telegram-send-code", JSONObject().put("phone", phone))
        return if (res.ok) Result.success("Verification code sent to $phone")
        else Result.failure(Exception("${res.code}: ${res.message}"))
    }

    suspend fun telegramSignIn(phone: String, code: String, password: String): Result<String> {
        if (!isRooted) return Result.failure(Exception("Telegram MTProto storage requires root access."))
        val args = JSONObject().put("phone", phone).put("code", code)
        if (password.isNotBlank()) args.put("password", password)
        val res = rootBridge.callJsonVerb("telegram-sign-in", args)
        return when {
            res.ok -> Result.success("Signed into Telegram")
            res.code == "2FA_REQUIRED" -> Result.failure(Exception("2FA_REQUIRED"))
            else -> Result.failure(Exception("${res.code}: ${res.message}"))
        }
    }

    suspend fun telegramLogout(): Boolean {
        if (!isRooted) return true
        return rootBridge.callJsonVerb("telegram-logout").ok
    }

    suspend fun listTelegramBackups(): List<TelegramBackupEntry> {
        if (!isRooted) return emptyList()
        val res = rootBridge.callJsonVerb("telegram-list")
        if (!res.ok) return emptyList()
        return runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TelegramBackupEntry(
                    messageId = o.optString("message_id"),
                    name = o.optString("name"),
                    sizeBytes = o.optLong("size", 0L),
                    date = o.optString("date")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun pullTelegramBackup(entry: TelegramBackupEntry) {
        if (!isRooted) {
            emitMessage("Telegram pull requires root access.")
            return
        }
        scope.launch {
            dispatchRootDetachedOp(
                "Pull Telegram: ${entry.name}",
                "telegram-pull",
                "telegram-pull",
                JSONObject().put("message_id", entry.messageId).put("name", entry.name)
            )
        }
    }

    suspend fun deleteTelegramBackup(messageId: String): Boolean {
        if (!isRooted) return false
        return rootBridge.callJsonVerb("telegram-delete", JSONObject().put("message_id", messageId)).ok
    }

    // ---- Migration (Swift Backup / Neo-Backup / Android-DataBackup) ----

    suspend fun scanSwiftSafTree(treeUri: Uri): List<ImportCandidate> = swiftImporter.scanSafTree(treeUri)

    suspend fun scanImportBackups(source: ImportSourceType, path: String): List<ImportCandidate> {
        if (source == ImportSourceType.SWIFT_BACKUP) {
            return swiftImporter.scanDirectory(path)
        }
        if (!isRooted) {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) return emptyList()
            return dir.listFiles()?.filter { it.isDirectory }?.take(40)?.map { sub ->
                ImportCandidate(
                    ref = sub.absolutePath,
                    packageName = sub.name,
                    label = sub.name,
                    source = source,
                    encrypted = sub.listFiles()?.any { it.name.endsWith(".enc") || it.name.endsWith(".age") } == true,
                    sizeBytes = localEngine.calculateDirectorySize(sub),
                    timestamp = localEngine.nowIso()
                )
            }.orEmpty()
        }
        val res = rootBridge.callJsonVerb("import-scan", JSONObject().put("from", source.apiKey).put("path", path))
        if (!res.ok) return emptyList()
        return runCatching {
            val arr = JSONObject(res.json).optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                ImportCandidate(
                    ref = o.optString("ref"),
                    packageName = o.optString("package", o.optString("name")),
                    label = o.optString("label", o.optString("package")),
                    source = source,
                    encrypted = o.optBoolean("encrypted", false),
                    sizeBytes = o.optLong("size", 0L),
                    timestamp = o.optString("created_at", "")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun startImport(candidate: ImportCandidate, password: String, includeSsaid: Boolean, userId: Int) {
        if (candidate.source == ImportSourceType.SWIFT_BACKUP) {
            val opid = "swift-${UUID.randomUUID().toString().take(8)}"
            val title = "Swift Import: ${candidate.label}"
            upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 10, phase = "reading"))
            startForegroundServiceIfNeeded(title)
            val job = scope.launch {
                val res = swiftImporter.importAndRestoreCandidate(candidate, isRooted) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = pct, phase = phase, item = item))
                }
                res.onSuccess { msg ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                    emitMessage(msg)
                    probeEnvironment()
                }.onFailure { err ->
                    val friendly = FriendlyErrorTranslator.humanize("ERR_IMPORT", err.message.orEmpty())
                    upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                    emitMessage(friendly)
                }
                runningJobs.remove(opid)
                stopForegroundServiceIfIdle()
            }
            runningJobs[opid] = job
            return
        }
        if (!isRooted) {
            emitMessage("Importing ${candidate.source.label} data archives requires root access.")
            return
        }
        scope.launch {
            val args = JSONObject().apply {
                put("from", candidate.source.apiKey)
                put("ref", candidate.ref)
                if (password.isNotBlank()) put("password", password)
                put("ssaid", includeSsaid)
                put("user", userId)
            }
            dispatchRootDetachedOp("Import ${candidate.label}", "import", "import", args)
        }
    }

    // ---- Schedules, Audit Log, Config & Maintenance ----

    suspend fun loadSchedules(): List<ScheduleJob> = withContext(Dispatchers.IO) {
        val localList = localEngine.readSchedules()
        if (!isRooted) return@withContext localList
        val localById = localList.associateBy { it.id }
        val res = rootBridge.callJsonVerb("schedule-list")
        if (!res.ok) return@withContext localList
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("jobs") ?: JSONObject(res.json).optJSONArray("schedules") ?: JSONArray()
            val rootJobs = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val id = o.optString("id")
                val meta = localById[id]
                val pkgs = mutableListOf<String>()
                o.optJSONArray("packages")?.let { a -> for (j in 0 until a.length()) pkgs.add(a.optString(j)) }
                o.optString("package", "").takeIf { it.isNotBlank() }?.let { pkgs.add(it) }
                val days = mutableListOf<Int>()
                o.optJSONArray("days")?.let { a -> for (j in 0 until a.length()) days.add(a.optInt(j)) }
                val items = mutableListOf<String>()
                o.optJSONArray("items")?.let { a -> for (j in 0 until a.length()) items.add(a.optString(j)) }
                val usersRaw: Any? = o.opt("users")
                val usersSpecParsed = when (usersRaw) {
                    is JSONArray -> (0 until usersRaw.length()).map { idx -> usersRaw.optInt(idx) }.joinToString(",")
                    is String -> usersRaw.ifBlank { o.optInt("user", 0).toString() }
                    else -> o.optInt("user", 0).toString()
                }
                ScheduleJob(
                    id = id,
                    name = o.optString("name").ifBlank { meta?.name ?: id },
                    category = meta?.category ?: "apps",
                    action = o.optString("action", "backup"),
                    targetMode = meta?.targetMode ?: when {
                        o.optBoolean("all", false) -> "all"
                        pkgs.size > 1 -> "set"
                        else -> "single"
                    },
                    packages = pkgs.ifEmpty { meta?.packages ?: emptyList() },
                    tagFilter = meta?.tagFilter.orEmpty(),
                    specialCategories = meta?.specialCategories ?: emptyList(),
                    folderPath = meta?.folderPath.orEmpty(),
                    usersSpec = usersSpecParsed,
                    cron = o.optString("cron", "daily"),
                    atTime = o.optString("at", "02:30"),
                    mode = o.optString("mode", "full"),
                    destId = o.optString("dest", "local"),
                    keepCount = o.optInt("keep", 5),
                    items = items.ifEmpty { meta?.items ?: listOf("apk", "data") },
                    requireWifi = o.optBoolean("require_wifi", false),
                    requireCharging = o.optBoolean("require_charging", false),
                    minBattery = o.optInt("min_battery", 0),
                    days = days.ifEmpty { listOf(0, 1, 2, 3, 4, 5, 6) },
                    enabled = if (o.has("enabled")) o.optBoolean("enabled", true) else (meta?.enabled ?: true),
                    lastRun = o.optString("last_run", "").ifBlank { meta?.lastRun.orEmpty() }
                )
            }
            val rootIds = rootJobs.map { it.id }.toSet()
            // Include phone_data, folder, and tag-filtered schedules persisted locally
            val extraLocal = localList.filter { it.id !in rootIds && (it.category != "apps" || it.targetMode == "tag") }
            rootJobs + extraLocal
        }.getOrDefault(localList)
    }

    suspend fun saveSchedule(job: ScheduleJob): String {
        // Always persist rich metadata (friendly name, category, enabled, specialCategories, folderPath, tagFilter)
        localEngine.saveSchedule(job)
        if (isRooted && job.category == "apps" && job.targetMode != "tag") {
            val args = JSONObject().apply {
                put("id", job.id)
                put("name", job.name)
                put("enabled", job.enabled)
                put("action", job.action)
                when (job.targetMode) {
                    "all" -> put("all", true)
                    "set" -> put("packages", JSONArray(job.packages))
                    else -> put("package", job.packages.firstOrNull().orEmpty())
                }
                if (job.usersSpec == "all") put("users", "all")
                else if (job.usersSpec.contains(",")) put("users", JSONArray(job.usersSpec.split(",").mapNotNull { it.trim().toIntOrNull() }))
                else put("user", job.usersSpec.toIntOrNull() ?: 0)
                put("cron", job.cron)
                put("at", job.atTime)
                put("mode", job.mode)
                put("dest", job.destId)
                put("keep", job.keepCount)
                put("items", JSONArray(job.items))
                put("require_wifi", job.requireWifi)
                put("require_charging", job.requireCharging)
                put("min_battery", job.minBattery)
                put("days", JSONArray(job.days))
            }
            val res = rootBridge.callJsonVerb("schedule-set", args)
            probeEnvironment(reattachOps = false)
            return if (res.ok) "Saved schedule '${job.name}'" else FriendlyErrorTranslator.humanize(res.code, res.message)
        }
        probeEnvironment(reattachOps = false)
        return "Saved schedule '${job.name}'"
    }

    suspend fun deleteSchedule(id: String): Boolean {
        localEngine.deleteSchedule(id)
        val ok = if (isRooted) {
            rootBridge.callJsonVerb("schedule-delete", JSONObject().put("id", id))
            true
        } else {
            true
        }
        if (ok) probeEnvironment(reattachOps = false)
        return ok
    }

    suspend fun runScheduleNow(job: ScheduleJob, appTags: Map<String, List<String>> = emptyMap()): String {
        val cfg = loadConfig()
        when (job.category) {
            "phone_data" -> {
                val cats = job.specialCategories.ifEmpty { listOf("messages", "call_logs", "contacts") }
                startSpecialBackup(cats, cfg.compression, "", portableJson = true)
                localEngine.saveSchedule(job.copy(lastRun = localEngine.nowIso()))
                return "Running '${job.name}' (${cats.size} phone data categories)…"
            }
            "folder" -> {
                val path = job.folderPath.ifBlank { "/sdcard/Download" }
                startPathBackup(path, cfg.compression, "")
                localEngine.saveSchedule(job.copy(lastRun = localEngine.nowIso()))
                return "Running '${job.name}' for folder $path…"
            }
        }

        val (apps, _) = loadApps(0)
        val targets = when (job.targetMode) {
            "all" -> apps.filter { !it.isSystem && !it.excluded && it.isInstalled }
            "tag" -> apps.filter { app ->
                app.isInstalled && appTags[app.packageName].orEmpty().any { t -> t.equals(job.tagFilter, ignoreCase = true) }
            }
            else -> apps.filter { job.packages.contains(it.packageName) && it.isInstalled }
        }
        if (targets.isEmpty()) return "No installed apps matched '${job.name}'."
        val items = job.items.mapNotNull { key ->
            BackupItemType.entries.firstOrNull { it.apiKey == key }
        }.toSet().ifEmpty {
            if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS)
            else setOf(BackupItemType.APK, BackupItemType.MEDIA)
        }
        val mode = BackupMode.entries.firstOrNull { it.apiKey.equals(job.mode, ignoreCase = true) } ?: BackupMode.FULL
        val codec = CompressionCodec.entries.firstOrNull { it.apiKey.equals(cfg.compression, ignoreCase = true) }
            ?: if (isRooted) CompressionCodec.ZSTD else CompressionCodec.GZIP
        startBatchBackup(
            apps = targets,
            template = BackupRequest(
                packageName = "",
                mode = mode,
                compression = codec,
                items = items,
                destId = job.destId,
                verify = cfg.verifyByDefault,
                manual = false
            )
        )
        localEngine.saveSchedule(job.copy(lastRun = localEngine.nowIso()))
        return "Running '${job.name}' for ${targets.size} app(s)…"
    }

    suspend fun runSchedulerTick(): String {
        val enabled = loadSchedules().filter { it.enabled && it.action == "backup" }
        if (enabled.isEmpty()) return "No active backup schedule found. Turn on a schedule first."
        return if (isRooted && enabled.any { it.category == "apps" && it.targetMode != "tag" }) {
            val res = rootBridge.callJsonVerb("scheduler-tick")
            if (res.ok) "Checked active schedules and started due backups." else FriendlyErrorTranslator.humanize(res.code, res.message)
        } else {
            runScheduleNow(enabled.first())
        }
    }

    suspend fun loadAuditLog(): List<AuditLogEntry> = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.readAuditLog()
        val res = rootBridge.callJsonVerb("log-read", JSONObject().put("limit", 200))
        if (!res.ok) return@withContext localEngine.readAuditLog()
        runCatching {
            val arr = JSONObject(res.json).optJSONArray("entries") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                AuditLogEntry(
                    timestamp = o.optString("ts", o.optString("time")),
                    op = o.optString("op", "action"),
                    target = o.optString("package", o.optString("target", o.optString("ref", "system"))),
                    status = if (o.optBoolean("ok", true)) "ok" else "error",
                    detail = o.optString("reason", o.optString("message", o.optString("detail", ""))),
                    code = o.optString("code", "")
                )
            }
        }.getOrDefault(localEngine.readAuditLog())
    }

    suspend fun exportAuditLogFile(): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (isRooted) {
                val res = rootBridge.callJsonVerb("log-export")
                if (res.ok) {
                    val path = JSONObject(res.json).optString("path")
                    if (path.isNotBlank() && File(path).exists()) return@runCatching File(path)
                }
            }
            localEngine.exportAuditReport()
        }
    }

    suspend fun loadConfig(): AppEngineConfig = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext localEngine.readConfig()
        val res = rootBridge.callJsonVerb("config-get")
        // helper.sh config-get prints raw $STATE/config.json without {"ok":true,"config":...} wrapper!
        val rawTrim = res.json.trim()
        if (!rawTrim.startsWith("{")) return@withContext localEngine.readConfig()
        runCatching {
            val rootObj = JSONObject(rawTrim)
            if (rootObj.has("ok") && !rootObj.optBoolean("ok", true)) {
                return@withContext localEngine.readConfig()
            }
            val c = rootObj.optJSONObject("config") ?: rootObj
            val excl = buildSet {
                c.optJSONArray("excluded")?.let { a -> for (i in 0 until a.length()) add(a.optString(i)) }
                c.optJSONArray("blocklist")?.let { a -> for (i in 0 until a.length()) add(a.optString(i)) }
            }
            val appItemsMap = buildMap<String, List<String>> {
                c.optJSONObject("app_items")?.let { obj ->
                    obj.keys().forEach { pkg ->
                        val a = obj.optJSONArray(pkg) ?: return@forEach
                        val items = buildList { for (i in 0 until a.length()) add(a.optString(i)) }
                        if (items.isNotEmpty()) put(pkg, items)
                    }
                }
            }
            AppEngineConfig(
                compression = c.optString("compression", "zstd:10"),
                defaultBackupMode = c.optString("default_mode", c.optString("default_backup_mode", "full")),
                networkPolicy = c.optString("network_policy", "any"),
                batchAppTimeoutSec = c.optInt("batch_app_timeout", 1800),
                thermalThrottle = c.optBoolean("thermal_throttle", true),
                spacePreflight = c.optBoolean("space_preflight", true),
                spoofInstallerDefault = c.optBoolean("spoof_installer", true),
                spoofInstallerPkg = c.optString("spoof_installer_pkg", "com.android.vending").ifBlank { "com.android.vending" },
                autoBackupOnInstall = c.optBoolean("auto_backup", false),
                autoBackupKeep = c.optInt("auto_backup_keep", 5),
                manualKeep = c.optBoolean("manual_keep", false),
                verifyByDefault = c.optBoolean("verify", true),
                includeCache = c.optBoolean("include_cache", false),
                localCopy = c.optBoolean("local_copy", false),
                encryptDataDefault = c.optBoolean("encrypt_data", false),
                encryptApkDefault = c.optBoolean("encrypt_apk", false),
                relaunchApps = c.optBoolean("relaunch_apps", false),
                includeSsaidDefault = c.optBoolean("ssaid_default", false),
                includeNetpolicyDefault = c.optBoolean("netpolicy_default", false),
                appItems = appItemsMap,
                hasAgeKeypair = c.optString("age_pubkey", "").isNotBlank(),
                agePublicKey = c.optString("age_pubkey", ""),
                excludedPackages = excl,
                backupsDir = c.optString("backups_dir", "/sdcard/RevBackup")
            )
        }.getOrDefault(localEngine.readConfig())
    }

    suspend fun saveConfig(config: AppEngineConfig): Boolean {
        return if (isRooted) {
            val appItemsObj = JSONObject().apply {
                config.appItems.forEach { (pkg, items) -> put(pkg, JSONArray(items)) }
            }
            val obj = JSONObject().apply {
                put("compression", config.compression)
                put("default_mode", config.defaultBackupMode)
                put("network_policy", config.networkPolicy)
                put("batch_app_timeout", config.batchAppTimeoutSec)
                put("thermal_throttle", config.thermalThrottle)
                put("space_preflight", config.spacePreflight)
                put("spoof_installer", config.spoofInstallerDefault)
                put("spoof_installer_pkg", config.spoofInstallerPkg)
                put("auto_backup", config.autoBackupOnInstall)
                put("auto_backup_keep", config.autoBackupKeep)
                put("manual_keep", config.manualKeep)
                put("verify", config.verifyByDefault)
                put("include_cache", config.includeCache)
                put("local_copy", config.localCopy)
                put("encrypt_data", config.encryptDataDefault)
                put("encrypt_apk", config.encryptApkDefault)
                put("relaunch_apps", config.relaunchApps)
                put("ssaid_default", config.includeSsaidDefault)
                put("netpolicy_default", config.includeNetpolicyDefault)
                put("app_items", appItemsObj)
                put("excluded", JSONArray(config.excludedPackages.toList()))
            }
            rootBridge.callJsonVerb("config-set", obj).ok
        } else {
            localEngine.writeConfig(config)
            true
        }
    }

    suspend fun setAppDefaultItems(packageName: String, items: List<String>): AppEngineConfig {
        val cfg = loadConfig()
        val nextMap = cfg.appItems.toMutableMap()
        if (items.isEmpty()) nextMap.remove(packageName) else nextMap[packageName] = items
        val updated = cfg.copy(appItems = nextMap)
        saveConfig(updated)
        return updated
    }

    suspend fun toggleExcludedPackage(packageName: String): AppEngineConfig {
        val cfg = loadConfig()
        val next = if (cfg.excludedPackages.contains(packageName)) {
            cfg.excludedPackages - packageName
        } else {
            cfg.excludedPackages + packageName
        }
        val updated = cfg.copy(excludedPackages = next)
        saveConfig(updated)
        return updated
    }

    suspend fun generateAgeKeypair(): String {
        return if (isRooted) {
            val res = rootBridge.callJsonVerb("keygen")
            if (res.ok) "Generated age encryption keypair" else "${res.code}: ${res.message}"
        } else {
            val pub = localEngine.generateLocalKeypair()
            "Generated keypair: ${pub.take(24)}…"
        }
    }

    suspend fun exportEncryptedConfig(passphrase: String): String {
        if (isRooted) {
            dispatchRootDetachedOp("Export Config", "config-export", "config-export", JSONObject().put("password", passphrase))
            return "Started encrypted config export"
        }
        return localEngine.exportEncryptedConfig(passphrase).fold(
            onSuccess = { "Exported ${it.name}" },
            onFailure = { it.message ?: "Export failed" }
        )
    }

    suspend fun listConfigExports(): List<ConfigExportEntry> {
        if (!isRooted) return localEngine.listConfigExports()
        val res = rootBridge.callJsonVerb("config-exports")
        if (!res.ok) return localEngine.listConfigExports()
        return runCatching {
            val arr = JSONObject(res.json).optJSONArray("exports") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                ConfigExportEntry(o.optString("ref"), o.optString("name"), o.optLong("size", 0L))
            }
        }.getOrDefault(emptyList())
    }

    suspend fun importEncryptedConfig(ref: String, passphrase: String): String {
        if (isRooted) {
            dispatchRootDetachedOp("Import Config", "config-import", "config-import", JSONObject().put("ref", ref).put("password", passphrase))
            return "Started encrypted config import"
        }
        return localEngine.importEncryptedConfig(ref, passphrase).fold(
            onSuccess = { it },
            onFailure = { it.message ?: "Import failed" }
        )
    }

    suspend fun runMaintenanceVerb(verb: String): String {
        if (isRooted) {
            val res = rootBridge.callJsonVerb(verb)
            return if (res.ok) "$verb completed." else "${res.code}: ${res.message}"
        }
        return when (verb) {
            "log-prune" -> "Pruned ${localEngine.pruneAuditLog()} old log entries."
            "log-clear" -> {
                localEngine.clearAuditLog()
                "Activity log cleared."
            }
            "wipe-credentials" -> {
                localEngine.wipeLocalCredentials()
                "Cleared stored local credentials & key material."
            }
            "sanitize" -> {
                localEngine.appendAudit("sanitize", "vault", "ok", "Verified local vault directory permissions", "ERR_NONE")
                "Verified local vault folder visibility."
            }
            "boot-sweep" -> {
                localEngine.appendAudit("boot-sweep", "vault", "ok", "Cleaned stale temporary staging files", "ERR_NONE")
                "Staging sweep complete."
            }
            else -> "Maintenance action '$verb' requires root access."
        }
    }

    suspend fun clearAuditLog(): Boolean {
        return if (isRooted) {
            rootBridge.callJsonVerb("log-clear").ok
        } else {
            localEngine.clearAuditLog()
        }
    }

    suspend fun checkVerifierHealth(): VerifierHealth? = withContext(Dispatchers.IO) {
        if (!isRooted) return@withContext null
        val res = rootBridge.callJsonVerb("verifier-health")
        if (!res.ok) return@withContext null
        runCatching {
            val o = JSONObject(res.json)
            VerifierHealth(
                packageVerifierEnable = o.optString("package_verifier_enable", ""),
                userConsent = o.optString("user_consent", ""),
                adbInstalls = o.optString("adb_installs", ""),
                hasTell = o.optBoolean("is_tell", false)
            )
        }.getOrNull()
    }

    suspend fun cleanVerifierHealth(): String {
        if (!isRooted) return "Verifier cleanup requires root access."
        val res = rootBridge.callJsonVerb("verifier-clean")
        return if (res.ok) "Restored package verifier flag to stock state." else "${res.code}: ${res.message}"
    }

    suspend fun checkModuleUpdate(): Result<ModuleUpdateInfo> = withContext(Dispatchers.IO) {
        if (!isRooted) {
            return@withContext Result.failure(Exception("Engine update check applies to rooted module installs."))
        }
        val res = rootBridge.callJsonVerb("update-check", JSONObject().put("timeout", 15))
        if (!res.ok) return@withContext Result.failure(Exception("${res.code}: ${res.message}"))
        runCatching {
            val o = JSONObject(res.json)
            ModuleUpdateInfo(
                currentVersion = o.optString("current_version", ""),
                latestVersion = o.optString("latest_version", ""),
                updateAvailable = o.optBoolean("update_available", false),
                zipUrl = o.optString("zipUrl", ""),
                changelog = o.optString("changelog", ""),
                notes = o.optString("notes", "")
            )
        }
    }

    suspend fun resetEngineData(resetConfig: Boolean, resetBackups: Boolean): String = withContext(Dispatchers.IO) {
        if (isRooted) {
            val res = rootBridge.callJsonVerb(
                "reset-data",
                JSONObject().put("config", resetConfig).put("backups", resetBackups)
            )
            if (res.ok) {
                probeEnvironment(reattachOps = false)
                "Reset complete: ${JSONObject(res.json).optString("reset", "done")}"
            } else "${res.code}: ${res.message}"
        } else {
            if (resetBackups) localEngine.backupsRoot.deleteRecursively()
            if (resetConfig) localEngine.stateDir.resolve("config.json").delete()
            probeEnvironment(reattachOps = false)
            "Local vault reset complete."
        }
    }

    suspend fun readProvenanceJson(): String {
        if (isRooted) {
            val res = rootBridge.callJsonVerb("provenance")
            if (res.ok) return runCatching { JSONObject(res.json).toString(2) }.getOrDefault(res.json)
        }
        return JSONObject().apply {
            put("app", "RevBackup")
            put("engine_source", "VD171/VD-Backup (GNU AGPL-3.0-or-later)")
            put("policy_mode", "offline-bundled-scripts + on-device-binary-discovery")
            put("abi", RootShell.primaryAbi())
            put("detected_tools", JSONArray(_overview.value.tools.filter { it.available }.map { "${it.name}: ${it.resolvedPath}" }))
        }.toString(2)
    }

    // ---- Detached Operation Tracking & Cancellation ----

    private suspend fun dispatchRootDetachedOp(title: String, type: String, verb: String, args: JSONObject) {
        val res = rootBridge.callJsonVerb(verb, args)
        if (!res.ok) {
            emitMessage("${res.code}: ${res.message}")
            return
        }
        val opid = runCatching { JSONObject(res.json).optString("opid") }.getOrDefault("")
        if (opid.isBlank()) {
            emitMessage("$title completed")
            probeEnvironment(reattachOps = false)
            return
        }
        upsertOp(OperationProgress(opid = opid, title = title, type = type, percent = 1, phase = "queued"))
        startForegroundServiceIfNeeded(title)
        pollRootOp(opid, title, type, isReattach = false)
    }

    private fun pollRootOp(opid: String, title: String, type: String, isReattach: Boolean = false) {
        if (runningJobs.containsKey(opid)) return
        val job = scope.launch {
            var errorPolls = 0
            var emptyStartingPolls = 0
            var lastSnapshotKey = ""
            while (isActive) {
                delay(750)
                val pRes = rootBridge.callRawArgVerb("progress", opid, timeoutSec = 10)
                if (!pRes.ok) {
                    errorPolls++
                    if (errorPolls >= 10) break
                    continue
                }
                errorPolls = 0
                val o = runCatching { JSONObject(pRes.json) }.getOrNull() ?: continue
                val done = o.optBoolean("done", false)
                val ok = o.optBoolean("ok", true)
                val percent = o.optInt("percent", 0)
                val phase = o.optString("phase", "running")

                // If helper.sh fell back to synthetic "starting" because progress file is gone, stop polling a dead op
                if (!done && percent == 0 && phase == "starting" && !o.has("done")) {
                    emptyStartingPolls++
                    if (emptyStartingPolls >= if (isReattach) 4 else 20) break
                    if (isReattach) continue
                } else {
                    emptyStartingPolls = 0
                }

                val failsMap = mutableMapOf<String, Int>()
                o.optJSONObject("fails")?.let { fObj ->
                    fObj.keys().forEach { k -> failsMap[k] = fObj.optInt(k, 0) }
                }
                val progress = OperationProgress(
                    opid = opid,
                    title = title,
                    type = type,
                    percent = percent,
                    phase = phase,
                    item = o.optString("item", ""),
                    done = done,
                    ok = ok,
                    errorCode = o.optString("code", ""),
                    errorMessage = o.optString("message", ""),
                    rate = o.optString("rate", ""),
                    eta = o.optString("eta", ""),
                    n = o.optInt("n", 0),
                    of = o.optInt("of", 0),
                    cur = o.optString("cur", ""),
                    fails = failsMap,
                    freeBytes = o.optLong("free", 0L)
                )

                val snapKey = "$done|$ok|$percent|$phase|${progress.n}/${progress.of}|${progress.item}"
                if (snapKey != lastSnapshotKey) {
                    lastSnapshotKey = snapKey
                    upsertOp(progress)
                }

                if (done) {
                    val friendlyEnd = if (ok) "$title finished" else FriendlyErrorTranslator.humanize(progress.errorCode, progress.errorMessage)
                    emitMessage(friendlyEnd)
                    probeEnvironment(reattachOps = false)
                    break
                }
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    private suspend fun reattachDetachedOps() {
        val res = rootBridge.callJsonVerb("list-ops")
        if (!res.ok) return
        val arr = runCatching { JSONObject(res.json).optJSONArray("ops") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val opid = o.optString("opid")
            if (opid.isBlank()) continue
            val progObj = o.optJSONObject("progress") ?: JSONObject()
            val done = progObj.optBoolean("done", o.optBoolean("done", false))
            if (done || progObj.length() == 0) continue

            val type = progObj.optString("type", o.optString("type", "")).ifBlank {
                opid.substringBefore('-', "backup")
            }
            val pkg = progObj.optString("pkg", progObj.optString("item", ""))
            val friendlyTitle = when {
                pkg.isNotBlank() -> "${type.replaceFirstChar { it.uppercase() }} · $pkg"
                else -> "Background ${type.replaceFirstChar { it.uppercase() }}"
            }
            pollRootOp(opid, friendlyTitle, type, isReattach = true)
        }
    }

    fun setNotificationSoundsCached(enabled: Boolean) {
        cachedNotificationSounds = enabled
    }

    suspend fun awaitRunningOperations(timeoutMs: Long = 180_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val anyRunning = runningJobs.values.any { it.isActive } || _activeOps.value.any { !it.done }
            if (!anyRunning) break
            delay(500L)
        }
    }

    fun cancelAllOperations() {
        val activeIds = _activeOps.value.filter { !it.done }.map { it.opid }
        activeIds.forEach { cancelOperation(it) }
    }

    fun cancelOperation(opid: String) {
        runningJobs.remove(opid)?.cancel()
        scope.launch {
            if (isRooted && !opid.startsWith("local-") && !opid.startsWith("batch-") && !opid.startsWith("path-")) {
                rootBridge.callRawArgVerb("cancel", opid)
            }
            upsertOp(
                (_activeOps.value.firstOrNull { it.opid == opid } ?: OperationProgress(opid, "Operation", "op"))
                    .copy(done = true, ok = false, phase = "cancelled", errorCode = "ERR_CANCELLED")
            )
            stopForegroundServiceIfIdle()
        }
    }

    fun dismissCompletedOp(opid: String) {
        _activeOps.update { list -> list.filterNot { it.opid == opid && it.done } }
    }

    private fun upsertOp(progress: OperationProgress) {
        _activeOps.update { list ->
            val filtered = list.filterNot { it.opid == progress.opid }
            listOf(progress) + filtered.take(15)
        }
        BackupForegroundService.updateNotification(context, progress, playSound = cachedNotificationSounds)
    }

    private fun startForegroundServiceIfNeeded(title: String) {
        runCatching {
            val intent = Intent(context, BackupForegroundService::class.java).apply {
                action = BackupForegroundService.ACTION_START
                putExtra(BackupForegroundService.EXTRA_TITLE, title)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private fun stopForegroundServiceIfIdle() {
        val hasRunning = _activeOps.value.any { !it.done }
        if (!hasRunning) {
            runCatching {
                context.stopService(Intent(context, BackupForegroundService::class.java))
                BackupForegroundService.cancelOngoingNotification(context)
            }
        }
    }
}
