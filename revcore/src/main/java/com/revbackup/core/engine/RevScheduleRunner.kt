package com.revbackup.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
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
import com.revbackup.core.privilege.PrivilegeManager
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

    private suspend fun loadAppsForSchedule(usersSpec: String): List<AppEntry> {
        val availableUserIds = if (isRooted) {
            runCatching { systemManager.listUsers().map { it.id } }.getOrDefault(listOf(0))
        } else {
            listOf(0)
        }
        val targetUserIds = parseUsersSpec(usersSpec, availableUserIds)
        return targetUserIds.flatMap { uid ->
            loadAppsProvider(uid).first.map { app ->
                if (app.userId == uid) app else app.copy(userId = uid)
            }
        }
    }

    private data class ScheduledJobOutcome(
        val runStatus: OperationRunStatus,
        val succeededCount: Int,
        val failedCount: Int,
        val summary: String,
        val errorMessage: String = ""
    )

    private suspend fun awaitOpOutcome(opid: String, defaultLabel: String): ScheduledJobOutcome {
        if (opid.isBlank()) {
            return ScheduledJobOutcome(
                runStatus = OperationRunStatus.FAILED,
                succeededCount = 0,
                failedCount = 1,
                summary = "$defaultLabel failed to start",
                errorMessage = "Operation failed to start"
            )
        }
        tracker.runningJobs[opid]?.join()
        val op = tracker.activeOps.value.firstOrNull { it.opid == opid }
            ?: return ScheduledJobOutcome(
                runStatus = OperationRunStatus.FAILED,
                succeededCount = 0,
                failedCount = 1,
                summary = "$defaultLabel lost progress state",
                errorMessage = "Missing operation result"
            )
        val failCount = op.fails.values.sum().let { f ->
            if (f > 0) f else op.partResults.count { it.status == PartOutcomeStatus.FAILED }
        }
        val okCount = if (op.of > 0) {
            op.n
        } else {
            op.partResults.count { it.status == PartOutcomeStatus.SUCCESS }.let { c ->
                if (c > 0) c else if (op.ok) 1 else 0
            }
        }
        val status = when {
            op.runStatus == OperationRunStatus.CANCELLED || op.phase == "cancelled" -> OperationRunStatus.FAILED
            op.runStatus == OperationRunStatus.FAILED || !op.ok -> OperationRunStatus.FAILED
            op.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES -> OperationRunStatus.COMPLETED_WITH_ISSUES
            else -> OperationRunStatus.SUCCESS
        }
        val err = op.errorMessage.ifBlank { if (status == OperationRunStatus.FAILED) op.summaryDetail else "" }
        return ScheduledJobOutcome(
            runStatus = status,
            succeededCount = okCount,
            failedCount = if (status == OperationRunStatus.FAILED) maxOf(1, failCount) else failCount,
            summary = op.summaryDetail.ifBlank { defaultLabel },
            errorMessage = err
        )
    }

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

    private suspend fun recordCompletedScheduleRun(
        job: ScheduleJob,
        outcome: ScheduledJobOutcome,
        durationMs: Long,
        attempts: Int = 1,
        allowRetryScheduling: Boolean = true
    ): Boolean {
        val nowIsoStr = store.nowIso()
        val latestJob = store.readSchedules().firstOrNull { it.id == job.id } ?: job
        return when (outcome.runStatus) {
            OperationRunStatus.SUCCESS -> {
                val updated = latestJob.copy(
                    lastRun = nowIsoStr,
                    lastRunStatus = "ok",
                    lastBlockReason = "",
                    consecutiveFailures = 0
                )
                val nextAt = SchedulePlannerMath.nextTriggerTimeMillis(updated, System.currentTimeMillis()) ?: 0L
                store.saveSchedule(updated.copy(nextRunAtMs = nextAt))
                runCatching {
                    store.indexRepository.recordScheduleNotice(
                        scheduleId = latestJob.id,
                        title = latestJob.name,
                        status = "ok",
                        blockReason = "",
                        detail = "${outcome.summary} (${durationMs}ms)"
                    )
                }
                store.appendAudit("schedule-run", latestJob.name, "SUCCESS", outcome.summary, "ERR_NONE")
                store.appendScheduleRun(
                    ScheduleRunRecord(
                        id = "run-${UUID.randomUUID().toString().take(8)}",
                        scheduleId = latestJob.id,
                        scheduleName = latestJob.name,
                        timestamp = nowIsoStr,
                        status = "ok",
                        attempts = attempts,
                        succeededCount = maxOf(1, outcome.succeededCount).takeIf { outcome.succeededCount > 0 } ?: 0,
                        failedCount = 0,
                        durationMs = durationMs,
                        summary = "${outcome.summary} (${durationMs}ms)"
                    )
                )
                true
            }

            OperationRunStatus.COMPLETED_WITH_ISSUES -> {
                val updated = latestJob.copy(
                    lastRun = nowIsoStr,
                    lastRunStatus = "partial",
                    lastBlockReason = outcome.errorMessage.take(120),
                    consecutiveFailures = 0
                )
                val nextAt = SchedulePlannerMath.nextTriggerTimeMillis(updated, System.currentTimeMillis()) ?: 0L
                store.saveSchedule(updated.copy(nextRunAtMs = nextAt))
                runCatching {
                    store.indexRepository.recordScheduleNotice(
                        scheduleId = latestJob.id,
                        title = latestJob.name,
                        status = "partial",
                        blockReason = outcome.errorMessage.take(80),
                        detail = outcome.summary
                    )
                }
                store.appendAudit("schedule-run", latestJob.name, "COMPLETED_WITH_ISSUES", outcome.summary, "ERR_PARTIAL")
                store.appendScheduleRun(
                    ScheduleRunRecord(
                        id = "run-${UUID.randomUUID().toString().take(8)}",
                        scheduleId = latestJob.id,
                        scheduleName = latestJob.name,
                        timestamp = nowIsoStr,
                        status = "partial",
                        attempts = attempts,
                        succeededCount = outcome.succeededCount,
                        failedCount = outcome.failedCount,
                        durationMs = durationMs,
                        summary = "${outcome.summary} (${durationMs}ms)"
                    )
                )
                true
            }

            else -> {
                val fails = if (allowRetryScheduling) latestJob.consecutiveFailures + 1 else latestJob.consecutiveFailures
                val retryPending = allowRetryScheduling && fails < SchedulePlannerMath.MAX_RETRY_ATTEMPTS
                val status = if (retryPending) "retry_pending" else "failed"
                val errText = outcome.errorMessage.ifBlank { outcome.summary }.ifBlank { "Scheduled run failed" }
                val updated = latestJob.copy(
                    lastRun = nowIsoStr,
                    lastRunStatus = status,
                    lastBlockReason = errText.take(120),
                    consecutiveFailures = fails
                )
                val nextAt = SchedulePlannerMath.nextTriggerTimeMillis(updated, System.currentTimeMillis()) ?: 0L
                store.saveSchedule(updated.copy(nextRunAtMs = nextAt))
                runCatching {
                    store.indexRepository.recordScheduleNotice(
                        scheduleId = latestJob.id,
                        title = latestJob.name,
                        status = status,
                        blockReason = errText.take(80),
                        detail = if (retryPending) "Retry scheduled in 15m ($errText)"
                        else "Failed: $errText"
                    )
                }
                store.appendAudit("schedule-fail", latestJob.name, "FAILED", errText, "ERR_SCHEDULE_FAIL")
                store.appendScheduleRun(
                    ScheduleRunRecord(
                        id = "run-${UUID.randomUUID().toString().take(8)}",
                        scheduleId = latestJob.id,
                        scheduleName = latestJob.name,
                        timestamp = nowIsoStr,
                        status = "failed",
                        attempts = attempts,
                        succeededCount = outcome.succeededCount,
                        failedCount = maxOf(1, outcome.failedCount),
                        durationMs = durationMs,
                        summary = "Failed: $errText"
                    )
                )
                false
            }
        }
    }

    private fun observeManualScheduleOp(
        job: ScheduleJob,
        opid: String,
        label: String,
        onAfterSuccess: (suspend (OperationProgress?) -> Unit)? = null
    ) {
        val startedAt = System.currentTimeMillis()
        tracker.scope.launch {
            val outcome = awaitOpOutcome(opid, label)
            val op = tracker.activeOps.value.firstOrNull { it.opid == opid }
            if (outcome.runStatus == OperationRunStatus.SUCCESS) {
                runCatching { onAfterSuccess?.invoke(op) }
            }
            recordCompletedScheduleRun(
                job = job,
                outcome = outcome,
                durationMs = System.currentTimeMillis() - startedAt,
                attempts = 1,
                allowRetryScheduling = false
            )
        }
    }

    override suspend fun runScheduleNow(job: ScheduleJob, appTags: Map<String, List<String>>): RevResult<String> =
        RevResult.catching {
            val cfg = store.readConfig()
            val effectiveTags = appTags.ifEmpty { env.readHostPrefs().appTags }
            if (job.action.equals("restore", ignoreCase = true)) {
                return@catching triggerScheduledRestore(job, effectiveTags, cfg.favoritePackages, awaitCompletion = false)
            }
            when (job.category.lowercase(Locale.US)) {
                "phone_data" -> {
                    val rawCats = job.items.ifEmpty { job.specialCategories }
                        .ifEmpty { listOf("messages", "contacts", "call_logs", "calendar", "wallpaper") }
                    val cats = RevPhoneDataEngine.normalizeCategories(rawCats)
                    val pass = if (cfg.encryptDataDefault) store.readGlobalPassphrase() else ""
                    val opid = specialCoordinator.startSpecialBackup(cats, pass, job.destId)
                    observeManualScheduleOp(job, opid, "Phone data backup") {
                        if (job.keepCount > 0) phoneDataEngine.pruneSpecialBackups(job.keepCount)
                    }
                    return@catching "Running phone data backup (${cats.size} categories)…"
                }
                "wifi" -> {
                    if (!isRooted) return@catching "Wi-Fi backup requires Root access."
                    val opid = specialCoordinator.startSpecialBackup(listOf("wifi"), store.readGlobalPassphrase(), job.destId)
                    observeManualScheduleOp(job, opid, "Scheduled Wi-Fi backup") {
                        if (job.keepCount > 0) phoneDataEngine.pruneSpecialBackups(job.keepCount)
                    }
                    return@catching "Running Wi-Fi networks backup…"
                }
                "wallpapers", "wallpaper" -> {
                    val pass = if (cfg.encryptDataDefault) store.readGlobalPassphrase() else ""
                    val opid = specialCoordinator.startSpecialBackup(listOf("wallpaper"), pass, job.destId)
                    observeManualScheduleOp(job, opid, "Scheduled wallpapers backup") {
                        if (job.keepCount > 0) phoneDataEngine.pruneSpecialBackups(job.keepCount)
                    }
                    return@catching "Running wallpapers backup…"
                }
                "folders", "folder" -> {
                    val path = job.folderPath.trim()
                    if (path.isBlank()) return@catching "No folder configured on '${job.name}'."
                    val hostPrefs = runCatching { env.readHostPrefs() }.getOrDefault(com.revbackup.core.api.PhoneDataEnginePrefs())
                    val pass = if (cfg.foldersEncrypt && hostPrefs.foldersEncrypt) store.readGlobalPassphrase() else ""
                    val opid = if (path.startsWith("content://")) {
                        specialCoordinator.startSafPathBackup(Uri.parse(path), pass, job.destId)
                    } else {
                        val folderId = com.revbackup.core.store.UnifiedManifestCodec.computeFolderId(path)
                        val usesIncremental = store.unifiedStore.listFolderUnifiedBackups(folderId)
                            .any { it.folderMeta?.engine == "revcore-incremental" }
                        specialCoordinator.startPathBackup(
                            sourcePath = path,
                            compression = cfg.folderCompression,
                            password = pass,
                            destId = job.destId,
                            mode = if (usesIncremental) "incremental" else "full"
                        )
                    }
                    observeManualScheduleOp(job, opid, "Scheduled folder backup ($path)") {
                        if (job.keepCount > 0) {
                            browser.prunePathBackups(path, job.keepCount)
                        }
                    }
                    return@catching "Running folder backup for $path…"
                }
                "app_config" -> {
                    val labelCfg = cfg.appLabelConfigs.firstOrNull { it.id == job.configId }
                        ?: cfg.appLabelConfigs.firstOrNull { it.labelName.equals(job.tagFilter, ignoreCase = true) }
                        ?: return@catching "App Config '${job.configId.ifBlank { job.name }}' not found."
                    val apps = loadAppsForSchedule(job.usersSpec)
                    val targets = selectAppsForLabelConfig(apps, labelCfg, effectiveTags, cfg.favoritePackages)
                    if (targets.isEmpty()) return@catching "No installed apps matched config '${labelCfg.name}'."
                    val opid = backupCoordinator.startBatchBackup(
                        apps = targets,
                        template = buildRequestFromLabelConfig(labelCfg, job.destId, cfg)
                    )
                    observeManualScheduleOp(job, opid, "App Config '${labelCfg.name}'") { op ->
                        if (labelCfg.maxBackups > 0) {
                            val cleanPkgs = op?.partResults
                                ?.filter { it.status == PartOutcomeStatus.SUCCESS }
                                ?.map { it.partId }
                                ?.toSet()
                                .orEmpty()
                            targets.filter { it.packageName in cleanPkgs }.forEach {
                                appEngine.prunePackageBackups(it.packageName, labelCfg.maxBackups)
                            }
                        }
                    }
                    return@catching "Running config '${labelCfg.name}' for ${targets.size} app(s)…"
                }
            }
            val apps = loadAppsForSchedule(job.usersSpec)
            val targets = selectTargetApps(apps, job, effectiveTags, cfg.favoritePackages)
            if (targets.isEmpty()) return@catching "No installed apps matched '${job.name}'."
            val (_, backend) = PrivilegeManager.resolveProviderAndBackend(env.appContext)
            val items = resolveItems(job.items, isRooted)
            val mode = if (backend != null) {
                BackupMode.entries.firstOrNull { it.apiKey.equals(job.mode, ignoreCase = true) } ?: BackupMode.FULL
            } else {
                BackupMode.FULL
            }
            val codec = CompressionCodec.fromApiKey(cfg.compression)
            val opid = backupCoordinator.startBatchBackup(
                apps = targets,
                template = BackupRequest(
                    packageName = "",
                    mode = mode,
                    compression = codec,
                    items = items,
                    destId = job.destId,
                    encryptData = cfg.encryptDataDefault,
                    verify = cfg.verifyByDefault,
                    manual = false,
                    multipleBackupStrategy = cfg.multipleBackupStrategy,
                    perPartSizeLimits = cfg.perPartSizeLimits,
                    includeMagiskDenyList = cfg.includeMagiskDenyList
                )
            )
            observeManualScheduleOp(job, opid, "Scheduled backup '${job.name}'") { op ->
                if (job.keepCount > 0) {
                    val cleanPkgs = op?.partResults
                        ?.filter { it.status == PartOutcomeStatus.SUCCESS }
                        ?.map { it.partId }
                        ?.toSet()
                        .orEmpty()
                    targets.filter { it.packageName in cleanPkgs }.forEach {
                        appEngine.prunePackageBackups(it.packageName, job.keepCount)
                    }
                }
            }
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

            val normCat = job.category.lowercase(Locale.US)
            val normSpecialItems = RevPhoneDataEngine.normalizeCategories(job.items.ifEmpty { job.specialCategories })
            val blockPair: Pair<String, String>? = when {
                cfg.thermalThrottle && tempTenthsC >= 440 ->
                    SchedulePlannerMath.BLOCK_HOT_DEVICE to "Device temperature ${tempTenthsC / 10.0}°C exceeds safe backup threshold"
                job.requireWifi && !isOnWifi ->
                    SchedulePlannerMath.BLOCK_NO_WIFI to "Waiting for Wi-Fi connection"
                job.requireCharging && !isCharging ->
                    SchedulePlannerMath.BLOCK_NOT_CHARGING to "Waiting for charger"
                batteryPercent < job.minBattery ->
                    SchedulePlannerMath.BLOCK_LOW_BATTERY to "Battery $batteryPercent% below ${job.minBattery}% minimum"
                (normCat == "wifi" || (normCat == "phone_data" && "wifi" in normSpecialItems)) && !isRooted ->
                    SchedulePlannerMath.BLOCK_WIFI_PRIVILEGED to "Wi-Fi backup requires Root access"
                normCat == "phone_data" && "messages" in normSpecialItems &&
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
            val attempts = 1
            val outcome = try {
                executeScheduledJobSync(job)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                ScheduledJobOutcome(
                    runStatus = OperationRunStatus.FAILED,
                    succeededCount = 0,
                    failedCount = 1,
                    summary = err.message ?: "Scheduled run failed",
                    errorMessage = err.message ?: "Scheduled run failed"
                )
            }
            val durationMs = System.currentTimeMillis() - startedAt
            val ok = recordCompletedScheduleRun(job, outcome, durationMs, attempts, allowRetryScheduling = true)
            if (ok) ran++ else skipped++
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
        when (job.category.lowercase(Locale.US)) {
            "phone_data" -> {
                val backups = phoneDataEngine.listSpecialBackupsLocal()
                val latest = backups.maxByOrNull { it.createdAt }
                    ?: error("ERR_NOT_FOUND: No local phone data backup available to restore for '${job.name}'")
                val cats = RevPhoneDataEngine.normalizeCategories(
                    job.items.ifEmpty { job.specialCategories }.ifEmpty { latest.categories }
                )
                val opid = specialCoordinator.startSpecialRestore(latest.ref, cats, globalPass)
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                else observeManualScheduleOp(job, opid, "Scheduled phone data restore")
                return "Running scheduled phone data restore (${cats.size} categories)…"
            }
            "wifi" -> {
                val backups = phoneDataEngine.listSpecialBackupsLocal().filter { "wifi" in RevPhoneDataEngine.normalizeCategories(it.categories) }
                val latest = backups.maxByOrNull { it.createdAt }
                    ?: error("ERR_NOT_FOUND: No local Wi-Fi backup available to restore for '${job.name}'")
                val opid = specialCoordinator.startSpecialRestore(latest.ref, listOf("wifi"), globalPass)
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                else observeManualScheduleOp(job, opid, "Scheduled Wi-Fi restore")
                return "Running scheduled Wi-Fi restore…"
            }
            "wallpapers", "wallpaper" -> {
                val backups = phoneDataEngine.listSpecialBackupsLocal().filter { "wallpaper" in RevPhoneDataEngine.normalizeCategories(it.categories) }
                val latest = backups.maxByOrNull { it.createdAt }
                    ?: error("ERR_NOT_FOUND: No local wallpapers backup available to restore for '${job.name}'")
                val opid = specialCoordinator.startSpecialRestore(latest.ref, listOf("wallpaper"), globalPass)
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                else observeManualScheduleOp(job, opid, "Scheduled wallpapers restore")
                return "Running scheduled wallpapers restore…"
            }
            "folders", "folder" -> {
                val targetPath = job.folderPath.trim()
                val allPaths = browser.listPathBackups()
                val latest = (if (targetPath.isNotBlank()) allPaths.filter { it.sourcePath == targetPath } else allPaths)
                    .maxByOrNull { it.createdAt }
                    ?: error("ERR_NOT_FOUND: No local folder backup found for '$targetPath'")
                val opid = specialCoordinator.startPathRestore(latest.ref, globalPass)
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                else observeManualScheduleOp(job, opid, "Scheduled folder restore ($targetPath)")
                return "Running scheduled folder restore for ${latest.sourcePath}…"
            }
            else -> {
                val localBackups = browser.listLocalBackups()
                val targets = selectTargetBackupsForRestore(localBackups, job, appTags, favoritePackages)
                if (targets.isEmpty()) {
                    return "No local app backups matched '${job.name}'."
                }
                val items = resolveItems(job.items, isRooted)
                val opid = backupCoordinator.startBatchRestore(
                    backups = targets,
                    items = items,
                    password = globalPass
                )
                if (awaitCompletion) tracker.runningJobs[opid]?.join()
                else observeManualScheduleOp(job, opid, "Scheduled restore '${job.name}'")
                return "Running scheduled restore '${job.name}' for ${targets.size} app(s)…"
            }
        }
    }

    private suspend fun executeScheduledRestoreSync(
        job: ScheduleJob,
        appTags: Map<String, List<String>>,
        favoritePackages: Set<String>
    ): ScheduledJobOutcome {
        val globalPass = store.readGlobalPassphrase()
        return when (job.category.lowercase(Locale.US)) {
            "phone_data" -> {
                val backups = phoneDataEngine.listSpecialBackupsLocal()
                val latest = backups.maxByOrNull { it.createdAt }
                    ?: return ScheduledJobOutcome(
                        OperationRunStatus.FAILED, 0, 1,
                        "No local phone data backup found", "ERR_NOT_FOUND: No local phone data backup"
                    )
                val cats = RevPhoneDataEngine.normalizeCategories(
                    job.items.ifEmpty { job.specialCategories }.ifEmpty { latest.categories }
                )
                val opid = specialCoordinator.startSpecialRestore(latest.ref, cats, globalPass)
                awaitOpOutcome(opid, "Phone data restore")
            }
            "wifi" -> {
                val backups = phoneDataEngine.listSpecialBackupsLocal().filter { "wifi" in RevPhoneDataEngine.normalizeCategories(it.categories) }
                val latest = backups.maxByOrNull { it.createdAt }
                    ?: return ScheduledJobOutcome(
                        OperationRunStatus.FAILED, 0, 1,
                        "No local Wi-Fi backup found", "ERR_NOT_FOUND: No local Wi-Fi backup"
                    )
                val opid = specialCoordinator.startSpecialRestore(latest.ref, listOf("wifi"), globalPass)
                awaitOpOutcome(opid, "Wi-Fi restore")
            }
            "wallpapers", "wallpaper" -> {
                val backups = phoneDataEngine.listSpecialBackupsLocal().filter { "wallpaper" in RevPhoneDataEngine.normalizeCategories(it.categories) }
                val latest = backups.maxByOrNull { it.createdAt }
                    ?: return ScheduledJobOutcome(
                        OperationRunStatus.FAILED, 0, 1,
                        "No local wallpapers backup found", "ERR_NOT_FOUND: No local wallpapers backup"
                    )
                val opid = specialCoordinator.startSpecialRestore(latest.ref, listOf("wallpaper"), globalPass)
                awaitOpOutcome(opid, "Wallpapers restore")
            }
            "folders", "folder" -> {
                val targetPath = job.folderPath.trim()
                val allPaths = browser.listPathBackups()
                val latest = (if (targetPath.isNotBlank()) allPaths.filter { it.sourcePath == targetPath } else allPaths)
                    .maxByOrNull { it.createdAt }
                    ?: return ScheduledJobOutcome(
                        OperationRunStatus.FAILED, 0, 1,
                        "No local folder backup found for '$targetPath'", "ERR_NOT_FOUND: No local folder backup"
                    )
                val opid = specialCoordinator.startPathRestore(latest.ref, globalPass)
                awaitOpOutcome(opid, "Folder restore ($targetPath)")
            }
            else -> {
                val localBackups = browser.listLocalBackups()
                val targets = selectTargetBackupsForRestore(localBackups, job, appTags, favoritePackages)
                if (targets.isEmpty()) {
                    return ScheduledJobOutcome(
                        OperationRunStatus.FAILED, 0, 1,
                        "No local app backups matched '${job.name}'", "No matching local app backups"
                    )
                }
                val items = resolveItems(job.items, isRooted)
                val opid = backupCoordinator.startBatchRestore(
                    backups = targets,
                    items = items,
                    password = globalPass
                )
                awaitOpOutcome(opid, "Scheduled restore '${job.name}'")
            }
        }
    }

    private suspend fun executeScheduledJobSync(job: ScheduleJob): ScheduledJobOutcome {
        val cfg = store.readConfig()
        val prefs = env.readHostPrefs()
        if (job.action.equals("restore", ignoreCase = true)) {
            return executeScheduledRestoreSync(job, prefs.appTags, cfg.favoritePackages)
        }
        val uploadTarget = cloudCoordinator.resolveUploadDestination(job.destId, autoCloudUpload = false, autoCloudWifiOnly = true)

        when (job.category.lowercase(Locale.US)) {
            "phone_data" -> {
                val rawCats = job.items.ifEmpty { job.specialCategories }
                    .ifEmpty { listOf("messages", "contacts", "call_logs", "calendar", "wallpaper") }
                val cats = RevPhoneDataEngine.normalizeCategories(rawCats)
                val shouldEncrypt = when {
                    cats == listOf("messages") -> prefs.messagesEncrypt
                    cats == listOf("call_logs") -> prefs.callLogsEncrypt
                    else -> cfg.encryptDataDefault
                }
                val pass = if (shouldEncrypt) store.readGlobalPassphrase() else ""
                val res = phoneDataEngine.backupSpecialLocal(
                    categories = cats,
                    passphrase = pass,
                    includeMms = cfg.messagesIncludeMms && prefs.messagesIncludeMms,
                    messagesMaxCount = cfg.messagesMaxCount.takeIf { it > 0 } ?: prefs.messagesMaxCount,
                    portableJson = cfg.messagesPortableJson && prefs.messagesPortableJson,
                    callLogsMaxCount = cfg.callLogsMaxCount.takeIf { it > 0 } ?: prefs.callLogsMaxCount,
                    callLogsIncludeBlocked = cfg.callLogsIncludeBlocked && prefs.callLogsIncludeBlocked,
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
                    }
                    // Encrypted RCS (`android:read_restricted_messages` on Android 17+) reminder is
                    // already emitted accurately inside phoneDataEngine.backupSpecialLocal via isRestrictedMessagesReadable().
                }
                return res.fold(
                    onSuccess = { rec ->
                        var effectiveStatus = rec.runStatus
                        var cloudErr = ""
                        if (uploadTarget != null && rec.runStatus != OperationRunStatus.FAILED) {
                            val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                            if (upRes.isFailure) {
                                cloudErr = "Cloud upload failed: ${upRes.exceptionOrNull()?.message ?: "unknown error"}"
                                if (effectiveStatus == OperationRunStatus.SUCCESS) {
                                    effectiveStatus = OperationRunStatus.COMPLETED_WITH_ISSUES
                                }
                            }
                        }
                        if (rec.runStatus == OperationRunStatus.SUCCESS) {
                            phoneDataEngine.applyPhoneDataRetention(
                                categoriesBackedUp = rec.categories,
                                messagesMaxBackups = cfg.messagesMaxBackups.takeIf { it > 0 } ?: prefs.messagesMaxBackups,
                                callLogsMaxBackups = cfg.callLogsMaxBackups.takeIf { it > 0 } ?: prefs.callLogsMaxBackups
                            )
                            if (job.keepCount > 0) {
                                phoneDataEngine.pruneSpecialBackups(job.keepCount)
                            }
                        }
                        val okParts = rec.partResults.count { it.status == PartOutcomeStatus.SUCCESS }
                            .let { if (it > 0) it else rec.categories.size }
                        val failParts = rec.partResults.count { it.status == PartOutcomeStatus.FAILED } + if (cloudErr.isNotBlank()) 1 else 0
                        val issueText = listOfNotNull(
                            rec.partResults
                                .firstOrNull { it.status == PartOutcomeStatus.FAILED || (it.status == PartOutcomeStatus.SKIPPED && it.errorMessage.isNotBlank()) }
                                ?.errorMessage?.takeIf { it.isNotBlank() },
                            cloudErr.takeIf { it.isNotBlank() }
                        ).joinToString("; ")
                        ScheduledJobOutcome(
                            runStatus = effectiveStatus,
                            succeededCount = okParts,
                            failedCount = failParts,
                            summary = "Phone data backup (${rec.categories.joinToString(", ")})",
                            errorMessage = issueText
                        )
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        val msg = err.message ?: "Phone data backup failed"
                        ScheduledJobOutcome(OperationRunStatus.FAILED, 0, 1, msg, msg)
                    }
                )
            }
            "wifi" -> {
                val daemonBackend = runCatching {
                    com.revbackup.core.privilege.PrivilegeManager.resolveDaemonBackend(env.appContext)
                }.getOrNull()
                if (!isRooted && daemonBackend == null) {
                    val msg = "${SchedulePlannerMath.BLOCK_WIFI_PRIVILEGED}: Root or Shizuku access required for Wi-Fi backup"
                    return ScheduledJobOutcome(OperationRunStatus.FAILED, 0, 1, msg, msg)
                }
                val pass = if (cfg.encryptDataDefault) store.readGlobalPassphrase() else ""
                val res = phoneDataEngine.backupSpecialLocal(
                    categories = listOf("wifi"),
                    passphrase = pass,
                    systemManager = systemManager,
                    isRooted = isRooted,
                    onProgress = { _, _, _ -> }
                )
                return res.fold(
                    onSuccess = { rec ->
                        var effectiveStatus = rec.runStatus
                        var cloudErr = ""
                        if (uploadTarget != null && rec.runStatus != OperationRunStatus.FAILED) {
                            val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                            if (upRes.isFailure) {
                                cloudErr = "Cloud upload failed: ${upRes.exceptionOrNull()?.message ?: "unknown error"}"
                                if (effectiveStatus == OperationRunStatus.SUCCESS) {
                                    effectiveStatus = OperationRunStatus.COMPLETED_WITH_ISSUES
                                }
                            }
                        }
                        if (job.keepCount > 0 && rec.runStatus == OperationRunStatus.SUCCESS) {
                            phoneDataEngine.pruneSpecialBackups(job.keepCount)
                        }
                        val failMsg = listOfNotNull(
                            rec.partResults.firstOrNull { it.status != PartOutcomeStatus.SUCCESS }?.errorMessage?.takeIf { it.isNotBlank() },
                            cloudErr.takeIf { it.isNotBlank() }
                        ).joinToString("; ")
                        ScheduledJobOutcome(
                            runStatus = effectiveStatus,
                            succeededCount = if (rec.runStatus == OperationRunStatus.FAILED) 0 else 1,
                            failedCount = if (rec.runStatus == OperationRunStatus.FAILED || cloudErr.isNotBlank()) 1 else 0,
                            summary = "Scheduled Wi-Fi backup",
                            errorMessage = failMsg
                        )
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        val msg = err.message ?: "Wi-Fi backup failed"
                        ScheduledJobOutcome(OperationRunStatus.FAILED, 0, 1, msg, msg)
                    }
                )
            }
            "wallpapers", "wallpaper" -> {
                val pass = if (cfg.encryptDataDefault) store.readGlobalPassphrase() else ""
                val res = phoneDataEngine.backupSpecialLocal(
                    categories = listOf("wallpaper"),
                    passphrase = pass,
                    systemManager = systemManager,
                    isRooted = isRooted,
                    onProgress = { _, _, _ -> }
                )
                return res.fold(
                    onSuccess = { rec ->
                        var effectiveStatus = rec.runStatus
                        var cloudErr = ""
                        if (uploadTarget != null && rec.runStatus != OperationRunStatus.FAILED) {
                            val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                            if (upRes.isFailure) {
                                cloudErr = "Cloud upload failed: ${upRes.exceptionOrNull()?.message ?: "unknown error"}"
                                if (effectiveStatus == OperationRunStatus.SUCCESS) {
                                    effectiveStatus = OperationRunStatus.COMPLETED_WITH_ISSUES
                                }
                            }
                        }
                        if (job.keepCount > 0 && rec.runStatus == OperationRunStatus.SUCCESS) {
                            phoneDataEngine.pruneSpecialBackups(job.keepCount)
                        }
                        val failMsg = listOfNotNull(
                            rec.partResults.firstOrNull { it.status != PartOutcomeStatus.SUCCESS }?.errorMessage?.takeIf { it.isNotBlank() },
                            cloudErr.takeIf { it.isNotBlank() }
                        ).joinToString("; ")
                        ScheduledJobOutcome(
                            runStatus = effectiveStatus,
                            succeededCount = if (rec.runStatus == OperationRunStatus.FAILED) 0 else 1,
                            failedCount = if (rec.runStatus == OperationRunStatus.FAILED || cloudErr.isNotBlank()) 1 else 0,
                            summary = "Scheduled wallpapers backup",
                            errorMessage = failMsg
                        )
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        val msg = err.message ?: "Wallpapers backup failed"
                        ScheduledJobOutcome(OperationRunStatus.FAILED, 0, 1, msg, msg)
                    }
                )
            }
            "app_config" -> {
                val cfg = store.readConfig()
                val labelCfg = cfg.appLabelConfigs.firstOrNull { it.id == job.configId }
                    ?: cfg.appLabelConfigs.firstOrNull { it.labelName.equals(job.tagFilter, ignoreCase = true) }
                    ?: return ScheduledJobOutcome(
                        OperationRunStatus.FAILED, 0, 1,
                        "App Config '${job.configId.ifBlank { job.name }}' not found",
                        "ERR_NOT_FOUND: App Config not found"
                    )
                val apps = loadAppsForSchedule(job.usersSpec)
                val targets = selectAppsForLabelConfig(apps, labelCfg, prefs.appTags, cfg.favoritePackages)
                if (targets.isEmpty()) {
                    return ScheduledJobOutcome(OperationRunStatus.SUCCESS, 0, 0, "No installed apps matched '${labelCfg.name}'")
                }
                val opid = backupCoordinator.startBatchBackup(
                    apps = targets,
                    template = buildRequestFromLabelConfig(labelCfg, job.destId, cfg)
                )
                val batchOut = awaitOpOutcome(opid, "App Config '${labelCfg.name}'")
                if (labelCfg.maxBackups > 0) {
                    val op = tracker.activeOps.value.firstOrNull { it.opid == opid }
                    val cleanPkgs = op?.partResults
                        ?.filter { it.status == PartOutcomeStatus.SUCCESS }
                        ?.map { it.partId }
                        ?.toSet()
                        .orEmpty()
                    targets.filter { it.packageName in cleanPkgs }.forEach {
                        appEngine.prunePackageBackups(it.packageName, labelCfg.maxBackups)
                    }
                }
                return batchOut
            }
            "folders", "folder" -> {
                val path = job.folderPath.trim()
                if (path.isBlank()) {
                    val msg = "No folder path configured on '${job.name}'"
                    return ScheduledJobOutcome(OperationRunStatus.FAILED, 0, 1, msg, msg)
                }
                val pass = if (cfg.foldersEncrypt && prefs.foldersEncrypt) store.readGlobalPassphrase() else ""
                var incrementalNoChanges = false
                val res = if (path.startsWith("content://")) {
                    phoneDataEngine.backupSafFolderTree(
                        treeUri = Uri.parse(path),
                        passphrase = pass,
                        includeHidden = cfg.foldersIncludeHidden,
                        skipCache = cfg.foldersSkipCache,
                        preserveTimestamps = cfg.foldersPreserveTimestamps,
                        compression = cfg.folderCompression
                    )
                } else {
                    val folderId = com.revbackup.core.store.UnifiedManifestCodec.computeFolderId(path)
                    val usesIncremental = store.unifiedStore.listFolderUnifiedBackups(folderId)
                        .any { it.folderMeta?.engine == "revcore-incremental" }
                    val srcDir = File(path)
                    if (usesIncremental && srcDir.isDirectory && srcDir.canRead()) {
                        runCatching {
                            val inc = com.revbackup.core.archive.RevFolderIncrementalEngine.createUnifiedIncrementalBackup(
                                sourceDir = srcDir,
                                unifiedStore = store.unifiedStore,
                                passphrase = pass,
                                candidatePassphrases = store.resolveCandidatePasswords(folderId, pass),
                                compression = cfg.folderCompression,
                                includeHidden = cfg.foldersIncludeHidden,
                                excludeCache = cfg.foldersSkipCache,
                                preserveTimestamps = cfg.foldersPreserveTimestamps
                            )
                            incrementalNoChanges = inc.noChanges
                            inc.manifest?.toPathBackupRecord() ?: PathBackupRecord(
                                ref = inc.outDir.absolutePath,
                                sourcePath = path,
                                createdAt = store.nowIso(),
                                sizeBytes = inc.archiveFile?.length() ?: 0L,
                                encrypted = pass.isNotBlank(),
                                compression = cfg.folderCompression,
                                mode = if (inc.isDelta) "incremental" else "base",
                                chainId = inc.baseRef
                            )
                        }.onFailure { if (it is CancellationException) throw it }
                    } else {
                        browser.backupPath(
                            sourcePath = path, passphrase = pass,
                            includeHidden = cfg.foldersIncludeHidden, skipCache = cfg.foldersSkipCache,
                            preserveTimestamps = cfg.foldersPreserveTimestamps,
                            compression = cfg.folderCompression
                        ) { _, _, _ -> }
                    }
                }
                return res.fold(
                    onSuccess = { rec ->
                        var effectiveStatus = rec.runStatus
                        var cloudErr = ""
                        if (!incrementalNoChanges && uploadTarget != null && rec.runStatus != OperationRunStatus.FAILED) {
                            val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                            if (upRes.isFailure) {
                                cloudErr = "Cloud upload failed: ${upRes.exceptionOrNull()?.message ?: "unknown error"}"
                                if (effectiveStatus == OperationRunStatus.SUCCESS) {
                                    effectiveStatus = OperationRunStatus.COMPLETED_WITH_ISSUES
                                }
                            }
                        }
                        if (!incrementalNoChanges && job.keepCount > 0 && rec.runStatus == OperationRunStatus.SUCCESS) {
                            browser.prunePathBackups(path, job.keepCount)
                        }
                        val errMsg = listOfNotNull(
                            rec.partResults.firstOrNull { it.status != PartOutcomeStatus.SUCCESS }?.errorMessage?.takeIf { it.isNotBlank() },
                            cloudErr.takeIf { it.isNotBlank() }
                        ).joinToString("; ")
                        ScheduledJobOutcome(
                            runStatus = effectiveStatus,
                            succeededCount = if (rec.runStatus == OperationRunStatus.FAILED) 0 else 1,
                            failedCount = if (rec.runStatus == OperationRunStatus.FAILED || cloudErr.isNotBlank()) 1 else 0,
                            summary = if (incrementalNoChanges) "Scheduled folder backup ($path): no changes"
                            else "Scheduled folder backup ($path)",
                            errorMessage = errMsg
                        )
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        val msg = err.message ?: "Folder backup failed ($path)"
                        ScheduledJobOutcome(OperationRunStatus.FAILED, 0, 1, msg, msg)
                    }
                )
            }
        }

        val apps = loadAppsForSchedule(job.usersSpec)
        val targets = selectTargetApps(apps, job, prefs.appTags, cfg.favoritePackages)
        if (targets.isEmpty()) {
            return ScheduledJobOutcome(OperationRunStatus.SUCCESS, 0, 0, "No installed apps matched '${job.name}'")
        }
        val (_, backend) = PrivilegeManager.resolveProviderAndBackend(env.appContext)
        val items = resolveItems(job.items, isRooted)
        val mode = if (backend != null) {
            BackupMode.entries.firstOrNull { it.apiKey.equals(job.mode, ignoreCase = true) } ?: BackupMode.FULL
        } else {
            BackupMode.FULL
        }
        val codec = CompressionCodec.fromApiKey(cfg.compression)
        val opid = backupCoordinator.startBatchBackup(
            apps = targets,
            template = BackupRequest(
                packageName = "",
                mode = mode,
                compression = codec,
                items = items,
                destId = job.destId,
                encryptData = cfg.encryptDataDefault,
                verify = cfg.verifyByDefault,
                manual = false,
                multipleBackupStrategy = cfg.multipleBackupStrategy,
                perPartSizeLimits = cfg.perPartSizeLimits,
                includeMagiskDenyList = cfg.includeMagiskDenyList
            )
        )
        val batchOut = awaitOpOutcome(opid, "Scheduled backup '${job.name}'")
        if (job.keepCount > 0) {
            val op = tracker.activeOps.value.firstOrNull { it.opid == opid }
            val cleanPkgs = op?.partResults
                ?.filter { it.status == PartOutcomeStatus.SUCCESS }
                ?.map { it.partId }
                ?.toSet()
                .orEmpty()
            targets.filter { it.packageName in cleanPkgs }.forEach {
                appEngine.prunePackageBackups(it.packageName, job.keepCount)
            }
        }
        return batchOut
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
        val succeededChangedPkgs = mutableSetOf<String>()
        if (changedPkgs.isNotEmpty()) {
            val (apps, _) = loadAppsProvider(0)
            val targetApps = apps.filter { it.packageName in changedPkgs && it.isInstalled }
            val (privilege, backend) = PrivilegeManager.resolveProviderAndBackend(env.appContext)
            val codec = CompressionCodec.fromApiKey(cfg.compression)
            for (app in targetApps) {
                val configuredKeys = cfg.appItems[app.packageName].orEmpty()
                val items = resolveItems(configuredKeys, isRooted)
                val req = BackupRequest(
                    packageName = app.packageName,
                    compression = codec,
                    items = items,
                    encryptData = cfg.encryptDataDefault,
                    verify = cfg.verifyByDefault,
                    manual = false,
                    multipleBackupStrategy = cfg.multipleBackupStrategy,
                    perPartSizeLimits = cfg.perPartSizeLimits,
                    includeMagiskDenyList = cfg.includeMagiskDenyList
                )
                if (backend != null) {
                    val opid = backupCoordinator.startAppBackup(app, req)
                    val out = awaitOpOutcome(opid, app.label)
                    if (out.runStatus != OperationRunStatus.FAILED) {
                        backedUpCount++
                        succeededChangedPkgs.add(app.packageName)
                    }
                } else {
                    val res = appEngine.backupAppApk(
                        app = app,
                        request = req,
                        sealMetadata = true,
                        skipExternalParts = false,
                        privilegeProvider = privilege,
                        finalizeCommit = true
                    ) { _, _, _ -> }
                    if (res.isSuccess && res.getOrNull()?.runStatus != OperationRunStatus.FAILED) {
                        backedUpCount++
                        succeededChangedPkgs.add(app.packageName)
                    }
                }
            }
            val failedAuto = targetApps.size - backedUpCount
            store.appendAudit(
                op = "auto-backup-install",
                target = "${targetApps.size} app(s)",
                status = when {
                    failedAuto == 0 -> "ok"
                    backedUpCount > 0 -> "partial"
                    else -> "error"
                },
                detail = "Auto-backed up $backedUpCount/${targetApps.size} updated/new apps (${changedPkgs.take(5).joinToString(", ")})",
                code = if (failedAuto == 0) "ERR_NONE" else "ERR_PARTIAL"
            )
        }
        val changedSet = changedPkgs.toSet()
        val prevSnapshot = currentMap.keys.mapNotNull { pkg ->
            if (prefs.contains("pkg_$pkg")) pkg to prefs.getLong("pkg_$pkg", -1L) else null
        }.toMap()
        prefs.edit().apply {
            clear()
            putBoolean(KEY_INITIALIZED, true)
            currentMap.forEach { (pkg, vc) ->
                if (pkg !in changedSet || pkg in succeededChangedPkgs) {
                    putLong("pkg_$pkg", vc)
                } else {
                    prevSnapshot[pkg]?.let { oldVc -> putLong("pkg_$pkg", oldVc) }
                }
            }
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
            val codec = CompressionCodec.fromApiKey(config.compression)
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

        fun parseUsersSpec(usersSpec: String, availableUserIds: List<Int> = listOf(0)): List<Int> {
            val trimmed = usersSpec.trim()
            val fallback = availableUserIds.filter { it >= 0 }.distinct().sorted().ifEmpty { listOf(0) }
            if (trimmed.isBlank()) return listOf(0)
            if (trimmed.equals("all", ignoreCase = true) || trimmed == "*") return fallback
            val parsed = trimmed.split(',', ';', ' ')
                .mapNotNull { token -> token.trim().toIntOrNull()?.takeIf { it >= 0 } }
                .distinct()
                .sorted()
            return parsed.ifEmpty { listOf(0) }
        }

        /**
         * Selects the newest local [BackupRecord] per (userId, package) matching [job]'s target mode
         * for scheduled restore jobs (`action == "restore"`).
         */
        fun selectTargetBackupsForRestore(
            backups: List<BackupRecord>,
            job: ScheduleJob,
            appTags: Map<String, List<String>> = emptyMap(),
            favoritePackages: Set<String> = emptySet()
        ): List<BackupRecord> {
            val allUsers = job.usersSpec.trim().let { it.equals("all", ignoreCase = true) || it == "*" }
            val allowedUsers = if (allUsers) emptySet() else parseUsersSpec(job.usersSpec).toSet()
            val userFiltered = if (allUsers) backups else backups.filter { it.userId in allowedUsers }
            val newestPerPkg = userFiltered
                .groupBy { "${it.userId}:${it.packageName}" }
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
            }.sortedWith(compareBy<BackupRecord> { it.userId }.thenBy { it.packageName })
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

