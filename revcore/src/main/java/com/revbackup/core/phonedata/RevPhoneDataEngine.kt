package com.revbackup.core.phonedata

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.CallLogPreviewItem
import com.revbackup.core.model.MessagePreviewItem
import com.revbackup.core.model.PathBackupRecord
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.model.SpecialBackupRecord
import com.revbackup.core.model.WifiNetworkEntry
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.SecurityValidators
import com.revbackup.core.store.*
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Unified phone-data & SAF tree backup/restore orchestrator (Contacts, SMS/MMS,
 * Call Logs, Calendar, Wallpaper, and root Wi-Fi/BT/RCS/DNS/System Settings),
 * backed by [UnifiedBackupStore].
 */
class RevPhoneDataEngine(
    private val context: Context,
    private val localEngine: RevVaultStore
) {
    private val store: RevVaultStore get() = localEngine
    private val engine: RevVaultStore get() = localEngine
    private val unified: UnifiedBackupStore get() = localEngine.unifiedStore
    val messagingStore = RevMessagingCallLogStore(context)
    val contactsWallpaperStore = RevContactsCalendarWallpaperStore(context)

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    suspend fun listSpecialBackupsLocal(): List<SpecialBackupRecord> =
        unified.listPhoneDataBackups()

    suspend fun pruneSpecialBackups(keep: Int): Int =
        unified.applyRetention(BackupKind.PHONE_DATA, "bundle", BackupRetentionStrategy.Conditional(keep))

    suspend fun loadLivePhoneDataCounts(): Map<String, Int> = withContext(Dispatchers.IO) {
        val counts = mutableMapOf<String, Int>()
        if (hasPerm(Manifest.permission.READ_CONTACTS)) {
            runCatching {
                context.contentResolver.query(
                    ContactsContract.Contacts.CONTENT_URI,
                    arrayOf(ContactsContract.Contacts._ID),
                    null, null, null
                )?.use { counts["contacts"] = it.count }
            }
        }
        if (hasPerm(Manifest.permission.READ_CALENDAR)) {
            runCatching {
                context.contentResolver.query(
                    CalendarContract.Events.CONTENT_URI,
                    arrayOf(CalendarContract.Events._ID),
                    "${CalendarContract.Events.DELETED} != 1",
                    null, null
                )?.use { counts["calendar"] = it.count }
            }
        }
        if (hasPerm(Manifest.permission.READ_SMS)) {
            runCatching {
                context.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID),
                    null, null, null
                )?.use { counts["messages"] = it.count }
            }
        }
        if (hasPerm(Manifest.permission.READ_CALL_LOG)) {
            runCatching {
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls._ID),
                    null, null, null
                )?.use { counts["call_logs"] = it.count }
            }
        }
        counts
    }

    fun isDefaultSmsApp(): Boolean = store.env.isDefaultSmsApp() || runCatching {
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
    }.getOrDefault(false)

    /**
     * Grants runtime permissions and clears Android 13+ `ACCESS_RESTRICTED_SETTINGS` for RevBackup
     * via Root/Shizuku daemon so sideloaded APK users on rooted devices never hit the
     * "Restricted settings" wall for SMS, Call Logs, Contacts, or Calendar.
     */
    suspend fun ensureSelfPermissionsViaRoot(permissions: Collection<String>): Boolean = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        if (pkg.isBlank() || permissions.isEmpty()) return@withContext true
        runCatching {
            RootShell.execRootArgs(
                "appops set --uid \"\$1\" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null; " +
                    "appops set \"\$1\" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null; true",
                listOf(pkg),
                timeoutSec = 6
            )
            permissions.distinct().forEach { perm ->
                if (perm.matches(Regex("^[A-Za-z0-9_.]+$"))) {
                    RootShell.execRootArgs("pm grant \"\$1\" \"\$2\" 2>/dev/null; true", listOf(pkg, perm), timeoutSec = 6)
                }
            }
        }
        permissions.all { hasPerm(it) }
    }

    private suspend fun ensureWriteSmsAppOpViaRoot(): Boolean = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        if (pkg.isBlank()) return@withContext false
        val r = RootShell.execRootArgs(
            "appops set --uid \"\$1\" WRITE_SMS allow 2>/dev/null; " +
                "appops set \"\$1\" WRITE_SMS allow 2>/dev/null",
            listOf(pkg),
            timeoutSec = 6
        )
        r.exitCode == 0
    }

    suspend fun loadMessagePreviews(limit: Int = 0): List<MessagePreviewItem> =
        messagingStore.loadMessagePreviews(limit)

    suspend fun loadCallLogPreviews(limit: Int = 0): List<CallLogPreviewItem> =
        messagingStore.loadCallLogPreviews(limit)

    suspend fun loadBackupMessagePreviews(ref: String, passphrase: String = ""): List<MessagePreviewItem> = withContext(Dispatchers.IO) {
        runCatching {
            val stageDir = extractSpecialBackupToTemp(ref, passphrase) ?: return@withContext emptyList()
            try {
                val smsFile = File(stageDir, "messages_sms.json")
                val arr = if (smsFile.exists()) {
                    JSONArray(smsFile.readText())
                } else {
                    messagingStore.readMessagesFromConversationBundles(stageDir)
                }
                messagingStore.groupSmsJsonToPreviews(arr)
            } finally {
                stageDir.deleteRecursively()
            }
        }.getOrDefault(emptyList())
    }

    suspend fun loadBackupCallLogPreviews(ref: String, passphrase: String = ""): List<CallLogPreviewItem> = withContext(Dispatchers.IO) {
        runCatching {
            val stageDir = extractSpecialBackupToTemp(ref, passphrase) ?: return@withContext emptyList()
            try {
                val callsFile = File(stageDir, "call_logs.json")
                if (!callsFile.exists()) return@withContext emptyList()
                messagingStore.parseCallLogsJsonToPreviews(JSONArray(callsFile.readText()))
            } finally {
                stageDir.deleteRecursively()
            }
        }.getOrDefault(emptyList())
    }

    private fun extractSpecialBackupToTemp(ref: String, passphrase: String): File? {
        val dir = File(ref)
        val mfFile = File(dir, "manifest.json")
        if (!mfFile.exists()) return null
        val mfObj = JSONObject(mfFile.readText())
        val archiveName = mfObj.optString("archive_file", "special.zip").ifBlank { "special.zip" }
        val archiveFile = File(dir, archiveName).takeIf { it.exists() }
            ?: File(dir, "special.zip").takeIf { it.exists() }
            ?: File(dir, "special.zip.rvb2").takeIf { it.exists() }
            ?: return null
        val encrypted = mfObj.optBoolean("encrypted", false) || archiveFile.name.endsWith(".rvb2")
        val stageDir = File(context.cacheDir, "sp_prev_${System.currentTimeMillis()}").apply { mkdirs() }
        val zipFile = if (encrypted) {
            if (passphrase.isBlank()) {
                stageDir.deleteRecursively()
                return null
            }
            File(stageDir, "dec.zip").also { engine.decryptFileAesGcmPublic(archiveFile, it, passphrase) }
        } else archiveFile
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val safeName = SecurityValidators.sanitizeArchiveEntry(entry.name)
                if (safeName != null && !entry.isDirectory) {
                    val out = SecurityValidators.requirePathUnderTarget(stageDir, safeName)
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { zis.copyTo(it) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return stageDir
    }

    suspend fun loadRootWifiNetworks(): List<WifiNetworkEntry> =
        contactsWallpaperStore.loadRootWifiNetworks()

    suspend fun loadWallpaperPreviewBitmap(): Bitmap? =
        contactsWallpaperStore.loadWallpaperPreviewBitmap()

    suspend fun backupSpecialLocal(
        categories: List<String>,
        passphrase: String,
        wallpaperPickUri: Uri? = null,
        includeMms: Boolean = true,
        messagesMaxCount: Int = 0,
        portableJson: Boolean = true,
        callLogsMaxCount: Int = 0,
        callLogsIncludeBlocked: Boolean = true,
        systemManager: RevSystemManager? = null,
        isRooted: Boolean = false,
        onProgress: (Int, String, String) -> Unit
    ): Result<SpecialBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val supported = if (isRooted && systemManager != null) {
                setOf("contacts", "calendar", "wallpaper", "messages", "call_logs", "wifi", "bluetooth", "rcs", "dns", "system_settings")
            } else {
                setOf("contacts", "calendar", "wallpaper", "messages", "call_logs")
            }
            val wanted = categories.filter { it in supported }
            if (wanted.isEmpty()) {
                error("Select at least one phone data category to back up.")
            }

            val outDir = unified.allocatePhoneDataDir(wanted)
            val stagingDir = File(context.cacheDir, "sp_stage_${System.currentTimeMillis()}").apply { mkdirs() }

            val partsList = mutableListOf<UnifiedBackupPart>()
            val notes = mutableListOf<String>()

            suspend fun runPart(partId: String, block: suspend () -> String) {
                val t0 = System.currentTimeMillis()
                runCatching { block() }
                    .onSuccess { msg ->
                        notes.add(msg)
                        partsList.add(
                            UnifiedBackupPart(
                                partId = partId,
                                status = PartStatus.SUCCESS,
                                durationMs = System.currentTimeMillis() - t0
                            )
                        )
                    }
                    .onFailure { err ->
                        val msg = err.message ?: "$partId failed"
                        val code = when {
                            msg.startsWith("ERR_") -> msg.substringBefore(":")
                            else -> "ERR_${partId.uppercase()}"
                        }
                        notes.add("$partId failed: $msg")
                        partsList.add(
                            UnifiedBackupPart(
                                partId = partId,
                                status = PartStatus.FAILED,
                                errorCode = code,
                                errorMessage = msg,
                                durationMs = System.currentTimeMillis() - t0
                            )
                        )
                    }
            }

            try {
                if ("contacts" in wanted) {
                    runPart("contacts") {
                        if (!hasPerm(Manifest.permission.READ_CONTACTS) && !(isRooted && ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)))) {
                            error("ERR_PERMISSION_CONTACTS: Grant Contacts permission to back up contacts.")
                        }
                        onProgress(18, "exporting", "contacts")
                        val (jsonArr, vcard, count) = contactsWallpaperStore.exportContacts()
                        if (portableJson) File(stagingDir, "contacts.json").writeText(jsonArr.toString(2))
                        File(stagingDir, "contacts.vcf").writeText(vcard)
                        "$count contacts"
                    }
                }

                if ("messages" in wanted) {
                    runPart("messages") {
                        if (!hasPerm(Manifest.permission.READ_SMS) && !(isRooted && ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_SMS)))) {
                            error("ERR_PERMISSION_SMS: Grant SMS permission to back up text messages.")
                        }
                        onProgress(36, "exporting", "messages")
                        val (smsArr, smsXml, count) = messagingStore.exportSmsMessages(maxCount = messagesMaxCount)
                        if (portableJson) File(stagingDir, "messages_sms.json").writeText(smsArr.toString(2))
                        File(stagingDir, "messages_sms.xml").writeText(smsXml)
                        var mmsCount = 0
                        val mmsArr = if (includeMms) {
                            val (arr, mCount) = messagingStore.exportMmsMetadata(maxCount = messagesMaxCount)
                            mmsCount = mCount
                            if (mmsCount > 0) {
                                File(stagingDir, "messages_mms.json").writeText(arr.toString(2))
                            }
                            arr
                        } else JSONArray()
                        messagingStore.writeConversationBundles(stagingDir, smsArr, mmsArr)
                        if (mmsCount > 0) "$count SMS + $mmsCount MMS" else "$count SMS messages"
                    }
                }

                if ("call_logs" in wanted) {
                    runPart("call_logs") {
                        if (!hasPerm(Manifest.permission.READ_CALL_LOG) && !(isRooted && ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)))) {
                            error("ERR_PERMISSION_CALL_LOG: Grant Call Logs permission to back up call history.")
                        }
                        onProgress(52, "exporting", "call_logs")
                        val (callsArr, count) = messagingStore.exportCallLogs(
                            maxCount = callLogsMaxCount,
                            includeBlocked = callLogsIncludeBlocked
                        )
                        File(stagingDir, "call_logs.json").writeText(callsArr.toString(2))
                        "$count call records"
                    }
                }

                if ("calendar" in wanted) {
                    runPart("calendar") {
                        if (!hasPerm(Manifest.permission.READ_CALENDAR) && !(isRooted && ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)))) {
                            error("ERR_PERMISSION_CALENDAR: Grant Calendar permission to back up events.")
                        }
                        onProgress(66, "exporting", "calendar")
                        val (calArr, count) = contactsWallpaperStore.exportCalendarEvents()
                        File(stagingDir, "calendar.json").writeText(calArr.toString(2))
                        "$count calendar events"
                    }
                }

                if ("wallpaper" in wanted) {
                    runPart("wallpaper") {
                        onProgress(76, "exporting", "wallpaper")
                        val savedWalls = contactsWallpaperStore.exportWallpapers(stagingDir, wallpaperPickUri)
                        if (savedWalls == 0) {
                            error("ERR_WALLPAPER_LOCKED: Android blocks reading the current wallpaper without Root. Tap 'Pick from gallery' to save a wallpaper image.")
                        }
                        "$savedWalls wallpaper(s)"
                    }
                }

                val rootCatsRequested = wanted.filter { it in setOf("wifi", "bluetooth", "rcs", "dns", "system_settings") }
                if (!isRooted && rootCatsRequested.isNotEmpty()) {
                    rootCatsRequested.forEach { rc ->
                        notes.add("$rc requires root access")
                        partsList.add(
                            UnifiedBackupPart(
                                partId = rc,
                                status = PartStatus.SKIPPED,
                                errorCode = "ERR_ROOT_REQUIRED",
                                errorMessage = "$rc requires root access"
                            )
                        )
                    }
                } else if (isRooted && systemManager != null) {
                    if (rootCatsRequested.isNotEmpty()) {
                        val (rootCats, rootNotes) = systemManager.backupRootSpecialCategories(
                            categories = rootCatsRequested,
                            outDir = outDir,
                            stagingDir = stagingDir,
                            passphrase = passphrase,
                            onProgress = onProgress
                        )
                        notes.addAll(rootNotes)
                        rootCatsRequested.forEach { rc ->
                            if (rc in rootCats) {
                                val arc = File(outDir, "root_$rc.rvb2").takeIf { it.exists() }
                                    ?: File(outDir, "root_$rc.tar.zst").takeIf { it.exists() }
                                partsList.add(
                                    UnifiedBackupPart(
                                        partId = rc,
                                        archiveFile = arc?.name.orEmpty(),
                                        sha256 = arc?.let { engine.sha256Public(it) }.orEmpty(),
                                        sizeBytes = arc?.length() ?: 0L,
                                        status = PartStatus.SUCCESS
                                    )
                                )
                            } else {
                                partsList.add(
                                    UnifiedBackupPart(
                                        partId = rc,
                                        status = PartStatus.FAILED,
                                        errorCode = "ERR_ROOT_PART",
                                        errorMessage = rootNotes.firstOrNull { it.contains(rc, ignoreCase = true) }
                                            ?: "$rc could not be read"
                                    )
                                )
                            }
                        }
                    }
                }

                val succeededCats = partsList.filter { it.status == PartStatus.SUCCESS }.map { it.partId }
                if (succeededCats.isEmpty()) {
                    runCatching { outDir.deleteRecursively() }
                    val firstError = partsList.firstOrNull { it.errorMessage.isNotBlank() }?.errorMessage
                        ?: notes.joinToString("; ").ifBlank { "No data was available for the selected items." }
                    error(firstError)
                }

                if (stagingDir.listFiles().isNullOrEmpty()) {
                    File(stagingDir, "meta.json").writeText(JSONObject().put("engine", "revcore-special").toString())
                }

                val stagingBytes = engine.calculateDirectorySize(stagingDir)
                engine.checkFreeSpaceBytes(stagingBytes).getOrThrow()
                val archiveStartMs = System.currentTimeMillis()
                val zipFile = File(outDir, "special.zip")
                onProgress(92, "archiving", "special.zip")
                ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                    stagingDir.walkTopDown().filter { it.isFile }.forEach { f ->
                        val rel = f.relativeTo(stagingDir).path.replace('\\', '/')
                        zos.putNextEntry(ZipEntry(rel))
                        BufferedInputStream(FileInputStream(f)).use { it.copyTo(zos, 64 * 1024) }
                        zos.closeEntry()
                    }
                }

                val encrypted = passphrase.isNotBlank()
                val finalArchive = if (encrypted) {
                    val encFile = File(outDir, "special.zip.rvb2")
                    engine.encryptFileAesGcmPublic(zipFile, encFile, passphrase)
                    zipFile.delete()
                    encFile
                } else zipFile

                val sha = engine.sha256Public(finalArchive)
                val nowMs = System.currentTimeMillis()
                val createdIso = UnifiedManifestCodec.formatMsToIso(nowMs)

                val finalParts = partsList.map { p ->
                    if (p.status == PartStatus.SUCCESS && p.archiveFile.isBlank()) {
                        p.copy(archiveFile = finalArchive.name, sha256 = sha, sizeBytes = finalArchive.length())
                    } else p
                }

                val spans = linkedMapOf<String, Long>().apply {
                    partsList.forEach { if (it.durationMs > 0L) put(it.partId, it.durationMs) }
                    put("archive", System.currentTimeMillis() - archiveStartMs)
                }
                val committed = unified.commitBackup(
                    dir = outDir,
                    manifest = UnifiedManifest(
                        backupId = outDir.name,
                        ref = outDir.absolutePath,
                        kind = BackupKind.PHONE_DATA,
                        scopeId = unified.phoneDataCategoryFolderName(wanted),
                        title = "Phone Data (${succeededCats.joinToString(", ")})",
                        createdAt = createdIso,
                        createdAtMs = nowMs,
                        mode = "full",
                        compression = "zip",
                        encrypted = encrypted,
                        sizeBytes = engine.calculateDirectorySize(outDir),
                        parts = finalParts,
                        timingSpans = spans,
                        phoneDataMeta = UnifiedPhoneDataMeta(
                            categories = succeededCats,
                            portableJson = portableJson,
                            summary = notes.joinToString(", ")
                        )
                    )
                )

                onProgress(100, "verified", notes.joinToString(", "))
                engine.appendAudit(
                    "special-backup",
                    succeededCats.joinToString(","),
                    if (committed.runStatus == RunStatus.COMPLETED_WITH_ISSUES) "partial" else "ok",
                    "Backed up ${notes.joinToString(", ")}",
                    "ERR_NONE",
                    timingSpans = spans
                )
                committed.toSpecialBackupRecord()
            } finally {
                stagingDir.deleteRecursively()
            }
        }
    }

    data class SpecialRestoreOutcome(
        val summary: String,
        val partResults: List<PartOutcome>,
        val runStatus: OperationRunStatus,
        val timingSpans: Map<String, Long> = emptyMap()
    )

    suspend fun restoreSpecialLocal(
        ref: String,
        categories: List<String>,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit,
        systemManager: RevSystemManager? = null,
        isRooted: Boolean = false
    ): Result<String> = restoreSpecialWithOutcomes(
        ref = ref,
        categories = categories,
        passphrase = passphrase,
        onProgress = onProgress,
        systemManager = systemManager,
        isRooted = isRooted
    ).map { it.summary }

    suspend fun restoreSpecialWithOutcomes(
        ref: String,
        categories: List<String>,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit,
        systemManager: RevSystemManager? = null,
        isRooted: Boolean = false
    ): Result<SpecialRestoreOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = unified.inspectBackup(ref, passphrase)
                ?: error("ERR_BAD_REF: Special backup manifest missing")
            val archiveName = mf.parts.firstOrNull { it.archiveFile.startsWith("special") }?.archiveFile
                ?: JSONObject(File(dir, "manifest.json").readText()).optString("archive_file", "special.zip")
            val archiveFile = File(dir, archiveName)
            val encrypted = mf.encrypted
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(20, "verifying", archiveFile.name)
            val expectedSha = mf.parts.firstOrNull { it.archiveFile == archiveName }?.sha256.orEmpty()
            if (expectedSha.isNotBlank() && engine.sha256Public(archiveFile) != expectedSha) {
                error("ERR_VERIFY: Backup archive SHA-256 mismatch")
            }

            val stageDir = File(context.cacheDir, "sp_rest_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val zipFile = if (encrypted) {
                    if (passphrase.isBlank()) error("ERR_PASSPHRASE_REQUIRED: Enter backup password")
                    onProgress(35, "decrypting", "aes-256-gcm")
                    File(stageDir, "dec.zip").also { engine.decryptFileAesGcmPublic(archiveFile, it, passphrase) }
                } else archiveFile

                onProgress(50, "extracting", archiveFile.name)
                ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val safeName = SecurityValidators.sanitizeArchiveEntry(entry.name)
                        if (safeName != null && !entry.isDirectory) {
                            val out = SecurityValidators.requirePathUnderTarget(stageDir, safeName)
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { zis.copyTo(it) }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }

                val targetCats = categories.ifEmpty {
                    mf.phoneDataMeta?.categories.orEmpty().ifEmpty { mf.succeededPartIds }
                }
                val summary = mutableListOf<String>()
                val failures = mutableListOf<String>()
                val partOutcomes = mutableListOf<PartOutcome>()
                val timingSpans = linkedMapOf<String, Long>()

                fun recordOutcome(partId: String, label: String, startMs: Long, err: Throwable? = null, skippedMsg: String? = null) {
                    val dt = System.currentTimeMillis() - startMs
                    timingSpans[partId] = dt
                    when {
                        err != null -> {
                            val msg = err.message ?: "$label failed"
                            val code = if (msg.startsWith("ERR_")) msg.substringBefore(":") else "ERR_${partId.uppercase()}"
                            failures.add(msg)
                            partOutcomes.add(PartOutcome(partId, label, PartOutcomeStatus.FAILED, durationMs = dt, errorCode = code, errorMessage = msg))
                        }
                        skippedMsg != null -> {
                            partOutcomes.add(PartOutcome(partId, label, PartOutcomeStatus.SKIPPED, durationMs = dt, errorCode = "ERR_SKIPPED", errorMessage = skippedMsg))
                        }
                        else -> {
                            partOutcomes.add(PartOutcome(partId, label, PartOutcomeStatus.SUCCESS, durationMs = dt))
                        }
                    }
                }

                if ("contacts" in targetCats && File(stageDir, "contacts.json").exists()) {
                    val t0 = System.currentTimeMillis()
                    runCatching {
                        if (!hasPerm(Manifest.permission.WRITE_CONTACTS) && !(isRooted && ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)))) {
                            error("ERR_PERMISSION_CONTACTS: Grant Contacts permission to restore contacts.")
                        }
                        onProgress(60, "restoring", "contacts")
                        val (added, skipped) = contactsWallpaperStore.importContacts(JSONArray(File(stageDir, "contacts.json").readText()))
                        summary.add("$added contacts added ($skipped skipped)")
                    }.onSuccess { recordOutcome("contacts", "Contacts", t0) }
                     .onFailure { recordOutcome("contacts", "Contacts", t0, err = it) }
                }

                if ("call_logs" in targetCats && File(stageDir, "call_logs.json").exists()) {
                    val t0 = System.currentTimeMillis()
                    runCatching {
                        if (!hasPerm(Manifest.permission.WRITE_CALL_LOG) && !(isRooted && ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)))) {
                            error("ERR_PERMISSION_CALL_LOG: Grant Call Logs permission to restore call history.")
                        }
                        onProgress(72, "restoring", "call_logs")
                        val (added, skipped) = messagingStore.importCallLogs(JSONArray(File(stageDir, "call_logs.json").readText()))
                        summary.add("$added calls restored ($skipped duplicates skipped)")
                    }.onSuccess { recordOutcome("call_logs", "Call Logs", t0) }
                     .onFailure { recordOutcome("call_logs", "Call Logs", t0, err = it) }
                }

                if ("messages" in targetCats) {
                    val smsFile = File(stageDir, "messages_sms.json")
                    val convSms = if (!smsFile.exists()) messagingStore.readMessagesFromConversationBundles(stageDir) else null
                    if (smsFile.exists() || (convSms != null && convSms.length() > 0)) {
                        val t0 = System.currentTimeMillis()
                        runCatching {
                            onProgress(80, "restoring", "messages")
                            val smsArr = if (smsFile.exists()) {
                                runCatching { JSONArray(smsFile.readText()) }.getOrDefault(JSONArray())
                            } else convSms!!
                            val count = smsArr.length()
                            if (smsFile.exists()) {
                                smsFile.copyTo(File(dir, "messages_sms_export.json"), overwrite = true)
                            }
                            val xmlFile = File(stageDir, "messages_sms.xml")
                            if (xmlFile.exists()) xmlFile.copyTo(File(dir, "messages_sms_export.xml"), overwrite = true)

                            if (isRooted) {
                                ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_SMS))
                            }
                            if (store.env.isDefaultSmsApp()) {
                                val (added, skipped) = messagingStore.importSmsMessages(smsArr)
                                summary.add("$added SMS restored ($skipped duplicates skipped) — restore your default messaging app now")
                            } else if (isRooted && ensureWriteSmsAppOpViaRoot()) {
                                val (added, skipped) = messagingStore.importSmsMessages(smsArr)
                                if (added > 0 || skipped > 0 || count == 0) {
                                    summary.add("$added SMS restored ($skipped duplicates skipped)")
                                } else {
                                    error("ERR_DEFAULT_SMS_ROLE: $count SMS ready — set RevBackup temporarily as Default SMS app to write inbox")
                                }
                            } else {
                                error("ERR_DEFAULT_SMS_ROLE: $count SMS ready — set RevBackup temporarily as Default SMS app to write inbox")
                            }
                        }.onSuccess { recordOutcome("messages", "Messages", t0) }
                         .onFailure { recordOutcome("messages", "Messages", t0, err = it) }
                    }
                }

                if ("calendar" in targetCats && File(stageDir, "calendar.json").exists()) {
                    val t0 = System.currentTimeMillis()
                    runCatching {
                        if (!hasPerm(Manifest.permission.WRITE_CALENDAR) && !(isRooted && ensureSelfPermissionsViaRoot(listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)))) {
                            error("ERR_PERMISSION_CALENDAR: Grant Calendar permission to restore events.")
                        }
                        onProgress(86, "restoring", "calendar")
                        val (added, skipped) = contactsWallpaperStore.importCalendarEvents(JSONArray(File(stageDir, "calendar.json").readText()))
                        summary.add("$added events added ($skipped skipped)")
                    }.onSuccess { recordOutcome("calendar", "Calendar", t0) }
                     .onFailure { recordOutcome("calendar", "Calendar", t0, err = it) }
                }

                if ("wallpaper" in targetCats) {
                    val t0 = System.currentTimeMillis()
                    runCatching {
                        onProgress(88, "restoring", "wallpaper")
                        val applied = contactsWallpaperStore.importWallpapers(stageDir)
                        if (applied > 0) summary.add("wallpaper applied")
                    }.onSuccess { recordOutcome("wallpaper", "Wallpaper", t0) }
                     .onFailure { recordOutcome("wallpaper", "Wallpaper", t0, err = it) }
                }

                if (isRooted && systemManager != null) {
                    val t0 = System.currentTimeMillis()
                    val rootNotes = systemManager.restoreRootSpecialCategories(
                        categories = targetCats,
                        backupDir = dir,
                        stagingDir = stageDir,
                        passphrase = passphrase,
                        onProgress = onProgress
                    )
                    val dt = System.currentTimeMillis() - t0
                    rootNotes.forEach { n ->
                        val isIssue = n.contains("failed", ignoreCase = true) || n.contains("error", ignoreCase = true)
                        if (isIssue) {
                            failures.add(n)
                            partOutcomes.add(PartOutcome("system", "System", PartOutcomeStatus.FAILED, durationMs = dt, errorCode = "ERR_ROOT_RESTORE", errorMessage = n))
                        } else {
                            summary.add(n)
                            partOutcomes.add(PartOutcome("system", n, PartOutcomeStatus.SUCCESS, durationMs = dt))
                        }
                    }
                }

                if (summary.isEmpty() && failures.isNotEmpty()) {
                    error(failures.joinToString("; "))
                }
                val combined = (summary + failures.map { "Issue: $it" }).ifEmpty { listOf("No matching data items restored") }
                val detail = combined.joinToString(", ")
                val runStatus = when {
                    failures.isEmpty() -> OperationRunStatus.SUCCESS
                    summary.isNotEmpty() -> OperationRunStatus.COMPLETED_WITH_ISSUES
                    else -> OperationRunStatus.FAILED
                }
                onProgress(100, if (runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) "completed_with_issues" else "restored", detail)
                engine.appendAudit(
                    "special-restore",
                    targetCats.joinToString(","),
                    if (failures.isEmpty()) "ok" else "partial",
                    detail,
                    if (failures.isEmpty()) "ERR_NONE" else "ERR_PARTIAL",
                    timingSpans = timingSpans
                )
                SpecialRestoreOutcome(
                    summary = "Restored: $detail",
                    partResults = partOutcomes,
                    runStatus = runStatus,
                    timingSpans = timingSpans
                )
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    private val safTreeEngine = RevSafTreeEngine(context, localEngine)

    suspend fun backupSafFolderTree(
        treeUri: Uri,
        passphrase: String = "",
        includeHidden: Boolean = true,
        skipCache: Boolean = true,
        onProgress: (Int, String, String) -> Unit = { _, _, _ -> }
    ): Result<PathBackupRecord> = safTreeEngine.backupSafFolderTree(treeUri, passphrase, includeHidden, skipCache, true, onProgress)

    suspend fun restoreSafFolderTree(
        ref: String,
        targetTreeUri: Uri?,
        passphrase: String = "",
        onProgress: (Int, String, String) -> Unit = { _, _, _ -> }
    ): Result<String> = safTreeEngine.restoreSafFolderTree(ref, targetTreeUri, passphrase, onProgress)
}
