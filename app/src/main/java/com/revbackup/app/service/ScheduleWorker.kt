package com.revbackup.app.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.revbackup.app.data.model.BackupItemType
import com.revbackup.app.data.model.BackupMode
import com.revbackup.app.data.model.BackupRequest
import com.revbackup.app.data.model.CompressionCodec
import com.revbackup.app.data.model.RootBackend
import com.revbackup.app.data.model.ScheduleJob
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.data.repository.BackupRepository
import kotlinx.coroutines.flow.first
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class ScheduleWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repo = BackupRepository(applicationContext)
        val env = repo.probeEnvironment(reattachOps = false)
        if (env.rootBackend != RootBackend.NONE) {
            repo.runSchedulerTick()
        }

        // Android 8+ blocks manifest PACKAGE_ADDED receivers, so diff installed packages here.
        checkNewInstalledPackages(repo, isRooted = env.rootBackend != RootBackend.NONE)

        // Gate evaluation + execution for non-root schedules AND special phone_data / folder / tag schedules
        val allSchedules = repo.loadSchedules().filter { it.enabled && it.action == "backup" }
        val schedules = if (env.rootBackend != RootBackend.NONE) {
            allSchedules.filter { it.category != "apps" || it.targetMode == "tag" }
        } else {
            allSchedules
        }
        if (schedules.isEmpty()) return Result.success()

        val batteryIntent = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = (level * 100) / scale.coerceAtLeast(1)
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
        val isHot = tempTenths >= 440 // >= 44C thermal gate

        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val nowCal = Calendar.getInstance()
        val dayOfWeek = nowCal.get(Calendar.DAY_OF_WEEK) - 1 // 0=Sunday

        for (job in schedules) {
            val dayMatches = job.days.isEmpty() || job.days.contains(dayOfWeek)
            if (!dayMatches) continue
            if (!isScheduleDue(job, nowCal)) continue
            val gateFail = when {
                isHot -> "device too warm"
                job.requireWifi && !onWifi -> "waiting for Wi-Fi"
                job.requireCharging && !isCharging -> "waiting for charger"
                batteryPct < job.minBattery -> "battery below ${job.minBattery}%"
                else -> null
            }
            if (gateFail != null) {
                repo.localEngine.appendAudit("scheduler-gated", job.name, "skipped", "Deferred ($gateFail)", "ERR_GATED")
                continue
            }
            runLocalScheduledJob(repo, job, isRooted = env.rootBackend != RootBackend.NONE)
        }
        return Result.success()
    }

    private fun isScheduleDue(job: ScheduleJob, nowCal: Calendar): Boolean {
        val lastMs = parseIsoMillis(job.lastRun)
        val elapsedMs = if (lastMs > 0L) (nowCal.timeInMillis - lastMs) else Long.MAX_VALUE
        val minIntervalMs = when (job.cron.lowercase(Locale.US)) {
            "hourly" -> TimeUnit.MINUTES.toMillis(55)
            "weekly" -> TimeUnit.DAYS.toMillis(6)
            else -> TimeUnit.HOURS.toMillis(20) // daily
        }
        if (elapsedMs < minIntervalMs) return false
        if (job.cron.equals("hourly", ignoreCase = true)) return true

        val parts = job.atTime.split(":")
        val targetHour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
        val targetMin = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 30
        val nowMinutes = nowCal.get(Calendar.HOUR_OF_DAY) * 60 + nowCal.get(Calendar.MINUTE)
        val targetMinutes = targetHour * 60 + targetMin
        // Handle late-night schedules (e.g., 23:45) that wake just after midnight (00:00..01:30)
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

    private suspend fun runLocalScheduledJob(repo: BackupRepository, job: ScheduleJob, isRooted: Boolean) {
        val uiPrefs = runCatching { AppPreferencesRepository(applicationContext).preferencesFlow.first() }.getOrNull()
        val remoteDest = if (job.destId != "local") {
            repo.localEngine.readDestinations().firstOrNull { it.id == job.destId }
                ?.takeIf { it.type in listOf("webdav", "saf") }
        } else null
        val remotePass = remoteDest?.let { repo.localEngine.readDestinationPassword(it.id) }.orEmpty()

        when (job.category) {
            "phone_data" -> {
                val cats = job.specialCategories.ifEmpty { listOf("messages", "call_logs", "contacts") }
                val wantsEnc = uiPrefs != null && (
                    (cats.contains("messages") && uiPrefs.messagesEncrypt) ||
                        (cats.contains("call_logs") && uiPrefs.callLogsEncrypt)
                    )
                val pass = if (wantsEnc) repo.localEngine.readGlobalPassphrase() else ""
                if (isRooted) {
                    repo.startSpecialBackup(cats, repo.loadConfig().compression, pass, uiPrefs?.messagesPortableJson ?: true, destId = job.destId)
                    repo.awaitRunningOperations()
                } else {
                    val res = repo.phoneDataEngine.backupSpecialLocal(
                        categories = cats,
                        passphrase = pass,
                        includeMms = uiPrefs?.messagesIncludeMms ?: true,
                        messagesMaxCount = uiPrefs?.messagesMaxCount ?: 0,
                        portableJson = uiPrefs?.messagesPortableJson ?: true,
                        callLogsMaxCount = uiPrefs?.callLogsMaxCount ?: 0,
                        callLogsIncludeBlocked = uiPrefs?.callLogsIncludeBlocked ?: true
                    ) { _, _, _ -> }
                    res.onSuccess { rec ->
                        if (remoteDest != null) {
                            repo.webDavClient.uploadBackupDir(remoteDest, remotePass, "_special", File(rec.ref))
                        }
                        if (job.keepCount > 0) {
                            repo.phoneDataEngine.pruneSpecialBackups(job.keepCount)
                        }
                    }
                }
                repo.saveSchedule(job.copy(lastRun = repo.localEngine.nowIso()))
                repo.localEngine.appendAudit("schedule-run", job.name, "ok", "Scheduled phone data backup (${cats.joinToString(", ")})", "ERR_NONE")
                return
            }
            "folder" -> {
                val path = job.folderPath.ifBlank { "/sdcard/Download" }
                val pass = if (uiPrefs?.foldersEncrypt == true) repo.localEngine.readGlobalPassphrase() else ""
                if (isRooted) {
                    repo.startPathBackup(path, repo.loadConfig().compression, pass, destId = job.destId)
                    repo.awaitRunningOperations()
                } else {
                    val res = repo.localEngine.backupPath(
                        sourcePath = path,
                        passphrase = pass,
                        includeHidden = uiPrefs?.foldersIncludeHidden ?: false,
                        skipCache = uiPrefs?.foldersSkipCache ?: true,
                        preserveTimestamps = uiPrefs?.foldersPreserveTimestamps ?: true
                    ) { _, _, _ -> }
                    res.onSuccess { rec ->
                        if (remoteDest != null) {
                            repo.webDavClient.uploadBackupDir(remoteDest, remotePass, "_paths", File(rec.ref))
                        }
                        if (job.keepCount > 0) {
                            repo.localEngine.prunePathBackups(path, job.keepCount)
                        }
                    }
                }
                repo.saveSchedule(job.copy(lastRun = repo.localEngine.nowIso()))
                repo.localEngine.appendAudit("schedule-run", job.name, "ok", "Scheduled folder backup ($path)", "ERR_NONE")
                return
            }
        }

        val (apps, _) = repo.loadApps(0)
        val appTags: Map<String, List<String>> = if (job.targetMode == "tag") {
            uiPrefs?.appTags.orEmpty()
        } else emptyMap()
        val targets = when (job.targetMode) {
            "all" -> apps.filter { !it.isSystem && !it.excluded && it.isInstalled }
            "tag" -> apps.filter { app ->
                app.isInstalled && appTags[app.packageName].orEmpty().any { t -> t.equals(job.tagFilter, ignoreCase = true) }
            }
            else -> apps.filter { job.packages.contains(it.packageName) && it.isInstalled }
        }
        if (targets.isEmpty()) return

        val items = job.items.mapNotNull { key ->
            BackupItemType.entries.firstOrNull { it.apiKey == key }
        }.toSet().ifEmpty {
            if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS)
            else setOf(BackupItemType.APK, BackupItemType.MEDIA)
        }

        if (isRooted) {
            val mode = BackupMode.entries.firstOrNull { it.apiKey.equals(job.mode, ignoreCase = true) } ?: BackupMode.FULL
            repo.startBatchBackup(
                apps = targets,
                template = BackupRequest(
                    packageName = "",
                    mode = mode,
                    compression = CompressionCodec.entries.firstOrNull { it.apiKey.equals(repo.loadConfig().compression, ignoreCase = true) } ?: CompressionCodec.ZSTD,
                    items = items,
                    destId = job.destId,
                    verify = true,
                    manual = false
                )
            )
            repo.awaitRunningOperations()
            repo.saveSchedule(job.copy(lastRun = repo.localEngine.nowIso()))
            return
        }

        var okCount = 0
        for (app in targets) {
            val req = BackupRequest(
                packageName = app.packageName,
                mode = BackupMode.FULL,
                compression = CompressionCodec.GZIP,
                items = items,
                destId = job.destId,
                verify = true,
                manual = false
            )
            val res = repo.localEngine.backupAppApk(app, req) { _, _, _ -> }
            res.onSuccess { rec ->
                okCount++
                if (remoteDest != null) {
                    repo.webDavClient.uploadBackupDir(remoteDest, remotePass, app.packageName, File(rec.ref))
                }
                if (job.keepCount > 0) {
                    repo.localEngine.prunePackageBackups(app.packageName, job.keepCount)
                }
            }
        }
        repo.saveSchedule(job.copy(lastRun = repo.localEngine.nowIso()))
        repo.localEngine.appendAudit(
            op = "schedule-run",
            target = job.name,
            status = if (okCount > 0) "ok" else "error",
            detail = "Scheduled backup saved $okCount / ${targets.size} app(s)",
            code = "ERR_NONE"
        )
    }

    /**
     * Replaces manifest PACKAGE_ADDED receivers blocked on Android 8+.
     * Persists a lightweight snapshot of installed user package versions and backs up
     * newly added or updated packages when `autoBackupOnInstall` is enabled.
     */
    private suspend fun checkNewInstalledPackages(repo: BackupRepository, isRooted: Boolean) {
        runCatching {
            val cfg = repo.loadConfig()
            val prefs = applicationContext.getSharedPreferences(PREFS_PKG_SNAPSHOT, Context.MODE_PRIVATE)
            val pm = applicationContext.packageManager
            @Suppress("DEPRECATION")
            val installed = pm.getInstalledPackages(0)
                .filter { pkgInfo ->
                    val flags = pkgInfo.applicationInfo?.flags ?: 0
                    (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 &&
                        pkgInfo.packageName != applicationContext.packageName
                }

            val currentMap = installed.associate { pkgInfo ->
                val vc = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pkgInfo.versionCode.toLong()
                }
                pkgInfo.packageName to vc
            }

            val initialized = prefs.getBoolean(KEY_INITIALIZED, false)
            if (!initialized) {
                prefs.edit().apply {
                    putBoolean(KEY_INITIALIZED, true)
                    currentMap.forEach { (pkg, vc) -> putLong("pkg_$pkg", vc) }
                    apply()
                }
                return@runCatching
            }

            val changedPkgs = if (cfg.autoBackupOnInstall) {
                currentMap.filter { (pkg, vc) ->
                    !cfg.excludedPackages.contains(pkg) &&
                        com.revbackup.app.data.privilege.SecurityValidators.isValidPackageName(pkg) &&
                        (!prefs.contains("pkg_$pkg") || prefs.getLong("pkg_$pkg", -1L) != vc)
                }.keys.toList()
            } else emptyList()

            if (changedPkgs.isNotEmpty()) {
                val (apps, _) = repo.loadApps(0)
                val targetApps = apps.filter { it.packageName in changedPkgs && it.isInstalled }
                for (app in targetApps) {
                    if (isRooted) {
                        repo.startAppBackup(app, BackupRequest(packageName = app.packageName, manual = false))
                    } else {
                        repo.localEngine.backupAppApk(app, BackupRequest(packageName = app.packageName, manual = false)) { _, _, _ -> }
                    }
                }
                repo.localEngine.appendAudit(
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
        }
    }

    companion object {
        private const val WORK_NAME = "revbackup_scheduler_heartbeat"
        private const val PREFS_PKG_SNAPSHOT = "revbackup_pkg_snapshot"
        private const val KEY_INITIALIZED = "initialized"

        fun enqueuePeriodicHeartbeat(context: Context) {
            val req = PeriodicWorkRequestBuilder<ScheduleWorker>(30, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
