package com.revbackup.core.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import com.revbackup.core.api.RevCloudFacade
import com.revbackup.core.api.RevError
import com.revbackup.core.api.RevResult
import com.revbackup.core.cloud.RevRcloneInstaller
import com.revbackup.core.cloud.SwiftBackupImporter
import com.revbackup.core.cloud.TelegramCloudClient
import com.revbackup.core.cloud.WebDavCloudClient
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Coordinates cloud destinations, WebDAV/SAF/rclone/Telegram transports, and external backup migration.
 */
internal class RevCloudCoordinator(
    private val store: RevVaultStore,
    private val systemManager: RevSystemManager,
    private val webDavClient: WebDavCloudClient,
    private val telegramClient: TelegramCloudClient,
    private val swiftImporter: SwiftBackupImporter,
    private val tracker: RevOperationTracker,
    private val isRootedProvider: () -> Boolean,
    private val onRefreshVault: suspend () -> Unit
) : RevCloudFacade {

    private val isRooted: Boolean get() = isRootedProvider()

    fun isOnWifi(): Boolean = runCatching {
        val cm = store.context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }.getOrDefault(false)

    suspend fun resolveUploadDestination(
        requestedDestId: String,
        autoCloudUpload: Boolean,
        autoCloudWifiOnly: Boolean
    ): Pair<DestinationConfig, String>? {
        val allDests = store.readDestinations()
        val rcloneReady = systemManager.rootPhoneAndRclone.findRcloneBinary(isRooted) != null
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
        return chosen to store.readDestinationPassword(chosen.id)
    }

    suspend fun uploadDirToDestination(
        dest: DestinationConfig,
        password: String,
        subFolder: String,
        localDir: File
    ): Result<String> = when (dest.type) {
        "rclone" -> systemManager.rootPhoneAndRclone.pushRcloneBackup(localDir, dest.pathOrRemote, subFolder, isRooted)
        "telegram" -> telegramClient.uploadBackupDir(subFolder, localDir)
        else -> webDavClient.uploadBackupDir(dest, password, subFolder, localDir).map { "synced" }
    }

    override suspend fun loadDestinations(): RevResult<List<DestinationConfig>> =
        RevResult.catching { store.readDestinations() }

    override suspend fun addDestination(dest: DestinationConfig, password: String): RevResult<String> =
        RevResult.catching {
            val normalizedType = if (dest.type == "drive") "gdrive" else dest.type
            val normalizedDest = dest.copy(type = normalizedType)
            store.saveDestination(normalizedDest)
            if (password.isNotBlank()) store.saveDestinationPassword(normalizedDest.id, password)
            when (normalizedType) {
                "webdav" -> "Connected WebDAV server '${normalizedDest.name}' — ready to sync & restore!"
                "saf" -> "Connected cloud folder '${normalizedDest.name}' — ready to sync & restore!"
                else -> "Saved destination '${normalizedDest.name}' (${normalizedType.uppercase()})"
            }
        }

    override suspend fun testDestination(id: String): RevResult<String> = RevResult.catching {
        val dest = store.readDestinations().firstOrNull { it.id == id }
            ?: return RevResult.Err(RevError.NotFound("Destination not found"))
        when (dest.type) {
            "local" -> "Local vault writable & ready"
            "webdav", "saf" -> webDavClient.testConnection(dest, store.readDestinationPassword(id)).fold(
                onSuccess = { it },
                onFailure = { FriendlyErrorTranslator.humanize(rawMessage = it.message.orEmpty()) }
            )
            "rclone" -> {
                val hasRclone = systemManager.rootPhoneAndRclone.findRcloneBinary(isRooted) != null
                if (!hasRclone) {
                    "Saved '${dest.name}' — tap Install rclone in Cloud settings to sync."
                } else {
                    systemManager.rootPhoneAndRclone.testRcloneRemote(dest.pathOrRemote, isRooted).fold(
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

    override suspend fun deleteDestination(id: String): RevResult<Boolean> = RevResult.catching {
        store.saveDestinationPassword(id, "")
        store.deleteDestination(id)
        true
    }

    override suspend fun loadRcloneRemotes(): RevResult<List<RcloneRemoteConfig>> =
        RevResult.catching { store.readRcloneRemotes() }

    override suspend fun addRcloneRemote(
        name: String,
        backend: String,
        params: Map<String, String>,
        autoCreateDestination: Boolean,
        folderPath: String
    ): RevResult<String> = RevResult.catching {
        val displayName = name.trim().ifBlank { backend.replaceFirstChar { it.uppercase() } }
        val remoteSlug = displayName.lowercase().replace(Regex("[^a-z0-9_-]"), "_").trim('_').ifBlank { backend }
        systemManager.rootPhoneAndRclone.writeRcloneConfig(remoteSlug, backend, params)
        store.saveRcloneRemote(RcloneRemoteConfig(remoteSlug, backend, params.keys.joinToString(", ")))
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
        "Saved '$displayName' (${backend.uppercase()}) destination config"
    }

    override suspend fun deleteRcloneRemote(name: String): RevResult<Boolean> = RevResult.catching {
        systemManager.rootPhoneAndRclone.deleteRcloneConfigSection(name)
        store.deleteRcloneRemote(name)
        true
    }

    override suspend fun startRcloneOAuth(backend: String): RevResult<String> =
        systemManager.rootPhoneAndRclone.startOAuth(backend, isRooted).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.OperationFailed(it.message ?: "rclone sign-in failed")) }
        )

    override suspend fun pollRcloneOAuth(): RevResult<Pair<Boolean, String>> =
        systemManager.rootPhoneAndRclone.pollOAuth().fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.OperationFailed(it.message ?: "rclone OAuth failed")) }
        )

    override suspend fun cancelRcloneOAuth(): RevResult<Boolean> {
        systemManager.rootPhoneAndRclone.cancelOAuth()
        return RevResult.Ok(true)
    }

    override fun fetchCloudBinaries() {
        tracker.scope.launch {
            installRcloneBinary()
        }
    }

    override suspend fun installRcloneBinary(): RevResult<String> {
        val opid = "rclone-install-${UUID.randomUUID().toString().take(8)}"
        val title = "Install rclone Cloud Engine"
        tracker.upsertOp(
            OperationProgress(opid = opid, title = title, type = "cloud-install", percent = 5, phase = "starting")
        )
        tracker.notifyForegroundStart(title)
        val res = RevRcloneInstaller.install(store.context, isRooted) { pct, msg ->
            tracker.upsertOp(
                OperationProgress(opid = opid, title = title, type = "cloud-install", percent = pct, phase = msg)
            )
        }
        val out = res.fold(
            onSuccess = { outcome ->
                val summary = if (outcome.executableVerified) {
                    "${outcome.versionLine} ready!"
                } else {
                    "rclone binary installed (${outcome.archLabel}). Note: direct execution requires Root or Termux on strict SELinux devices."
                }
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid,
                        title = title,
                        type = "cloud-install",
                        percent = 100,
                        phase = "installed",
                        done = true,
                        ok = true,
                        summaryDetail = summary
                    )
                )
                tracker.emitMessage(summary)
                onRefreshVault()
                RevResult.Ok(summary)
            },
            onFailure = { err ->
                val msg = "rclone install failed: ${err.message ?: "Network or extraction error"}"
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid,
                        title = title,
                        type = "cloud-install",
                        percent = 100,
                        phase = "failed",
                        done = true,
                        ok = false,
                        errorMessage = msg
                    )
                )
                tracker.emitMessage(msg)
                RevResult.Err(RevError.OperationFailed(msg))
            }
        )
        tracker.notifyForegroundStopIfIdle()
        return out
    }

    override suspend fun installGdriveCompanion(): RevResult<String> =
        RevResult.Ok("Use Google Drive (rclone OAuth) or Synced Folder (SAF) to connect Google Drive.")

    override suspend fun loadCloudBinaryStatus(): RevResult<CloudBinaryStatus> = RevResult.catching {
        val tools = RootShell.discoverTools(isRooted)
        val rcloneFound = systemManager.rootPhoneAndRclone.findRcloneBinary(isRooted) != null
        CloudBinaryStatus(
            rcloneAvailable = rcloneFound,
            resticAvailable = tools.any { it.name == "restic" && it.available },
            companionInstalled = false,
            companionBundled = false,
            companionVersionCode = ""
        )
    }

    override suspend fun listGdriveBackups(destId: String): RevResult<List<GdriveBackupEntry>> =
        RevResult.Ok(emptyList())

    override fun pullGdriveBackup(entry: GdriveBackupEntry) {
        tracker.emitMessage("Use Cloud Folder (SAF) destination pull for Google Drive folders.")
    }

    override suspend fun deleteGdriveBackup(entry: GdriveBackupEntry): RevResult<Boolean> =
        RevResult.Ok(false)

    override suspend fun listRcloneBackups(destId: String): RevResult<List<RcloneBackupEntry>> = RevResult.catching {
        val dest = store.readDestinations().firstOrNull { it.id == destId } ?: return RevResult.Ok(emptyList())
        when (dest.type) {
            in listOf("webdav", "saf") -> webDavClient.listBackups(dest, store.readDestinationPassword(destId))
            "rclone" -> systemManager.rootPhoneAndRclone.listRcloneRemote(destId, dest.pathOrRemote, isRooted)
            "telegram" -> telegramClient.listBackups().map { tg ->
                RcloneBackupEntry(
                    destId = destId,
                    rref = tg.messageId,
                    packageName = tg.name.substringBefore('/', tg.subFolder),
                    timestampVersion = tg.name.substringAfter('/', tg.date)
                )
            }
            else -> emptyList()
        }
    }

    override fun pullRcloneBackup(destId: String, rref: String) {
        tracker.scope.launch {
            val dest = store.readDestinations().firstOrNull { it.id == destId }
            if (dest != null && dest.type in listOf("webdav", "saf", "rclone", "telegram")) {
                val opid = "cloudpull-${UUID.randomUUID().toString().take(8)}"
                val title = "Download Cloud: $rref"
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 15, phase = "downloading"))
                tracker.notifyForegroundStart(title)
                val res = when (dest.type) {
                    "rclone" -> systemManager.rootPhoneAndRclone.pullRcloneRemote(dest.pathOrRemote, rref, store.backupsRoot, isRooted)
                    "telegram" -> {
                        val tgEntry = telegramClient.listBackups().firstOrNull { it.messageId == rref || it.name == rref }
                        if (tgEntry == null) Result.failure(Exception("Telegram backup not found in catalog"))
                        else telegramClient.pullBackup(tgEntry, store.backupsRoot).map { "Pulled" }
                    }
                    else -> webDavClient.pullBackup(dest, store.readDestinationPassword(destId), rref, store.backupsRoot).map { "Pulled" }
                }
                res.onSuccess {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "downloaded", done = true, ok = true, summaryDetail = "Pulled $rref to local vault"))
                    tracker.emitMessage("Downloaded $rref to vault — ready to restore!")
                    onRefreshVault()
                }.onFailure { err ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()))
                    tracker.emitMessage("Cloud download failed: ${err.message}")
                }
                tracker.notifyForegroundStopIfIdle()
            } else {
                tracker.emitMessage("Direct pull is supported on WebDAV, SAF Cloud Folder, Telegram, and configured rclone destinations.")
            }
        }
    }

    override suspend fun deleteRcloneBackup(destId: String, rref: String): RevResult<Boolean> = RevResult.catching {
        val dest = store.readDestinations().firstOrNull { it.id == destId } ?: return RevResult.Ok(false)
        when (dest.type) {
            in listOf("webdav", "saf") -> webDavClient.deleteBackup(dest, store.readDestinationPassword(destId), rref)
            "rclone" -> systemManager.rootPhoneAndRclone.deleteRcloneRemoteEntry(dest.pathOrRemote, rref, isRooted)
            "telegram" -> telegramClient.deleteBackup(rref)
            else -> false
        }
    }

    override suspend fun checkTelegramSession(): RevResult<TelegramSessionState> =
        RevResult.catching { telegramClient.loadSession() }

    override suspend fun detectTelegramChat(botToken: String): RevResult<Pair<String, String>> =
        telegramClient.detectChatFromUpdates(botToken).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_TELEGRAM")) }
        )

    override suspend fun connectTelegramBot(botToken: String, chatId: String): RevResult<TelegramSessionState> =
        telegramClient.connectBot(botToken, chatId).fold(
            onSuccess = { session ->
                store.saveDestination(
                    DestinationConfig(
                        id = "telegram_cloud",
                        name = "Telegram Cloud (${session.channelDisplay.ifBlank { session.chatId }})",
                        type = "telegram",
                        pathOrRemote = session.chatId,
                        username = session.userDisplay
                    )
                )
                RevResult.Ok(session)
            },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_TELEGRAM")) }
        )

    override suspend fun telegramLogout(): RevResult<Boolean> = RevResult.catching {
        store.deleteDestination("telegram_cloud")
        telegramClient.logout()
    }

    override suspend fun listTelegramBackups(): RevResult<List<TelegramBackupEntry>> =
        RevResult.catching { telegramClient.listBackups() }

    override fun pullTelegramBackup(entry: TelegramBackupEntry) {
        tracker.scope.launch {
            val opid = "tgpull-${UUID.randomUUID().toString().take(8)}"
            val title = "Download Telegram: ${entry.name}"
            tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 15, phase = "downloading"))
            tracker.notifyForegroundStart(title)
            telegramClient.pullBackup(entry, store.backupsRoot)
                .onSuccess { outDir ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "downloaded", done = true, ok = true, summaryDetail = "Pulled ${entry.name} to ${outDir.name}"))
                    tracker.emitMessage("Downloaded ${entry.name} from Telegram — ready to restore!")
                    onRefreshVault()
                }
                .onFailure { err ->
                    val friendly = FriendlyErrorTranslator.humanize("ERR_TELEGRAM_PULL", err.message.orEmpty())
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "cloud-pull", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                    tracker.emitMessage(friendly)
                }
            tracker.notifyForegroundStopIfIdle()
        }
    }

    override suspend fun deleteTelegramBackup(messageId: String): RevResult<Boolean> =
        RevResult.catching { telegramClient.deleteBackup(messageId) }

    override suspend fun scanSwiftSafTree(treeUri: Uri): RevResult<List<ImportCandidate>> =
        RevResult.catching { swiftImporter.scanSafTree(treeUri) }

    override suspend fun scanImportBackups(source: ImportSourceType, path: String): RevResult<List<ImportCandidate>> =
        RevResult.catching {
            when (source) {
                ImportSourceType.SWIFT_BACKUP,
                ImportSourceType.NEO_BACKUP,
                ImportSourceType.ANDROID_DATABACKUP -> swiftImporter.scanDirectory(path, source)
                else -> withContext(Dispatchers.IO) {
                    val root = File(path)
                    if (!root.exists() || !root.isDirectory) return@withContext emptyList()
                    root.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
                        val pkg = dir.name
                        if (!pkg.contains('.')) return@mapNotNull null
                        ImportCandidate(
                            ref = dir.absolutePath,
                            packageName = pkg,
                            label = pkg,
                            source = source,
                            encrypted = dir.listFiles()?.any { it.name.endsWith(".enc") || it.name.endsWith(".rvb2") } == true,
                            sizeBytes = store.calculateDirectorySize(dir),
                            timestamp = store.nowIso()
                        )
                    }.orEmpty()
                }
            }
        }

    fun startImport(candidate: ImportCandidate, password: String, includeSsaid: Boolean, userId: Int): String {
        val opid = "imp-${UUID.randomUUID().toString().take(8)}"
        val title = "Import: ${candidate.label.ifBlank { candidate.packageName }}"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 10, phase = "scanning"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val res = if (candidate.source in setOf(
                    ImportSourceType.SWIFT_BACKUP,
                    ImportSourceType.NEO_BACKUP,
                    ImportSourceType.ANDROID_DATABACKUP
                )
            ) {
                swiftImporter.importAndRestoreCandidate(
                    candidate = candidate,
                    isRooted = isRooted,
                    password = password,
                    includeSsaid = includeSsaid,
                    targetUserId = userId
                ) { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = pct, phase = phase, item = item))
                }
            } else {
                Result.failure(Exception("Format '${candidate.source.label}' import requires Swift/Neo/DataBackup archive layout."))
            }
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 100, phase = "imported", done = true, ok = true, summaryDetail = msg))
                tracker.emitMessage(msg)
                onRefreshVault()
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_IMPORT", err.message.orEmpty())
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "import", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                tracker.emitMessage(friendly)
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    override suspend fun runCloudDiagnostics(destId: String): RevResult<CloudDiagnosticReport> = RevResult.catching {
        val dest = store.readDestinations().firstOrNull { it.id == destId }
            ?: return RevResult.Err(RevError.NotFound("Destination not found"))
        val started = System.currentTimeMillis()
        when (dest.type) {
            "local" -> {
                val root = store.backupsRoot
                val ok = root.exists() && root.canWrite()
                CloudDiagnosticReport(
                    destId = dest.id,
                    reachable = ok,
                    authenticated = ok,
                    latencyMs = System.currentTimeMillis() - started,
                    protocol = "Local Filesystem",
                    detail = if (ok) "Writable at ${root.absolutePath}" else "Local vault not writable"
                )
            }
            "webdav", "saf" -> webDavClient.diagnoseConnection(dest, store.readDestinationPassword(destId))
            "telegram" -> {
                val res = telegramClient.testConnection()
                CloudDiagnosticReport(
                    destId = dest.id,
                    reachable = res.isSuccess,
                    authenticated = res.isSuccess,
                    latencyMs = System.currentTimeMillis() - started,
                    protocol = "Telegram Bot API (HTTPS)",
                    detail = res.fold(onSuccess = { it }, onFailure = { it.message ?: "Telegram check failed" })
                )
            }
            "rclone" -> {
                val hasBin = systemManager.rootPhoneAndRclone.findRcloneBinary(isRooted) != null
                if (!hasBin) {
                    CloudDiagnosticReport(dest.id, false, false, 0L, "rclone", detail = "rclone binary not installed")
                } else {
                    val res = systemManager.rootPhoneAndRclone.testRcloneRemote(dest.pathOrRemote, isRooted)
                    CloudDiagnosticReport(
                        destId = dest.id,
                        reachable = res.isSuccess,
                        authenticated = res.isSuccess,
                        latencyMs = System.currentTimeMillis() - started,
                        protocol = "rclone",
                        detail = res.fold(onSuccess = { it }, onFailure = { it.message ?: "rclone probe failed" })
                    )
                }
            }
            else -> CloudDiagnosticReport(dest.id, true, true, 0L, dest.type.uppercase(), detail = "Configured")
        }
    }

    override suspend fun scanCloudOrphans(
        destId: String,
        localBackups: List<BackupRecord>,
        keepPerPackage: Int
    ): RevResult<List<CloudOrphanEntry>> = RevResult.catching {
        val entries = listRcloneBackups(destId).getOrNull().orEmpty()
        computeCloudOrphans(destId, entries, localBackups, keepPerPackage)
    }

    override suspend fun deleteCloudOrphans(
        destId: String,
        orphans: List<CloudOrphanEntry>
    ): RevResult<Int> = RevResult.catching {
        var deleted = 0
        for (o in orphans) {
            val ok = deleteRcloneBackup(destId, o.remoteRef).getOrNull() == true
            if (ok) deleted++
        }
        store.appendAudit("cloud-orphan-clean", destId, "ok", "Deleted $deleted/${orphans.size} remote orphan(s)", "ERR_NONE")
        deleted
    }

    companion object {
        fun computeCloudOrphans(
            destId: String,
            remoteEntries: List<RcloneBackupEntry>,
            localBackups: List<BackupRecord>,
            keepPerPackage: Int = 5
        ): List<CloudOrphanEntry> {
            // Protect remote snapshots that correspond to pinned or locked local backups
            val protectedRemoteKeys = localBackups
                .asSequence()
                .filter { it.pinned || it.locked }
                .flatMap { rec ->
                    val folderSlug = File(rec.ref).name
                    sequenceOf(
                        "${rec.packageName}/$folderSlug",
                        "${rec.packageName}/${rec.createdAt}"
                    )
                }
                .toSet()

            val orphans = mutableListOf<CloudOrphanEntry>()
            val seen = mutableSetOf<String>()
            remoteEntries.groupBy { it.packageName }.forEach { (pkg, pkgEntries) ->
                if (pkg.startsWith("_")) return@forEach
                val sorted = pkgEntries.sortedByDescending { it.timestampVersion }
                sorted.forEachIndexed { idx, entry ->
                    val matchKey = "$pkg/${entry.timestampVersion}"
                    val isProtected = matchKey in protectedRemoteKeys || entry.rref in protectedRemoteKeys
                    // Offsite-only cloud backups (where no local copy exists) are valid vault records and MUST NOT be flagged as orphans.
                    val reason = when {
                        entry.timestampVersion.isBlank() ||
                            entry.timestampVersion.endsWith(".tmp") ||
                            entry.timestampVersion.contains(".webdav_pull_") ||
                            entry.timestampVersion.contains(".rclone_pull_") ->
                            "Incomplete or temporary upload"
                        keepPerPackage > 0 && idx >= keepPerPackage && !isProtected ->
                            "Exceeds retention limit (keep $keepPerPackage)"
                        else -> null
                    }
                    if (reason != null && seen.add(entry.rref)) {
                        orphans.add(
                            CloudOrphanEntry(
                                destId = destId,
                                remoteRef = entry.rref,
                                packageName = pkg,
                                timestampVersion = entry.timestampVersion,
                                reason = reason
                            )
                        )
                    }
                }
            }
            return orphans
        }
    }
}
