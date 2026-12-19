package com.revbackup.core.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.core.content.ContextCompat
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.index.RevIndexDatabase
import com.revbackup.core.index.RevIndexRepository
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevSecretBox
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Persistent local vault metadata & storage manager (paths, config, passphrases,
 * destinations, rclone remotes, schedules, and audit log).
 */
class RevVaultStore(val env: EngineEnvironment) {
    val context: Context get() = env.appContext

    val stateDir: File get() {
        val revDir = env.stateDir
        val legacyDir = File(context.filesDir, "vdbackup")
        if (!revDir.exists() && legacyDir.exists()) {
            legacyDir.renameTo(revDir)
        }
        return revDir.apply { mkdirs() }
    }
    private val stateLock = Any()
    private val configMutex = Mutex()

    private fun writeAtomicStateText(target: File, text: String) {
        synchronized(stateLock) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
            try {
                tmp.writeText(text, Charsets.UTF_8)
                RevPosixFs.atomicReplaceFile(tmp, target, fsyncFile = true)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun readSecretSlot(file: File): String =
        RevSecretBox.readSecretFile(file, stateDir)

    private fun writeSecretSlot(file: File, value: String) {
        RevSecretBox.writeSecretFile(file, value, stateDir)
    }

    private fun wipeSecretSlot(file: File): Boolean =
        RevSecretBox.secureZeroAndDelete(file)

    val indexRepository: RevIndexRepository by lazy {
        RevIndexRepository(RevIndexDatabase.getInstance(context))
    }

    val unifiedStore: com.revbackup.core.store.UnifiedBackupStore by lazy {
        com.revbackup.core.store.UnifiedBackupStore(this)
    }

    val legacyBackupsRoot: File get() = File(stateDir, "backups").apply { mkdirs() }

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun defaultSurvivableExternalDir(): File? = runCatching {
        Environment.getExternalStorageDirectory()?.let { File(it, "RevBackup") }
    }.getOrNull()

    fun ensureNoMedia(dir: File) {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            if (dir.isDirectory && dir.canWrite()) {
                val nm = File(dir, ".nomedia")
                if (!nm.exists()) nm.writeText("")
            }
        }
    }

    private fun isWritableDir(target: File): Boolean = runCatching {
        if (!target.exists()) target.mkdirs()
        if (target.isDirectory && target.canWrite()) {
            val probe = File(target, ".rev_probe")
            probe.writeText("ok")
            probe.delete()
            ensureNoMedia(target)
            true
        } else false
    }.getOrDefault(false)

    val backupsRoot: File
        get() {
            val configured = readConfiguredBackupsDir()
            if (configured.isNotBlank()) {
                val target = File(configured)
                if (isWritableDir(target)) return target
                if (configured.startsWith("/sdcard") || configured.startsWith("/storage")) {
                    context.getExternalFilesDir("RevBackup")?.let { extDir ->
                        if (isWritableDir(extDir)) return extDir
                    }
                }
            }
            if (hasAllFilesAccess()) {
                defaultSurvivableExternalDir()?.let { extRoot ->
                    if (isWritableDir(extRoot)) return extRoot
                }
            }
            env.defaultBackupRoot?.let { customDefault ->
                if (isWritableDir(customDefault)) return customDefault
            }
            return legacyBackupsRoot.also { ensureNoMedia(it) }
        }

    val pathBackupsRoot: File get() = File(backupsRoot, ".paths").apply { ensureNoMedia(this) }
    val configExportsDir: File get() = File(backupsRoot, ".config_exports").apply { ensureNoMedia(this) }
    val logsDir: File get() = File(stateDir, "logs").apply { mkdirs() }

    private fun readConfiguredBackupsDir(): String = runCatching {
        if (!configFile.exists()) return@runCatching ""
        JSONObject(configFile.readText()).optString("backups_dir", "").trim()
    }.getOrDefault("")

    fun allBackupRoots(): List<File> = listOfNotNull(
        backupsRoot,
        defaultSurvivableExternalDir(),
        env.defaultBackupRoot,
        runCatching { context.getExternalFilesDir("RevBackup") }.getOrNull(),
        legacyBackupsRoot
    )
        .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        .filter { it.exists() && it.isDirectory }

    internal val configFile: File get() = File(stateDir, "config.json")
    internal val destsFile: File get() = File(stateDir, "dests.json")
    internal val remotesFile: File get() = File(stateDir, "remotes.json")
    internal val schedulesFile: File get() = File(stateDir, "schedules.json")
    private val auditFile: File get() = File(logsDir, "audit.jsonl")

    private val isoFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

    private val stampFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun nowIso(): String = isoFormat.format(Date())


    val stampNow: String get() = stampFormat.format(Date())

    fun getStorageStats(dir: File = backupsRoot): Pair<Long, Long> {
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes to stat.totalBytes
        }.getOrDefault(0L to 0L)
    }

