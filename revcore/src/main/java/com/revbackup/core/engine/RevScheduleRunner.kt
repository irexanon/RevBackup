package com.revbackup.core.engine

import kotlinx.coroutines.delay
import java.util.UUID

import android.content.Context
import android.content.pm.ApplicationInfo
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import android.os.Build
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.api.RevResult
import com.revbackup.core.api.RevScheduleFacade
import com.revbackup.core.api.SchedulePlannerMath
import com.revbackup.core.api.ScheduleTickSummary
import com.revbackup.core.model.*
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.privilege.SecurityValidators
import com.revbackup.core.system.RevSystemManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Owns ALL scheduled backup logic inside `:revcore`:
 * schedule CRUD, due-window calculation, charging/Wi-Fi/battery/thermal gating,
 * app/phone-data/folder scheduled runs, retention pruning, and auto-backup-on-install diffing.
 */
internal class RevScheduleRunner(
    private val env: EngineEnvironment,
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine,
    private val appEngine: RevAppBackupEngine,
    private val phoneDataEngine: RevPhoneDataEngine,
    private val systemManager: RevSystemManager,
    private val cloudCoordinator: RevCloudCoordinator,
    private val backupCoordinator: RevBackupRestoreCoordinator,
    private val specialCoordinator: RevSpecialAndPathCoordinator,
    private val tracker: RevOperationTracker,
    private val loadAppsProvider: suspend (Int) -> Pair<List<AppEntry>, List<BackupRecord>>,
    private val isRootedProvider: () -> Boolean
) : RevScheduleFacade {

    private val isRooted: Boolean get() = isRootedProvider()

    override suspend fun loadScheduleRuns(limit: Int): RevResult<List<ScheduleRunRecord>> = RevResult.catching {
        store.readScheduleRuns(limit)
    }

    override suspend fun loadSchedules(): RevResult<List<ScheduleJob>> =
        RevResult.catching { store.readSchedules() }

    override suspend fun saveSchedule(job: ScheduleJob): RevResult<String> = RevResult.catching {
        val nextAt = SchedulePlannerMath.nextTriggerTimeMillis(job) ?: 0L
        store.saveSchedule(job.copy(nextRunAtMs = nextAt))
        "Saved schedule '${job.name}'"
    }

    override suspend fun deleteSchedule(id: String): RevResult<Boolean> = RevResult.catching {
        store.deleteSchedule(id)
        true
    }

    override suspend fun reorderSchedules(orderedIds: List<String>): RevResult<Boolean> = RevResult.catching {
        store.reorderSchedules(orderedIds)
        true
    }

    override suspend fun runScheduleNow(job: ScheduleJob, appTags: Map<String, List<String>>): RevResult<String> =
        RevResult.catching {
            val cfg = store.readConfig()
            val effectiveTags = appTags.ifEmpty { env.readHostPrefs().appTags }
            if (job.action.equals("restore", ignoreCase = true)) {
                return@catching triggerScheduledRestore(job, effectiveTags, cfg.favoritePackages, awaitCompletion = false)
            }
            when (job.category) {
                "phone_data" -> {
                    val cats = job.items.ifEmpty { listOf("messages", "contacts", "call_logs", "calendar", "wallpapers") }
                    specialCoordinator.startSpecialBackup(cats, "", job.destId)
                    store.saveSchedule(job.copy(lastRun = store.nowIso()))
                    return@catching "Running phone data backup (${cats.size} categories)…"
                }
                "wifi" -> {
                    if (!isRooted) return@catching "Wi-Fi backup requires Root access."
                    specialCoordinator.startSpecialBackup(listOf("wifi"), "", job.destId)
                    store.saveSchedule(job.copy(lastRun = store.nowIso()))
                    return@catching "Running Wi-Fi networks backup…"
                }
                "wallpapers" -> {
                    specialCoordinator.startSpecialBackup(listOf("wallpaper"), "", job.destId)
                    store.saveSchedule(job.copy(lastRun = store.nowIso()))
                    return@catching "Running wallpapers backup…"
                }
                "folders" -> {
                    val path = job.folderPath.trim()
                    if (path.isBlank()) return@catching "No folder configured on '${job.name}'."
                    if (path.startsWith("content://")) {
                        specialCoordinator.startSafPathBackup(Uri.parse(path), "", job.destId)
                    } else {
                        specialCoordinator.startPathBackup(path, cfg.compression, "", job.destId)
                    }
                    store.saveSchedule(job.copy(lastRun = store.nowIso()))
                    return@catching "Running folder backup for $path…"
                }
                "app_config" -> {
                    val labelCfg = cfg.appLabelConfigs.firstOrNull { it.id == job.configId }
                        ?: cfg.appLabelConfigs.firstOrNull { it.labelName.equals(job.tagFilter, ignoreCase = true) }
                        ?: return@catching "App Config '${job.configId.ifBlank { job.name }}' not found."
                    val (apps, _) = loadAppsProvider(0)
                    val targets = selectAppsForLabelConfig(apps, labelCfg, effectiveTags, cfg.favoritePackages)
                    if (targets.isEmpty()) return@catching "No installed apps matched config '${labelCfg.name}'."
                    backupCoordinator.startBatchBackup(
                        apps = targets,
                        template = buildRequestFromLabelConfig(labelCfg, job.destId, cfg)
                    )
                    store.saveSchedule(job.copy(lastRun = store.nowIso()))
                    return@catching "Running config '${labelCfg.name}' for ${targets.size} app(s)…"
                }
            }
            val (apps, _) = loadAppsProvider(0)
            val targets = selectTargetApps(apps, job, effectiveTags, cfg.favoritePackages)
            if (targets.isEmpty()) return@catching "No installed apps matched '${job.name}'."
            val items = resolveItems(job.items, isRooted)
            val mode = BackupMode.entries.firstOrNull { it.apiKey.equals(job.mode, ignoreCase = true) } ?: BackupMode.FULL
            val codec = CompressionCodec.entries.firstOrNull { it.apiKey.equals(cfg.compression, ignoreCase = true) }
                ?: if (isRooted) CompressionCodec.ZSTD else CompressionCodec.GZIP
            backupCoordinator.startBatchBackup(
                apps = targets,
                template = BackupRequest(
                    packageName = "",
                    mode = mode,
                    compression = codec,
                    items = items,
                    destId = job.destId,
                    verify = cfg.verifyByDefault,
                    manual = false,
                    multipleBackupStrategy = cfg.multipleBackupStrategy,
                    perPartSizeLimits = cfg.perPartSizeLimits,
                    includeMagiskDenyList = cfg.includeMagiskDenyList
                )
            )
            store.saveSchedule(job.copy(lastRun = store.nowIso()))
            "Running '${job.name}' for ${targets.size} app(s)…"
        }

    override suspend fun runScheduledTick(
        isCharging: Boolean,
        isOnWifi: Boolean,
        batteryPercent: Int,
        trigger: String,
        tempTenthsC: Int
    ): RevResult<ScheduleTickSummary> = RevResult.catching {
        val autoBackedUp = checkNewInstalledPackages()
        val enabled = store.readSchedules().filter {
            it.enabled && (it.action.equals("backup", ignoreCase = true) || it.action.equals("restore", ignoreCase = true))
        }.sortedBy { it.sortOrder }
        if (trigger == "manual") {
            if (enabled.isEmpty()) {
                return@catching ScheduleTickSummary(0, 0, 0, autoBackedUp, "No active schedule found. Turn on a schedule first.")
            }
            val msg = runScheduleNow(enabled.first()).getOrNull() ?: "Triggered schedule"
            return@catching ScheduleTickSummary(1, 1, 0, autoBackedUp, msg)
        }

        val cfg = store.readConfig()
        val nowCal = Calendar.getInstance()
        val nowMs = nowCal.timeInMillis
        val dayOfWeek = nowCal.get(Calendar.DAY_OF_WEEK) - 1
        var ran = 0
        var skipped = 0

        for (job in enabled) {
            val retryDue = SchedulePlannerMath.isRetryDue(job, nowMs)
            val dayMatches = job.days.isEmpty() || job.days.contains(dayOfWeek)
            if (!retryDue && (!dayMatches || !isScheduleDue(job, nowCal))) continue

            val blockPair: Pair<String, String>? = when {
                cfg.thermalThrottle && tempTenthsC >= 440 ->
                    SchedulePlannerMath.BLOCK_HOT_DEVICE to "Device temperature ${tempTenthsC / 10.0}°C exceeds safe backup threshold"
                job.requireWifi && !isOnWifi ->
                    SchedulePlannerMath.BLOCK_NO_WIFI to "Waiting for Wi-Fi connection"
                job.requireCharging && !isCharging ->
                    SchedulePlannerMath.BLOCK_NOT_CHARGING to "Waiting for charger"
                batteryPercent < job.minBattery ->
                    SchedulePlannerMath.BLOCK_LOW_BATTERY to "Battery $batteryPercent% below ${job.minBattery}% minimum"
                (job.category == "wifi" || (job.category == "phone_data" && "wifi" in job.items)) && !isRooted ->
                    SchedulePlannerMath.BLOCK_WIFI_PRIVILEGED to "Wi-Fi backup requires Root access"
                job.category == "phone_data" && "messages" in job.items &&
                    ContextCompat.checkSelfPermission(env.appContext, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED ->
                    SchedulePlannerMath.BLOCK_MISSING_PERMISSIONS to "Grant SMS permission in RevBackup to run scheduled messages backup"
                else -> null
            }
            if (blockPair != null) {
                val (blockCode, detail) = blockPair
                val nextAt = SchedulePlannerMath.nextTriggerTimeMillis(job, nowMs) ?: 0L
                store.saveSchedule(
                    job.copy(
                        lastRunStatus = "blocked",
                        lastBlockReason = blockCode,
                        nextRunAtMs = nextAt
                    )
                )
                runCatching {
                    store.indexRepository.recordScheduleNotice(
                        scheduleId = job.id,
                        title = job.name,
                        status = "blocked",
                        blockReason = blockCode,
                        detail = detail
                    )
                }
                store.appendAudit("scheduler-gated", job.name, "skipped", "Deferred ($blockCode: $detail)", "ERR_GATED")
                skipped++
                continue
            }

            val startedAt = System.currentTimeMillis()
            var attempts = 0
            var lastErr: Throwable? = null
            var succeeded = false
            while (attempts < 3 && !succeeded) {
                attempts++
                val attemptRes = runCatching { executeScheduledJobSync(job) }
                if (attemptRes.isSuccess) {
                    succeeded = true
                } else {
                    lastErr = attemptRes.exceptionOrNull()
                    if (attempts < 3) delay(attempts * 2_000L)
                }
            }
            val durationMs = System.currentTimeMillis() - startedAt
            val nowIsoStr = store.nowIso()
            if (succeeded) {
                val updated = job.copy(
                    lastRun = nowIsoStr,
                    lastRunStatus = "ok",
                    lastBlockReason = "",
                    consecutiveFailures = 0
                )
                val nextAt = SchedulePlannerMath.nextTriggerTimeMillis(updated, System.currentTimeMillis()) ?: 0L
                store.saveSchedule(updated.copy(nextRunAtMs = nextAt))
                runCatching {
                    store.indexRepository.recordScheduleNotice(
                        scheduleId = job.id,
                        title = job.name,
                        status = "ok",
                        blockReason = "",
                        detail = "Completed in ${durationMs}ms (attempt $attempts)"
                    )
                }
                ran++
            } else {
                val fails = job.consecutiveFailures + 1
                val retryPending = fails < SchedulePlannerMath.MAX_RETRY_ATTEMPTS
                val status = if (retryPending) "retry_pending" else "failed"
                val updated = job.copy(
                    lastRun = nowIsoStr,
                    lastRunStatus = status,
                    lastBlockReason = lastErr?.message.orEmpty().take(120),
                    consecutiveFailures = fails
                )
                val nextAt = SchedulePlannerMath.nextTriggerTimeMillis(updated, System.currentTimeMillis()) ?: 0L
                store.saveSchedule(updated.copy(nextRunAtMs = nextAt))
                runCatching {
                    store.indexRepository.recordScheduleNotice(
                        scheduleId = job.id,
                        title = job.name,
                        status = status,
                        blockReason = lastErr?.message.orEmpty().take(80),
                        detail = if (retryPending) "Retry $fails/${SchedulePlannerMath.MAX_RETRY_ATTEMPTS} scheduled in 15m"
                        else "Failed after $fails attempts"
                    )
                }
                store.appendAudit("schedule-fail", job.name, "error", lastErr?.message ?: "Scheduled run failed", "ERR_SCHEDULE_FAIL")
                skipped++
            }
            store.appendScheduleRun(
                ScheduleRunRecord(
                    id = "run-${UUID.randomUUID().toString().take(8)}",
                    scheduleId = job.id,
                    scheduleName = job.name,
                    timestamp = nowIsoStr,
                    status = if (succeeded) "ok" else "failed",
                    attempts = attempts,
                    succeededCount = if (succeeded) 1 else 0,
                    failedCount = if (succeeded) 0 else 1,
                    durationMs = durationMs,
                    summary = if (succeeded) "Completed in ${durationMs}ms (attempt $attempts)"
                    else "Failed after $attempts attempt(s): ${lastErr?.message.orEmpty()}"
                )
            )
        }
        ScheduleTickSummary(
            evaluatedCount = enabled.size,
            ranCount = ran,
            skippedCount = skipped,
            autoBackedUpNewApps = autoBackedUp,
            message = "Evaluated ${enabled.size} schedule(s): $ran ran, $skipped deferred, $autoBackedUp auto-backed-up"
        )
    }

    private suspend fun triggerScheduledRestore(
        job: ScheduleJob,
        appTags: Map<String, List<String>>,
        favoritePackages: Set<String>,
        awaitCompletion: Boolean
    ): String {
        val globalPass = store.readGlobalPassphrase()
        when (job.category) {
            "phone_data" -> {
                val backups = phoneDataEngine.listSpecialBackupsLocal()
                val latest = backups.maxByOrNull { it.createdAt }
                    ?: error("ERR_NOT_FOUND: No local phone data backup available to restore for '${job.name}'")
                val cats = job.items.ifEmpty { latest.categories }
                specialCoordinator.startSpecialRestore(latest.ref, cats, globalPass)
                if (awaitCompletion) tracker.awaitRunningOperations()
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-restore", job.name, "ok", "Scheduled phone data restore (${cats.joinToString(", ")})", "ERR_NONE")
                return "Running scheduled phone data restore (${cats.size} categories)…"
            }
            "folders" -> {
                val targetPath = job.folderPath.trim()
                val allPaths = browser.listPathBackups()
                val latest = (if (targetPath.isNotBlank()) allPaths.filter { it.sourcePath == targetPath } else allPaths)
                    .maxByOrNull { it.createdAt }
                    ?: error("ERR_NOT_FOUND: No local folder backup found for '$targetPath'")
                specialCoordinator.startPathRestore(latest.ref, globalPass)
                if (awaitCompletion) tracker.awaitRunningOperations()
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-restore", job.name, "ok", "Scheduled folder restore (${latest.sourcePath})", "ERR_NONE")
                return "Running scheduled folder restore for ${latest.sourcePath}…"
            }
            else -> {
                val localBackups = browser.listLocalBackups()
                val targets = selectTargetBackupsForRestore(localBackups, job, appTags, favoritePackages)
                if (targets.isEmpty()) {
                    return "No local app backups matched '${job.name}'."
                }
                val items = resolveItems(job.items, isRooted)
                backupCoordinator.startBatchRestore(
                    backups = targets,
                    items = items,
                    password = globalPass
                )
                if (awaitCompletion) tracker.awaitRunningOperations()
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-restore", job.name, "ok", "Scheduled restore of ${targets.size} app(s)", "ERR_NONE")
                return "Running scheduled restore '${job.name}' for ${targets.size} app(s)…"
            }
        }
    }

    private suspend fun executeScheduledJobSync(job: ScheduleJob) {
        val prefs = env.readHostPrefs()
        if (job.action.equals("restore", ignoreCase = true)) {
            triggerScheduledRestore(job, prefs.appTags, store.readConfig().favoritePackages, awaitCompletion = true)
            return
        }
        val uploadTarget = cloudCoordinator.resolveUploadDestination(job.destId, autoCloudUpload = false, autoCloudWifiOnly = true)

        when (job.category) {
            "phone_data" -> {
                val cats = job.items.ifEmpty { listOf("messages", "contacts", "call_logs", "calendar", "wallpapers") }
                val wantsEnc = (cats.contains("messages") && prefs.messagesEncrypt) || (cats.contains("call_logs") && prefs.callLogsEncrypt)
                val pass = if (wantsEnc) store.readGlobalPassphrase() else ""
                val res = phoneDataEngine.backupSpecialLocal(
                    categories = cats,
                    passphrase = pass,
                    includeMms = prefs.messagesIncludeMms,
                    messagesMaxCount = prefs.messagesMaxCount,
                    portableJson = prefs.messagesPortableJson,
                    callLogsMaxCount = prefs.callLogsMaxCount,
                    callLogsIncludeBlocked = prefs.callLogsIncludeBlocked,
                    systemManager = systemManager,
                    isRooted = isRooted,
                    onProgress = { _, _, _ -> }
                )
                if ("messages" in cats && !prefs.suppressIncompleteMessagesReminder) {
                    val hasSmsPerm = ContextCompat.checkSelfPermission(
                        env.appContext,
                        Manifest.permission.READ_SMS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!hasSmsPerm) {
                        env.foregroundBridge.onIncompleteMessagesReminder(
                            "Scheduled messages backup incomplete",
                            "Grant SMS permission in RevBackup so scheduled jobs can back up messages."
                        )
                    } else if (prefs.messagesIncludeRcs && !isRooted) {
                        env.foregroundBridge.onIncompleteMessagesReminder(
                            "SMS backed up (encrypted RCS skipped)",
                            "Standard SMS/MMS backed up. Open RevBackup to grant restricted messages access or use Root."
                        )
                    }
                }
                res.onSuccess { rec ->
                    if (uploadTarget != null) {
                        cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                    }
                    if (job.keepCount > 0) phoneDataEngine.pruneSpecialBackups(job.keepCount)
                }
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-run", job.name, "ok", "Scheduled phone data backup (${cats.joinToString(", ")})", "ERR_NONE")
                return
            }
            "wifi" -> {
                if (!isRooted) error("${SchedulePlannerMath.BLOCK_WIFI_PRIVILEGED}: Root access required for Wi-Fi backup")
                val res = phoneDataEngine.backupSpecialLocal(
                    categories = listOf("wifi"),
                    passphrase = store.readGlobalPassphrase(),
                    systemManager = systemManager,
                    isRooted = true,
                    onProgress = { _, _, _ -> }
                )
                res.onSuccess {
                    if (job.keepCount > 0) phoneDataEngine.pruneSpecialBackups(job.keepCount)
                }
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-run", job.name, "ok", "Scheduled Wi-Fi backup", "ERR_NONE")
                return
            }
            "wallpapers" -> {
                val res = phoneDataEngine.backupSpecialLocal(
                    categories = listOf("wallpaper"),
                    passphrase = "",
                    systemManager = systemManager,
                    isRooted = isRooted,
                    onProgress = { _, _, _ -> }
                )
                res.onSuccess {
                    if (job.keepCount > 0) phoneDataEngine.pruneSpecialBackups(job.keepCount)
                }
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-run", job.name, "ok", "Scheduled wallpapers backup", "ERR_NONE")
                return
            }
            "app_config" -> {
                val cfg = store.readConfig()
                val labelCfg = cfg.appLabelConfigs.firstOrNull { it.id == job.configId }
                    ?: cfg.appLabelConfigs.firstOrNull { it.labelName.equals(job.tagFilter, ignoreCase = true) }
                    ?: error("ERR_NOT_FOUND: App Config '${job.configId.ifBlank { job.name }}' not found")
                val (apps, _) = loadAppsProvider(0)
                val targets = selectAppsForLabelConfig(apps, labelCfg, prefs.appTags, cfg.favoritePackages)
                if (targets.isEmpty()) return
                backupCoordinator.startBatchBackup(
                    apps = targets,
                    template = buildRequestFromLabelConfig(labelCfg, job.destId, cfg)
                )
                tracker.awaitRunningOperations()
                if (labelCfg.maxBackups > 0) {
                    targets.forEach { appEngine.prunePackageBackups(it.packageName, labelCfg.maxBackups) }
                }
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-run", job.name, "ok", "Ran App Config '${labelCfg.name}' for ${targets.size} app(s)", "ERR_NONE")
                return
            }
            "folders" -> {
                val path = job.folderPath.trim()
                val pass = if (prefs.foldersEncrypt) store.readGlobalPassphrase() else ""
                if (path.startsWith("content://")) {
                    val res = phoneDataEngine.backupSafFolderTree(Uri.parse(path), pass, prefs.foldersIncludeHidden, prefs.foldersSkipCache)
                    res.onSuccess { rec ->
                        if (uploadTarget != null) {
                            cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                        }
                    }
                } else if (path.isNotBlank()) {
                    val res = browser.backupPath(
                        sourcePath = path, passphrase = pass,
                        includeHidden = prefs.foldersIncludeHidden, skipCache = prefs.foldersSkipCache,
                        preserveTimestamps = prefs.foldersPreserveTimestamps
                    ) { _, _, _ -> }
                    res.onSuccess { rec ->
                        if (uploadTarget != null) {
                            cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                        }
                        if (job.keepCount > 0) browser.prunePathBackups(path, job.keepCount)
                    }
                }
                store.saveSchedule(job.copy(lastRun = store.nowIso()))
                store.appendAudit("schedule-run", job.name, "ok", "Scheduled folder backup ($path)", "ERR_NONE")
                return
            }
        }

        val (apps, _) = loadAppsProvider(0)
        val targets = selectTargetApps(apps, job, prefs.appTags, store.readConfig().favoritePackages)
        if (targets.isEmpty()) return
        val items = resolveItems(job.items, isRooted)
        val cfg = store.readConfig()

        if (isRooted) {
            val mode = BackupMode.entries.firstOrNull { it.apiKey.equals(job.mode, ignoreCase = true) } ?: BackupMode.FULL
            val codec = CompressionCodec.entries.firstOrNull { it.apiKey.equals(cfg.compression, ignoreCase = true) } ?: CompressionCodec.ZSTD
            backupCoordinator.startBatchBackup(
                apps = targets,
                template = BackupRequest(
                    packageName = "", mode = mode, compression = codec,
                    items = items, destId = job.destId, verify = true, manual = false,
                    multipleBackupStrategy = cfg.multipleBackupStrategy,
                    perPartSizeLimits = cfg.perPartSizeLimits,
                    includeMagiskDenyList = cfg.includeMagiskDenyList
                )
            )
            tracker.awaitRunningOperations()
            if (job.keepCount > 0) {
                targets.forEach { appEngine.prunePackageBackups(it.packageName, job.keepCount) }
            }
            store.saveSchedule(job.copy(lastRun = store.nowIso()))
            return
        }

        var okCount = 0
        for (app in targets) {
            val req = BackupRequest(
                packageName = app.packageName, mode = BackupMode.FULL,
                compression = CompressionCodec.GZIP, items = items,
                destId = job.destId, verify = true, manual = false,
                multipleBackupStrategy = cfg.multipleBackupStrategy,
                perPartSizeLimits = cfg.perPartSizeLimits
            )
            val res = appEngine.backupAppApk(app, req) { _, _, _ -> }
            res.onSuccess { rec ->
                okCount++
                if (uploadTarget != null) {
                    cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, app.packageName, File(rec.ref))
                }
                if (job.keepCount > 0) appEngine.prunePackageBackups(app.packageName, job.keepCount)
            }
        }
        store.saveSchedule(job.copy(lastRun = store.nowIso()))
        store.appendAudit(
            op = "schedule-run",
            target = job.name,
            status = if (okCount > 0) "ok" else "error",
            detail = "Scheduled backup saved $okCount / ${targets.size} app(s)",
            code = "ERR_NONE"
        )
    }

    /**
     * Replaces manifest PACKAGE_ADDED receivers blocked on Android 8+.
     * Diffs installed user package versions and backs up newly installed or updated apps.
     */
    private suspend fun checkNewInstalledPackages(): Int = runCatching {
        val cfg = store.readConfig()
        val prefs = env.appContext.getSharedPreferences(PREFS_PKG_SNAPSHOT, Context.MODE_PRIVATE)
        @Suppress("DEPRECATION")
        val installed = env.packageManager.getInstalledPackages(0)
            .filter { pkgInfo ->
                val flags = pkgInfo.applicationInfo?.flags ?: 0
                (flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                    pkgInfo.packageName != env.appContext.packageName
            }
        val currentMap = installed.associate { pkgInfo ->
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            pkgInfo.packageName to vc
        }
        if (!prefs.getBoolean(KEY_INITIALIZED, false)) {
            prefs.edit().apply {
                putBoolean(KEY_INITIALIZED, true)
                currentMap.forEach { (pkg, vc) -> putLong("pkg_$pkg", vc) }
                apply()
            }
            return@runCatching 0
        }
        val changedPkgs = if (cfg.autoBackupOnInstall) {
            currentMap.filter { (pkg, vc) ->
                !cfg.excludedPackages.contains(pkg) &&
                    SecurityValidators.isValidPackageName(pkg) &&
                    (!prefs.contains("pkg_$pkg") || prefs.getLong("pkg_$pkg", -1L) != vc)
            }.keys.toList()
        } else emptyList()

        var backedUpCount = 0
        if (changedPkgs.isNotEmpty()) {
            val (apps, _) = loadAppsProvider(0)
            val targetApps = apps.filter { it.packageName in changedPkgs && it.isInstalled }
            for (app in targetApps) {
                if (isRooted) {
                    backupCoordinator.startAppBackup(app, BackupRequest(packageName = app.packageName, manual = false))
                    backedUpCount++
                } else {
                    if (appEngine.backupAppApk(app, BackupRequest(packageName = app.packageName, manual = false)) { _, _, _ -> }.isSuccess) {
                        backedUpCount++
                    }
                }
            }
            if (isRooted && backedUpCount > 0) tracker.awaitRunningOperations()
            store.appendAudit(
                op = "auto-backup-install",
                target = "${targetApps.size} app(s)",
                status = "ok",
                detail = "Detected updated/new apps: ${changedPkgs.take(5).joinToString(", ")}",
                code = "ERR_NONE"
            )
        }
        prefs.edit().apply {
            clear()
            putBoolean(KEY_INITIALIZED, true)
            currentMap.forEach { (pkg, vc) -> putLong("pkg_$pkg", vc) }
            apply()
        }
        backedUpCount
    }.getOrDefault(0)

    companion object {
        private const val PREFS_PKG_SNAPSHOT = "revbackup_pkg_snapshot"
        private const val KEY_INITIALIZED = "initialized"

        fun selectAppsForLabelConfig(
            apps: List<AppEntry>,
            config: AppLabelConfig,
            appTags: Map<String, List<String>> = emptyMap(),
            favoritePackages: Set<String> = emptySet()
        ): List<AppEntry> {
            val lbl = config.labelName.trim()
            return when {
                lbl.isBlank() || lbl.equals("All User Apps", ignoreCase = true) ->
                    apps.filter { !it.isSystem && !it.excluded && it.isInstalled }
                lbl.equals("Favorites", ignoreCase = true) ->
                    apps.filter { it.isInstalled && !it.excluded && it.packageName in favoritePackages }
                else -> apps.filter { app ->
                    app.isInstalled && !app.excluded &&
                        appTags[app.packageName].orEmpty().any { it.equals(lbl, ignoreCase = true) }
                }
            }
        }

        fun buildRequestFromLabelConfig(
            config: AppLabelConfig,
            destId: String,
            globalConfig: AppEngineConfig
        ): BackupRequest {
            val resolvedItems = config.items
                .mapNotNull { key -> BackupItemType.entries.firstOrNull { it.apiKey == key } }
                .toMutableSet()
                .apply {
                    if (isEmpty()) addAll(listOf(BackupItemType.APK, BackupItemType.DATA))
                    if (config.includeRuntimePerms || config.includeSpecialData) add(BackupItemType.PERMISSIONS)
                    if (config.includeSsaid) add(BackupItemType.SSAID)
                }
            val mode = BackupMode.entries.firstOrNull { it.apiKey.equals(config.mode, ignoreCase = true) } ?: BackupMode.FULL
            val codec = CompressionCodec.entries.firstOrNull { it.apiKey.equals(config.compression, ignoreCase = true) }
                ?: CompressionCodec.ZSTD
            return BackupRequest(
                packageName = "",
                mode = mode,
                compression = codec,
                items = resolvedItems,
                destId = destId,
                encryptData = config.encryptData,
                verify = globalConfig.verifyByDefault,
                includeSsaid = config.includeSsaid,
                manual = false,
                multipleBackupStrategy = config.multipleBackupStrategy,
                backupCacheOverride = config.backupCache,
                perPartSizeLimits = config.sizeLimits,
                includeMagiskDenyList = config.includeMagiskDenyList
            )
        }

        fun selectTargetApps(apps: List<AppEntry>, job: ScheduleJob, appTags: Map<String, List<String>> = emptyMap(), favoritePackages: Set<String> = emptySet()): List<AppEntry> =
            when (job.targetMode) {
                "all" -> apps.filter { !it.isSystem && !it.excluded && it.isInstalled }
                "favorites" -> apps.filter { it.isInstalled && it.packageName in favoritePackages }
                "tag" -> apps.filter { app ->
                    app.isInstalled && appTags[app.packageName].orEmpty().any { t -> t.equals(job.tagFilter, ignoreCase = true) }
                }
                else -> apps.filter { job.packages.contains(it.packageName) && it.isInstalled }
            }

        /**
         * Selects the newest local [BackupRecord] per package matching [job]'s target mode
         * for scheduled restore jobs (`action == "restore"`).
         */
        fun selectTargetBackupsForRestore(
            backups: List<BackupRecord>,
            job: ScheduleJob,
            appTags: Map<String, List<String>> = emptyMap(),
            favoritePackages: Set<String> = emptySet()
        ): List<BackupRecord> {
            val newestPerPkg = backups
                .groupBy { it.packageName }
                .values
                .mapNotNull { list -> list.maxByOrNull { it.createdAt } }
            return when (job.targetMode) {
                "all" -> newestPerPkg
                "favorites" -> newestPerPkg.filter { it.packageName in favoritePackages }
                "tag" -> newestPerPkg.filter { rec ->
                    val tagsForPkg = appTags[rec.packageName].orEmpty() + rec.tags
                    tagsForPkg.any { t -> t.equals(job.tagFilter, ignoreCase = true) }
                }
                else -> newestPerPkg.filter { job.packages.contains(it.packageName) }
            }.sortedBy { it.packageName }
        }

        fun resolveItems(keys: List<String>, isRooted: Boolean): Set<BackupItemType> =
            keys.mapNotNull { key -> BackupItemType.entries.firstOrNull { it.apiKey == key } }
                .toSet()
                .ifEmpty {
                    if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PERMISSIONS)
                    else setOf(BackupItemType.APK, BackupItemType.MEDIA)
                }

        fun isScheduleDue(job: ScheduleJob, nowCal: Calendar): Boolean {
            val dayOfWeek = nowCal.get(Calendar.DAY_OF_WEEK) - 1
            if (job.days.isNotEmpty() && !job.days.contains(dayOfWeek)) return false
            val lastMs = parseIsoMillis(job.lastRun)
            val elapsedMs = if (lastMs > 0L) (nowCal.timeInMillis - lastMs) else Long.MAX_VALUE
            val minIntervalMs = when (job.cron.lowercase(Locale.US)) {
                "hourly" -> TimeUnit.MINUTES.toMillis(55)
                "weekly" -> TimeUnit.DAYS.toMillis(6)
                else -> TimeUnit.HOURS.toMillis(20)
            }
            if (elapsedMs < minIntervalMs) return false
            if (job.cron.equals("hourly", ignoreCase = true)) return true
            val parts = job.atTime.split(":")
            val targetHour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
            val targetMin = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 30
            val nowMinutes = nowCal.get(Calendar.HOUR_OF_DAY) * 60 + nowCal.get(Calendar.MINUTE)
            val targetMinutes = targetHour * 60 + targetMin
            val lateNightCatchup = targetMinutes >= 23 * 60 && nowMinutes < 90
            return nowMinutes >= targetMinutes || lateNightCatchup
        }

        private fun parseIsoMillis(iso: String): Long {
            if (iso.isBlank()) return 0L
            return runCatching {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(iso)?.time ?: 0L
            }.getOrDefault(0L)
        }
    }
}

