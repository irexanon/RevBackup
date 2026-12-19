package com.revbackup.core.phonedata

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.Telephony
import com.revbackup.core.model.CallLogPreviewItem
import com.revbackup.core.model.MessagePreviewItem
import com.revbackup.core.privilege.SecurityValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

data class ExportSmsResult(val json: JSONArray, val xml: String, val count: Int)

/**
 * SMS, MMS metadata, Swift-compatible conversation bundles (`messages_backup/conversations`),
 * and Call Log capture, deduplicated restore with retry cap, and preview loaders.
 */
class RevMessagingCallLogStore(private val context: Context) {
    private fun hasPerm(perm: String): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(context, perm) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * One item per CONVERSATION (latest message + message count), newest first.
     * Reads every SMS once and groups by thread, so the list covers the whole phone,
     * not just the last few messages. `limit` caps the number of conversations.
     */
    suspend fun loadMessagePreviews(limit: Int = 50): List<MessagePreviewItem> = withContext(Dispatchers.IO) {
        if (!hasPerm(Manifest.permission.READ_SMS)) return@withContext emptyList()
        class Acc(var address: String, var body: String, var date: Long, var sent: Boolean, var count: Int)
        val threads = LinkedHashMap<String, Acc>()
        runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.THREAD_ID),
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val addr = c.getString(0).orEmpty().ifBlank { "Unknown" }
                    val threadId = c.getLong(4)
                    val key = if (threadId > 0) "t$threadId" else "a$addr"
                    val acc = threads[key]
                    if (acc != null) {
                        acc.count++
                    } else {
                        if (threads.size >= limit) continue
                        val type = c.getInt(3)
                        threads[key] = Acc(
                            address = addr,
                            body = c.getString(1).orEmpty(),
                            date = c.getLong(2),
                            sent = type == Telephony.Sms.MESSAGE_TYPE_SENT || type == Telephony.Sms.MESSAGE_TYPE_OUTBOX,
                            count = 1
                        )
                    }
                }
            }
        }
        threads.values.map { MessagePreviewItem(it.address, it.body, it.date, it.sent, it.count) }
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

    fun exportSmsMessages(maxCount: Int = 0): ExportSmsResult {
        val resolver = context.contentResolver
        val arr = JSONArray()
        val xml = StringBuilder()
        xml.appendLine("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>")
        val rowsXml = StringBuilder()
        val baseCols = arrayOf(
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
        )
        val cursor = runCatching {
            resolver.query(
                Telephony.Sms.CONTENT_URI,
                baseCols + Telephony.Sms.SUBSCRIPTION_ID,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )
        }.getOrNull() ?: resolver.query(
            Telephony.Sms.CONTENT_URI,
            baseCols,
            null,
            null,
            "${Telephony.Sms.DATE} DESC"
        )
        cursor?.use { c ->
            val subIdx = c.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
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
                val subId = if (subIdx >= 0 && !c.isNull(subIdx)) c.getInt(subIdx) else -1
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
                    if (subId >= 0) put("sub_id", subId)
                })
                rowsXml.append("  <sms address=\"").append(xmlEsc(address))
                    .append("\" date=\"").append(date)
                    .append("\" date_sent=\"").append(dateSent)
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
     * Writes Swift-compatible `messages_backup/conversations/<thread>.json` and `messages_backup/mms_data/mms_metadata.json`
     * from exported SMS + MMS arrays, including MMS-only conversations.
     */
    fun writeConversationBundles(stagingDir: File, smsArr: JSONArray, mmsArr: JSONArray) {
        val convRoot = File(stagingDir, "messages_backup/conversations").apply { mkdirs() }
        val mmsRoot = File(stagingDir, "messages_backup/mms_data").apply { mkdirs() }

        val smsByThread = linkedMapOf<String, MutableList<JSONObject>>()
        val mmsByThread = linkedMapOf<String, MutableList<JSONObject>>()
        val allThreadIds = linkedSetOf<String>()

        for (i in 0 until smsArr.length()) {
            val o = smsArr.optJSONObject(i) ?: continue
            val tid = o.optLong("thread_id", 0L).let {
                if (it > 0L) it.toString() else normalizePhone(o.optString("address")).ifBlank { "unknown" }
            }
            allThreadIds.add(tid)
            smsByThread.getOrPut(tid) { mutableListOf() }.add(o)
        }
        for (i in 0 until mmsArr.length()) {
            val o = mmsArr.optJSONObject(i) ?: continue
            val fallbackAddr = o.optJSONArray("addresses")?.optJSONObject(0)?.optString("address").orEmpty()
            val tid = o.optLong("thread_id", 0L).let {
                if (it > 0L) it.toString() else normalizePhone(fallbackAddr).ifBlank { "unknown" }
            }
            allThreadIds.add(tid)
            mmsByThread.getOrPut(tid) { mutableListOf() }.add(o)
        }

        for (tid in allThreadIds) {
            val sortedSms = smsByThread[tid].orEmpty().sortedByDescending { it.optLong("date", 0L) }
            val sortedMms = mmsByThread[tid].orEmpty().sortedByDescending { it.optLong("date", 0L) }
            if (sortedSms.isEmpty() && sortedMms.isEmpty()) continue
            val newestSms = sortedSms.firstOrNull()
            val newestMms = sortedMms.firstOrNull()
            val primaryAddr = newestSms?.optString("address")?.takeIf { it.isNotBlank() }
                ?: newestMms?.optJSONArray("addresses")?.optJSONObject(0)?.optString("address").orEmpty()
            val snippet = newestSms?.optString("body")?.takeIf { it.isNotBlank() }?.take(120)
                ?: newestMms?.optString("subject")?.takeIf { it.isNotBlank() }?.take(120)
                ?: "[MMS]"
            val lastDate = maxOf(
                newestSms?.optLong("date", 0L) ?: 0L,
                newestMms?.optLong("date", 0L) ?: 0L
            )
            val convObj = JSONObject().apply {
                put("id", tid)
                put("threadId", tid.toLongOrNull() ?: 0L)
                put("address", primaryAddr)
                put("displayName", primaryAddr)
                put("photoUri", "")
                put("snippet", snippet)
                put("messageCounts", sortedSms.size + sortedMms.size)
                put("lastSmsDate", lastDate)
                put("smsItemList", JSONArray(sortedSms))
                put("mmsItemList", JSONArray(sortedMms))
            }
            val safeFile = tid.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "unknown" }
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

    fun readMmsFromConversationBundles(stagingDir: File): JSONArray {
        val convRoot = File(stagingDir, "messages_backup/conversations")
        if (!convRoot.exists() || !convRoot.isDirectory) return JSONArray()
        val combined = JSONArray()
        convRoot.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { f ->
            runCatching {
                val obj = JSONObject(f.readText())
                val list = obj.optJSONArray("mmsItemList") ?: return@forEach
                for (i in 0 until list.length()) {
                    list.optJSONObject(i)?.let { combined.put(it) }
                }
            }
        }
        return combined
    }

    fun exportMmsMetadata(maxCount: Int = 0, stagingDir: File? = null): Pair<JSONArray, Int> {
        val resolver = context.contentResolver
        val arr = JSONArray()
        val mmsBinRoot = stagingDir?.let { File(it, "messages_backup/mms_data").apply { mkdirs() } }
        runCatching {
            val baseCols = arrayOf(
                Telephony.Mms._ID,
                Telephony.Mms.DATE,
                Telephony.Mms.SUBJECT,
                Telephony.Mms.MESSAGE_BOX,
                Telephony.Mms.READ,
                Telephony.Mms.SEEN,
                Telephony.Mms.THREAD_ID
            )
            val extCols = baseCols + arrayOf(Telephony.Mms.DATE_SENT, Telephony.Mms.MESSAGE_TYPE)
            val cursor = runCatching {
                resolver.query(Telephony.Mms.CONTENT_URI, extCols, null, null, "${Telephony.Mms.DATE} DESC")
            }.getOrNull() ?: resolver.query(
                Telephony.Mms.CONTENT_URI,
                baseCols,
                null,
                null,
                "${Telephony.Mms.DATE} DESC"
            )
            cursor?.use { c ->
                val dateSentIdx = c.getColumnIndex(Telephony.Mms.DATE_SENT)
                val mTypeIdx = c.getColumnIndex(Telephony.Mms.MESSAGE_TYPE)
                while (c.moveToNext()) {
                    if (maxCount > 0 && arr.length() >= maxCount) break
                    val mmsId = c.getLong(0)
                    val rawDate = c.getLong(1)
                    val dateMs = if (rawDate in 1L..99_999_999_999L) rawDate * 1000L else rawDate
                    val dateSec = dateMs / 1000L
                    val subject = c.getString(2).orEmpty()
                    val box = c.getInt(3)
                    val read = c.getInt(4)
                    val seen = c.getInt(5)
                    val threadId = c.getLong(6)
                    val rawDateSent = if (dateSentIdx >= 0 && !c.isNull(dateSentIdx)) c.getLong(dateSentIdx) else 0L
                    val dateSentSec = if (rawDateSent > 99_999_999_999L) rawDateSent / 1000L else rawDateSent
                    val defaultMType = if (box == Telephony.Mms.MESSAGE_BOX_SENT) 128 else 132
                    val mType = if (mTypeIdx >= 0 && !c.isNull(mTypeIdx)) c.getInt(mTypeIdx).takeIf { it > 0 } ?: defaultMType else defaultMType

                    val addrs = JSONArray()
                    runCatching {
                        resolver.query(
                            Uri.parse("content://mms/$mmsId/addr"),
                            arrayOf("address", "type", "charset"),
                            null, null, null
                        )?.use { ac ->
                            while (ac.moveToNext()) {
                                val addr = ac.getString(0).orEmpty()
                                if (addr.isNotBlank() && !addr.equals("insert-address-token", ignoreCase = true)) {
                                    addrs.put(
                                        JSONObject()
                                            .put("address", addr)
                                            .put("type", ac.getInt(1))
                                            .put("charset", ac.getInt(2))
                                    )
                                }
                            }
                        }
                    }

                    val parts = JSONArray()
                    runCatching {
                        resolver.query(
                            Uri.parse("content://mms/$mmsId/part"),
                            arrayOf("_id", "ct", "name", "cl", "text", "_data"),
                            null, null, null
                        )?.use { pc ->
                            while (pc.moveToNext()) {
                                val partId = pc.getLong(0)
                                val ct = pc.getString(1).orEmpty()
                                if (ct.equals("application/smil", ignoreCase = true)) continue
                                val name = pc.getString(2).orEmpty()
                                val cl = pc.getString(3).orEmpty()
                                val text = pc.getString(4).orEmpty()
                                val dataCol = pc.getString(5).orEmpty()
                                val partObj = JSONObject()
                                    .put("ct", ct)
                                    .put("name", name)
                                    .put("cl", cl)
                                if (text.isNotEmpty()) {
                                    partObj.put("text", text)
                                }
                                if (dataCol.isNotBlank() && mmsBinRoot != null) {
                                    val relPath = "messages_backup/mms_data/part_${mmsId}_${partId}.bin"
                                    val outBin = File(stagingDir, relPath)
                                    val copied = runCatching {
                                        resolver.openInputStream(Uri.parse("content://mms/part/$partId"))?.use { ins ->
                                            FileOutputStream(outBin).use { outs -> ins.copyTo(outs, 64 * 1024) }
                                            true
                                        } ?: false
                                    }.getOrDefault(false)
                                    if (copied && outBin.exists() && outBin.length() > 0L) {
                                        partObj.put("file", relPath)
                                    } else {
                                        outBin.delete()
                                    }
                                }
                                parts.put(partObj)
                            }
                        }
                    }

                    arr.put(JSONObject().apply {
                        put("id", mmsId)
                        put("date", dateMs)
                        put("date_sec", dateSec)
                        put("date_sent", dateSentSec)
                        put("m_type", mType)
                        put("subject", subject)
                        put("box", box)
                        put("read", read)
                        put("seen", seen)
                        put("thread_id", threadId)
                        put("addresses", addrs)
                        put("parts", parts)
                    })
                }
            }
        }
        return arr to arr.length()
    }

    /**
     * Restores MMS messages using Swift Backup v5.1.1's exact deduplication key
     * `(date, date_sent, m_type)` (`Lyo5$a.isMmsOnDevice`) and cleans up any partial MMS row
     * (`Lcm;.deletePartialMms`) if address or binary-part writing fails.
     */
    fun importMmsMessages(arr: JSONArray, stageDir: File): Pair<Int, Int> {
        if (arr.length() == 0) return 0 to 0
        val resolver = context.contentResolver
        val existing = HashSet<String>()
        if (hasPerm(Manifest.permission.READ_SMS)) {
            runCatching {
                val cols = arrayOf(Telephony.Mms.DATE, Telephony.Mms.DATE_SENT, Telephony.Mms.MESSAGE_TYPE, Telephony.Mms.MESSAGE_BOX)
                val cur = runCatching {
                    resolver.query(Telephony.Mms.CONTENT_URI, cols, null, null, null)
                }.getOrNull()
                cur?.use { c ->
                    while (c.moveToNext()) {
                        val rawDate = c.getLong(0)
                        val dateSec = if (rawDate > 99_999_999_999L) rawDate / 1000L else rawDate
                        val rawDateSent = if (!c.isNull(1)) c.getLong(1) else 0L
                        val dateSentSec = if (rawDateSent > 99_999_999_999L) rawDateSent / 1000L else rawDateSent
                        val box = if (!c.isNull(3)) c.getInt(3) else Telephony.Mms.MESSAGE_BOX_INBOX
                        val mType = if (!c.isNull(2)) c.getInt(2).takeIf { it > 0 } ?: (if (box == Telephony.Mms.MESSAGE_BOX_SENT) 128 else 132)
                        else (if (box == Telephony.Mms.MESSAGE_BOX_SENT) 128 else 132)
                        existing.add("$dateSec|$dateSentSec|$mType")
                    }
                }
            }
        }
        var added = 0
        var skipped = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawMs = o.optLong("date", 0L)
            val dateSec = o.optLong("date_sec", 0L).takeIf { it > 0L }
                ?: if (rawMs > 99_999_999_999L) rawMs / 1000L else rawMs
            if (dateSec <= 0L) continue
            val box = o.optInt("box", Telephony.Mms.MESSAGE_BOX_INBOX)
            val rawDateSent = o.optLong("date_sent", 0L)
            val dateSentSec = if (rawDateSent > 99_999_999_999L) rawDateSent / 1000L else rawDateSent
            val defaultMType = if (box == Telephony.Mms.MESSAGE_BOX_SENT) 128 else 132
            val mType = o.optInt("m_type", defaultMType).takeIf { it > 0 } ?: defaultMType
            val subject = o.optString("subject")
            val key = "$dateSec|$dateSentSec|$mType"
            if (existing.contains(key)) {
                skipped++
                continue
            }
            val addrs = o.optJSONArray("addresses") ?: JSONArray()
            val parts = o.optJSONArray("parts") ?: JSONArray()
            if (addrs.length() == 0 && parts.length() == 0 && subject.isBlank()) {
                skipped++
                continue
            }
            val participantAddrs = linkedSetOf<String>()
            for (a in 0 until addrs.length()) {
                val ao = addrs.optJSONObject(a) ?: continue
                val addrStr = ao.optString("address").trim()
                val addrType = ao.optInt("type", 0)
                if (addrStr.isNotBlank() && !addrStr.equals("insert-address-token", ignoreCase = true)) {
                    if (addrs.length() == 1 || (box == Telephony.Mms.MESSAGE_BOX_SENT && addrType != 137) || (box != Telephony.Mms.MESSAGE_BOX_SENT && addrType != 151) || participantAddrs.isEmpty()) {
                        participantAddrs.add(addrStr)
                    }
                }
            }
            if (participantAddrs.isEmpty()) {
                for (a in 0 until addrs.length()) {
                    val addrStr = addrs.optJSONObject(a)?.optString("address")?.trim().orEmpty()
                    if (addrStr.isNotBlank() && !addrStr.equals("insert-address-token", ignoreCase = true)) {
                        participantAddrs.add(addrStr)
                    }
                }
            }
            val resolvedThreadId = if (participantAddrs.isNotEmpty()) {
                runCatching { Telephony.Threads.getOrCreateThreadId(context, participantAddrs) }.getOrDefault(0L)
            } else 0L

            val cv = ContentValues().apply {
                put(Telephony.Mms.DATE, dateSec)
                put(Telephony.Mms.DATE_SENT, dateSentSec)
                put(Telephony.Mms.MESSAGE_BOX, box)
                put(Telephony.Mms.READ, o.optInt("read", 1))
                put(Telephony.Mms.SEEN, o.optInt("seen", 1))
                put(Telephony.Mms.MESSAGE_TYPE, mType)
                put(Telephony.Mms.MMS_VERSION, 18)
                put(Telephony.Mms.CONTENT_TYPE, "application/vnd.wap.multipart.related")
                if (resolvedThreadId > 0L) put(Telephony.Mms.THREAD_ID, resolvedThreadId)
                if (subject.isNotBlank()) put(Telephony.Mms.SUBJECT, subject)
            }
            val insertedUri = runCatching { resolver.insert(Telephony.Mms.CONTENT_URI, cv) }.getOrNull() ?: continue
            val newId = insertedUri.lastPathSegment?.toLongOrNull()
            if (newId == null) {
                runCatching { resolver.delete(insertedUri, null, null) }
                continue
            }
            var partialFailed = false
            for (a in 0 until addrs.length()) {
                val ao = addrs.optJSONObject(a) ?: continue
                val address = ao.optString("address")
                if (address.isBlank()) continue
                val acv = ContentValues().apply {
                    put("msg_id", newId)
                    put("address", address)
                    put("type", ao.optInt("type", if (box == Telephony.Mms.MESSAGE_BOX_SENT) 151 else 137))
                    put("charset", ao.optInt("charset", 106))
                }
                if (runCatching { resolver.insert(Uri.parse("content://mms/$newId/addr"), acv) }.getOrNull() == null) {
                    partialFailed = true
                    break
                }
            }
            if (!partialFailed) {
                for (p in 0 until parts.length()) {
                    val po = parts.optJSONObject(p) ?: continue
                    val ct = po.optString("ct").ifBlank { "text/plain" }
                    val text = po.optString("text")
                    val relFile = po.optString("file")
                    val pcv = ContentValues().apply {
                        put("mid", newId)
                        put("seq", p)
                        put("ct", ct)
                        val name = po.optString("name")
                        if (name.isNotBlank()) put("name", name)
                        val cl = po.optString("cl")
                        if (cl.isNotBlank()) put("cl", cl)
                        if (text.isNotEmpty()) {
                            put("chset", 106)
                            put("text", text)
                        }
                    }
                    val partUri = runCatching { resolver.insert(Uri.parse("content://mms/$newId/part"), pcv) }.getOrNull()
                    if (partUri == null) {
                        partialFailed = true
                        break
                    }
                    if (relFile.isNotBlank()) {
                        val wrotePart = runCatching {
                            val safeRel = SecurityValidators.sanitizeArchiveEntry(relFile)
                                ?: error("Invalid MMS part path")
                            val binFile = SecurityValidators.requirePathUnderTarget(stageDir, safeRel)
                            if (!binFile.exists() || !binFile.isFile) error("Missing MMS attachment binary")
                            resolver.openOutputStream(partUri)?.use { outs ->
                                FileInputStream(binFile).use { ins -> ins.copyTo(outs, 64 * 1024) }
                                true
                            } ?: false
                        }.getOrDefault(false)
                        if (!wrotePart) {
                            partialFailed = true
                            break
                        }
                    }
                }
            }
            if (partialFailed) {
                runCatching { resolver.delete(insertedUri, null, null) }
            } else {
                existing.add(key)
                added++
            }
        }
        return added to skipped
    }

    private fun xmlEsc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
        .replace("\n", "&#10;")

    private fun callLogQueryUris(): List<Uri> = buildList {
        if (Build.VERSION.SDK_INT >= 37) {
            add(CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter("include_voip_calls", "true").build())
        }
        add(CallLog.Calls.CONTENT_URI)
        add(Uri.parse("content://call_log/calls"))
    }.distinct()

    private fun callLogInsertUris(): List<Uri> = buildList {
        if (Build.VERSION.SDK_INT >= 37) {
            add(CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter("include_voip_calls", "true").build())
        }
        add(CallLog.Calls.CONTENT_URI)
        add(Uri.parse("content://call_log/calls"))
        add(Uri.parse("content://call_log_shadow/calls"))
    }.distinct()

    @SuppressLint("MissingPermission")
    fun exportCallLogs(
        maxCount: Int = 0,
        includeBlocked: Boolean = true
    ): Pair<JSONArray, Int> {
        val resolver = context.contentResolver
        val arr = JSONArray()
        val uris = callLogQueryUris()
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
                        CallLog.Calls.NEW,
                        CallLog.Calls.NUMBER_PRESENTATION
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
                    val presIdx = c.getColumnIndex(CallLog.Calls.NUMBER_PRESENTATION)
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
                        val country = if (isoIdx >= 0 && !c.isNull(isoIdx)) c.getString(isoIdx).orEmpty() else ""
                        val isNew = if (newIdx >= 0 && !c.isNull(newIdx)) c.getInt(newIdx) else 0
                        val presentation = if (presIdx >= 0 && !c.isNull(presIdx)) c.getInt(presIdx) else CallLog.Calls.PRESENTATION_ALLOWED
                        arr.put(JSONObject().apply {
                            put("number", number)
                            if (name.isNotBlank()) put("cached_name", name)
                            put("type", type)
                            put("date", date)
                            put("duration", duration)
                            if (country.isNotBlank()) put("country_iso", country)
                            put("new", isNew)
                            put("presentation", presentation)
                        })
                    }
                }
                break
            }
        }
        return arr to arr.length()
    }

    /**
     * Restores Call Logs matching Swift Backup v5.1.1 (`Ly31;` / `CallsTask`):
     * - Exact deduplication key `(date, number, type)` (including empty-number private/withheld calls)
     * - Fallback content URIs + per-item retry cap of 10 attempts without aborting remaining items.
     */
    @SuppressLint("MissingPermission")
    fun importCallLogs(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        val existing = HashSet<String>()
        if (hasPerm(Manifest.permission.READ_CALL_LOG)) {
            for (qUri in callLogQueryUris()) {
                val ok = runCatching {
                    resolver.query(
                        qUri,
                        arrayOf(CallLog.Calls.DATE, CallLog.Calls.NUMBER, CallLog.Calls.TYPE),
                        null, null, null
                    )?.use { c ->
                        while (c.moveToNext()) {
                            val dt = c.getLong(0)
                            val num = c.getString(1).orEmpty()
                            val tp = c.getInt(2)
                            existing.add("$dt|$num|$tp")
                        }
                        true
                    } ?: false
                }.getOrDefault(false)
                if (ok) break
            }
        }
        val insertUris = callLogInsertUris()
        var added = 0
        var skipped = 0
        val maxRetriesPerItem = 10
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val number = o.optString("number")
            val date = o.optLong("date", 0L)
            val type = o.optInt("type", CallLog.Calls.INCOMING_TYPE)
            if (date <= 0L) continue
            val key = "$date|$number|$type"
            if (existing.contains(key)) {
                skipped++
                continue
            }
            val defaultPres = if (number.isBlank()) CallLog.Calls.PRESENTATION_RESTRICTED else CallLog.Calls.PRESENTATION_ALLOWED
            val presentation = o.optInt("presentation", defaultPres)
            val fullCv = ContentValues().apply {
                put(CallLog.Calls.NUMBER, number)
                put(CallLog.Calls.NUMBER_PRESENTATION, presentation)
                val cachedName = o.optString("cached_name")
                if (cachedName.isNotBlank()) put(CallLog.Calls.CACHED_NAME, cachedName)
                put(CallLog.Calls.TYPE, type)
                put(CallLog.Calls.DATE, date)
                put(CallLog.Calls.DURATION, o.optLong("duration", 0L))
                val iso = o.optString("country_iso")
                if (iso.isNotBlank()) put(CallLog.Calls.COUNTRY_ISO, iso)
                put(CallLog.Calls.NEW, o.optInt("new", 0))
            }
            val minimalCv = ContentValues().apply {
                put(CallLog.Calls.NUMBER, number)
                if (number.isBlank()) put(CallLog.Calls.NUMBER_PRESENTATION, presentation)
                put(CallLog.Calls.TYPE, type)
                put(CallLog.Calls.DATE, date)
                put(CallLog.Calls.DURATION, o.optLong("duration", 0L))
            }
            var inserted: Uri? = null
            var attempt = 0
            while (attempt < maxRetriesPerItem && inserted == null) {
                val targetUri = insertUris[attempt % insertUris.size]
                val values = if (attempt < insertUris.size) fullCv else minimalCv
                inserted = runCatching { resolver.insert(targetUri, values) }.getOrNull()
                attempt++
            }
            if (inserted != null) {
                added++
                existing.add(key)
            }
        }
        return added to skipped
    }

    /**
     * Restores SMS messages matching Swift Backup v5.1.1 (`Lht7$a.isSmsOnDevice`):
     * exact deduplication key `(date, date_sent, address, type)`.
     */
    fun importSmsMessages(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        val existing = HashSet<String>()
        if (hasPerm(Manifest.permission.READ_SMS)) {
            runCatching {
                val cols = arrayOf(Telephony.Sms.DATE, Telephony.Sms.DATE_SENT, Telephony.Sms.ADDRESS, Telephony.Sms.TYPE)
                val cur = runCatching {
                    resolver.query(Telephony.Sms.CONTENT_URI, cols, null, null, null)
                }.getOrNull() ?: resolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms.DATE, Telephony.Sms.ADDRESS, Telephony.Sms.TYPE),
                    null, null, null
                )
                cur?.use { c ->
                    val hasDateSent = c.columnCount >= 4
                    while (c.moveToNext()) {
                        val dt = c.getLong(0)
                        val dtSent = if (hasDateSent && !c.isNull(1)) c.getLong(1) else 0L
                        val addr = c.getString(if (hasDateSent) 2 else 1).orEmpty()
                        val tp = c.getInt(if (hasDateSent) 3 else 2)
                        existing.add("$dt|$dtSent|$addr|$tp")
                    }
                }
            }
        }
        var added = 0
        var skipped = 0
        val batch = ArrayList<ContentValues>(100)
        val threadCache = HashMap<String, Long>()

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
            val dateSent = o.optLong("date_sent", 0L)
            val type = o.optInt("type", Telephony.Sms.MESSAGE_TYPE_INBOX)
            if (date <= 0L || (address.isBlank() && body.isBlank())) continue
            val key = "$date|$dateSent|$address|$type"
            if (!existing.add(key)) {
                skipped++
                continue
            }
            val resolvedThreadId = if (address.isNotBlank()) {
                val normAddr = normalizePhone(address)
                threadCache.getOrPut(normAddr) {
                    runCatching { Telephony.Threads.getOrCreateThreadId(context, address) }.getOrDefault(0L)
                }
            } else 0L
            val cv = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                put(Telephony.Sms.DATE_SENT, dateSent)
                put(Telephony.Sms.TYPE, type)
                put(Telephony.Sms.READ, o.optInt("read", 1))
                put(Telephony.Sms.SEEN, o.optInt("seen", 1))
                if (o.has("status")) put(Telephony.Sms.STATUS, o.optInt("status", Telephony.Sms.STATUS_NONE))
                val subId = o.optInt("sub_id", -1)
                if (subId >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, subId)
                if (resolvedThreadId > 0L) put(Telephony.Sms.THREAD_ID, resolvedThreadId)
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
        RevContactsCalendarWallpaperStore.normalizePhoneKey(num)
}
