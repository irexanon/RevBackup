package com.revbackup.core.phonedata

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.CallLog
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.*
import com.revbackup.core.privilege.SecurityValidators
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Unified phone-data & SAF tree backup/restore orchestrator (Contacts, SMS/MMS,
 * Call Logs, Calendar, Wallpaper, and root Wi-Fi/BT/RCS/DNS/System Settings).
 */
class RevPhoneDataEngine(
    private val context: Context,
    private val localEngine: RevVaultStore
) {
    private val store: RevVaultStore get() = localEngine
    private val engine: RevVaultStore get() = localEngine
    val messagingStore = RevMessagingCallLogStore(context)
    val contactsWallpaperStore = RevContactsCalendarWallpaperStore(context)

    val specialBackupsRoot: File
        get() = File(localEngine.backupsRoot, ".special_backups").apply { mkdirs() }

    private val stampFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    suspend fun listSpecialBackupsLocal(): List<SpecialBackupRecord> = withContext(Dispatchers.IO) {
        engine.allBackupRoots().flatMap { root ->
            // Backups are written to ".special_backups"; ".special" is the older location.
            listOf(".special_backups", ".special").flatMap { sub ->
                File(root, sub).listFiles()?.filter { it.isDirectory }.orEmpty()
            }.mapNotNull { dir ->
                val mf = File(dir, "manifest.json")
                if (!mf.exists()) return@mapNotNull null
                runCatching {
                    val o = JSONObject(mf.readText())
                    val arr = o.optJSONArray("categories") ?: JSONArray()
                    val cats = buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
                    SpecialBackupRecord(
                        ref = dir.absolutePath,
                        createdAt = o.optString("created_at", ""),
                        categories = cats,
                        encrypted = o.optBoolean("encrypted", false),
                        portableJson = o.optBoolean("portable", true),
                        sizeBytes = o.optLong("size_bytes", engine.calculateDirectorySize(dir))
                    )
                }.getOrNull()
            }
        }.distinctBy { it.ref }.sortedByDescending { it.createdAt }
    }

    suspend fun pruneSpecialBackups(keep: Int): Int = withContext(Dispatchers.IO) {
        if (keep <= 0) return@withContext 0
        val list = listSpecialBackupsLocal()
        if (list.size <= keep) return@withContext 0
        var removed = 0
        list.drop(keep).forEach { rec ->
            if (File(rec.ref).deleteRecursively()) removed++
        }
        removed
    }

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


    suspend fun loadMessagePreviews(limit: Int = 50): List<MessagePreviewItem> =
        messagingStore.loadMessagePreviews(limit)

    suspend fun loadCallLogPreviews(limit: Int = 50): List<CallLogPreviewItem> =
        messagingStore.loadCallLogPreviews(limit)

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

            val ts = stampFormat.format(Date())
            val outDir = File(specialBackupsRoot, "special_$ts").apply { mkdirs() }
            val stagingDir = File(context.cacheDir, "sp_stage_$ts").apply { mkdirs() }

            val backedCats = mutableListOf<String>()
            val notes = mutableListOf<String>()

            try {
                if ("contacts" in wanted) {
                    if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
                        error("ERR_PERMISSION_CONTACTS: Grant Contacts permission to back up contacts.")
                    }
                    onProgress(18, "exporting", "contacts")
                    val (jsonArr, vcard, count) = contactsWallpaperStore.exportContacts()
                    if (portableJson) File(stagingDir, "contacts.json").writeText(jsonArr.toString(2))
                    File(stagingDir, "contacts.vcf").writeText(vcard)
                    backedCats.add("contacts")
                    notes.add("$count contacts")
                }

                if ("messages" in wanted) {
                    if (!hasPerm(Manifest.permission.READ_SMS)) {
                        error("ERR_PERMISSION_SMS: Grant SMS permission to back up text messages.")
                    }
                    onProgress(36, "exporting", "messages")
                    val (smsArr, smsXml, count) = messagingStore.exportSmsMessages(maxCount = messagesMaxCount)
                    if (portableJson) File(stagingDir, "messages_sms.json").writeText(smsArr.toString(2))
                    File(stagingDir, "messages_sms.xml").writeText(smsXml)
                    var mmsCount = 0
                    if (includeMms) {
                        val (mmsArr, mCount) = messagingStore.exportMmsMetadata(maxCount = messagesMaxCount)
                        mmsCount = mCount
                        if (mmsCount > 0) {
                            File(stagingDir, "messages_mms.json").writeText(mmsArr.toString(2))
                        }
                    }
                    backedCats.add("messages")
                    notes.add(if (mmsCount > 0) "$count SMS + $mmsCount MMS" else "$count SMS messages")
                }

                if ("call_logs" in wanted) {
                    if (!hasPerm(Manifest.permission.READ_CALL_LOG)) {
                        error("ERR_PERMISSION_CALL_LOG: Grant Call Logs permission to back up call history.")
                    }
                    onProgress(52, "exporting", "call_logs")
                    val (callsArr, count) = messagingStore.exportCallLogs(
                        maxCount = callLogsMaxCount,
                        includeBlocked = callLogsIncludeBlocked
                    )
                    File(stagingDir, "call_logs.json").writeText(callsArr.toString(2))
                    backedCats.add("call_logs")
                    notes.add("$count call records")
                }

                if ("calendar" in wanted) {
                    if (!hasPerm(Manifest.permission.READ_CALENDAR)) {
                        error("ERR_PERMISSION_CALENDAR: Grant Calendar permission to back up events.")
                    }
                    onProgress(66, "exporting", "calendar")
                    val (calArr, count) = contactsWallpaperStore.exportCalendarEvents()
                    File(stagingDir, "calendar.json").writeText(calArr.toString(2))
                    backedCats.add("calendar")
                    notes.add("$count calendar events")
                }

                if ("wallpaper" in wanted) {
                    onProgress(76, "exporting", "wallpaper")
                    val savedWalls = contactsWallpaperStore.exportWallpapers(stagingDir, wallpaperPickUri)
                    if (savedWalls == 0) {
                        error("ERR_WALLPAPER_LOCKED: Android blocks reading the current wallpaper without Root. Tap 'Pick from gallery' to save a wallpaper image.")
                    }
                    backedCats.add("wallpaper")
                    notes.add("$savedWalls wallpaper(s)")
                }

                if (isRooted && systemManager != null) {
                    val (rootCats, rootNotes) = systemManager.backupRootSpecialCategories(
                        categories = wanted,
                        outDir = outDir,
                        stagingDir = stagingDir,
                        passphrase = passphrase,
                        onProgress = onProgress
                    )
                    backedCats.addAll(rootCats)
                    notes.addAll(rootNotes)
                }

                if (backedCats.isEmpty()) {
                    // Never report an empty "success": tell the user why nothing was saved.
                    error("Nothing was backed up. " + notes.joinToString("; ").ifBlank { "No data was available for the selected items." })
                }

                if (stagingDir.listFiles().isNullOrEmpty()) {
                    File(stagingDir, "meta.json").writeText(JSONObject().put("engine", "revcore-special").toString())
                }

                val zipFile = File(outDir, "special.zip")
                onProgress(92, "archiving", "special.zip")
                ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                    stagingDir.listFiles()?.filter { it.isFile }?.forEach { f ->
                        zos.putNextEntry(ZipEntry(f.name))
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
                val createdIso = engine.nowIso()
                val totalDirBytes = engine.calculateDirectorySize(outDir)
                val manifest = JSONObject().apply {
                    put("format_version", 2)
                    put("engine", "revbackup-native")
                    put("created_at", createdIso)
                    put("categories", JSONArray(backedCats))
                    put("archive_file", finalArchive.name)
                    put("sha256", sha)
                    put("size_bytes", totalDirBytes)
                    put("encrypted", encrypted)
                    put("portable", portableJson)
                    put("summary", notes.joinToString(", "))
                }
                File(outDir, "manifest.json").writeText(manifest.toString(2))

                onProgress(100, "verified", notes.joinToString(", "))
                engine.appendAudit("special-backup", backedCats.joinToString(","), "ok", "Backed up ${notes.joinToString(", ")}", "ERR_NONE")

                SpecialBackupRecord(
                    ref = outDir.absolutePath,
                    createdAt = createdIso,
                    categories = backedCats,
                    encrypted = encrypted,
                    portableJson = portableJson,
                    sizeBytes = totalDirBytes
                )
            } finally {
                stagingDir.deleteRecursively()
            }
        }
    }

    suspend fun restoreSpecialLocal(
        ref: String,
        categories: List<String>,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit,
        systemManager: RevSystemManager? = null,
        isRooted: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) error("ERR_BAD_REF: Special backup manifest missing")
            val m = JSONObject(mf.readText())
            val archiveFile = File(dir, m.optString("archive_file", "special.zip"))
            val encrypted = m.optBoolean("encrypted", false)
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(20, "verifying", archiveFile.name)
            val expectedSha = m.optString("sha256", "")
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
                        if (!entry.isDirectory && !entry.name.contains("..") && !entry.name.startsWith("/")) {
                            FileOutputStream(File(stageDir, File(entry.name).name)).use { zis.copyTo(it) }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }

                val targetCats = categories.ifEmpty {
                    val a = m.optJSONArray("categories") ?: JSONArray()
                    buildList { for (i in 0 until a.length()) add(a.optString(i)) }
                }
                val summary = mutableListOf<String>()

                if ("contacts" in targetCats && File(stageDir, "contacts.json").exists()) {
                    if (!hasPerm(Manifest.permission.WRITE_CONTACTS)) {
                        error("ERR_PERMISSION_CONTACTS: Grant Contacts permission to restore contacts.")
                    }
                    onProgress(60, "restoring", "contacts")
                    val (added, skipped) = contactsWallpaperStore.importContacts(JSONArray(File(stageDir, "contacts.json").readText()))
                    summary.add("$added contacts added ($skipped skipped)")
                }

                if ("call_logs" in targetCats && File(stageDir, "call_logs.json").exists()) {
                    if (!hasPerm(Manifest.permission.WRITE_CALL_LOG)) {
                        error("ERR_PERMISSION_CALL_LOG: Grant Call Logs permission to restore call history.")
                    }
                    onProgress(72, "restoring", "call_logs")
                    val (added, skipped) = messagingStore.importCallLogs(JSONArray(File(stageDir, "call_logs.json").readText()))
                    summary.add("$added calls restored ($skipped duplicates skipped)")
                }

                if ("messages" in targetCats && File(stageDir, "messages_sms.json").exists()) {
                    onProgress(80, "restoring", "messages")
                    val smsFile = File(stageDir, "messages_sms.json")
                    val smsArr = runCatching { JSONArray(smsFile.readText()) }.getOrDefault(JSONArray())
                    val count = smsArr.length()
                    val exportTarget = File(dir, "messages_sms_export.json")
                    smsFile.copyTo(exportTarget, overwrite = true)
                    val xmlFile = File(stageDir, "messages_sms.xml")
                    if (xmlFile.exists()) xmlFile.copyTo(File(dir, "messages_sms_export.xml"), overwrite = true)

                    if (store.env.isDefaultSmsApp()) {
                        val (added, skipped) = messagingStore.importSmsMessages(smsArr)
                        summary.add("$added SMS restored ($skipped duplicates skipped) — restore your default messaging app now")
                    } else {
                        summary.add("$count SMS verified & extracted (set RevBackup temporarily as Default SMS app for non-root inbox restore)")
                    }
                }

                if ("calendar" in targetCats && File(stageDir, "calendar.json").exists()) {
                    if (!hasPerm(Manifest.permission.WRITE_CALENDAR)) {
                        error("ERR_PERMISSION_CALENDAR: Grant Calendar permission to restore events.")
                    }
                    onProgress(86, "restoring", "calendar")
                    val (added, skipped) = contactsWallpaperStore.importCalendarEvents(JSONArray(File(stageDir, "calendar.json").readText()))
                    summary.add("$added events added ($skipped skipped)")
                }

                if ("wallpaper" in targetCats) {
                    onProgress(80, "restoring", "wallpaper")
                    val applied = contactsWallpaperStore.importWallpapers(stageDir)
                    if (applied > 0) summary.add("wallpaper applied")
                }

                if (isRooted && systemManager != null) {
                    summary.addAll(
                        systemManager.restoreRootSpecialCategories(
                            categories = targetCats,
                            backupDir = dir,
                            stagingDir = stageDir,
                            passphrase = passphrase,
                            onProgress = onProgress
                        )
                    )
                }

                val detail = summary.ifEmpty { listOf("No matching data items restored") }.joinToString(", ")
                onProgress(100, "restored", detail)
                engine.appendAudit("special-restore", targetCats.joinToString(","), "ok", detail, "ERR_NONE")
                "Restored: $detail"
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    // ---- Contacts Export / Import ----

    private data class ExportContactsResult(val json: JSONArray, val vcard: String, val count: Int)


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