    fun calculateDirectorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }


    // ---- Config, Destinations, Remotes, Schedules, Audit Log ----

    suspend fun readConfig(): AppEngineConfig = withContext(Dispatchers.IO) {
        if (!configFile.exists()) return@withContext AppEngineConfig(backupsDir = backupsRoot.absolutePath)
        runCatching {
            val o = JSONObject(configFile.readText())
            val excl = buildSet {
                val arr = o.optJSONArray("excluded_packages") ?: o.optJSONArray("excluded")
                if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
            }
            val dataExcl = buildSet {
                val arr = o.optJSONArray("data_excluded_packages") ?: o.optJSONArray("blacklist_data")
                if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
            }
            val appItemsMap = buildMap<String, List<String>> {
                o.optJSONObject("app_items")?.let { obj ->
                    obj.keys().forEach { pkg ->
                        val a = obj.optJSONArray(pkg) ?: return@forEach
                        val items = buildList { for (i in 0 until a.length()) add(a.optString(i)) }
                        if (items.isNotEmpty()) put(pkg, items)
                    }
                }
            }
            val favorites = buildSet {
                o.optJSONArray("favorite_packages")?.let { arr ->
                    for (i in 0 until arr.length()) add(arr.optString(i))
                }
            }
            val includeGlobsMap = buildMap<String, List<String>> {
                o.optJSONObject("app_include_globs")?.let { obj ->
                    obj.keys().forEach { pkg ->
                        val a = obj.optJSONArray(pkg) ?: return@forEach
                        val globs = buildList { for (i in 0 until a.length()) add(a.optString(i)) }.filter { it.isNotBlank() }
                        if (globs.isNotEmpty()) put(pkg, globs)
                    }
                }
            }
            val excludeGlobsMap = buildMap<String, List<String>> {
                o.optJSONObject("app_exclude_globs")?.let { obj ->
                    obj.keys().forEach { pkg ->
                        val a = obj.optJSONArray(pkg) ?: return@forEach
                        val globs = buildList { for (i in 0 until a.length()) add(a.optString(i)) }.filter { it.isNotBlank() }
                        if (globs.isNotEmpty()) put(pkg, globs)
                    }
                }
            }
            val maxSizeMap = buildMap<String, Int> {
                o.optJSONObject("app_max_size_mb")?.let { obj ->
                    obj.keys().forEach { pkg ->
                        val mb = obj.optInt(pkg, 0)
                        if (mb > 0) put(pkg, mb)
                    }
                }
            }
            val profilesList = buildList {
                o.optJSONArray("backup_profiles")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val po = arr.optJSONObject(i) ?: continue
                        val pItems = mutableListOf<String>()
                        po.optJSONArray("items")?.let { a -> for (k in 0 until a.length()) pItems.add(a.optString(k)) }
                        val pInc = mutableListOf<String>()
                        po.optJSONArray("include_globs")?.let { a -> for (k in 0 until a.length()) pInc.add(a.optString(k)) }
                        val pExc = mutableListOf<String>()
                        po.optJSONArray("exclude_globs")?.let { a -> for (k in 0 until a.length()) pExc.add(a.optString(k)) }
                        add(
                            BackupConfigProfile(
                                id = po.optString("id"),
                                name = po.optString("name"),
                                mode = po.optString("mode", "full"),
                                compression = po.optString("compression", "zstd:1").let { if (it == "zstd:10") "zstd:1" else it },
                                items = pItems.ifEmpty { listOf("apk", "data", "permissions") },
                                keepCount = po.optInt("keep_count", 5),
                                encryptData = po.optBoolean("encrypt_data", true),
                                includeGlobs = pInc,
                                excludeGlobs = pExc,
                                maxSizeMb = po.optInt("max_size_mb", 0),
                                cleanRestore = po.optBoolean("clean_restore", false)
                            )
                        )
                    }
                }
            }
            val perPartLimits = o.optJSONObject("per_part_size_limits")?.let { lim ->
                PerPartSizeLimits(
                    dataMb = lim.optInt("data_mb", 0),
                    externalMb = lim.optInt("external_mb", 0),
                    mediaMb = lim.optInt("media_mb", 0),
                    obbMb = lim.optInt("obb_mb", 0)
                )
            } ?: PerPartSizeLimits()
            val labelConfigsList = buildList {
                o.optJSONArray("app_label_configs")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val co = arr.optJSONObject(i) ?: continue
                        val cItems = mutableListOf<String>()
                        co.optJSONArray("items")?.let { a -> for (k in 0 until a.length()) cItems.add(a.optString(k)) }
                        val limObj = co.optJSONObject("size_limits")
                        add(
                            AppLabelConfig(
                                id = co.optString("id"),
                                name = co.optString("name", co.optString("label_name")),
                                labelName = co.optString("label_name"),
                                items = cItems.ifEmpty { listOf("apk", "data", "permissions") },
                                mode = co.optString("mode", "full"),
                                compression = CompressionCodec.normalizeKey(co.optString("compression", "zstd:1")),
                                multipleBackupStrategy = MultipleBackupStrategy.fromWire(co.optString("multiple_backup_strategy", "single")),
                                maxBackups = co.optInt("max_backups", 5),
                                maxAgeDays = co.optInt("max_age_days", 30),
                                backupCache = co.optBoolean("backup_cache", false),
                                encryptData = co.optBoolean("encrypt_data", true),
                                includeRuntimePerms = co.optBoolean("include_runtime_perms", true),
                                includeSpecialData = co.optBoolean("include_special_data", true),
                                includeSsaid = co.optBoolean("include_ssaid", false),
                                includeMagiskDenyList = co.optBoolean("include_magisk_denylist", false),
                                sizeLimits = PerPartSizeLimits(
                                    dataMb = limObj?.optInt("data_mb", 0) ?: 0,
                                    externalMb = limObj?.optInt("external_mb", 0) ?: 0,
                                    mediaMb = limObj?.optInt("media_mb", 0) ?: 0,
                                    obbMb = limObj?.optInt("obb_mb", 0) ?: 0
                                ),
                                enabled = co.optBoolean("enabled", true)
                            )
                        )
                    }
                }
            }
            AppEngineConfig(
                compression = CompressionCodec.normalizeKey(o.optString("compression", "zstd:1")),
                folderCompression = CompressionCodec.normalizeKey(o.optString("folder_compression", "zstd:1")),
                defaultBackupMode = o.optString("default_backup_mode", "full"),
                networkPolicy = o.optString("network_policy", "any"),
                batchAppTimeoutSec = o.optInt("batch_app_timeout", 1800),
                thermalThrottle = o.optBoolean("thermal_throttle", true),
                spacePreflight = o.optBoolean("space_preflight", true),
                spoofInstallerDefault = o.optBoolean("spoof_installer", false),
                spoofInstallerPkg = o.optString("spoof_installer_pkg", "com.android.vending"),
                autoBackupOnInstall = o.optBoolean("auto_backup_on_install", false),
                autoBackupKeep = o.optInt("auto_backup_keep", 5),
                manualKeep = o.optBoolean("manual_keep", false),
                verifyByDefault = o.optBoolean("verify_default", true),
                includeCache = o.optBoolean("include_cache", false),
                localCopy = o.optBoolean("local_copy", false),
                encryptDataDefault = o.optBoolean("encrypt_data", true),
                encryptApkDefault = o.optBoolean("encrypt_apk", false),
                relaunchApps = o.optBoolean("relaunch_apps", false),
                includeSsaidDefault = o.optBoolean("include_ssaid_default", false),
                includeNetpolicyDefault = o.optBoolean("include_netpolicy_default", false),
                appItems = appItemsMap,
                hasAgeKeypair = o.optBoolean("has_age_keypair", false),
                agePublicKey = o.optString("age_public_key", ""),
                excludedPackages = excl,
                dataExcludedPackages = dataExcl,
                favoritePackages = favorites,
                appIncludeGlobs = includeGlobsMap,
                appExcludeGlobs = excludeGlobsMap,
                appMaxSizeMb = maxSizeMap,
                backupProfiles = profilesList,
                backupsDir = o.optString("backups_dir", backupsRoot.absolutePath),
                multipleBackupStrategy = MultipleBackupStrategy.fromWire(o.optString("multiple_backup_strategy", "single")),
                maxBackupAgeDays = o.optInt("max_backup_age_days", 30),
                allowBatchApkDowngrades = o.optBoolean("allow_batch_apk_downgrades", false),
                inPlaceApkDowngrades = o.optBoolean("in_place_apk_downgrades", false),
                forcePlayStoreInstaller = o.optBoolean("force_play_store_installer", false),
                includeMagiskDenyList = o.optBoolean("include_magisk_denylist", false),
                perPartSizeLimits = perPartLimits,
                appLabelConfigs = labelConfigsList,
                runtimePermissionsRestoreMode = o.optString("runtime_permissions_restore_mode", "backed_up"),
                restoreSpecialDataDefault = o.optBoolean("restore_special_data_default", true),
                encryptionPasswordStrategy = o.optString("encryption_password_strategy", "standard"),
                showSystemApps = o.optBoolean("show_system_apps", false),
                messagesIncludeMms = o.optBoolean("messages_include_mms", true),
                messagesIncludeRcs = o.optBoolean("messages_include_rcs", true),
                messagesPortableJson = o.optBoolean("messages_portable_json", true),
                messagesMaxCount = o.optInt("messages_max_count", 0),
                messagesMaxBackups = o.optInt("messages_max_backups", 0),
                messagesCompression = CompressionCodec.normalizeKey(o.optString("messages_compression", o.optString("compression", "zstd:1"))),
                callLogsMaxCount = o.optInt("call_logs_max_count", 0),
                callLogsMaxBackups = o.optInt("call_logs_max_backups", 0),
                callLogsIncludeBlocked = o.optBoolean("call_logs_include_blocked", true),
                callLogsCompression = CompressionCodec.normalizeKey(o.optString("call_logs_compression", o.optString("compression", "zstd:1"))),
                foldersIncludeHidden = o.optBoolean("folders_include_hidden", false),
                foldersSkipCache = o.optBoolean("folders_skip_cache", true),
                foldersPreserveTimestamps = o.optBoolean("folders_preserve_timestamps", true),
                foldersEncrypt = o.optBoolean("folders_encrypt", true),
                autoCloudUpload = o.optBoolean("auto_cloud_upload", false),
                autoCloudWifiOnly = o.optBoolean("auto_cloud_wifi_only", true),
                testPdras = o.optBoolean("test_pdras", false),
                extraLogging = o.optBoolean("extra_logging", false),
                skipSpaceChecks = o.optBoolean("skip_space_checks", false),
                extendScheduleDataSyncTimeout = o.optBoolean("extend_datasync_timeout", false)
            )
        }.getOrDefault(AppEngineConfig(backupsDir = backupsRoot.absolutePath))
    }

    suspend fun writeConfig(cfg: AppEngineConfig) = withContext(Dispatchers.IO) {
        val appItemsObj = JSONObject().apply {
            cfg.appItems.forEach { (pkg, items) -> put(pkg, JSONArray(items)) }
        }
        val obj = JSONObject().apply {
            put("compression", CompressionCodec.normalizeKey(cfg.compression))
            put("folder_compression", CompressionCodec.normalizeKey(cfg.folderCompression))
            put("default_backup_mode", cfg.defaultBackupMode)
            put("network_policy", cfg.networkPolicy)
            put("batch_app_timeout", cfg.batchAppTimeoutSec)
            put("thermal_throttle", cfg.thermalThrottle)
            put("space_preflight", cfg.spacePreflight)
            put("spoof_installer", cfg.spoofInstallerDefault)
            put("spoof_installer_pkg", cfg.spoofInstallerPkg)
            put("auto_backup_on_install", cfg.autoBackupOnInstall)
            put("auto_backup_keep", cfg.autoBackupKeep)
            put("manual_keep", cfg.manualKeep)
            put("verify_default", cfg.verifyByDefault)
            put("include_cache", cfg.includeCache)
            put("local_copy", cfg.localCopy)
            put("encrypt_data", cfg.encryptDataDefault)
            put("encrypt_apk", cfg.encryptApkDefault)
            put("relaunch_apps", cfg.relaunchApps)
            put("include_ssaid_default", cfg.includeSsaidDefault)
            put("include_netpolicy_default", cfg.includeNetpolicyDefault)
            put("app_items", appItemsObj)
            put("has_age_keypair", cfg.hasAgeKeypair)
            put("age_public_key", cfg.agePublicKey)
            put("excluded_packages", JSONArray(cfg.excludedPackages.toList()))
            put("data_excluded_packages", JSONArray(cfg.dataExcludedPackages.toList()))
            put("favorite_packages", JSONArray(cfg.favoritePackages.toList()))
            put("app_include_globs", JSONObject().apply {
                cfg.appIncludeGlobs.forEach { (k, v) -> put(k, JSONArray(v)) }
            })
            put("app_exclude_globs", JSONObject().apply {
                cfg.appExcludeGlobs.forEach { (k, v) -> put(k, JSONArray(v)) }
            })
            put("app_max_size_mb", JSONObject().apply {
                cfg.appMaxSizeMb.forEach { (k, v) -> put(k, v) }
            })
            put("backup_profiles", JSONArray().apply {
                cfg.backupProfiles.forEach { p ->
                    put(JSONObject().apply {
                        put("id", p.id)
                        put("name", p.name)
                        put("mode", p.mode)
                        put("compression", CompressionCodec.normalizeKey(p.compression))
                        put("items", JSONArray(p.items))
                        put("keep_count", p.keepCount)
                        put("encrypt_data", p.encryptData)
                        put("include_globs", JSONArray(p.includeGlobs))
                        put("exclude_globs", JSONArray(p.excludeGlobs))
                        put("max_size_mb", p.maxSizeMb)
                        put("clean_restore", p.cleanRestore)
                    })
                }
            })
            put("backups_dir", cfg.backupsDir)
            put("multiple_backup_strategy", cfg.multipleBackupStrategy.wireKey)
            put("max_backup_age_days", cfg.maxBackupAgeDays)
            put("allow_batch_apk_downgrades", cfg.allowBatchApkDowngrades)
            put("in_place_apk_downgrades", cfg.inPlaceApkDowngrades)
            put("force_play_store_installer", cfg.forcePlayStoreInstaller)
            put("include_magisk_denylist", cfg.includeMagiskDenyList)
            put("runtime_permissions_restore_mode", cfg.runtimePermissionsRestoreMode)
            put("restore_special_data_default", cfg.restoreSpecialDataDefault)
            put("encryption_password_strategy", cfg.encryptionPasswordStrategy)
            put("show_system_apps", cfg.showSystemApps)
            put("messages_include_mms", cfg.messagesIncludeMms)
            put("messages_include_rcs", cfg.messagesIncludeRcs)
            put("messages_portable_json", cfg.messagesPortableJson)
            put("messages_max_count", cfg.messagesMaxCount)
            put("messages_max_backups", cfg.messagesMaxBackups)
            put("messages_compression", CompressionCodec.normalizeKey(cfg.messagesCompression))
            put("call_logs_max_count", cfg.callLogsMaxCount)
            put("call_logs_max_backups", cfg.callLogsMaxBackups)
            put("call_logs_include_blocked", cfg.callLogsIncludeBlocked)
            put("call_logs_compression", CompressionCodec.normalizeKey(cfg.callLogsCompression))
            put("folders_include_hidden", cfg.foldersIncludeHidden)
            put("folders_skip_cache", cfg.foldersSkipCache)
            put("folders_preserve_timestamps", cfg.foldersPreserveTimestamps)
            put("folders_encrypt", cfg.foldersEncrypt)
            put("auto_cloud_upload", cfg.autoCloudUpload)
            put("auto_cloud_wifi_only", cfg.autoCloudWifiOnly)
            put("test_pdras", cfg.testPdras)
            put("extra_logging", cfg.extraLogging)
            put("skip_space_checks", cfg.skipSpaceChecks)
            put("extend_datasync_timeout", cfg.extendScheduleDataSyncTimeout)
            put("per_part_size_limits", JSONObject().apply {
                put("data_mb", cfg.perPartSizeLimits.dataMb)
                put("external_mb", cfg.perPartSizeLimits.externalMb)
                put("media_mb", cfg.perPartSizeLimits.mediaMb)
                put("obb_mb", cfg.perPartSizeLimits.obbMb)
            })
            put("app_label_configs", JSONArray().apply {
                cfg.appLabelConfigs.forEach { c ->
                    put(JSONObject().apply {
                        put("id", c.id)
                        put("name", c.name)
                        put("label_name", c.labelName)
                        put("items", JSONArray(c.items))
                        put("mode", c.mode)
                        put("compression", c.compression)
                        put("multiple_backup_strategy", c.multipleBackupStrategy.wireKey)
                        put("max_backups", c.maxBackups)
                        put("max_age_days", c.maxAgeDays)
                        put("backup_cache", c.backupCache)
                        put("encrypt_data", c.encryptData)
                        put("include_runtime_perms", c.includeRuntimePerms)
                        put("include_special_data", c.includeSpecialData)
                        put("include_ssaid", c.includeSsaid)
                        put("include_magisk_denylist", c.includeMagiskDenyList)
                        put("size_limits", JSONObject().apply {
                            put("data_mb", c.sizeLimits.dataMb)
                            put("external_mb", c.sizeLimits.externalMb)
                            put("media_mb", c.sizeLimits.mediaMb)
                            put("obb_mb", c.sizeLimits.obbMb)
                        })
                        put("enabled", c.enabled)
                    })
                }
            })
        }
        writeAtomicStateText(configFile, obj.toString(2))
    }

    suspend fun updateConfig(transform: (AppEngineConfig) -> AppEngineConfig): AppEngineConfig =
        withContext(Dispatchers.IO) {
            configMutex.withLock {
                val next = transform(readConfig())
                writeConfig(next)
                next
            }
        }

    private val localCredsDir: File
        get() = File(stateDir, "creds").apply {
            mkdirs()
            RevSecretBox.enforceOwnerOnlyDir(this)
        }
    private val oldPasswordsFile: File get() = File(localCredsDir, "pass.history.json")
    private val ageIdentityFile: File get() = File(localCredsDir, "age_identity.pk8")

    /**
     * Imports any legacy `.rev_device_key` files left on external backup roots by older versions
     * into KeyStore-wrapped `pass.device` / `pass.history.json`, then zeroes and deletes them
     * so shared storage never holds plaintext encryption keys.
     */
    private fun migrateAndPurgeLegacyExternalDeviceKeys(activeKey: String = ""): List<String> {
        val migrated = mutableListOf<String>()
        val legacyFiles = runCatching {
            allBackupRoots().map { File(it, VAULT_DEVICE_KEY_FILE) }
        }.getOrDefault(emptyList())
        for (vf in legacyFiles) {
            if (!vf.exists() || !vf.isFile) continue
            val vk = runCatching { vf.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            if (vk.isNotBlank()) {
                migrated.add(vk)
                if (activeKey.isNotBlank() && vk != activeKey) {
                    addOldPasswordSync(vk)
                }
            }
            runCatching { RevSecretBox.secureZeroAndDelete(vf) }
        }
        return migrated.distinct()
    }

    suspend fun getLocalPassphraseStatus(packageName: String): PassphraseStatus = withContext(Dispatchers.IO) {
        val g = File(localCredsDir, "pass.global").exists()
        val a = packageName.isNotBlank() && File(localCredsDir, "pass.app.$packageName").exists()
        PassphraseStatus(globalSet = g, appSet = a)
    }

    suspend fun setLocalGlobalPassphrase(password: String): Boolean = withContext(Dispatchers.IO) {
        synchronized(stateLock) {
            val f = File(localCredsDir, "pass.global")
            val previous = readSecretSlot(f).trim()
            if (previous.isNotBlank() && previous != password.trim()) {
                addOldPasswordSync(previous)
            }
            if (password.isBlank()) {
                wipeSecretSlot(f)
                !f.exists()
            } else {
                writeSecretSlot(f, password.trim())
                f.exists()
            }
        }
    }

    suspend fun setLocalAppPassphrase(packageName: String, password: String): Boolean = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext false
        synchronized(stateLock) {
            val f = File(localCredsDir, "pass.app.$packageName")
            val previous = readSecretSlot(f).trim()
            if (previous.isNotBlank() && previous != password.trim()) {
                addOldPasswordSync(previous)
            }
            if (password.isBlank()) {
                wipeSecretSlot(f)
                !f.exists()
            } else {
                writeSecretSlot(f, password.trim())
                f.exists()
            }
        }
    }

    fun readOldPasswords(): List<String> = synchronized(stateLock) {
        runCatching {
            if (!oldPasswordsFile.exists()) return@runCatching emptyList()
            val raw = readSecretSlot(oldPasswordsFile)
            if (raw.isBlank()) return@runCatching emptyList()
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }

    private fun addOldPasswordSync(password: String) {
        val trimmed = password.trim()
        if (trimmed.isBlank()) return
        synchronized(stateLock) {
            val updated = (listOf(trimmed) + readOldPasswords().filterNot { it == trimmed }).take(16)
            writeSecretSlot(oldPasswordsFile, JSONArray(updated).toString())
        }
    }

    suspend fun addOldPassword(password: String): List<String> = withContext(Dispatchers.IO) {
        addOldPasswordSync(password)
        readOldPasswords()
    }

    suspend fun removeOldPassword(index: Int): List<String> = withContext(Dispatchers.IO) {
        synchronized(stateLock) {
            val list = readOldPasswords().toMutableList()
            if (index in list.indices) {
                list.removeAt(index)
                writeSecretSlot(oldPasswordsFile, JSONArray(list).toString())
            }
            list
        }
    }

    suspend fun clearOldPasswords(): Boolean = withContext(Dispatchers.IO) {
        synchronized(stateLock) {
            runCatching { wipeSecretSlot(oldPasswordsFile) }.getOrDefault(false)
        }
    }

    fun getOrCreateDeviceManagedKey(): String = synchronized(stateLock) {
        val devFile = File(localCredsDir, "pass.device")
        if (devFile.exists()) {
            val existing = runCatching { readSecretSlot(devFile).trim() }.getOrDefault("")
            if (existing.isNotBlank()) {
                migrateAndPurgeLegacyExternalDeviceKeys(activeKey = existing)
                return@synchronized existing
            }
        }

        // One-time migration from any legacy external `.rev_device_key` file, immediately purging it from shared storage
        val migratedLegacy = migrateAndPurgeLegacyExternalDeviceKeys()
        val recovered = migratedLegacy.firstOrNull()
        if (recovered != null) {
            runCatching { writeSecretSlot(devFile, recovered) }
            migratedLegacy.drop(1).forEach { extra ->
                if (extra != recovered) addOldPasswordSync(extra)
            }
            return@synchronized recovered
        }

        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val generated = "revdev_" + bytes.joinToString("") { "%02x".format(it) }
        runCatching {
            writeSecretSlot(devFile, generated)
        }
        generated
    }

    fun exportCredentialsBundleSync(includeCustomSecrets: Boolean): JSONObject = synchronized(stateLock) {
        JSONObject().apply {
            val devFile = File(localCredsDir, "pass.device")
            if (devFile.exists()) {
                val dk = readSecretSlot(devFile).trim()
                if (dk.isNotBlank()) put("device_key", dk)
            }
            put("old_passwords", JSONArray(readOldPasswords()))
            if (includeCustomSecrets) {
                val globalFile = File(localCredsDir, "pass.global")
                if (globalFile.exists()) put("global_pass", readSecretSlot(globalFile).trim())
                val appPasses = JSONObject()
                val destPasses = JSONObject()
                localCredsDir.listFiles()?.forEach { f ->
                    when {
                        f.name.startsWith("pass.app.") -> {
                            appPasses.put(f.name.removePrefix("pass.app."), readSecretSlot(f).trim())
                        }
                        f.name.startsWith("dest.") && f.name.endsWith(".pass") -> {
                            val id = f.name.removePrefix("dest.").removeSuffix(".pass")
                            destPasses.put(id, readSecretSlot(f))
                        }
                    }
                }
                put("app_passes", appPasses)
                put("dest_passes", destPasses)
            }
        }
    }

    fun importCredentialsBundleSync(credsObj: JSONObject?) {
        if (credsObj == null) return
        synchronized(stateLock) {
            credsObj.optJSONArray("old_passwords")?.let { arr ->
                for (i in (arr.length() - 1) downTo 0) {
                    val p = arr.optString(i).trim()
                    if (p.isNotBlank()) addOldPasswordSync(p)
                }
            }
            val importedDevKey = credsObj.optString("device_key", "").trim()
            if (importedDevKey.isNotBlank()) {
                val devFile = File(localCredsDir, "pass.device")
                val prev = readSecretSlot(devFile).trim()
                if (prev.isNotBlank() && prev != importedDevKey) addOldPasswordSync(prev)
                writeSecretSlot(devFile, importedDevKey)
            }
            val importedGlobal = credsObj.optString("global_pass", "").trim()
            if (importedGlobal.isNotBlank()) {
                val gf = File(localCredsDir, "pass.global")
                val prev = readSecretSlot(gf).trim()
                if (prev.isNotBlank() && prev != importedGlobal) addOldPasswordSync(prev)
                writeSecretSlot(gf, importedGlobal)
            }
            credsObj.optJSONObject("app_passes")?.let { apps ->
                apps.keys().forEach { pkg ->
                    val p = apps.optString(pkg, "").trim()
                    if (pkg.isNotBlank() && p.isNotBlank()) {
                        val af = File(localCredsDir, "pass.app.$pkg")
                        val prev = readSecretSlot(af).trim()
                        if (prev.isNotBlank() && prev != p) addOldPasswordSync(prev)
                        writeSecretSlot(af, p)
                    }
                }
            }
            credsObj.optJSONObject("dest_passes")?.let { dests ->
                dests.keys().forEach { id ->
                    val p = dests.optString(id, "")
                    if (id.isNotBlank() && p.isNotBlank()) {
                        writeSecretSlot(File(localCredsDir, "dest.$id.pass"), p)
                    }
                }
            }
            // Clean up any legacy unused age_identity.pk8 stub file if present
            if (ageIdentityFile.exists()) {
                wipeSecretSlot(ageIdentityFile)
            }
        }
    }

    fun readEncryptionStrategySync(): String = runCatching {
        if (configFile.exists()) JSONObject(configFile.readText()).optString("encryption_password_strategy", "standard")
        else "standard"
    }.getOrDefault("standard")

    fun isExtraLoggingEnabledSync(): Boolean = runCatching {
        if (configFile.exists()) JSONObject(configFile.readText()).optBoolean("extra_logging", false)
        else false
    }.getOrDefault(false)

    fun resolveCandidatePasswords(packageName: String = "", explicitPassphrase: String = ""): List<String> = synchronized(stateLock) {
        val devFile = File(localCredsDir, "pass.device")
        val devKey = readSecretSlot(devFile).trim()
        val legacyKeys = migrateAndPurgeLegacyExternalDeviceKeys(activeKey = devKey)
        if (devKey.isBlank() && legacyKeys.isNotEmpty()) {
            runCatching { writeSecretSlot(devFile, legacyKeys.first()) }
            legacyKeys.drop(1).forEach { addOldPasswordSync(it) }
        }
        val globalFile = File(localCredsDir, "pass.global")
        val globalKey = readSecretSlot(globalFile).trim()
        val extras = buildList {
            add(STANDARD_PORTABLE_VAULT_KEY)
            if (globalKey.isNotBlank()) add(globalKey)
            if (devKey.isNotBlank()) add(devKey)
            addAll(legacyKeys)
            addAll(readOldPasswords())
        }.distinct()
        com.revbackup.core.crypto.RevPasswordKeyring.buildCandidates(
            explicitPassphrase = explicitPassphrase,
            activePassphrase = resolvePassphrase(packageName),
            oldPasswords = extras
        )
    }

    fun hasActiveUserPassword(): Boolean = synchronized(stateLock) {
        val globalFile = File(localCredsDir, "pass.global")
        globalFile.exists() && readSecretSlot(globalFile).trim().isNotBlank()
    }

    fun resolvePassphrase(packageName: String): String = synchronized(stateLock) {
        if (packageName.isNotBlank()) {
            val appFile = File(localCredsDir, "pass.app.$packageName")
            if (appFile.exists()) {
                val appPass = readSecretSlot(appFile).trim()
                if (appPass.isNotBlank()) return@synchronized appPass
            }
        }
        val globalFile = File(localCredsDir, "pass.global")
        val globalPass = readSecretSlot(globalFile).trim()
        val strategy = readEncryptionStrategySync()
        if (strategy.equals("advanced", ignoreCase = true)) {
            return@synchronized globalPass.ifBlank { STANDARD_PORTABLE_VAULT_KEY }
        }
        STANDARD_PORTABLE_VAULT_KEY
    }

    /**
     * Swift v5.1.1 parity (`Lr66.e`): when `advanced` (USER_PASSWORD) mode is enabled, refuse to
     * silently encrypt new backups with the standard key if no custom user/app password is set.
     */
    fun resolvePassphraseForBackup(packageName: String, encryptionRequested: Boolean = true): String = synchronized(stateLock) {
        if (packageName.isNotBlank()) {
            val appFile = File(localCredsDir, "pass.app.$packageName")
            if (appFile.exists()) {
                val appPass = readSecretSlot(appFile).trim()
                if (appPass.isNotBlank()) return@synchronized appPass
            }
        }
        val globalFile = File(localCredsDir, "pass.global")
        val globalPass = readSecretSlot(globalFile).trim()
        val strategy = readEncryptionStrategySync()
        if (strategy.equals("advanced", ignoreCase = true)) {
            if (encryptionRequested && globalPass.isBlank()) {
                throw IllegalStateException("ERR_NO_PASSWORD: Custom password mode is enabled, but no encryption password is set.")
            }
            return@synchronized globalPass
        }
        STANDARD_PORTABLE_VAULT_KEY
    }

    fun readGlobalPassphrase(): String = resolvePassphrase("")

    fun saveDestinationPassword(destId: String, password: String) {
        synchronized(stateLock) {
            val f = File(localCredsDir, "dest.$destId.pass")
            if (password.isBlank()) wipeSecretSlot(f) else writeSecretSlot(f, password)
        }
    }

    fun readDestinationPassword(destId: String): String = synchronized(stateLock) {
        val f = File(localCredsDir, "dest.$destId.pass")
        readSecretSlot(f)
    }

    suspend fun generateLocalKeypair(): String = withContext(Dispatchers.IO) {
        val (alias, backendLabel) = RevSecretBox.ensureVaultKeyDescriptor(stateDir)
        val devKey = getOrCreateDeviceManagedKey()
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest("$alias:$devKey".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
        if (ageIdentityFile.exists()) {
            wipeSecretSlot(ageIdentityFile)
        }
        val pub = "$backendLabel · ID:$fingerprint"
        updateConfig { it.copy(hasAgeKeypair = true, agePublicKey = pub) }
        appendAudit("keygen", "vault", "ok", "Verified $backendLabel vault seal ($fingerprint)", "ERR_NONE")
        pub
    }

    suspend fun readDestinations(): List<DestinationConfig> = withContext(Dispatchers.IO) {
        val defaultLocal = DestinationConfig(
            id = "local",
            name = "Local Vault",
            type = "local",
            pathOrRemote = backupsRoot.absolutePath,
            lastTestStatus = "Ready"
        )
        if (!destsFile.exists()) return@withContext listOf(defaultLocal)
        val list = runCatching {
            val arr = JSONArray(destsFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DestinationConfig(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    type = o.optString("type"),
                    pathOrRemote = o.optString("path"),
                    host = o.optString("host"),
                    port = o.optInt("port", 0),
                    username = o.optString("username"),
                    lastTestStatus = o.optString("last_test", "")
                )
            }
        }.getOrDefault(emptyList())
        if (list.none { it.id == "local" }) listOf(defaultLocal) + list else list
    }

    suspend fun saveDestination(dest: DestinationConfig) = withContext(Dispatchers.IO) {
        val updated = readDestinations().filterNot { it.id == dest.id } + dest
        val arr = JSONArray()
        updated.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id)
                put("name", d.name)
                put("type", d.type)
                put("path", d.pathOrRemote)
                put("host", d.host)
                put("port", d.port)
                put("username", d.username)
                put("last_test", d.lastTestStatus)
            })
        }
        writeAtomicStateText(destsFile, arr.toString(2))
        appendAudit("dest-add", dest.id, "ok", "Saved ${dest.type} destination '${dest.name}'", "ERR_NONE")
    }

    suspend fun deleteDestination(id: String) = withContext(Dispatchers.IO) {
        if (id == "local") return@withContext
        val updated = readDestinations().filterNot { it.id == id }
        val arr = JSONArray()
        updated.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id); put("name", d.name); put("type", d.type)
                put("path", d.pathOrRemote); put("host", d.host); put("port", d.port)
                put("username", d.username); put("last_test", d.lastTestStatus)
            })
        }
        writeAtomicStateText(destsFile, arr.toString(2))
        saveDestinationPassword(id, "")
        appendAudit("dest-del", id, "ok", "Deleted destination $id", "ERR_NONE")
    }

    suspend fun readRcloneRemotes(): List<RcloneRemoteConfig> = withContext(Dispatchers.IO) {
        if (!remotesFile.exists()) return@withContext emptyList()
        runCatching {
            val arr = JSONArray(remotesFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RcloneRemoteConfig(
                    name = o.optString("name"),
                    backend = o.optString("backend"),
                    summary = o.optString("summary")
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun saveRcloneRemote(remote: RcloneRemoteConfig) = withContext(Dispatchers.IO) {
        val updated = readRcloneRemotes().filterNot { it.name == remote.name } + remote
        val arr = JSONArray()
        updated.forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name); put("backend", r.backend); put("summary", r.summary)
            })
        }
        writeAtomicStateText(remotesFile, arr.toString(2))
        appendAudit("remote-add", remote.name, "ok", "Added rclone backend ${remote.backend}", "ERR_NONE")
    }

    suspend fun deleteRcloneRemote(name: String) = withContext(Dispatchers.IO) {
        val updated = readRcloneRemotes().filterNot { it.name == name }
        val arr = JSONArray()
        updated.forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name); put("backend", r.backend); put("summary", r.summary)
            })
        }
        writeAtomicStateText(remotesFile, arr.toString(2))
        appendAudit("remote-del", name, "ok", "Removed rclone remote $name", "ERR_NONE")
    }

    suspend fun readSchedules(): List<ScheduleJob> = withContext(Dispatchers.IO) {
        if (!schedulesFile.exists()) return@withContext emptyList()
        runCatching {
            val arr = JSONArray(schedulesFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val pkgs = mutableListOf<String>()
                o.optJSONArray("packages")?.let { a -> for (j in 0 until a.length()) pkgs.add(a.optString(j)) }
                val items = mutableListOf<String>()
                o.optJSONArray("items")?.let { a -> for (j in 0 until a.length()) items.add(a.optString(j)) }
                val days = mutableListOf<Int>()
                o.optJSONArray("days")?.let { a -> for (j in 0 until a.length()) days.add(a.optInt(j)) }
                val specialCats = mutableListOf<String>()
                o.optJSONArray("special_categories")?.let { a -> for (j in 0 until a.length()) specialCats.add(a.optString(j)) }
                val quickActionIds = mutableListOf<Int>()
                o.optJSONArray("quick_action_ids")?.let { a ->
                    for (j in 0 until a.length()) {
                        val idVal = a.optInt(j, 0)
                        if (idVal > 0) quickActionIds.add(idVal)
                    }
                }
                val allowedAppTypes = linkedSetOf<String>()
                o.optJSONArray("allowed_app_types")?.let { a ->
                    for (j in 0 until a.length()) {
                        val t = a.optString(j).trim().lowercase(Locale.US)
                        if (t.isNotEmpty()) allowedAppTypes.add(t)
                    }
                }
                ScheduleJob(
                    id = o.optString("id"),
                    name = o.optString("name", o.optString("id")),
                    category = o.optString("category", "apps"),
                    action = o.optString("action", "backup"),
                    targetMode = o.optString("target_mode", "all"),
                    packages = pkgs,
                    tagFilter = o.optString("tag_filter", ""),
                    specialCategories = specialCats,
                    folderPath = o.optString("folder_path", ""),
                    usersSpec = o.optString("users", "0"),
                    cron = o.optString("cron", "daily"),
                    atTime = o.optString("at", "02:30"),
                    mode = o.optString("mode", "full"),
                    destId = o.optString("dest", "local"),
                    keepCount = o.optInt("keep", 5),
                    items = items.ifEmpty { listOf("apk", "data") },
                    requireWifi = o.optBoolean("require_wifi", true),
                    requireCharging = o.optBoolean("require_charging", false),
                    minBattery = o.optInt("min_battery", 20),
                    days = days.ifEmpty { listOf(0, 1, 2, 3, 4, 5, 6) },
                    enabled = o.optBoolean("enabled", true),
                    lastRun = o.optString("last_run", ""),
                    lastRunStatus = o.optString("last_run_status", ""),
                    lastBlockReason = o.optString("last_block_reason", ""),
                    consecutiveFailures = o.optInt("consecutive_failures", 0),
                    nextRunAtMs = o.optLong("next_run_at_ms", 0L),
                    sortOrder = o.optInt("sort_order", i),
                    configId = o.optString("config_id", ""),
                    batteryCondition = o.optString("battery_condition", ""),
                    quickActionIds = quickActionIds,
                    allowedAppTypes = allowedAppTypes
                )
            }.sortedWith(compareBy<ScheduleJob> { it.sortOrder }.thenBy { it.name.lowercase(Locale.US) })
        }.getOrDefault(emptyList())
    }

    suspend fun saveSchedule(job: ScheduleJob) = withContext(Dispatchers.IO) {
        val existing = readSchedules()
        val resolvedOrder = if (job.sortOrder == 0 && existing.none { it.id == job.id } && existing.isNotEmpty()) {
            (existing.maxOfOrNull { it.sortOrder } ?: 0) + 1
        } else {
            job.sortOrder
        }
        val updated = existing.filterNot { it.id == job.id } + job.copy(sortOrder = resolvedOrder)
        writeSchedules(updated.sortedBy { it.sortOrder })
        appendAudit("schedule-set", job.id, "ok", "${job.category}/${job.action} (${job.cron} @ ${job.atTime})", "ERR_NONE")
    }

    suspend fun reorderSchedules(orderedIds: List<String>) = withContext(Dispatchers.IO) {
        val current = readSchedules().associateBy { it.id }
        val reordered = orderedIds.mapIndexedNotNull { idx, id ->
            current[id]?.copy(sortOrder = idx)
        } + current.values.filterNot { it.id in orderedIds }.mapIndexed { idx, job ->
            job.copy(sortOrder = orderedIds.size + idx)
        }
        writeSchedules(reordered)
        appendAudit("schedule-reorder", "schedules", "ok", "Updated execution order for ${reordered.size} schedule(s)", "ERR_NONE")
    }

    suspend fun deleteSchedule(id: String) = withContext(Dispatchers.IO) {
        writeSchedules(readSchedules().filterNot { it.id == id })
        appendAudit("schedule-delete", id, "ok", "Deleted schedule $id", "ERR_NONE")
    }

    private fun writeSchedules(list: List<ScheduleJob>) {
        val arr = JSONArray()
        list.forEachIndexed { idx, j ->
            arr.put(JSONObject().apply {
                put("id", j.id)
                put("name", j.name)
                put("category", j.category)
                put("action", j.action)
                put("target_mode", j.targetMode)
                put("packages", JSONArray(j.packages))
                put("tag_filter", j.tagFilter)
                put("special_categories", JSONArray(j.specialCategories))
                put("folder_path", j.folderPath)
                put("users", j.usersSpec)
                put("cron", j.cron)
                put("at", j.atTime)
                put("mode", j.mode)
                put("dest", j.destId)
                put("keep", j.keepCount)
                put("items", JSONArray(j.items))
                put("require_wifi", j.requireWifi)
                put("require_charging", j.requireCharging)
                put("min_battery", j.minBattery)
                put("days", JSONArray(j.days))
                put("enabled", j.enabled)
                put("last_run", j.lastRun)
                put("last_run_status", j.lastRunStatus)
                put("last_block_reason", j.lastBlockReason)
                put("consecutive_failures", j.consecutiveFailures)
                put("next_run_at_ms", j.nextRunAtMs)
                put("sort_order", if (j.sortOrder >= 0) j.sortOrder else idx)
                put("config_id", j.configId)
                put("battery_condition", j.batteryCondition)
                put("quick_action_ids", JSONArray(j.quickActionIds))
                put("allowed_app_types", JSONArray(j.allowedAppTypes.toList()))
            })
        }
        writeAtomicStateText(schedulesFile, arr.toString(2))
    }

    fun checkFreeSpaceBytes(requiredBytes: Long, minReserveBytes: Long = 50L * 1024L * 1024L): Result<Long> {
        val (freeBytes, _) = getStorageStats()
        val skipSpace = runCatching {
            if (configFile.exists()) {
                val o = JSONObject(configFile.readText())
                o.optBoolean("skip_space_checks", false) || !o.optBoolean("space_preflight", true)
            } else false
        }.getOrDefault(false)
        if (skipSpace) {
            return Result.success(freeBytes)
        }
        if (freeBytes <= 0L) return Result.success(freeBytes)
        val reserveBytes = minReserveBytes.coerceAtLeast(0L)
        if (reserveBytes > 0L && freeBytes <= reserveBytes) {
            return Result.failure(
                IllegalStateException("ERR_LOW_SPACE: Very low storage space (${formatBytes(freeBytes)} free)")
            )
        }
        val reqClean = requiredBytes.coerceAtLeast(0L)
        val overheadMargin = if (reserveBytes > 0L) {
            maxOf(16L * 1024L * 1024L, reqClean / 100L)
        } else 0L
        val needed = reqClean + overheadMargin
        val availableAfterReserve = freeBytes - reserveBytes
        return if (availableAfterReserve < needed) {
            Result.failure(
                IllegalStateException(
                    "ERR_LOW_SPACE: Need ${formatBytes(needed + reserveBytes)} free space, only ${formatBytes(freeBytes)} available"
                )
            )
        } else {
            Result.success(freeBytes)
        }
    }

    suspend fun appendAudit(
        op: String,
        target: String,
        status: String,
        detail: String,
        code: String = "",
        timingSpans: Map<String, Long> = emptyMap(),
        stageTimings: List<StageTiming> = emptyList()
    ) =
        withContext(Dispatchers.IO) {
            runCatching {
                val effectiveSpans = if (timingSpans.isNotEmpty()) {
                    timingSpans
                } else {
                    stageTimings.associate { it.name to it.durationMs }
                }
                val spanSuffix = when {
                    stageTimings.isNotEmpty() -> " [" + stageTimings.joinToString(", ") { it.formatCompact() } + "]"
                    effectiveSpans.isNotEmpty() -> " [" + effectiveSpans.entries.joinToString(", ") { "${it.key}=${it.value}ms" } + "]"
                    else -> ""
                }
                val fullDetail = detail + spanSuffix
                val obj = JSONObject().apply {
                    put("ts", nowIso())
                    put("op", op)
                    put("target", target)
                    put("status", status)
                    put("detail", fullDetail)
                    put("code", code)
                    if (effectiveSpans.isNotEmpty()) {
                        put("timing_spans", JSONObject(effectiveSpans))
                    }
                    if (stageTimings.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        stageTimings.forEach { arr.put(it.toJson()) }
                        put("stage_timings", arr)
                    }
                }
                synchronized(stateLock) {
                    auditFile.parentFile?.mkdirs()
                    auditFile.appendText(obj.toString() + "\n")
                }
                val level = when (status.lowercase(Locale.US)) {
                    "error", "failed", "fail" -> "ERROR"
                    "warn", "warning", "skipped", "partial", "blocked" -> "WARN"
                    else -> "INFO"
                }
                val category = when {
                    op.contains("schedule", ignoreCase = true) -> "schedule"
                    op.contains("restore", ignoreCase = true) -> "restore"
                    op.contains("backup", ignoreCase = true) -> "backup"
                    op.contains("key", ignoreCase = true) || op.contains("pass", ignoreCase = true) -> "crypto"
                    op.contains("root", ignoreCase = true) || op.contains("magisk", ignoreCase = true) || op.contains("sys", ignoreCase = true) -> "system"
                    else -> "engine"
                }
                indexRepository.logDiagnostic(
                    level = level,
                    category = category,
                    tag = op,
                    message = "$target: $fullDetail",
                    detail = code
                )
            }
        }

    private val scheduleRunsFile: File get() = File(stateDir, "schedule_runs.jsonl")

    suspend fun appendScheduleRun(record: ScheduleRunRecord) = withContext(Dispatchers.IO) {
        val line = JSONObject().apply {
            put("id", record.id)
            put("schedule_id", record.scheduleId)
            put("schedule_name", record.scheduleName)
            put("timestamp", record.timestamp)
            put("status", record.status)
            put("attempts", record.attempts)
            put("succeeded", record.succeededCount)
            put("failed", record.failedCount)
            put("duration_ms", record.durationMs)
            put("summary", record.summary)
        }.toString()
        synchronized(stateLock) {
            scheduleRunsFile.parentFile?.mkdirs()
            scheduleRunsFile.appendText(line + "\n")
            runCatching {
                val lines = scheduleRunsFile.readLines().filter { it.isNotBlank() }
                if (lines.size > 100) {
                    writeAtomicStateText(scheduleRunsFile, lines.takeLast(100).joinToString("\n") + "\n")
                }
            }
        }
    }

    suspend fun readScheduleRuns(limit: Int = 50): List<ScheduleRunRecord> = withContext(Dispatchers.IO) {
        if (!scheduleRunsFile.exists()) return@withContext emptyList()
        scheduleRunsFile.readLines()
            .filter { it.isNotBlank() }
            .takeLast(limit)
            .reversed()
            .mapNotNull { line ->
                runCatching {
                    val o = JSONObject(line)
                    ScheduleRunRecord(
                        id = o.optString("id"),
                        scheduleId = o.optString("schedule_id"),
                        scheduleName = o.optString("schedule_name"),
                        timestamp = o.optString("timestamp"),
                        status = o.optString("status", "ok"),
                        attempts = o.optInt("attempts", 1),
                        succeededCount = o.optInt("succeeded", 0),
                        failedCount = o.optInt("failed", 0),
                        durationMs = o.optLong("duration_ms", 0L),
                        summary = o.optString("summary", "")
                    )
                }.getOrNull()
            }
    }

    suspend fun readAuditLog(limit: Int = 200): List<AuditLogEntry> = withContext(Dispatchers.IO) {
        if (!auditFile.exists()) return@withContext emptyList()
        runCatching {
            auditFile.readLines()
                .filter { it.isNotBlank() }
                .takeLast(limit)
                .reversed()
                .mapNotNull { line ->
                    runCatching {
                        val o = JSONObject(line)
                        AuditLogEntry(
                            timestamp = o.optString("ts"),
                            op = o.optString("op"),
                            target = o.optString("target"),
                            status = o.optString("status", "ok"),
                            detail = o.optString("detail"),
                            code = o.optString("code")
                        )
                    }.getOrNull()
                }
        }.getOrDefault(emptyList())
    }

    suspend fun pruneAuditLog(maxEntries: Int = 100): Int = withContext(Dispatchers.IO) {
        synchronized(stateLock) {
            if (!auditFile.exists()) return@withContext 0
            val lines = auditFile.readLines().filter { it.isNotBlank() }
            val removed = (lines.size - maxEntries).coerceAtLeast(0)
            if (removed > 0) {
                writeAtomicStateText(auditFile, lines.takeLast(maxEntries).joinToString("\n") + "\n")
            }
            removed
        }
    }

    suspend fun clearAuditLog(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            writeAtomicStateText(auditFile, "")
            appendAudit("log-clear", "vault", "ok", "Cleared activity log", "ERR_NONE")
            true
        }.getOrDefault(false)
    }

    suspend fun exportAuditReport(): File = withContext(Dispatchers.IO) {
        val outFile = File(logsDir, "revbackup-report-${stampFormat.format(Date())}.txt")
        val entries = readAuditLog(500)
        val header = buildString {
            appendLine("=== RevBackup Diagnostic & Audit Report ===")
            appendLine("Generated: ${nowIso()}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("ABI: ${RootShell.primaryAbi()}")
            appendLine("Entries: ${entries.size}")
            appendLine("===========================================")
            appendLine()
            entries.forEach { e ->
                appendLine("[${e.timestamp}] ${e.op.uppercase(Locale.US)} | ${e.target} | ${e.status} ${e.code} — ${e.detail}")
            }
        }
        outFile.writeText(header)
        outFile
    }


    suspend fun wipeLocalCredentials(): Int = withContext(Dispatchers.IO) {
        var deletedCount = 0
        synchronized(stateLock) {
            localCredsDir.listFiles()?.forEach { f ->
                if (f.isFile && RevSecretBox.secureZeroAndDelete(f)) {
                    deletedCount++
                }
            }
            allBackupRoots().forEach { root ->
                val anchor = File(root, VAULT_DEVICE_KEY_FILE)
                if (anchor.exists() && RevSecretBox.secureZeroAndDelete(anchor)) deletedCount++
            }
        }
        val cfg = readConfig()
        if (cfg.hasAgeKeypair || cfg.agePublicKey.isNotBlank()) {
            writeConfig(cfg.copy(hasAgeKeypair = false, agePublicKey = ""))
            if (deletedCount == 0) deletedCount = 1
        }
        appendAudit("wipe-credentials", "vault", "ok", "Cleared $deletedCount stored credential/key file(s)", "ERR_NONE")
        deletedCount
    }

    // ---- Streaming Chunked AEAD (RVB2 AES-256-GCM) Encryption & SHA-256 ----

    private fun encryptFileAesGcm(inputFile: File, outputFile: File, passphrase: String) {
        RevVaultCrypto.encryptFile(inputFile, outputFile, passphrase)
    }

    private fun decryptFileAesGcm(inputFile: File, outputFile: File, passphrase: String) {
        RevVaultCrypto.decryptFile(inputFile, outputFile, passphrase)
    }

    fun encryptFileAesGcmPublic(inputFile: File, outputFile: File, passphrase: String) =
        RevVaultCrypto.encryptFile(inputFile, outputFile, passphrase)

    fun decryptFileAesGcmPublic(inputFile: File, outputFile: File, passphrase: String) =
        RevVaultCrypto.decryptFile(inputFile, outputFile, passphrase)

    fun sha256Public(file: File): String = sha256OfFile(file)

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(file)).use { bis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val r = bis.read(buf)
                if (r <= 0) break
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }


    companion object {
        const val VAULT_DEVICE_KEY_FILE = ".rev_device_key"
        /**
         * Portable Standard encryption vault key modeled after Swift Backup's Standard strategy:
         * encrypts every local archive with AES-256-GCM at rest while surviving factory resets
         * and copy-to-new-phone restores without losing device-only Keystore files.
         */
        const val STANDARD_PORTABLE_VAULT_KEY = "revbackup-standard-v1-portable-aes256gcm"
        fun formatBytes(bytes: Long): String = RevFormatters.formatBytes(bytes)
    }
}
