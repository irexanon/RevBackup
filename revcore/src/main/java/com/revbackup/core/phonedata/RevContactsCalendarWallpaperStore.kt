package com.revbackup.core.phonedata

import android.Manifest
import android.annotation.SuppressLint
import android.app.WallpaperManager
import java.util.Locale
import java.util.TimeZone
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import android.provider.ContactsContract
import com.revbackup.core.model.WifiNetworkEntry
import com.revbackup.core.privilege.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.StringReader

data class ExportContactsResult(val json: JSONArray, val vcf: String, val count: Int)

/**
 * Contacts, Calendar events, Wallpaper, and root Wi-Fi preview capture/restore store.
 */
class RevContactsCalendarWallpaperStore(private val context: Context) {
    private fun hasPerm(perm: String): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(context, perm) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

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
        var eap = ""
        var phase2 = ""
        var identity = ""
        var domainSuffix = ""
        var caCert = ""
        var inNet = false
        text.lines().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("network={") -> {
                    inNet = true; ssid = ""; psk = ""; keyMgmt = "WPA/WPA2"
                    eap = ""; phase2 = ""; identity = ""; domainSuffix = ""; caCert = ""
                }
                line == "}" && inNet -> {
                    inNet = false
                    if (ssid.isNotBlank()) {
                        val isEnt = eap.isNotBlank() || keyMgmt.contains("EAP", ignoreCase = true)
                        val sec = if (isEnt && eap.isNotBlank()) "Enterprise ($eap)" else keyMgmt
                        entries.add(
                            WifiNetworkEntry(
                                ssid = ssid,
                                security = sec,
                                preSharedKey = psk,
                                isEnterprise = isEnt,
                                eapMethod = eap,
                                phase2Method = phase2,
                                identity = identity,
                                domainSuffixMatch = domainSuffix,
                                caCertAlias = caCert
                            )
                        )
                    }
                }
                inNet && line.startsWith("ssid=") -> ssid = line.removePrefix("ssid=").trim('"')
                inNet && line.startsWith("psk=") -> psk = line.removePrefix("psk=").trim('"')
                inNet && line.startsWith("password=") -> if (psk.isBlank()) psk = line.removePrefix("password=").trim('"')
                inNet && line.startsWith("key_mgmt=") -> keyMgmt = line.removePrefix("key_mgmt=")
                inNet && line.startsWith("eap=") -> eap = line.removePrefix("eap=").trim('"')
                inNet && line.startsWith("phase2=") -> phase2 = line.removePrefix("phase2=").trim('"').removePrefix("auth=")
                inNet && line.startsWith("identity=") -> identity = line.removePrefix("identity=").trim('"')
                inNet && line.startsWith("domain_suffix_match=") -> domainSuffix = line.removePrefix("domain_suffix_match=").trim('"')
                inNet && line.startsWith("ca_cert=") -> caCert = line.removePrefix("ca_cert=").trim('"')
            }
        }
        entries.distinctBy { it.ssid }.sortedBy { it.ssid.lowercase(Locale.US) }
    }

    companion object {
        private fun eapMethodLabel(raw: String): String = when (raw.trim()) {
            "0" -> "PEAP"
            "1" -> "TLS"
            "2" -> "TTLS"
            "3" -> "PWD"
            "4" -> "SIM"
            "5" -> "AKA"
            "6" -> "AKA'"
            "7" -> "UNAUTH_TLS"
            else -> raw.trim()
        }

        private fun phase2MethodLabel(raw: String): String = when (raw.trim()) {
            "0", "NONE" -> ""
            "1" -> "PAP"
            "2" -> "MSCHAP"
            "3" -> "MSCHAPV2"
            "4" -> "GTC"
            "5" -> "SIM"
            "6" -> "AKA"
            "7" -> "AKA'"
            else -> raw.trim()
        }

        fun parseWifiConfigStoreXml(xmlText: String): List<WifiNetworkEntry> {
            val list = mutableListOf<WifiNetworkEntry>()
            runCatching {
                val parser = XmlPullParserFactory.newInstance().newPullParser()
                parser.setInput(xmlText.reader())
                var inWifiConfig = false
                var inEnterpriseConfig = false
                var currentAttr = ""
                var ssid = ""
                var psk = ""
                var hidden = false
                var security = "Open"
                var isEnterprise = false
                var eapMethod = ""
                var phase2Method = ""
                var identity = ""
                var domainSuffixMatch = ""
                var caCertAlias = ""

                fun resetFields() {
                    currentAttr = ""
                    ssid = ""; psk = ""; hidden = false; security = "Open"
                    isEnterprise = false; eapMethod = ""; phase2Method = ""
                    identity = ""; domainSuffixMatch = ""; caCertAlias = ""
                }

                fun flushEntry() {
                    if (ssid.isNotBlank()) {
                        val finalSec = if (isEnterprise) {
                            if (eapMethod.isNotBlank()) "Enterprise ($eapMethod)" else "WPA2/WPA3 Enterprise"
                        } else {
                            security
                        }
                        list.add(
                            WifiNetworkEntry(
                                ssid = ssid,
                                security = finalSec,
                                preSharedKey = psk,
                                hidden = hidden,
                                isEnterprise = isEnterprise,
                                eapMethod = eapMethod,
                                phase2Method = phase2Method,
                                identity = identity,
                                domainSuffixMatch = domainSuffixMatch,
                                caCertAlias = caCertAlias
                            )
                        )
                    }
                    resetFields()
                }

                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            when (parser.name) {
                                "Network" -> {
                                    flushEntry()
                                    inWifiConfig = false
                                    inEnterpriseConfig = false
                                }
                                "WifiConfiguration" -> {
                                    if (ssid.isNotBlank()) flushEntry()
                                    inWifiConfig = true
                                    inEnterpriseConfig = false
                                }
                                "WifiEnterpriseConfiguration" -> {
                                    inEnterpriseConfig = true
                                    isEnterprise = true
                                }
                                else -> if (inWifiConfig || inEnterpriseConfig) {
                                    currentAttr = parser.getAttributeValue(null, "name").orEmpty()
                                    val attrVal = parser.getAttributeValue(null, "value").orEmpty()
                                    when {
                                        parser.name == "boolean" && currentAttr == "HiddenSSID" -> {
                                            hidden = attrVal == "true"
                                        }
                                        inEnterpriseConfig && parser.name == "int" && currentAttr == "EapMethod" -> {
                                            val lbl = eapMethodLabel(attrVal)
                                            if (lbl.isNotBlank()) eapMethod = lbl
                                        }
                                        inEnterpriseConfig && parser.name == "int" && currentAttr == "Phase2Method" -> {
                                            val lbl = phase2MethodLabel(attrVal)
                                            if (lbl.isNotBlank()) phase2Method = lbl
                                        }
                                        parser.name == "string" && currentAttr == "KeyMgmt" && attrVal.contains("EAP", ignoreCase = true) -> {
                                            isEnterprise = true
                                        }
                                    }
                                }
                            }
                        }
                        XmlPullParser.TEXT -> {
                            if (inWifiConfig || inEnterpriseConfig) {
                                val txt = parser.text?.trim().orEmpty()
                                if (txt.isNotBlank()) {
                                    when (currentAttr) {
                                        "SSID" -> ssid = txt.trim('"')
                                        "PreSharedKey" -> {
                                            psk = txt.trim('"')
                                            if (!isEnterprise) security = "WPA2/WPA3 PSK"
                                        }
                                        "SAE" -> if (!isEnterprise) security = "WPA3 SAE"
                                        "AllowedKeyMgmt" -> {
                                            val lower = txt.lowercase(Locale.US)
                                            if (lower.contains("eap") || lower.contains("802")) {
                                                isEnterprise = true
                                            }
                                        }
                                        "EapMethod" -> if (inEnterpriseConfig) eapMethod = eapMethodLabel(txt)
                                        "Phase2Method" -> if (inEnterpriseConfig) phase2Method = phase2MethodLabel(txt)
                                        "Identity" -> if (inEnterpriseConfig) identity = txt.trim('"')
                                        "Password" -> if (inEnterpriseConfig && psk.isBlank()) psk = txt.trim('"')
                                        "DomainSuffixMatch", "DomSuffixMatch" -> if (inEnterpriseConfig) domainSuffixMatch = txt.trim('"')
                                        "CaCertificateAlias", "CaCertificateAliases" -> if (inEnterpriseConfig) caCertAlias = txt.trim('"')
                                    }
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            when (parser.name) {
                                "WifiEnterpriseConfiguration" -> inEnterpriseConfig = false
                                "WifiConfiguration" -> inWifiConfig = false
                                "Network" -> {
                                    inWifiConfig = false
                                    inEnterpriseConfig = false
                                    flushEntry()
                                }
                                "string", "boolean", "byte-array", "int" -> currentAttr = ""
                            }
                        }
                    }
                    event = parser.next()
                }
                flushEntry()
            }
            return list.distinctBy { it.ssid }.sortedBy { it.ssid.lowercase(Locale.US) }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun loadWallpaperPreviewBitmap(): Bitmap? = withContext(Dispatchers.IO) {
        fun drawableToBitmap(dr: android.graphics.drawable.Drawable): Bitmap? = runCatching {
            if (dr is BitmapDrawable && dr.bitmap != null) return@runCatching dr.bitmap
            val w = dr.intrinsicWidth.takeIf { it > 0 }?.coerceIn(180, 720) ?: 360
            val h = dr.intrinsicHeight.takeIf { it > 0 }?.coerceIn(240, 1280) ?: 640
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                val c = Canvas(bmp)
                dr.setBounds(0, 0, c.width, c.height)
                dr.draw(c)
            }
        }.getOrNull()

        val wm = WallpaperManager.getInstance(context)

        // 1) Static wallpaper (null while a live wallpaper is active).
        runCatching { wm.peekDrawable() }.getOrNull()?.let { dr ->
            drawableToBitmap(dr)?.let { return@withContext it }
        }

        // 2) Live wallpaper: use its thumbnail from the package manager.
        runCatching { wm.wallpaperInfo?.loadThumbnail(context.packageManager) }.getOrNull()?.let { dr ->
            drawableToBitmap(dr)?.let { return@withContext it }
        }

        // 3) Root: decode the system wallpaper store directly.
        runCatching {
            val tmp = File(context.cacheDir, "wp_preview_${System.currentTimeMillis()}.img")
            val r = com.revbackup.core.privilege.RootShell.execRoot(
                "f=/data/system/users/0/wallpaper; [ -s \"${'$'}f\" ] && cp \"${'$'}f\" '${tmp.absolutePath}' && chmod 666 '${tmp.absolutePath}'"
            )
            if (r.exitCode == 0 && tmp.length() > 0) {
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
                val bmp = android.graphics.BitmapFactory.decodeFile(tmp.absolutePath, opts)
                tmp.delete()
                if (bmp != null) return@withContext bmp
            } else tmp.delete()
        }

        // 4) Last resort: the system's default wallpaper drawable.
        runCatching { wm.drawable }.getOrNull()?.let { dr -> drawableToBitmap(dr) }
    }


    fun exportContacts(): ExportContactsResult {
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

    fun importContacts(arr: JSONArray): Pair<Int, Int> {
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

    fun exportCalendarEvents(): Pair<JSONArray, Int> {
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

    fun importCalendarEvents(arr: JSONArray): Pair<Int, Int> {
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


    fun exportWallpapers(stagingDir: File, pickedUri: Uri?): Int {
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
        if (count == 0) {
            // Root: copy the system wallpaper store directly (Android blocks apps from reading it).
            runCatching {
                kotlinx.coroutines.runBlocking {
                    val home = File(stagingDir, "home_wallpaper.png")
                    val lock = File(stagingDir, "lock_wallpaper.png")
                    for ((src, dst) in listOf("wallpaper" to home, "wallpaper_lock" to lock)) {
                        val r = com.revbackup.core.privilege.RootShell.execRoot(
                            "f=/data/system/users/0/$src; [ -s \"${'$'}f\" ] && cp \"${'$'}f\" '${dst.absolutePath}' && chmod 666 '${dst.absolutePath}'"
                        )
                        if (r.exitCode == 0 && dst.exists() && dst.length() > 0) count++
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

    fun importWallpapers(stagingDir: File): Int {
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

}
