package com.revbackup.core.phonedata

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import com.revbackup.core.model.CallLogPreviewItem
import com.revbackup.core.model.MessagePreviewItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ExportSmsResult(val json: JSONArray, val xml: String, val count: Int)

/**
 * SMS, MMS metadata, Swift-compatible conversation bundles (`messages_backup/conversations`),
 * and Call Log capture, deduplicated restore with retry cap, and preview loaders.
 */
class RevMessagingCallLogStore(private val context: Context) {
    private fun hasPerm(perm: String): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(context, perm) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun buildContactNameLookup(): Map<String, String> {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) return emptyMap()
        val map = HashMap<String, String>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val raw = c.getString(0).orEmpty()
                    val name = c.getString(1).orEmpty().trim()
                    if (name.isBlank()) continue
                    val norm = normalizePhone(raw)
                    if (norm.isNotBlank()) {
                        map[norm] = name
                        if (norm.length >= 10) map[norm.takeLast(10)] = name
                    }
                }
            }
        }
        return map
    }

    private fun lookupContactName(lookup: Map<String, String>, address: String): String {
        if (lookup.isEmpty()) return ""
        val norm = normalizePhone(address)
        if (norm.isBlank()) return ""
        return lookup[norm] ?: if (norm.length >= 10) lookup[norm.takeLast(10)].orEmpty() else ""
    }

    private fun threadGroupKey(address: String): String {
        val trimmed = address.trim()
        val digits = trimmed.filter { it.isDigit() }
        return when {
            digits.length >= 10 && trimmed.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' } ->
                digits.takeLast(10)
            trimmed.isNotBlank() -> trimmed.lowercase()
            else -> "unknown"
        }
    }

    /**
     * Loads ALL SMS conversations grouped by thread/sender with exact message counts,
     * contact display names, and newest message snippet — matching Swift Backup.
     * Pass [limit] <= 0 to load all conversations without truncation.
     */
    suspend fun loadMessagePreviews(limit: Int = 0): List<MessagePreviewItem> = withContext(Dispatchers.IO) {
        if (!hasPerm(Manifest.permission.READ_SMS)) return@withContext emptyList()
        val contacts = buildContactNameLookup()
        data class Acc(
            val address: String,
            val displayName: String,
            val body: String,
            val dateMs: Long,
            val isSent: Boolean,
            var count: Int
        )
        val byKey = LinkedHashMap<String, Acc>()
        runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val addr = c.getString(0).orEmpty().ifBlank { "Unknown" }
                    val body = c.getString(1).orEmpty()
                    val date = c.getLong(2)
                    val type = c.getInt(3)
                    val key = threadGroupKey(addr)
                    val existing = byKey[key]
                    if (existing == null) {
                        val name = lookupContactName(contacts, addr)
                        byKey[key] = Acc(
                            address = addr,
                            displayName = name,
                            body = body,
                            dateMs = date,
                            isSent = type == Telephony.Sms.MESSAGE_TYPE_SENT || type == Telephony.Sms.MESSAGE_TYPE_OUTBOX,
                            count = 1
                        )
                    } else {
                        existing.count++
                    }
                }
            }
        }
        val all = byKey.values.map {
            MessagePreviewItem(
                address = it.address,
                body = it.body,
                dateMs = it.dateMs,
                isSent = it.isSent,
                displayName = it.displayName,
                messageCount = it.count
            )
        }.sortedByDescending { it.dateMs }
        if (limit > 0) all.take(limit) else all
    }

    fun groupSmsJsonToPreviews(arr: JSONArray): List<MessagePreviewItem> {
        val contacts = buildContactNameLookup()
        data class Acc(
            val address: String,
            val displayName: String,
            var body: String,
            var dateMs: Long,
            var isSent: Boolean,
            var count: Int
        )
        val byKey = LinkedHashMap<String, Acc>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val addr = o.optString("address").ifBlank { "Unknown" }
            val body = o.optString("body")
            val date = o.optLong("date", 0L)
            val type = o.optInt("type", Telephony.Sms.MESSAGE_TYPE_INBOX)
            val isSent = type == Telephony.Sms.MESSAGE_TYPE_SENT || type == Telephony.Sms.MESSAGE_TYPE_OUTBOX
            val key = threadGroupKey(addr)
            val existing = byKey[key]
            if (existing == null) {
                byKey[key] = Acc(
                    address = addr,
                    displayName = lookupContactName(contacts, addr),
                    body = body,
                    dateMs = date,
                    isSent = isSent,
                    count = 1
                )
            } else {
                existing.count++
                if (date > existing.dateMs) {
                    existing.dateMs = date
                    existing.body = body
                    existing.isSent = isSent
                }
            }
        }
        return byKey.values.map {
            MessagePreviewItem(
                address = it.address,
                body = it.body,
                dateMs = it.dateMs,
                isSent = it.isSent,
                displayName = it.displayName,
                messageCount = it.count
            )
        }.sortedByDescending { it.dateMs }
    }

    fun parseCallLogsJsonToPreviews(arr: JSONArray): List<CallLogPreviewItem> {
        val list = ArrayList<CallLogPreviewItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(
                CallLogPreviewItem(
                    number = o.optString("number").ifBlank { "Private number" },
                    cachedName = o.optString("cached_name"),
                    type = o.optInt("type", CallLog.Calls.INCOMING_TYPE),
                    durationSec = o.optLong("duration", 0L),
                    dateMs = o.optLong("date", 0L)
                )
            )
        }
        return list.sortedByDescending { it.dateMs }
    }

    @SuppressLint("MissingPermission")
    suspend fun loadCallLogPreviews(limit: Int = 0): List<CallLogPreviewItem> = withContext(Dispatchers.IO) {
        if (!hasPerm(Manifest.permission.READ_CALL_LOG)) return@withContext emptyList()
        val cap = if (limit > 0) limit else 5000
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
                while (c.moveToNext() && list.size < cap) {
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

    fun exportSmsMessages(maxCount: Int = 0): ExportSmsResult {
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
                Telephony.Sms.STATUS,
                Telephony.Sms.THREAD_ID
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
                val threadId = c.getLong(9)
                arr.put(JSONObject().apply {
                    put("address", address)
                    put("date", date)
                    put("date_sent", dateSent)
                    put("type", type)
                    put("body", body)
                    put("read", read)
                    put("seen", seen)
                    put("thread_id", threadId)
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

    /**
     * Writes Swift-compatible `messages_backup/conversations/<thread>.json` and `messages_backup/mms_data/index.json`
     * from exported SMS + MMS arrays.
     */
    fun writeConversationBundles(stagingDir: File, smsArr: JSONArray, mmsArr: JSONArray) {
        val convRoot = File(stagingDir, "messages_backup/conversations").apply { mkdirs() }
        val mmsRoot = File(stagingDir, "messages_backup/mms_data").apply { mkdirs() }

        val byThread = linkedMapOf<String, MutableList<JSONObject>>()
        for (i in 0 until smsArr.length()) {
            val o = smsArr.optJSONObject(i) ?: continue
            val tid = o.optLong("thread_id", 0L).let {
                if (it > 0L) it.toString() else normalizePhone(o.optString("address")).ifBlank { "unknown" }
            }
            byThread.getOrPut(tid) { mutableListOf() }.add(o)
        }
        byThread.forEach { (tid, items) ->
            val sorted = items.sortedByDescending { it.optLong("date", 0L) }
            val newest = sorted.firstOrNull() ?: return@forEach
            val convObj = JSONObject().apply {
                put("id", tid)
                put("threadId", tid.toLongOrNull() ?: 0L)
                put("address", newest.optString("address"))
                put("displayName", newest.optString("address"))
                put("photoUri", "")
                put("snippet", newest.optString("body").take(120))
                put("messageCounts", sorted.size)
                put("lastSmsDate", newest.optLong("date", 0L))
                put("smsItemList", JSONArray(sorted))
                put("mmsItemList", JSONArray())
            }
            val safeFile = tid.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            File(convRoot, "$safeFile.json").writeText(convObj.toString(2))
        }
        if (mmsArr.length() > 0) {
            File(mmsRoot, "mms_metadata.json").writeText(mmsArr.toString(2))
        }
    }

    fun readMessagesFromConversationBundles(stagingDir: File): JSONArray {
        val convRoot = File(stagingDir, "messages_backup/conversations")
        if (!convRoot.exists() || !convRoot.isDirectory) return JSONArray()
        val combined = JSONArray()
        convRoot.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { f ->
            runCatching {
                val obj = JSONObject(f.readText())
                val list = obj.optJSONArray("smsItemList") ?: return@forEach
                for (i in 0 until list.length()) {
                    list.optJSONObject(i)?.let { combined.put(it) }
                }
            }
        }
        return combined
    }

    fun exportMmsMetadata(maxCount: Int = 0): Pair<JSONArray, Int> {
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

    @SuppressLint("MissingPermission")
    fun exportCallLogs(
        maxCount: Int = 0,
        includeBlocked: Boolean = true
    ): Pair<JSONArray, Int> {
        val resolver = context.contentResolver
        val arr = JSONArray()
        val uris = listOf(CallLog.Calls.CONTENT_URI)
        for (uri in uris) {
            val queried = runCatching {
                resolver.query(
                    uri,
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
                )
            }.getOrNull() ?: runCatching {
                resolver.query(
                    uri,
                    arrayOf(
                        CallLog.Calls.NUMBER,
                        CallLog.Calls.CACHED_NAME,
                        CallLog.Calls.TYPE,
                        CallLog.Calls.DATE,
                        CallLog.Calls.DURATION
                    ),
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC"
                )
            }.getOrNull()

            if (queried != null) {
                queried.use { c ->
                    val isoIdx = c.getColumnIndex(CallLog.Calls.COUNTRY_ISO)
                    val newIdx = c.getColumnIndex(CallLog.Calls.NEW)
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
                        val country = if (isoIdx >= 0) c.getString(isoIdx).orEmpty() else ""
                        val isNew = if (newIdx >= 0) c.getInt(newIdx) else 0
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
                break
            }
        }
        return arr to arr.length()
    }

    @SuppressLint("MissingPermission")
    fun importCallLogs(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        val existing = HashSet<String>()
        if (hasPerm(Manifest.permission.READ_CALL_LOG)) {
            runCatching {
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
        }
        var added = 0
        var skipped = 0
        var consecutiveErrors = 0
        var lastError: String? = null
        val maxRetries = 12
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawNumber = o.optString("number").trim()
            val number = if (rawNumber.isBlank() || rawNumber.equals("Private number", ignoreCase = true)) "-1" else rawNumber
            val date = o.optLong("date", 0L)
            val type = o.optInt("type", CallLog.Calls.INCOMING_TYPE)
            if (date <= 0L) continue
            val key = "${normalizePhone(number)}|$date|$type"
            if (existing.contains(key)) {
                skipped++
                continue
            }
            val duration = o.optLong("duration", 0L).coerceAtLeast(0L)
            val cv = ContentValues().apply {
                put(CallLog.Calls.NUMBER, number)
                val cachedName = o.optString("cached_name")
                if (cachedName.isNotBlank()) put(CallLog.Calls.CACHED_NAME, cachedName)
                put(CallLog.Calls.TYPE, type)
                put(CallLog.Calls.DATE, date)
                put(CallLog.Calls.DURATION, duration)
                val iso = o.optString("country_iso")
                if (iso.isNotBlank()) put(CallLog.Calls.COUNTRY_ISO, iso)
                put(CallLog.Calls.NEW, o.optInt("new", 0))
            }
            val firstTry = runCatching { resolver.insert(CallLog.Calls.CONTENT_URI, cv) }
            val inserted = firstTry.getOrNull() ?: run {
                lastError = firstTry.exceptionOrNull()?.message
                // Retry with minimal universal columns (fixes OxygenOS / ColorOS / OneUI strict column checks)
                val minimalCv = ContentValues().apply {
                    put(CallLog.Calls.NUMBER, number)
                    put(CallLog.Calls.TYPE, type)
                    put(CallLog.Calls.DATE, date)
                    put(CallLog.Calls.DURATION, duration)
                }
                val retry = runCatching { resolver.insert(CallLog.Calls.CONTENT_URI, minimalCv) }
                if (retry.isFailure) lastError = retry.exceptionOrNull()?.message ?: lastError
                retry.getOrNull()
            }
            if (inserted != null) {
                added++
                existing.add(key)
                consecutiveErrors = 0
            } else {
                consecutiveErrors++
                if (consecutiveErrors >= maxRetries) {
                    break
                }
            }
        }
        if (added == 0 && skipped == 0 && arr.length() > 0) {
            error("ERR_CALL_LOG_WRITE: Android blocked writing call logs${lastError?.let { " ($it)" } ?: ""}. Check Call Logs permission.")
        }
        return added to skipped
    }

    fun importSmsMessages(arr: JSONArray): Pair<Int, Int> {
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

    private fun normalizePhone(num: String): String =
        num.filter { it.isDigit() || it == '+' }.trim()
}
