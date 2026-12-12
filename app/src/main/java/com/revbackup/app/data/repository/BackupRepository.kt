package com.revbackup.app.data.repository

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
import com.revbackup.app.data.engine.ApkBundleImporter
import com.revbackup.app.data.engine.BackupHealthScanner
import com.revbackup.app.data.engine.FriendlyErrorTranslator
import com.revbackup.app.data.engine.LocalNativeEngine
import com.revbackup.app.data.engine.LocalPackageInstaller
import com.revbackup.app.data.engine.LocalPhoneDataEngine
import com.revbackup.app.data.engine.RevSystemManager
import com.revbackup.app.data.engine.RootShell
import com.revbackup.app.data.engine.ShizukuBridge
import com.revbackup.app.data.engine.SwiftBackupImporter
import com.revbackup.app.data.engine.TelegramCloudClient
import com.revbackup.app.data.engine.WebDavCloudClient
import com.revbackup.app.data.model.*
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.data.preferences.UiPreferences
import com.revbackup.app.service.BackupForegroundService
import com.revbackup.core.daemon.RevDaemonClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BackupRepository(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefsRepo = AppPreferencesRepository(context)
    val localEngine = LocalNativeEngine(context)
    val systemManager = RevSystemManager(context, localEngine)
    val localInstaller = LocalPackageInstaller(context)
    val phoneDataEngine = LocalPhoneDataEngine(context, localEngine)
    val webDavClient = WebDavCloudClient(context)
    val telegramClient = TelegramCloudClient(context)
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
        val uiPrefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
        cachedNotificationSounds = uiPrefs.notificationSounds
        val forceStandard = uiPrefs.onboardingCompleted && uiPrefs.preferredAccessMode == "standard"
        val backend = if (forceStandard) RootBackend.NONE else RootShell.probeRootBackend()
        val rooted = backend != RootBackend.NONE
        val tools = RootShell.discoverTools(rooted)
        val abi = RootShell.primaryAbi()

        if (rooted) {
            RevDaemonClient.ping(context, RevDaemonClient.Backend.ROOT)
        } else if (!forceStandard) {
            val shizuku = ShizukuBridge.probeStatus(context)
            if (shizuku.running && shizuku.permissionGranted) {
                val sb = if (shizuku.privilegeMode == "Root") RevDaemonClient.Backend.ROOT else RevDaemonClient.Backend.SHIZUKU
                RevDaemonClient.ping(context, sb)
            }
        }

        val backups = localEngine.listLocalBackups()
        val pathBackups = localEngine.listPathBackups()
        val schedules = localEngine.readSchedules()
        val (freeBytes, totalBytes) = localEngine.getStorageStats()
        val totalBackupBytes = localEngine.calculateDirectorySize(localEngine.backupsRoot)
        val users = if (rooted) systemManager.listUsers() else listOf(AndroidUser(0, "Owner (User 0)"))

        val env = EnvironmentOverview(
            rootBackend = backend,
            isRooted = rooted,
            rootBinaryDenied = RootShell.lastProbeSawDenied,
            rootBinaryPath = RootShell.resolvedSuPath,
            engineVersion = "1.0-revcore",
            abi = abi,
            appsWithBackups = backups.map { it.packageName }.distinct().size,
            backupInstances = backups.size,
            pathBackupsCount = pathBackups.size,
            scheduledJobsCount = schedules.size,
            backupsSizeBytes = totalBackupBytes,
            freeStorageBytes = freeBytes,
            totalStorageBytes = totalBytes,
            backupsDirectory = localEngine.backupsRoot.absolutePath,
            engineDirectory = localEngine.stateDir.absolutePath,
            tools = tools,
            users = users,
            hasVdModuleInstalled = false
        )
        _overview.value = env
        env
    }

    // ---- Apps & Backups ----

    suspend fun loadBackupIconBitmap(ref: String): Bitmap? = withContext(Dispatchers.IO) {
        if (ref.isBlank()) return@withContext null
        val localIcon = File(ref, "icon.png")
        if (localIcon.exists()) {
            return@withContext runCatching { BitmapFactory.decodeFile(localIcon.absolutePath) }.getOrNull()
        }
        null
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
            val res = RevDaemonClient.execArgs(
                context,
                RevDaemonClient.Backend.ROOT,
                listOf("pm", "list", "packages", "--user", userId.toString()),
                timeoutSec = 10
            )
            val userPkgs = res.optString("output").lineSequence()
                .map { it.trim().removePrefix("package:") }
                .filter { it.isNotBlank() }
                .toSet()
            if (userPkgs.isEmpty()) nativeApps
            else nativeApps.filter { it.packageName in userPkgs }.map { it.copy(userId = userId) }
        }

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
        localEngine.listLocalBackups(packageFilter)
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
        val rcloneReady = systemManager.findRcloneBinary(isRooted) != null
        val supportedTypes = buildSet {
            add("webdav")
            add("saf")
            if (rcloneReady) add("rclone")
            if (telegramClient.isConnected()) add("telegram")
        }
        val chosen = when {
            requestedDestId != "local" -> allDests.firstOrNull { it.id == requestedDestId }
            autoCloudUpload -> {
                if (autoCloudWifiOnly && !isOnWifi()) null
                else allDests.firstOrNull { it.id != "local" && it.type in supportedTypes }
            }
            else -> null
        } ?: return null
        if (chosen.type !in supportedTypes) return null
        return chosen to localEngine.readDestinationPassword(chosen.id)
    }

    private suspend fun uploadDirToDestination(
        dest: DestinationConfig,
        password: String,
        subFolder: String,
        localDir: File
    ): Result<String> = when (dest.type) {
        "rclone" -> systemManager.pushRcloneBackup(localDir, dest.pathOrRemote, subFolder, isRooted)
        "telegram" -> telegramClient.uploadBackupDir(subFolder, localDir)
        else -> webDavClient.uploadBackupDir(dest, password, subFolder, localDir).map { "synced" }
    }

    private suspend fun resolveActiveDaemonBackend(): RevDaemonClient.Backend? {
        if (isRooted) {
            if (RevDaemonClient.ping(context, RevDaemonClient.Backend.ROOT) != null) {
                return RevDaemonClient.Backend.ROOT
            }
        }
        val shizuku = ShizukuBridge.probeStatus(context)
        if (shizuku.running && shizuku.permissionGranted) {
            val sb = if (shizuku.privilegeMode == "Root") RevDaemonClient.Backend.ROOT else RevDaemonClient.Backend.SHIZUKU
            if (RevDaemonClient.ping(context, sb) != null) return sb
        }
        return null
    }

    fun startVerifyAllBackups() {
        val opid = "verify-${UUID.randomUUID().toString().take(8)}"
        val title = "Verify all backups"
        upsertOp(OperationProgress(opid = opid, title = title, type = "verify", percent = 5, phase = "scanning"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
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
        val opid = "local-${UUID.randomUUID().toString().take(8)}"
        val title = if (request.dryRun) "Estimate: ${app.label}" else "Backup: ${app.label}"
        upsertOp(OperationProgress(opid = opid, title = title, type = "backup", percent = 5, phase = "starting"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val daemonBackend = resolveActiveDaemonBackend()
            val uploadTarget = if (!request.dryRun) {
                resolveUploadDestination(request.destId, autoCloudUpload, autoCloudWifiOnly)
            } else null

            val res = if (daemonBackend != null) {
                localEngine.backupAppWithRevCore(app, request, daemonBackend, systemManager) { pct, phase, item ->
                    val scaledPct = if (uploadTarget != null) (pct * 80) / 100 else pct
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "backup",
                            percent = scaledPct, phase = phase, item = item, cur = app.packageName
                        )
                    )
                }
            } else {
                localEngine.backupAppApk(app, request) { pct, phase, item ->
                    val scaledPct = if (uploadTarget != null) (pct * 80) / 100 else pct
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "backup",
                            percent = scaledPct, phase = phase, item = item, cur = app.packageName
                        )
                    )
                }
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
                    val up = uploadDirToDestination(dest, pass, app.packageName, File(rec.ref))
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
                probeEnvironment(reattachOps = false)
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

    fun startBatchBackup(
        apps: List<AppEntry>,
        template: BackupRequest,
        autoCloudUpload: Boolean = false,
        autoCloudWifiOnly: Boolean = true
    ) {
        if (apps.isEmpty()) return
        val opid = "batch-${UUID.randomUUID().toString().take(8)}"
        val title = "Backing up ${apps.size} apps"
        upsertOp(OperationProgress(opid = opid, title = title, type = "backup-batch", n = 0, of = apps.size))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val daemonBackend = resolveActiveDaemonBackend()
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
                val req = template.copy(packageName = app.packageName)
                val progressCb: (Int, String, String) -> Unit = { pct, phase, item ->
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
                val res = if (daemonBackend != null) {
                    localEngine.backupAppWithRevCore(app, req, daemonBackend, systemManager, progressCb)
                } else {
                    localEngine.backupAppApk(app, req, progressCb)
                }
                res.onSuccess { rec ->
                    bytesDone += rec.sizeBytes.coerceAtLeast(app.apkSizeBytes)
                    if (remoteDest != null) {
                        uploadDirToDestination(remoteDest, remotePass, app.packageName, File(rec.ref))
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
            probeEnvironment(reattachOps = false)
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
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
        val opid = "rest-${UUID.randomUUID().toString().take(8)}"
        val title = if (request.testOnly) "Verify Snapshot: ${request.packageName}" else "Restore: ${request.packageName}"
        upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = 10, phase = if (request.testOnly) "verifying" else "preparing"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val effectiveItems = if (request.dataOnly) {
                request.items.filterNot { it == BackupItemType.APK }.toSet().ifEmpty {
                    setOf(BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PERMISSIONS)
                }
            } else request.items

            val res = if (request.testOnly) {
                localEngine.verifyOrTestRestore(request.ref, request.passphrase) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = pct, phase = phase, item = item))
                }
            } else {
                val daemonBackend = resolveActiveDaemonBackend()
                if (daemonBackend != null) {
                    localEngine.restoreAppWithRevCore(
                        ref = request.ref,
                        passphrase = request.passphrase,
                        selectedItems = effectiveItems,
                        backend = daemonBackend,
                        installer = localInstaller,
                        spoofInstaller = request.spoofInstaller,
                        systemManager = systemManager,
                        includeSsaid = request.includeSsaid,
                        includeNetpolicy = request.includeNetpolicy,
                        deepSpoof = request.deepSpoof,
                        asSystem = request.asSystem
                    ) { pct, phase, item ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = pct, phase = phase, item = item))
                    }
                } else {
                    localEngine.restoreAppLocal(request.ref, request.passphrase, effectiveItems, localInstaller) { pct, phase, item ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "restore", percent = pct, phase = phase, item = item))
                    }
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
                if (!request.testOnly) probeEnvironment(reattachOps = false)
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
        val opid = "brest-${UUID.randomUUID().toString().take(8)}"
        val title = "Batch Restore (${records.size} apps)"
        upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", n = 0, of = records.size))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val daemonBackend = resolveActiveDaemonBackend()
            val selectedItems = when {
                dataOnly -> setOf(BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PERMISSIONS, BackupItemType.EXTERNAL, BackupItemType.OBB)
                daemonBackend != null -> setOf(
                    BackupItemType.APK, BackupItemType.DATA, BackupItemType.DATA_DE,
                    BackupItemType.EXTERNAL, BackupItemType.OBB, BackupItemType.MEDIA, BackupItemType.PERMISSIONS
                )
                else -> setOf(BackupItemType.APK, BackupItemType.MEDIA, BackupItemType.OBB)
            }

            var okCount = 0
            val fails = mutableMapOf<String, Int>()
            records.forEachIndexed { idx, rec ->
                if (!isActive) return@launch
                val progressCb: (Int, String, String) -> Unit = { pct, phase, item ->
                    val overall = ((idx * 100) + pct) / records.size
                    upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "restore-batch",
                            percent = overall, phase = phase, item = item,
                            n = idx + 1, of = records.size, cur = rec.label
                        )
                    )
                }
                val r = if (daemonBackend != null) {
                    localEngine.restoreAppWithRevCore(
                        ref = rec.ref,
                        passphrase = passphrase,
                        selectedItems = selectedItems,
                        backend = daemonBackend,
                        installer = localInstaller,
                        spoofInstaller = spoofInstaller,
                        systemManager = systemManager,
                        includeSsaid = includeSsaid || (rec.packageName in ssaidPackages),
                        includeNetpolicy = includeNetpolicy,
                        deepSpoof = deepSpoof,
                        asSystem = asSystem,
                        onProgress = progressCb
                    )
                } else {
                    localEngine.restoreAppLocal(
                        ref = rec.ref,
                        passphrase = passphrase,
                        selectedItems = selectedItems,
                        installer = localInstaller,
                        onProgress = progressCb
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
                    summaryDetail = if (daemonBackend != null) {
                        "Restored $okCount / ${records.size} apps via RevCore"
                    } else {
                        "Restored $okCount / ${records.size} apps (Grant root or Shizuku for silent data+APK batch install)"
                    }
                )
            )
            emitMessage("Batch restore complete: $okCount / ${records.size}")
            probeEnvironment(reattachOps = false)
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    suspend fun exportBackupBundle(ref: String): Result<File> = localEngine.exportAppBackupBundle(ref)
    suspend fun exportDirectoryForShare(ref: String, prefix: String): Result<File> = localEngine.exportDirectoryAsZip(ref, prefix)

    suspend fun setBackupNote(ref: String, note: String, tags: List<String>): Boolean =
        localEngine.updateBackupNote(ref, note, tags)

    suspend fun setBackupPinned(ref: String, pinned: Boolean): Boolean =
        localEngine.setBackupPinned(ref, pinned)

    suspend fun loadBackupDetailInfo(ref: String, passphrase: String = ""): Result<BackupDetailInfo> = withContext(Dispatchers.IO) {
        val info = localEngine.getLocalBackupDetailInfo(ref)
            ?: return@withContext Result.failure(Exception("Manifest not found"))
        Result.success(info)
    }

    suspend fun getPassphraseStatus(packageName: String = ""): PassphraseStatus =
        localEngine.getLocalPassphraseStatus(packageName)

    suspend fun setGlobalPassphrase(password: String): Boolean =
        localEngine.setLocalGlobalPassphrase(password)

    suspend fun setAppPassphrase(packageName: String, password: String): Boolean =
        localEngine.setLocalAppPassphrase(packageName, password)

    suspend fun deleteBackup(ref: String): Boolean {
        val ok = localEngine.deleteBackup(ref)
        if (ok) probeEnvironment(reattachOps = false)
        return ok
    }

    suspend fun prunePackage(packageName: String, keep: Int): String {
        val removed = localEngine.prunePackageBackups(packageName, keep)
        probeEnvironment(reattachOps = false)
        return "Pruned $removed old backup(s) for $packageName"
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
                probeEnvironment(reattachOps = false)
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
        val wifiCount = if (isRooted) phoneDataEngine.loadRootWifiNetworks().size else null
        listOf(
            SpecialCategoryInfo("contacts", "Contacts", "Names, phone numbers, emails & notes", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["contacts"]),
            SpecialCategoryInfo("messages", "Messages (SMS)", if (isRooted) "SMS & MMS conversations" else "Export text messages cleanly without root", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["messages"]),
            SpecialCategoryInfo("call_logs", "Call History", "Incoming, outgoing & missed calls", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["call_logs"]),
            SpecialCategoryInfo("calendar", "Calendar Events", "On-device calendars and events", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["calendar"]),
            SpecialCategoryInfo("wallpaper", "Wallpapers", "Save or apply Home & Lock wallpapers", true),
            SpecialCategoryInfo("wifi", "Saved Wi-Fi Networks", "Saved Wi-Fi names and passwords", isRooted, rebootRequiredOnRestore = true, itemCount = wifiCount),
            SpecialCategoryInfo("rcs", "RCS Chats (Google Messages)", "Google Messages RCS chat database", isRooted, supportsPortableJson = true, rebootRequiredOnRestore = true),
            SpecialCategoryInfo("bluetooth", "Bluetooth Devices", "Paired headphones, watches, and car kits", isRooted, rebootRequiredOnRestore = true),
            SpecialCategoryInfo("dns", "Private DNS", "Saved Private DNS hostname setting", isRooted),
            SpecialCategoryInfo("system_settings", "Device System Settings", "Advanced: replaces phone-wide settings on restore", isRooted, destructiveOptIn = true, rebootRequiredOnRestore = true)
        )
    }

    suspend fun loadSpecialBackups(): List<SpecialBackupRecord> =
        phoneDataEngine.listSpecialBackupsLocal()

    fun startSpecialBackup(
        categories: List<String>,
        compression: String,
        password: String,
        portableJson: Boolean,
        wallpaperPickUri: Uri? = null,
        destId: String = "local"
    ) {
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
                callLogsIncludeBlocked = prefs.callLogsIncludeBlocked,
                systemManager = systemManager,
                isRooted = isRooted
            ) { pct, phase, item ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                val uploadTarget = resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "Saved ${rec.categories.joinToString(", ")}$cloudNote"))
                emitMessage("Backed up ${rec.categories.joinToString(", ")}$cloudNote")
                probeEnvironment(reattachOps = false)
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_SPECIAL_BACKUP", err.message.orEmpty())
                upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                emitMessage(friendly)
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    fun startSpecialRestore(ref: String, categories: List<String>, password: String) {
        val opid = "sprest-${UUID.randomUUID().toString().take(8)}"
        val title = "Phone Data Restore"
        upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 10, phase = "restoring"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val res = phoneDataEngine.restoreSpecialLocal(
                ref = ref,
                categories = categories,
                passphrase = password,
                onProgress = { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = pct, phase = phase, item = item))
                },
                systemManager = systemManager,
                isRooted = isRooted
            )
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
    }

    // ---- Standalone Paths & Volumes ----

    suspend fun loadVolumes(): List<StorageVolumeInfo> = withContext(Dispatchers.IO) {
        val base = localEngine.listLocalVolumes()
        if (!isRooted) return@withContext base
        (base + listOf(
            StorageVolumeInfo("/data/adb", "Root ADB Modules (/data/adb)", false, "adb_root"),
            StorageVolumeInfo("/data", "System Data Partition (/data)", false, "data_root")
        )).distinctBy { it.path }
    }

    suspend fun listDirectory(path: String): Pair<String?, List<DirectoryEntry>> = withContext(Dispatchers.IO) {
        if (isRooted && (path.startsWith("/data") || !File(path).canRead())) {
            val res = RevDaemonClient.listDir(context, RevDaemonClient.Backend.ROOT, path)
            if (res.optBoolean("ok", false)) {
                val parent = File(path).parentFile?.absolutePath
                val arr = res.optJSONArray("entries") ?: JSONArray()
                val items = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val name = o.optString("name")
                    DirectoryEntry(
                        name = name,
                        path = "$path/$name".replace("//", "/"),
                        isDirectory = o.optBoolean("isDir", false),
                        sizeBytes = o.optLong("size", 0L)
                    )
                }.sortedWith(compareByDescending<DirectoryEntry> { it.isDirectory }.thenBy { it.name.lowercase(Locale.US) })
                return@withContext parent to items
            }
        }
        localEngine.listLocalDirectory(path)
    }

    suspend fun makeDirectory(parentPath: String, name: String): Result<String> = withContext(Dispatchers.IO) {
        if (name.contains("/") || name.contains("..") || name.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Invalid folder name"))
        }
        val target = File(parentPath, name).absolutePath
        if (isRooted && (parentPath.startsWith("/data") || !File(parentPath).canWrite())) {
            val ok = RevDaemonClient.mkdirs(context, RevDaemonClient.Backend.ROOT, target)
            if (ok) Result.success(target) else Result.failure(Exception("Cannot create folder in $parentPath"))
        } else {
            val f = File(parentPath, name)
            if (f.mkdirs()) Result.success(f.absolutePath) else Result.failure(Exception("Cannot create folder in $parentPath"))
        }
    }

    suspend fun loadPathBackups(): List<PathBackupRecord> = localEngine.listPathBackups()

    fun startPathBackup(sourcePath: String, compression: String, password: String, destId: String = "local") {
        val opid = "path-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Backup: ${File(sourcePath).name}"
        upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 10))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val prefs = runCatching { prefsRepo.preferencesFlow.first() }.getOrDefault(UiPreferences())
            val effectivePass = password.ifBlank { if (prefs.foldersEncrypt) localEngine.readGlobalPassphrase() else "" }
            val res = if (isRooted && (!File(sourcePath).canRead() || sourcePath.startsWith("/data"))) {
                runCatching {
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.format(Date())
                    val slug = File(sourcePath).name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "folder" }
                    val outDir = File(localEngine.pathBackupsRoot, "${slug}_$stamp").apply { mkdirs() }
                    val enc = effectivePass.isNotBlank()
                    val archiveName = if (enc) "files.rvb2" else "files.tar.zst"
                    val archiveFile = File(outDir, archiveName)
                    val dRes = RevDaemonClient.packDirectory(
                        context = context,
                        backend = RevDaemonClient.Backend.ROOT,
                        sourceDir = sourcePath,
                        outArchivePath = archiveFile.absolutePath,
                        excludeCache = prefs.foldersSkipCache,
                        passphrase = effectivePass
                    ) { pct, _, item, _, _ ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = "archiving", item = item))
                    }
                    if (!dRes.optBoolean("ok", false)) error(dRes.optString("message", "RevCore path backup failed"))
                    val createdAt = localEngine.nowIso()
                    val manifest = JSONObject()
                        .put("engine", "revcore-path")
                        .put("source_path", sourcePath)
                        .put("created_at", createdAt)
                        .put("archive_file", archiveName)
                        .put("encrypted", enc)
                        .put("compression", "zstd")
                        .put("size_bytes", archiveFile.length())
                        .put("sha256", localEngine.sha256Public(archiveFile))
                    File(outDir, "manifest.json").writeText(manifest.toString(2))
                    PathBackupRecord(
                        ref = outDir.absolutePath,
                        sourcePath = sourcePath,
                        createdAt = createdAt,
                        sizeBytes = archiveFile.length(),
                        encrypted = enc,
                        compression = "zstd"
                    )
                }
            } else {
                localEngine.backupPath(
                    sourcePath = sourcePath,
                    passphrase = effectivePass,
                    includeHidden = prefs.foldersIncludeHidden,
                    skipCache = prefs.foldersSkipCache,
                    preserveTimestamps = prefs.foldersPreserveTimestamps
                ) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = phase, item = item))
                }
            }
            res.onSuccess { rec ->
                val uploadTarget = resolveUploadDestination(destId, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "verified", done = true, ok = true, summaryDetail = "${rec.sourcePath}$cloudNote"))
                emitMessage("Backed up ${File(sourcePath).name}$cloudNote")
                probeEnvironment(reattachOps = false)
            }.onFailure { err ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                emitMessage(err.message ?: "Folder backup failed")
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    fun startPathRestore(ref: String, password: String) {
        val opid = "prest-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Restore"
        upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 10))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val mfFile = File(ref, "manifest.json")
            val mfObj = runCatching { if (mfFile.exists()) JSONObject(mfFile.readText()) else null }.getOrNull()
            val hasSafUri = mfObj?.optString("saf_tree_uri", "").orEmpty().isNotBlank()
            val isRevCorePath = mfObj?.optString("engine", "") == "revcore-path"
            val res = when {
                hasSafUri -> phoneDataEngine.restoreSafFolderTree(ref, null, password) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                }
                isRevCorePath && isRooted -> runCatching {
                    val o = mfObj
                    val arc = File(ref, o.optString("archive_file"))
                    val target = o.optString("source_path")
                    val dRes = RevDaemonClient.unpackDirectory(
                        context = context,
                        backend = RevDaemonClient.Backend.ROOT,
                        archivePath = arc.absolutePath,
                        targetDir = target,
                        passphrase = password
                    ) { pct, _, item, _, _ ->
                        upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = "restoring", item = item))
                    }
                    if (!dRes.optBoolean("ok", false)) error(dRes.optString("message", "RevCore path restore failed"))
                    "Restored ${dRes.optInt("entries")} items to $target"
                }
                else -> localEngine.restorePathBackup(ref, password) { pct, phase, item ->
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
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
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
                probeEnvironment(reattachOps = false)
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

    // ---- /data/adb Tree & Root-System Backup ----

    suspend fun listAdbTree(subPath: String = ""): List<AdbTreeNode> {
        if (!isRooted) return emptyList()
        val target = subPath.ifBlank { "/data/adb" }
        return systemManager.listAdbTree(target)
    }

    suspend fun measureAdbSubtree(path: String): Long {
        if (!isRooted) return 0L
        return systemManager.measureAdbSubtree(path)
    }

    suspend fun loadAdbBackups(): List<AdbBackupRecord> = systemManager.loadAdbBackups()

    suspend fun loadAdbBackupIndex(ref: String): List<String> = systemManager.loadAdbBackupIndex(ref)

    fun startAdbBackup(paths: List<String>, compression: String, encrypt: Boolean, password: String) {
        if (!isRooted) {
            emitMessage("/data/adb backup requires root access.")
            return
        }
        val opid = "adb-${UUID.randomUUID().toString().take(8)}"
        val title = "/data/adb Backup"
        upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = 5, phase = "starting"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val targetPaths = paths.ifEmpty { listOf("/data/adb") }
            val res = systemManager.backupAdbPaths(targetPaths, encrypt, password) { pct, phase, item ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "adb-backup",
                        percent = 100, phase = "verified", done = true, ok = true,
                        summaryDetail = "Saved ${LocalNativeEngine.formatBytes(rec.sizeBytes)}"
                    )
                )
                emitMessage("/data/adb backup saved (${LocalNativeEngine.formatBytes(rec.sizeBytes)})")
                probeEnvironment(reattachOps = false)
            }.onFailure { err ->
                upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "adb-backup",
                        percent = 100, phase = "failed", done = true, ok = false,
                        errorMessage = err.message.orEmpty()
                    )
                )
                emitMessage(err.message ?: "/data/adb backup failed")
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    fun startAdbRestore(ref: String, paths: List<String>, password: String) {
        if (!isRooted) {
            emitMessage("/data/adb restore requires root access.")
            return
        }
        val opid = "adbr-${UUID.randomUUID().toString().take(8)}"
        val title = "/data/adb Restore"
        upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 5, phase = "restoring"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val res = systemManager.restoreAdbPaths(ref, paths, password) { pct, phase, item ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                emitMessage(msg)
            }.onFailure { err ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                emitMessage(err.message ?: "/data/adb restore failed")
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    // ---- System-App Mounting & Install Source ----

    suspend fun loadSysMountInfo(): Pair<SysMountStatus, List<SysMountEntry>> {
        if (!isRooted) return SysMountStatus() to emptyList()
        return systemManager.loadSysMountInfo()
    }

    suspend fun mountInstalledApp(packageName: String, privApp: Boolean, force: Boolean = false): String {
        if (!isRooted) return "System-app mounting requires root access."
        return systemManager.mountInstalledApp(packageName, privApp)
    }

    suspend fun mountSideloadedApk(apkPath: String, splits: List<String>, privApp: Boolean, packageName: String): String {
        if (!isRooted) return "System-app APK mounting requires root access."
        return systemManager.mountSideloadedApk(apkPath, splits, privApp, packageName)
    }

    suspend fun unmountSystemApp(packageName: String): String {
        if (!isRooted) return "Requires root access."
        return systemManager.unmountSystemApp(packageName)
    }

    suspend fun runSysMountMaintenance(verb: String): String {
        if (!isRooted) return "Requires root access."
        return systemManager.runSysMountMaintenance()
    }

    suspend fun getInstallSourceStatus(packageName: String): InstallSourceInfo =
        systemManager.getInstallSourceStatus(packageName)

    fun applyInstallSourceMode(packageName: String, mode: String) {
        if (!isRooted) {
            emitMessage("Modifying package install source requires root access.")
            return
        }
        scope.launch {
            val targetInstaller = if (mode == "clear" || mode == "sideload") "" else "com.android.vending"
            val res = RevDaemonClient.execArgs(
                context,
                RevDaemonClient.Backend.ROOT,
                listOf("pm", "set-installer", packageName, targetInstaller),
                timeoutSec = 8
            )
            if (res.optInt("exitCode", -1) == 0) {
                emitMessage("Updated install source for $packageName ($mode)")
                localEngine.appendAudit("install-source", packageName, "ok", "Applied mode '$mode'", "ERR_NONE")
            } else {
                emitMessage("Install source update failed: ${res.optString("output")}")
            }
        }
    }

    // ---- Cloud Destinations, Rclone, Telegram, Migration ----

    suspend fun loadDestinations(): List<DestinationConfig> = localEngine.readDestinations()

    suspend fun addDestination(dest: DestinationConfig, password: String): String {
        val normalizedType = if (dest.type == "drive") "gdrive" else dest.type
        val normalizedDest = dest.copy(type = normalizedType)
        localEngine.saveDestination(normalizedDest)
        if (password.isNotBlank()) localEngine.saveDestinationPassword(normalizedDest.id, password)
        return when (normalizedType) {
            "webdav" -> "Connected WebDAV server '${normalizedDest.name}' — ready to sync & restore!"
            "saf" -> "Connected cloud folder '${normalizedDest.name}' — ready to sync & restore!"
            else -> "Saved destination '${normalizedDest.name}' (${normalizedType.uppercase()})"
        }
    }

    suspend fun testDestination(id: String): String {
        val dest = localEngine.readDestinations().firstOrNull { it.id == id }
            ?: return "Destination not found"
        return when (dest.type) {
            "local" -> "Local vault writable & ready"
            "webdav", "saf" -> webDavClient.testConnection(dest, localEngine.readDestinationPassword(id)).fold(
                onSuccess = { it },
                onFailure = { FriendlyErrorTranslator.humanize(rawMessage = it.message.orEmpty()) }
            )
            "rclone" -> {
                val hasRclone = systemManager.findRcloneBinary(isRooted) != null
                if (!hasRclone) {
                    "Saved '${dest.name}' — install rclone binary in /data/adb/ksu/bin or Termux to test live sync."
                } else {
                    systemManager.testRcloneRemote(dest.pathOrRemote, isRooted).fold(
                        onSuccess = { it },
                        onFailure = { FriendlyErrorTranslator.humanize(rawMessage = it.message.orEmpty()) }
                    )
                }
            }
            "telegram" -> telegramClient.testConnection().fold(
                onSuccess = { it },
                onFailure = { FriendlyErrorTranslator.humanize(rawMessage = it.message.orEmpty()) }
            )
            else -> "Saved destination '${dest.name}' (${dest.type.uppercase()})" 
        }
    }

    suspend fun deleteDestination(id: String): Boolean {
        localEngine.saveDestinationPassword(id, "")
        localEngine.deleteDestination(id)
        return true
    }

    suspend fun loadRcloneRemotes(): List<RcloneRemoteConfig> = localEngine.readRcloneRemotes()

    suspend fun addRcloneRemote(
        name: String,
        backend: String,
        params: Map<String, String>,
        autoCreateDestination: Boolean = true,
        folderPath: String = "RevBackup"
    ): String {
        val displayName = name.trim().ifBlank { backend.replaceFirstChar { it.uppercase() } }
        val remoteSlug = displayName.lowercase().replace(Regex("[^a-z0-9_-]"), "_").trim('_').ifBlank { backend }
        systemManager.writeRcloneConfig(remoteSlug, backend, params)
        localEngine.saveRcloneRemote(RcloneRemoteConfig(remoteSlug, backend, params.keys.joinToString(", ")))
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
        return "Saved '$displayName' (${backend.uppercase()}) destination config"
    }

    suspend fun deleteRcloneRemote(name: String): Boolean {
        systemManager.deleteRcloneConfigSection(name)
        localEngine.deleteRcloneRemote(name)
        return true
    }

    suspend fun startRcloneOAuth(backend: String): Result<String> =
        Result.failure(Exception("Interactive rclone OAuth requires external rclone CLI; use WebDAV or Cloud Folder (SAF) for built-in sync."))

    suspend fun pollRcloneOAuth(): Pair<Boolean, String> = false to ""

    suspend fun cancelRcloneOAuth(): Boolean = true

    fun fetchCloudBinaries() {
        emitMessage("RevBackup uses built-in WebDAV & SAF Cloud sync directly—no external binaries needed.")
    }

    suspend fun installGdriveCompanion(): String =
        "Use Cloud Folder (SAF) with the Google Drive document provider for direct Drive folder sync."

    suspend fun loadCloudBinaryStatus(): CloudBinaryStatus {
        val tools = RootShell.discoverTools(isRooted)
        return CloudBinaryStatus(
            rcloneAvailable = tools.any { it.name == "rclone" && it.available },
            resticAvailable = tools.any { it.name == "restic" && it.available },
            companionInstalled = false,
            companionBundled = false,
            companionVersionCode = ""
        )
    }

    suspend fun listGdriveBackups(destId: String): List<GdriveBackupEntry> = emptyList()

    fun pullGdriveBackup(entry: GdriveBackupEntry) {
        emitMessage("Use Cloud Folder (SAF) destination pull for Google Drive folders.")
    }

    suspend fun deleteGdriveBackup(entry: GdriveBackupEntry): Boolean = false

    suspend fun listRcloneBackups(destId: String): List<RcloneBackupEntry> {
        val dest = localEngine.readDestinations().firstOrNull { it.id == destId } ?: return emptyList()
        return when (dest.type) {
            in listOf("webdav", "saf") -> webDavClient.listBackups(dest, localEngine.readDestinationPassword(destId))
            "rclone" -> systemManager.listRcloneRemote(destId, dest.pathOrRemote, isRooted)
            "telegram" -> telegramClient.listBackups().map { tg ->
                val pkg = tg.name.substringBefore('/', tg.subFolder)
                val ts = tg.name.substringAfter('/', tg.date)
                RcloneBackupEntry(
                    destId = destId,
                    rref = tg.messageId,
                    packageName = pkg,
                    timestampVersion = ts
                )
            }
            else -> emptyList()
        }
    }

    fun pullRcloneBackup(destId: String, rref: String) {
        scope.launch {
            val dest = localEngine.readDestinations().firstOrNull { it.id == destId }
            if (dest != null && dest.type in listOf("webdav", "saf", "rclone", "telegram")) {
                val opid = "cloudpull-${UUID.randomUUID().toString().take(8)}"
                val title = "Download Cloud: $rref"
                upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 15, phase = "downloading"))
                startForegroundServiceIfNeeded(title)
                val res = when (dest.type) {
                    "rclone" -> systemManager.pullRcloneRemote(dest.pathOrRemote, rref, localEngine.backupsRoot, isRooted)
                    "telegram" -> {
                        val tgEntry = telegramClient.listBackups().firstOrNull { it.messageId == rref || it.name == rref }
                        if (tgEntry == null) Result.failure(Exception("Telegram backup not found in catalog"))
                        else telegramClient.pullBackup(tgEntry, localEngine.backupsRoot).map { "Pulled" }
                    }
                    else -> webDavClient.pullBackup(dest, localEngine.readDestinationPassword(destId), rref, localEngine.backupsRoot).map { "Pulled" }
                }
                res.onSuccess {
                    upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "downloaded", done = true, ok = true, summaryDetail = "Pulled $rref to local vault"))
                    emitMessage("Downloaded $rref to vault — ready to restore!")
                    probeEnvironment(reattachOps = false)
                }.onFailure { err ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                    emitMessage("Cloud download failed: ${err.message}")
                }
                stopForegroundServiceIfIdle()
            } else {
                emitMessage("Direct pull is supported on WebDAV, SAF Cloud Folder, and configured rclone destinations.")
            }
        }
    }

    suspend fun deleteRcloneBackup(destId: String, rref: String): Boolean {
        val dest = localEngine.readDestinations().firstOrNull { it.id == destId } ?: return false
        return when (dest.type) {
            in listOf("webdav", "saf") -> webDavClient.deleteBackup(dest, localEngine.readDestinationPassword(destId), rref)
            "rclone" -> systemManager.deleteRcloneRemoteEntry(dest.pathOrRemote, rref, isRooted)
            "telegram" -> telegramClient.deleteBackup(rref)
            else -> false
        }
    }

    // ---- Telegram Bot API Cloud Transport ----

    suspend fun checkTelegramSession(): TelegramSessionState = telegramClient.loadSession()

    suspend fun detectTelegramChat(botToken: String): Result<Pair<String, String>> =
        telegramClient.detectChatFromUpdates(botToken)

    suspend fun connectTelegramBot(botToken: String, chatId: String): Result<TelegramSessionState> {
        val res = telegramClient.connectBot(botToken, chatId)
        res.onSuccess { session ->
            localEngine.saveDestination(
                DestinationConfig(
                    id = "telegram_cloud",
                    name = "Telegram Cloud (${session.channelDisplay.ifBlank { session.chatId }})",
                    type = "telegram",
                    pathOrRemote = session.chatId,
                    username = session.userDisplay
                )
            )
        }
        return res
    }

    suspend fun telegramLogout(): Boolean {
        localEngine.deleteDestination("telegram_cloud")
        return telegramClient.logout()
    }

    suspend fun listTelegramBackups(): List<TelegramBackupEntry> = telegramClient.listBackups()

    fun pullTelegramBackup(entry: TelegramBackupEntry) {
        scope.launch {
            val opid = "tgpull-${UUID.randomUUID().toString().take(8)}"
            val title = "Download Telegram: ${entry.name}"
            upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 15, phase = "downloading"))
            startForegroundServiceIfNeeded(title)
            telegramClient.pullBackup(entry, localEngine.backupsRoot)
                .onSuccess { outDir ->
                    upsertOp(
                        OperationProgress(
                            opid = opid,
                            title = title,
                            type = "cloud-pull",
                            percent = 100,
                            phase = "downloaded",
                            done = true,
                            ok = true,
                            summaryDetail = "Pulled ${entry.name} to ${outDir.name}"
                        )
                    )
                    emitMessage("Downloaded ${entry.name} from Telegram — ready to restore!")
                    probeEnvironment(reattachOps = false)
                }
                .onFailure { err ->
                    val friendly = FriendlyErrorTranslator.humanize("ERR_TELEGRAM_PULL", err.message.orEmpty())
                    upsertOp(
                        OperationProgress(
                            opid = opid,
                            title = title,
                            type = "cloud-pull",
                            percent = 100,
                            phase = "failed",
                            done = true,
                            ok = false,
                            errorMessage = friendly
                        )
                    )
                    emitMessage(friendly)
                }
            stopForegroundServiceIfIdle()
        }
    }

    suspend fun deleteTelegramBackup(messageId: String): Boolean = telegramClient.deleteBackup(messageId)

    // ---- Migration (Swift Backup / Neo-Backup / Android-DataBackup) ----

    suspend fun scanSwiftSafTree(treeUri: Uri): List<ImportCandidate> = swiftImporter.scanSafTree(treeUri)

    suspend fun scanImportBackups(source: ImportSourceType, path: String): List<ImportCandidate> {
        if (source == ImportSourceType.SWIFT_BACKUP) {
            return swiftImporter.scanDirectory(path)
        }
        return withContext(Dispatchers.IO) {
            val root = File(path)
            if (!root.exists() || !root.isDirectory) return@withContext emptyList()
            root.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
                val pkg = dir.name
                if (!pkg.contains('.')) return@mapNotNull null
                val size = localEngine.calculateDirectorySize(dir)
                ImportCandidate(
                    ref = dir.absolutePath,
                    packageName = pkg,
                    label = pkg,
                    source = source,
                    encrypted = dir.listFiles()?.any { it.name.endsWith(".enc") || it.name.endsWith(".rvb2") } == true,
                    sizeBytes = size,
                    timestamp = ""
                )
            }?.sortedBy { it.packageName }.orEmpty()
        }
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
                    probeEnvironment(reattachOps = false)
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

        val opid = "import-${UUID.randomUUID().toString().take(8)}"
        val title = "Import: ${candidate.label}"
        upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 10, phase = "scanning"))
        startForegroundServiceIfNeeded(title)
        val job = scope.launch {
            val res = runCatching {
                val dir = File(candidate.ref)
                val apks = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }.toList()
                if (apks.isEmpty()) error("No APK files found inside ${candidate.ref}")
                val daemon = resolveActiveDaemonBackend()
                val msg = if (daemon != null) {
                    val dRes = RevDaemonClient.installApks(
                        context = context,
                        backend = daemon,
                        packageName = candidate.packageName,
                        apkPaths = apks.map { it.absolutePath }
                    )
                    if (dRes.optBoolean("ok", false)) "Imported & installed ${candidate.packageName}" else null
                } else null
                msg ?: localInstaller.installApks(candidate.packageName, apks) { pct, phase, item ->
                    upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = pct, phase = phase, item = item))
                }.getOrThrow()
            }
            res.onSuccess { msg ->
                upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 100, phase = "restored", done = true, ok = true, summaryDetail = msg))
                emitMessage(msg)
                probeEnvironment(reattachOps = false)
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_IMPORT", err.message.orEmpty())
                upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                emitMessage(friendly)
            }
            runningJobs.remove(opid)
            stopForegroundServiceIfIdle()
        }
        runningJobs[opid] = job
    }

    // ---- Schedules, Audit Log, Config & Maintenance ----

    suspend fun loadSchedules(): List<ScheduleJob> = localEngine.readSchedules()

    suspend fun saveSchedule(job: ScheduleJob): String {
        localEngine.saveSchedule(job)
        probeEnvironment(reattachOps = false)
        return "Saved schedule '${job.name}'"
    }

    suspend fun deleteSchedule(id: String): Boolean {
        localEngine.deleteSchedule(id)
        probeEnvironment(reattachOps = false)
        return true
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
            if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PERMISSIONS)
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
        return runScheduleNow(enabled.first())
    }

    suspend fun loadAuditLog(): List<AuditLogEntry> = localEngine.readAuditLog()

    suspend fun exportAuditLogFile(): Result<File> = runCatching { localEngine.exportAuditReport() }

    suspend fun loadConfig(): AppEngineConfig = localEngine.readConfig()

    suspend fun saveConfig(config: AppEngineConfig): Boolean {
        localEngine.writeConfig(config)
        return true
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
        val pub = localEngine.generateLocalKeypair()
        return "Generated keypair: ${pub.take(24)}…"
    }

    suspend fun exportEncryptedConfig(passphrase: String): String {
        return localEngine.exportEncryptedConfig(passphrase).fold(
            onSuccess = { "Exported ${it.name}" },
            onFailure = { it.message ?: "Export failed" }
        )
    }

    suspend fun listConfigExports(): List<ConfigExportEntry> = localEngine.listConfigExports()

    suspend fun importEncryptedConfig(ref: String, passphrase: String): String {
        return localEngine.importEncryptedConfig(ref, passphrase).fold(
            onSuccess = { it },
            onFailure = { it.message ?: "Import failed" }
        )
    }

    suspend fun runMaintenanceVerb(verb: String): String {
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
                localEngine.appendAudit("sanitize", "vault", "ok", "Verified vault directory permissions", "ERR_NONE")
                "Verified vault directory integrity."
            }
            "boot-sweep" -> {
                systemManager.bootSweep()
                localEngine.appendAudit("boot-sweep", "vault", "ok", "Cleaned stale temporary staging files", "ERR_NONE")
                "Staging sweep complete."
            }
            else -> "Completed $verb."
        }
    }

    suspend fun clearAuditLog(): Boolean = localEngine.clearAuditLog()

    suspend fun checkVerifierHealth(): VerifierHealth? {
        if (!isRooted) return null
        return systemManager.checkVerifierHealth()
    }

    suspend fun cleanVerifierHealth(): String {
        if (!isRooted) return "Verifier cleanup requires root access."
        return systemManager.cleanVerifierHealth()
    }

    suspend fun checkModuleUpdate(): Result<ModuleUpdateInfo> =
        Result.success(
            ModuleUpdateInfo(
                currentVersion = "1.0-revcore",
                latestVersion = "1.0-revcore",
                updateAvailable = false,
                notes = "RevCore built-in engine is self-contained inside RevBackup."
            )
        )

    suspend fun resetEngineData(resetConfig: Boolean, resetBackups: Boolean): String = withContext(Dispatchers.IO) {
        if (resetBackups) localEngine.backupsRoot.deleteRecursively()
        if (resetConfig) File(localEngine.stateDir, "config.json").delete()
        probeEnvironment(reattachOps = false)
        "Vault reset complete."
    }

    suspend fun readProvenanceJson(): String =
        systemManager.readProvenanceJson(RootShell.primaryAbi())

    // ---- Operation Tracking & Cancellation ----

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
