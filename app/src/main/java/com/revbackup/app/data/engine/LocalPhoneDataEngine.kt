package com.revbackup.app.data.engine

import android.Manifest
import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.revbackup.app.data.model.CallLogPreviewItem
import com.revbackup.app.data.model.MessagePreviewItem
import com.revbackup.app.data.model.PathBackupRecord
import com.revbackup.app.data.model.SpecialBackupRecord
import com.revbackup.app.data.model.WifiNetworkEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Standard Android API implementation for non-root Phone Data (Contacts, Calendar, Wallpapers)
 * and user-selected SAF folder trees (DocumentsContract) without broad storage permissions.
 */
class LocalPhoneDataEngine(
    private val context: Context,
    private val engine: LocalNativeEngine
) {
    val specialBackupsRoot: File get() = File(engine.backupsRoot, ".special").apply { mkdirs() }

    private val stampFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    suspend fun listSpecialBackupsLocal(): List<SpecialBackupRecord> = withContext(Dispatchers.IO) {
        engine.allBackupRoots().flatMap { root ->
            val dirRoot = File(root, ".special")
            dirRoot.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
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
            }.orEmpty()
        }.distinctBy { it.ref }.sortedByDescending { it.createdAt }
    }

    suspend fun pruneSpecialBackups(keep: Int): Int = withContext(Dispatchers.IO) {
        if (keep <= 0) return@withContext 0
        val list = listSpecialBackupsLocal()
        if (list.size <= keep) return@withContext 0
        var removed = 0
        list.drop(keep).forEach { rec ->
            if (engine.deleteBackup(rec.ref)) removed++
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

    fun isDefaultSmsApp(): Boolean = runCatching {
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
    }.getOrDefault(false)

    suspend fun loadMessagePreviews(limit: Int = 50): List<MessagePreviewItem> = withContext(Dispatchers.IO) {
        if (!hasPerm(Manifest.permission.READ_SMS)) return@withContext emptyList()
        val list = mutableListOf<MessagePreviewItem>()
        runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext() && list.size < limit) {
                    val addr = c.getString(0).orEmpty().ifBlank { "Unknown" }
                    val body = c.getString(1).orEmpty()
                    val date = c.getLong(2)
                    val type = c.getInt(3)
                    list.add(
                        MessagePreviewItem(
                            address = addr,
                            body = body,
                            dateMs = date,
                            isSent = type == Telephony.Sms.MESSAGE_TYPE_SENT || type == Telephony.Sms.MESSAGE_TYPE_OUTBOX
                        )
                    )
                }
            }
        }
        list
    }

    @SuppressLint("MissingPermission")
    suspend fun loadCallLogPreviews(limit: Int = 50): List<CallLogPreviewItem> = withContext(Dispatchers.IO) {
        if (!hasPerm(Manifest.permission.READ_CALL_LOG)) return@withContext emptyList()
        val list = mutableListOf<CallLogPreviewItem>()
        runCatching {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DURATION,
                    CallLog.Calls.DATE
                ),
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext() && list.size < limit) {
                    list.add(
                        CallLogPreviewItem(
                            number = c.getString(0).orEmpty().ifBlank { "Private number" },
                            cachedName = c.getString(1).orEmpty(),
                            type = c.getInt(2),
                            durationSec = c.getLong(3),
                            dateMs = c.getLong(4)
                        )
                    )
                }
            }
        }
        list
    }

    suspend fun loadRootWifiNetworks(): List<WifiNetworkEntry> = withContext(Dispatchers.IO) {
        val cmd = "cat /data/misc/apexdata/com.android.wifi/WifiConfigStore.xml 2>/dev/null || " +
            "cat /data/misc/wifi/WifiConfigStore.xml 2>/dev/null || " +
            "cat /data/misc/wifi/wpa_supplicant.conf 2>/dev/null"
        val res = RootShell.execRoot(cmd, timeoutSec = 8)
        if (res.exitCode != 0 || res.stdout.isBlank()) return@withContext emptyList()
        val text = res.stdout
        if (text.contains("<WifiConfigStoreData") || text.contains("<NetworkList>")) {
            return@withContext parseWifiConfigStoreXml(text)
        }
        // Fallback wpa_supplicant.conf parser
        val entries = mutableListOf<WifiNetworkEntry>()
        var ssid = ""
        var psk = ""
        var keyMgmt = "OPEN"
        var inNet = false
        text.lines().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("network={") -> {
                    inNet = true; ssid = ""; psk = ""; keyMgmt = "WPA/WPA2"
                }
                line == "}" && inNet -> {
                    inNet = false
                    if (ssid.isNotBlank()) entries.add(WifiNetworkEntry(ssid = ssid, security = keyMgmt, preSharedKey = psk))
                }
                inNet && line.startsWith("ssid=") -> ssid = line.removePrefix("ssid=").trim('"')
                inNet && line.startsWith("psk=") -> psk = line.removePrefix("psk=").trim('"')
                inNet && line.startsWith("key_mgmt=") -> keyMgmt = line.removePrefix("key_mgmt=")
            }
        }
        entries.distinctBy { it.ssid }.sortedBy { it.ssid.lowercase(Locale.US) }
    }

    private fun parseWifiConfigStoreXml(xmlText: String): List<WifiNetworkEntry> {
        val list = mutableListOf<WifiNetworkEntry>()
        runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(xmlText.reader())
            var inWifiConfig = false
            var currentAttr = ""
            var ssid = ""
            var psk = ""
            var hidden = false
            var security = "WPA/WPA2"
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name == "WifiConfiguration") {
                            inWifiConfig = true
                            ssid = ""; psk = ""; hidden = false; security = "Open"
                        } else if (inWifiConfig) {
                            currentAttr = parser.getAttributeValue(null, "name").orEmpty()
                            if (parser.name == "boolean" && currentAttr == "HiddenSSID") {
                                hidden = parser.getAttributeValue(null, "value") == "true"
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inWifiConfig) {
                            val txt = parser.text?.trim().orEmpty()
                            when (currentAttr) {
                                "SSID" -> if (txt.isNotBlank()) ssid = txt.trim('"')
                                "PreSharedKey" -> if (txt.isNotBlank()) {
                                    psk = txt.trim('"')
                                    security = "WPA2/WPA3 PSK"
                                }
                                "SAE" -> if (txt.isNotBlank()) security = "WPA3 SAE"
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "WifiConfiguration" && inWifiConfig) {
                            inWifiConfig = false
                            if (ssid.isNotBlank()) {
                                list.add(WifiNetworkEntry(ssid = ssid, security = security, preSharedKey = psk, hidden = hidden))
                            }
                        } else if (parser.name in setOf("string", "boolean", "byte-array", "int")) {
                            currentAttr = ""
                        }
                    }
                }
                event = parser.next()
            }
        }
        return list.distinctBy { it.ssid }.sortedBy { it.ssid.lowercase(Locale.US) }
    }

    @SuppressLint("MissingPermission")
    suspend fun loadWallpaperPreviewBitmap(): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val wm = WallpaperManager.getInstance(context)
            val dr = wm.peekDrawable() ?: return@runCatching null
            if (dr is BitmapDrawable && dr.bitmap != null) {
                dr.bitmap
            } else {
                val w = dr.intrinsicWidth.coerceIn(180, 480)
                val h = dr.intrinsicHeight.coerceIn(240, 720)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                    val c = Canvas(bmp)
                    dr.setBounds(0, 0, c.width, c.height)
                    dr.draw(c)
                }
            }
        }.getOrNull()
    }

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
                    val (jsonArr, vcard, count) = exportContacts()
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
                    val (smsArr, smsXml, count) = exportSmsMessages(maxCount = messagesMaxCount)
                    if (portableJson) File(stagingDir, "messages_sms.json").writeText(smsArr.toString(2))
                    File(stagingDir, "messages_sms.xml").writeText(smsXml)
                    var mmsCount = 0
                    if (includeMms) {
                        val (mmsArr, mCount) = exportMmsMetadata(maxCount = messagesMaxCount)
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
                    val (callsArr, count) = exportCallLogs(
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
                    val (calArr, count) = exportCalendarEvents()
                    File(stagingDir, "calendar.json").writeText(calArr.toString(2))
                    backedCats.add("calendar")
                    notes.add("$count calendar events")
                }

                if ("wallpaper" in wanted) {
                    onProgress(76, "exporting", "wallpaper")
                    val savedWalls = exportWallpapers(stagingDir, wallpaperPickUri)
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
                    val (added, skipped) = importContacts(JSONArray(File(stageDir, "contacts.json").readText()))
                    summary.add("$added contacts added ($skipped skipped)")
                }

                if ("call_logs" in targetCats && File(stageDir, "call_logs.json").exists()) {
                    if (!hasPerm(Manifest.permission.WRITE_CALL_LOG)) {
                        error("ERR_PERMISSION_CALL_LOG: Grant Call Logs permission to restore call history.")
                    }
                    onProgress(72, "restoring", "call_logs")
                    val (added, skipped) = importCallLogs(JSONArray(File(stageDir, "call_logs.json").readText()))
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

                    if (com.revbackup.app.service.DefaultSmsRoleHelper.isDefaultSmsApp(context)) {
                        val (added, skipped) = importSmsMessages(smsArr)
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
                    val (added, skipped) = importCalendarEvents(JSONArray(File(stageDir, "calendar.json").readText()))
                    summary.add("$added events added ($skipped skipped)")
                }

                if ("wallpaper" in targetCats) {
                    onProgress(80, "restoring", "wallpaper")
                    val applied = importWallpapers(stageDir)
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

    private fun exportContacts(): ExportContactsResult {
        val resolver = context.contentResolver
        val outArr = JSONArray()
        val vcardBuilder = StringBuilder()

        val contactIds = mutableListOf<Pair<Long, Boolean>>()
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.STARRED),
            null,
            null,
            null
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
            val starIdx = c.getColumnIndexOrThrow(ContactsContract.Contacts.STARRED)
            while (c.moveToNext()) {
                contactIds.add(c.getLong(idIdx) to (c.getInt(starIdx) == 1))
            }
        }

        val dataMap = HashMap<Long, MutableList<JSONObject>>()
        resolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1,
                ContactsContract.Data.DATA2,
                ContactsContract.Data.DATA3,
                ContactsContract.Data.DATA4,
                ContactsContract.Data.DATA5
            ),
            null,
            null,
            null
        )?.use { c ->
            val cidIdx = c.getColumnIndexOrThrow(ContactsContract.Data.CONTACT_ID)
            val mimeIdx = c.getColumnIndexOrThrow(ContactsContract.Data.MIMETYPE)
            val d1Idx = c.getColumnIndexOrThrow(ContactsContract.Data.DATA1)
            val d2Idx = c.getColumnIndexOrThrow(ContactsContract.Data.DATA2)
            val d3Idx = c.getColumnIndexOrThrow(ContactsContract.Data.DATA3)
            val d4Idx = c.getColumnIndexOrThrow(ContactsContract.Data.DATA4)
            while (c.moveToNext()) {
                val cid = c.getLong(cidIdx)
                val row = JSONObject().apply {
                    put("mime", c.getString(mimeIdx).orEmpty())
                    put("d1", c.getString(d1Idx).orEmpty())
                    put("d2", c.getString(d2Idx).orEmpty())
                    put("d3", c.getString(d3Idx).orEmpty())
                    put("d4", c.getString(d4Idx).orEmpty())
                }
                dataMap.getOrPut(cid) { mutableListOf() }.add(row)
            }
        }

        contactIds.forEach { (cid, starred) ->
            val rows = dataMap[cid].orEmpty()
            var displayName = ""
            var given = ""
            var family = ""
            var org = ""
            var title = ""
            var note = ""
            val phones = JSONArray()
            val emails = JSONArray()
            val addresses = JSONArray()

            rows.forEach { r ->
                when (r.optString("mime")) {
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE -> {
                        displayName = r.optString("d1")
                        given = r.optString("d2")
                        family = r.optString("d3")
                    }
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE -> {
                        val num = r.optString("d1")
                        if (num.isNotBlank()) {
                            phones.put(JSONObject().put("number", num).put("type", r.optString("d2").toIntOrNull() ?: 2))
                        }
                    }
                    ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE -> {
                        val em = r.optString("d1")
                        if (em.isNotBlank()) {
                            emails.put(JSONObject().put("address", em).put("type", r.optString("d2").toIntOrNull() ?: 1))
                        }
                    }
                    ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE -> {
                        val addr = r.optString("d1")
                        if (addr.isNotBlank()) {
                            addresses.put(JSONObject().put("formatted", addr).put("type", r.optString("d2").toIntOrNull() ?: 1))
                        }
                    }
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                        org = r.optString("d1")
                        title = r.optString("d4")
                    }
                    ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE -> {
                        note = r.optString("d1")
                    }
                }
            }

            if (displayName.isNotBlank() || phones.length() > 0 || emails.length() > 0) {
                val obj = JSONObject().apply {
                    put("display_name", displayName.ifBlank { given })
                    put("given_name", given)
                    put("family_name", family)
                    put("starred", starred)
                    put("phones", phones)
                    put("emails", emails)
                    put("addresses", addresses)
                    if (org.isNotBlank()) put("org", org)
                    if (title.isNotBlank()) put("title", title)
                    if (note.isNotBlank()) put("note", note)
                }
                outArr.put(obj)

                vcardBuilder.appendLine("BEGIN:VCARD")
                vcardBuilder.appendLine("VERSION:3.0")
                vcardBuilder.appendLine("FN:${displayName.ifBlank { given }}")
                vcardBuilder.appendLine("N:$family;$given;;;")
                for (i in 0 until phones.length()) {
                    vcardBuilder.appendLine("TEL;TYPE=CELL:${phones.getJSONObject(i).optString("number")}")
                }
                for (i in 0 until emails.length()) {
                    vcardBuilder.appendLine("EMAIL:${emails.getJSONObject(i).optString("address")}")
                }
                if (org.isNotBlank()) vcardBuilder.appendLine("ORG:$org")
                if (note.isNotBlank()) vcardBuilder.appendLine("NOTE:$note")
                vcardBuilder.appendLine("END:VCARD")
            }
        }

        return ExportContactsResult(outArr, vcardBuilder.toString(), outArr.length())
    }

    private fun importContacts(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        val existingPhones = HashSet<String>()
        val existingNames = HashSet<String>()

        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { c ->
            val idx = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (c.moveToNext()) {
                val norm = normalizePhone(c.getString(idx).orEmpty())
                if (norm.isNotBlank()) existingPhones.add(norm)
            }
        }
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null, null, null
        )?.use { c ->
            val idx = c.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            while (c.moveToNext()) {
                c.getString(idx)?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }?.let { existingNames.add(it) }
            }
        }

        var added = 0
        var skipped = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("display_name").trim()
            val phones = o.optJSONArray("phones") ?: JSONArray()
            val emails = o.optJSONArray("emails") ?: JSONArray()

            var isDup = name.isNotBlank() && existingNames.contains(name.lowercase(Locale.US))
            if (!isDup) {
                for (p in 0 until phones.length()) {
                    val norm = normalizePhone(phones.getJSONObject(p).optString("number"))
                    if (norm.isNotBlank() && existingPhones.contains(norm)) {
                        isDup = true
                        break
                    }
                }
            }
            if (isDup) {
                skipped++
                continue
            }

            val ops = ArrayList<ContentProviderOperation>()
            val rawIdx = 0
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                    .withValue(ContactsContract.RawContacts.STARRED, if (o.optBoolean("starred", false)) 1 else 0)
                    .build()
            )
            if (name.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, o.optString("given_name"))
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, o.optString("family_name"))
                        .build()
                )
            }
            for (p in 0 until phones.length()) {
                val po = phones.getJSONObject(p)
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, po.optString("number"))
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, po.optInt("type", 2))
                        .build()
                )
            }
            for (e in 0 until emails.length()) {
                val eo = emails.getJSONObject(e)
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, eo.optString("address"))
                        .withValue(ContactsContract.CommonDataKinds.Email.TYPE, eo.optInt("type", 1))
                        .build()
                )
            }
            val org = o.optString("org")
            if (org.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Organization.COMPANY, org)
                        .withValue(ContactsContract.CommonDataKinds.Organization.TITLE, o.optString("title"))
                        .build()
                )
            }
            val note = o.optString("note")
            if (note.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Note.NOTE, note)
                        .build()
                )
            }
            runCatching {
                resolver.applyBatch(ContactsContract.AUTHORITY, ops)
                added++
                if (name.isNotBlank()) existingNames.add(name.lowercase(Locale.US))
            }
        }
        return added to skipped
    }

    private fun normalizePhone(num: String): String =
        num.filter { it.isDigit() }.takeLast(9)

    // ---- Calendar Export / Import ----

    private fun exportCalendarEvents(): Pair<JSONArray, Int> {
        val resolver = context.contentResolver
        val arr = JSONArray()
        resolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(
                CalendarContract.Events.TITLE,
                CalendarContract.Events.DESCRIPTION,
                CalendarContract.Events.EVENT_LOCATION,
                CalendarContract.Events.DTSTART,
                CalendarContract.Events.DTEND,
                CalendarContract.Events.DURATION,
                CalendarContract.Events.ALL_DAY,
                CalendarContract.Events.RRULE,
                CalendarContract.Events.EVENT_TIMEZONE,
                CalendarContract.Events.DELETED
            ),
            "${CalendarContract.Events.DELETED} != 1",
            null,
            null
        )?.use { c ->
            while (c.moveToNext()) {
                val title = c.getString(0).orEmpty()
                if (title.isBlank()) continue
                arr.put(JSONObject().apply {
                    put("title", title)
                    put("description", c.getString(1).orEmpty())
                    put("location", c.getString(2).orEmpty())
                    put("dtstart", c.getLong(3))
                    put("dtend", c.getLong(4))
                    put("duration", c.getString(5).orEmpty())
                    put("all_day", c.getInt(6) == 1)
                    put("rrule", c.getString(7).orEmpty())
                    put("timezone", c.getString(8).orEmpty().ifBlank { TimeZone.getDefault().id })
                })
            }
        }
        return arr to arr.length()
    }

    private fun importCalendarEvents(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        var targetCalendarId = -1L
        resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            "${CalendarContract.Calendars.IS_PRIMARY} DESC"
        )?.use { c ->
            if (c.moveToFirst()) targetCalendarId = c.getLong(0)
        }
        if (targetCalendarId < 0) return 0 to arr.length()

        val existingKeys = HashSet<String>()
        resolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                existingKeys.add("${c.getString(0).orEmpty()}|${c.getLong(1)}")
            }
        }

        var added = 0
        var skipped = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title")
            val dtStart = o.optLong("dtstart", 0L)
            if (title.isBlank() || dtStart <= 0L) continue
            val key = "$title|$dtStart"
            if (existingKeys.contains(key)) {
                skipped++
                continue
            }
            val cv = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, targetCalendarId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DESCRIPTION, o.optString("description"))
                put(CalendarContract.Events.EVENT_LOCATION, o.optString("location"))
                put(CalendarContract.Events.DTSTART, dtStart)
                val dtEnd = o.optLong("dtend", 0L)
                val dur = o.optString("duration")
                if (dtEnd > dtStart) put(CalendarContract.Events.DTEND, dtEnd)
                else if (dur.isNotBlank()) put(CalendarContract.Events.DURATION, dur)
                else put(CalendarContract.Events.DTEND, dtStart + 3600_000L)
                put(CalendarContract.Events.ALL_DAY, if (o.optBoolean("all_day", false)) 1 else 0)
                val rrule = o.optString("rrule")
                if (rrule.isNotBlank()) put(CalendarContract.Events.RRULE, rrule)
                put(CalendarContract.Events.EVENT_TIMEZONE, o.optString("timezone").ifBlank { TimeZone.getDefault().id })
            }
            if (runCatching { resolver.insert(CalendarContract.Events.CONTENT_URI, cv) }.getOrNull() != null) {
                added++
                existingKeys.add(key)
            }
        }
        return added to skipped
    }

    // ---- SMS Messages Export (Non-Root Standard API) ----

    private data class ExportSmsResult(val json: JSONArray, val xml: String, val count: Int)

    private fun exportSmsMessages(maxCount: Int = 0): ExportSmsResult {
        val resolver = context.contentResolver
        val arr = JSONArray()
        val xml = StringBuilder()
        xml.appendLine("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>")
        val rowsXml = StringBuilder()
        resolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(
                Telephony.Sms.ADDRESS,
                Telephony.Sms.DATE,
                Telephony.Sms.DATE_SENT,
                Telephony.Sms.TYPE,
                Telephony.Sms.BODY,
                Telephony.Sms.READ,
                Telephony.Sms.SEEN,
                Telephony.Sms.SUBJECT,
                Telephony.Sms.STATUS
            ),
            null,
            null,
            "${Telephony.Sms.DATE} DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                if (maxCount > 0 && arr.length() >= maxCount) break
                val address = c.getString(0).orEmpty()
                val date = c.getLong(1)
                val dateSent = c.getLong(2)
                val type = c.getInt(3)
                val body = c.getString(4).orEmpty()
                val read = c.getInt(5)
                val seen = c.getInt(6)
                val subject = c.getString(7).orEmpty()
                val status = c.getInt(8)
                arr.put(JSONObject().apply {
                    put("address", address)
                    put("date", date)
                    put("date_sent", dateSent)
                    put("type", type)
                    put("body", body)
                    put("read", read)
                    put("seen", seen)
                    if (subject.isNotBlank()) put("subject", subject)
                    put("status", status)
                })
                rowsXml.append("  <sms address=\"").append(xmlEsc(address))
                    .append("\" date=\"").append(date)
                    .append("\" type=\"").append(type)
                    .append("\" body=\"").append(xmlEsc(body))
                    .append("\" read=\"").append(read)
                    .append("\" status=\"").append(status)
                    .append("\" />\n")
            }
        }
        xml.appendLine("<smses count=\"${arr.length()}\">")
        xml.append(rowsXml)
        xml.appendLine("</smses>")
        return ExportSmsResult(arr, xml.toString(), arr.length())
    }

    private fun exportMmsMetadata(maxCount: Int = 0): Pair<JSONArray, Int> {
        val arr = JSONArray()
        runCatching {
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI,
                arrayOf(
                    Telephony.Mms._ID,
                    Telephony.Mms.DATE,
                    Telephony.Mms.SUBJECT,
                    Telephony.Mms.MESSAGE_BOX,
                    Telephony.Mms.READ
                ),
                null,
                null,
                "${Telephony.Mms.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    if (maxCount > 0 && arr.length() >= maxCount) break
                    arr.put(JSONObject().apply {
                        put("id", c.getLong(0))
                        put("date", c.getLong(1) * 1000L)
                        put("subject", c.getString(2).orEmpty())
                        put("box", c.getInt(3))
                        put("read", c.getInt(4))
                    })
                }
            }
        }
        return arr to arr.length()
    }

    private fun xmlEsc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
        .replace("\n", "&#10;")

    // ---- Call Logs Export / Import (Non-Root Standard API) ----

    @SuppressLint("MissingPermission")
    private fun exportCallLogs(
        maxCount: Int = 0,
        includeBlocked: Boolean = true
    ): Pair<JSONArray, Int> {
        val resolver = context.contentResolver
        val arr = JSONArray()
        resolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION,
                CallLog.Calls.COUNTRY_ISO,
                CallLog.Calls.NEW
            ),
            null,
            null,
            "${CallLog.Calls.DATE} DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                if (maxCount > 0 && arr.length() >= maxCount) break
                val type = c.getInt(2)
                if (!includeBlocked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && type == CallLog.Calls.BLOCKED_TYPE) {
                    continue
                }
                val number = c.getString(0).orEmpty()
                val name = c.getString(1).orEmpty()
                val date = c.getLong(3)
                val duration = c.getLong(4)
                val country = c.getString(5).orEmpty()
                val isNew = c.getInt(6)
                arr.put(JSONObject().apply {
                    put("number", number)
                    if (name.isNotBlank()) put("cached_name", name)
                    put("type", type)
                    put("date", date)
                    put("duration", duration)
                    if (country.isNotBlank()) put("country_iso", country)
                    put("new", isNew)
                })
            }
        }
        return arr to arr.length()
    }

    @SuppressLint("MissingPermission")
    private fun importCallLogs(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        val existing = HashSet<String>()
        if (hasPerm(Manifest.permission.READ_CALL_LOG)) {
            resolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    existing.add("${normalizePhone(c.getString(0).orEmpty())}|${c.getLong(1)}|${c.getInt(2)}")
                }
            }
        }
        var added = 0
        var skipped = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val number = o.optString("number")
            val date = o.optLong("date", 0L)
            val type = o.optInt("type", CallLog.Calls.INCOMING_TYPE)
            if (number.isBlank() || date <= 0L) continue
            val key = "${normalizePhone(number)}|$date|$type"
            if (existing.contains(key)) {
                skipped++
                continue
            }
            val cv = ContentValues().apply {
                put(CallLog.Calls.NUMBER, number)
                val cachedName = o.optString("cached_name")
                if (cachedName.isNotBlank()) put(CallLog.Calls.CACHED_NAME, cachedName)
                put(CallLog.Calls.TYPE, type)
                put(CallLog.Calls.DATE, date)
                put(CallLog.Calls.DURATION, o.optLong("duration", 0L))
                val iso = o.optString("country_iso")
                if (iso.isNotBlank()) put(CallLog.Calls.COUNTRY_ISO, iso)
                put(CallLog.Calls.NEW, o.optInt("new", 0))
            }
            if (runCatching { resolver.insert(CallLog.Calls.CONTENT_URI, cv) }.getOrNull() != null) {
                added++
                existing.add(key)
            }
        }
        return added to skipped
    }

    /**
     * Inserts restored SMS messages into Telephony.Sms.CONTENT_URI when RevBackup holds the
     * Default SMS App role. Deduplicates on (normalized address, date, body hash) and preserves
     * read state, message type, and timestamp.
     */
    private fun importSmsMessages(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        val existing = HashSet<String>()
        if (hasPerm(Manifest.permission.READ_SMS)) {
            runCatching {
                resolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val addr = normalizePhone(c.getString(0).orEmpty())
                        val dt = c.getLong(1)
                        val bodyHash = c.getString(2).orEmpty().hashCode()
                        existing.add("$addr|$dt|$bodyHash")
                    }
                }
            }
        }
        var added = 0
        var skipped = 0
        val batch = ArrayList<ContentValues>(100)

        fun flushBatch() {
            if (batch.isEmpty()) return
            val inserted = runCatching {
                resolver.bulkInsert(Telephony.Sms.CONTENT_URI, batch.toTypedArray())
            }.getOrElse {
                var ok = 0
                batch.forEach { cv ->
                    if (runCatching { resolver.insert(Telephony.Sms.CONTENT_URI, cv) }.getOrNull() != null) ok++
                }
                ok
            }
            added += inserted
            batch.clear()
        }

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val address = o.optString("address")
            val body = o.optString("body")
            val date = o.optLong("date", 0L)
            if (address.isBlank() || date <= 0L) continue
            val key = "${normalizePhone(address)}|$date|${body.hashCode()}"
            if (!existing.add(key)) {
                skipped++
                continue
            }
            val cv = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                put(Telephony.Sms.TYPE, o.optInt("type", Telephony.Sms.MESSAGE_TYPE_INBOX))
                put(Telephony.Sms.READ, o.optInt("read", 1))
                put(Telephony.Sms.SEEN, o.optInt("seen", 1))
                val subject = o.optString("subject")
                if (subject.isNotBlank()) put(Telephony.Sms.SUBJECT, subject)
            }
            batch.add(cv)
            if (batch.size >= 100) flushBatch()
        }
        flushBatch()
        return added to skipped
    }

    // ---- Wallpaper Export / Import ----

    @SuppressLint("MissingPermission")
    private fun exportWallpapers(stagingDir: File, pickedUri: Uri?): Int {
        var count = 0
        if (pickedUri != null) {
            runCatching {
                context.contentResolver.openInputStream(pickedUri)?.use { input ->
                    FileOutputStream(File(stagingDir, "home_wallpaper.png")).use { out ->
                        input.copyTo(out)
                    }
                    count++
                }
            }
        }
        val wm = WallpaperManager.getInstance(context)
        if (count == 0) {
            runCatching {
                val pfd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)
                } else null
                if (pfd != null) {
                    pfd.use { parcel ->
                        FileInputStream(parcel.fileDescriptor).use { fis ->
                            FileOutputStream(File(stagingDir, "home_wallpaper.png")).use { fos -> fis.copyTo(fos) }
                        }
                    }
                    count++
                } else {
                    val dr = wm.peekDrawable() ?: wm.drawable
                    if (dr != null) {
                        val bmp = if (dr is BitmapDrawable && dr.bitmap != null) {
                            dr.bitmap
                        } else {
                            Bitmap.createBitmap(
                                dr.intrinsicWidth.coerceIn(256, 2160),
                                dr.intrinsicHeight.coerceIn(256, 3840),
                                Bitmap.Config.ARGB_8888
                            ).also { b ->
                                val c = Canvas(b)
                                dr.setBounds(0, 0, c.width, c.height)
                                dr.draw(c)
                            }
                        }
                        FileOutputStream(File(stagingDir, "home_wallpaper.png")).use {
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                        count++
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                wm.getWallpaperFile(WallpaperManager.FLAG_LOCK)?.use { parcel ->
                    FileInputStream(parcel.fileDescriptor).use { fis ->
                        FileOutputStream(File(stagingDir, "lock_wallpaper.png")).use { fos -> fis.copyTo(fos) }
                    }
                    count++
                }
            }
        }
        return count
    }

    private fun importWallpapers(stagingDir: File): Int {
        val wm = WallpaperManager.getInstance(context)
        var restored = 0
        val homeFile = File(stagingDir, "home_wallpaper.png")
        if (homeFile.exists()) {
            runCatching {
                FileInputStream(homeFile).use { fis ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        wm.setStream(fis, null, true, WallpaperManager.FLAG_SYSTEM)
                    } else {
                        wm.setStream(fis)
                    }
                }
                restored++
            }
        }
        val lockFile = File(stagingDir, "lock_wallpaper.png")
        if (lockFile.exists() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                FileInputStream(lockFile).use { fis ->
                    wm.setStream(fis, null, true, WallpaperManager.FLAG_LOCK)
                }
                restored++
            }
        }
        return restored
    }

    // ---- SAF Tree Folder Backup & Restore (Android 11+ Scoped Storage Friendly) ----

    suspend fun backupSafFolderTree(
        treeUri: Uri,
        passphrase: String,
        includeHidden: Boolean = false,
        skipCache: Boolean = true,
        preserveTimestamps: Boolean = true,
        onProgress: (Int, String, String) -> Unit
    ): Result<PathBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val folderName = queryDisplayName(treeUri, rootDocUri) ?: treeDocId.substringAfterLast(':').ifBlank { "Folder" }

            val ts = stampFormat.format(Date())
            val slug = folderName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "saf_folder" }
            val outDir = File(engine.pathBackupsRoot, "${slug}_$ts").apply { mkdirs() }
            val zipFile = File(outDir, "path.zip")

            onProgress(10, "scanning", folderName)
            val entries = mutableListOf<Triple<String, Uri, Long>>()
            collectSafFiles(treeUri, treeDocId, "", includeHidden, skipCache, entries)
            if (entries.isEmpty()) error("ERR_EMPTY_FOLDER: Selected folder '$folderName' has no readable files.")

            onProgress(25, "archiving", folderName)
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                entries.forEachIndexed { idx, (relPath, fileUri, lastModified) ->
                    runCatching {
                        resolver.openInputStream(fileUri)?.use { bis ->
                            val ze = ZipEntry(relPath).apply {
                                if (preserveTimestamps && lastModified > 0L) time = lastModified
                            }
                            zos.putNextEntry(ze)
                            bis.copyTo(zos, 64 * 1024)
                            zos.closeEntry()
                        }
                    }
                    onProgress(25 + ((idx + 1) * 55 / entries.size), "archiving", relPath)
                }
            }

            val encrypted = passphrase.isNotBlank()
            val finalFile = if (encrypted) {
                onProgress(85, "encrypting", "aes-256-gcm")
                val enc = File(outDir, "path.zip.rvb2")
                engine.encryptFileAesGcmPublic(zipFile, enc, passphrase)
                zipFile.delete()
                enc
            } else zipFile

            val sha = engine.sha256Public(finalFile)
            val created = engine.nowIso()
            val manifest = JSONObject().apply {
                put("format_version", 2)
                put("source_path", "SAF/$folderName ($treeDocId)")
                put("saf_tree_uri", treeUri.toString())
                put("created_at", created)
                put("archive_file", finalFile.name)
                put("sha256", sha)
                put("size_bytes", finalFile.length())
                put("encrypted", encrypted)
                put("compression", "zip-deflate")
            }
            File(outDir, "manifest.json").writeText(manifest.toString(2))
            onProgress(100, "verified", folderName)
            engine.appendAudit("path-backup", folderName, "ok", "Archived ${entries.size} SAF file(s) (${LocalNativeEngine.formatBytes(finalFile.length())})", "ERR_NONE")

            PathBackupRecord(
                ref = outDir.absolutePath,
                sourcePath = "SAF/$folderName",
                createdAt = created,
                sizeBytes = finalFile.length(),
                encrypted = encrypted,
                compression = "zip"
            )
        }
    }

    suspend fun restoreSafFolderTree(
        ref: String,
        targetTreeUri: Uri?,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) error("ERR_BAD_REF: Manifest missing")
            val m = JSONObject(mf.readText())
            val uriStr = targetTreeUri?.toString() ?: m.optString("saf_tree_uri", "")
            if (uriStr.isBlank()) error("ERR_NO_URI: No target folder URI")
            val treeUri = Uri.parse(uriStr)

            val archiveFile = File(dir, m.optString("archive_file", "path.zip"))
            val encrypted = m.optBoolean("encrypted", false)
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(20, "verifying", archiveFile.name)
            val expectedSha = m.optString("sha256", "")
            if (expectedSha.isNotBlank() && engine.sha256Public(archiveFile) != expectedSha) {
                error("ERR_VERIFY: SHA-256 mismatch")
            }

            val tempZip = if (encrypted) {
                if (passphrase.isBlank()) error("ERR_PASSPHRASE_REQUIRED: Passphrase required")
                File(context.cacheDir, "saf_dec_${System.currentTimeMillis()}.zip").also {
                    engine.decryptFileAesGcmPublic(archiveFile, it, passphrase)
                }
            } else archiveFile

            val resolver = context.contentResolver
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            var restored = 0
            try {
                onProgress(50, "restoring", m.optString("source_path"))
                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && !entry.name.contains("..") && !entry.name.startsWith("/")) {
                            val parts = entry.name.split('/').filter { it.isNotBlank() }
                            if (parts.isNotEmpty()) {
                                val fileName = parts.last()
                                var parentDocId = rootDocId
                                for (dirName in parts.dropLast(1)) {
                                    parentDocId = findOrCreateSafChildDir(treeUri, parentDocId, dirName) ?: parentDocId
                                }
                                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                                val existingFileUri = findSafChildUri(treeUri, parentDocId, fileName)
                                val targetFileUri = existingFileUri ?: DocumentsContract.createDocument(
                                    resolver,
                                    parentUri,
                                    "application/octet-stream",
                                    fileName
                                )
                                if (targetFileUri != null) {
                                    resolver.openOutputStream(targetFileUri, "wt")?.use { zis.copyTo(it) }
                                    restored++
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                onProgress(100, "restored", "$restored files")
                engine.appendAudit("path-restore", m.optString("source_path"), "ok", "Restored $restored SAF file(s)", "ERR_NONE")
                "Restored $restored file(s) back to selected folder"
            } finally {
                if (encrypted) tempZip.delete()
            }
        }
    }

    private fun queryDisplayName(treeUri: Uri, docUri: Uri): String? = runCatching {
        context.contentResolver.query(
            docUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun collectSafFiles(
        treeUri: Uri,
        docId: String,
        relPrefix: String,
        includeHidden: Boolean,
        skipCache: Boolean,
        out: MutableList<Triple<String, Uri, Long>>
    ) {
        val cacheNames = setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val childId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                val lastMod = runCatching { c.getLong(3) }.getOrDefault(0L)
                if (!includeHidden && name.startsWith(".")) continue
                if (skipCache && name.lowercase(Locale.US) in cacheNames) continue
                val rel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    collectSafFiles(treeUri, childId, rel, includeHidden, skipCache, out)
                } else {
                    if (skipCache && name.endsWith(".tmp", ignoreCase = true)) continue
                    out.add(Triple(rel, DocumentsContract.buildDocumentUriUsingTree(treeUri, childId), lastMod))
                }
            }
        }
    }

    private fun findSafChildUri(treeUri: Uri, parentDocId: String, displayName: String): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == displayName) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                }
            }
        }
        return null
    }

    private fun findOrCreateSafChildDir(treeUri: Uri, parentDocId: String, dirName: String): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == dirName && c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    return c.getString(0)
                }
            }
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val createdUri = runCatching {
            DocumentsContract.createDocument(context.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName)
        }.getOrNull() ?: return null
        return DocumentsContract.getDocumentId(createdUri)
    }
}
