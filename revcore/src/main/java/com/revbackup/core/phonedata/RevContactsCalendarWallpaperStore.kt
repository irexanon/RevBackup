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
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.WifiNetworkEntry
import com.revbackup.core.privilege.PrivilegeManager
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
        val backend = runCatching { PrivilegeManager.resolveDaemonBackend(context) }.getOrNull()
        if (backend != null) {
            val res = runCatching { RevDaemonClient.readPrivilegedWifiNetworks(context, backend) }.getOrNull()
            val arr = res?.optJSONArray("networks")
            if (res?.optBoolean("ok", false) == true && arr != null && arr.length() > 0) {
                val fromDaemon = buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val ssid = o.optString("ssid").trim()
                        if (ssid.isBlank()) continue
                        add(
                            WifiNetworkEntry(
                                ssid = ssid,
                                security = o.optString("security", "Open"),
                                preSharedKey = o.optString("psk"),
                                hidden = o.optBoolean("hidden", false),
                                isEnterprise = o.optBoolean("isEnterprise", false),
                                eapMethod = o.optString("eap"),
                                phase2Method = o.optString("phase2"),
                                identity = o.optString("identity"),
                                domainSuffixMatch = o.optString("domain"),
                                caCertAlias = o.optString("caCert")
                            )
                        )
                    }
                }
                if (fromDaemon.isNotEmpty()) {
                    return@withContext fromDaemon.distinctBy { it.ssid }.sortedBy { it.ssid.lowercase(Locale.US) }
                }
            }
        }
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

        fun normalizePhoneKey(num: String): String {
            val trimmed = num.trim()
            val digits = trimmed.filter { it.isDigit() }
            return when {
                digits.length >= 10 -> digits.takeLast(10)
                digits.isNotEmpty() -> digits
                else -> trimmed.lowercase(Locale.US)
            }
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

        // 3) Privileged daemon: decode the system wallpaper store directly via owner-only temp directory.
        runCatching {
            val backend = PrivilegeManager.resolveDaemonBackend(context)
            if (backend != null) {
                val tmpDir = File(context.cacheDir, "wp_preview_${System.nanoTime()}").apply { mkdirs() }
                try {
                    val myUserId = android.os.Process.myUid() / 100_000
                    val r = RevDaemonClient.exportSystemWallpapersToDir(context, backend, myUserId, tmpDir.absolutePath)
                    val homeFile = File(tmpDir, "home_wallpaper.png")
                    if (r.optBoolean("ok", false) && homeFile.isFile && homeFile.length() > 0L) {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                        val bmp = BitmapFactory.decodeFile(homeFile.absolutePath, opts)
                        if (bmp != null) return@withContext bmp
                    }
                } finally {
                    runCatching { tmpDir.deleteRecursively() }
                }
            }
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
            val d5Idx = c.getColumnIndexOrThrow(ContactsContract.Data.DATA5)
            while (c.moveToNext()) {
                val cid = c.getLong(cidIdx)
                val row = JSONObject().apply {
                    put("mime", c.getString(mimeIdx).orEmpty())
                    put("d1", c.getString(d1Idx).orEmpty())
                    put("d2", c.getString(d2Idx).orEmpty())
                    put("d3", c.getString(d3Idx).orEmpty())
                    put("d4", c.getString(d4Idx).orEmpty())
                    put("d5", c.getString(d5Idx).orEmpty())
                }
                dataMap.getOrPut(cid) { mutableListOf() }.add(row)
            }
        }

        contactIds.forEach { (cid, starred) ->
            val rows = dataMap[cid].orEmpty()
            var displayName = ""
            var given = ""
            var middle = ""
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
                        middle = r.optString("d5")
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
                    if (middle.isNotBlank()) put("middle_name", middle)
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
                vcardBuilder.appendLine("N:$family;$given;$middle;;")
                for (i in 0 until phones.length()) {
                    vcardBuilder.appendLine("TEL;TYPE=CELL:${phones.getJSONObject(i).optString("number")}")
                }
                for (i in 0 until emails.length()) {
                    vcardBuilder.appendLine("EMAIL:${emails.getJSONObject(i).optString("address")}")
                }
                for (i in 0 until addresses.length()) {
                    val formatted = addresses.getJSONObject(i).optString("formatted").replace("\r", "").replace("\n", "\\n")
                    if (formatted.isNotBlank()) vcardBuilder.appendLine("ADR:;;$formatted;;;;")
                }
                if (org.isNotBlank()) vcardBuilder.appendLine("ORG:$org")
                if (title.isNotBlank()) vcardBuilder.appendLine("TITLE:$title")
                if (note.isNotBlank()) vcardBuilder.appendLine("NOTE:${note.replace("\r", "").replace("\n", "\\n")}")
                vcardBuilder.appendLine("END:VCARD")
            }
        }

        return ExportContactsResult(outArr, vcardBuilder.toString(), outArr.length())
    }

    fun importContacts(arr: JSONArray): Pair<Int, Int> {
        val resolver = context.contentResolver
        val existingPhones = HashSet<String>()
        val existingEmails = HashSet<String>()
        val contactsWithEmail = HashSet<Long>()
        val existingNameOnly = HashSet<String>()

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
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                ContactsContract.CommonDataKinds.Email.ADDRESS
            ),
            null, null, null
        )?.use { c ->
            val cidIdx = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.CONTACT_ID)
            val emIdx = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.ADDRESS)
            while (c.moveToNext()) {
                contactsWithEmail.add(c.getLong(cidIdx))
                val em = c.getString(emIdx)?.trim()?.lowercase(Locale.US).orEmpty()
                if (em.isNotBlank()) existingEmails.add(em)
            }
        }
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(
                ContactsContract.Contacts._ID,
                ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                ContactsContract.Contacts.HAS_PHONE_NUMBER
            ),
            null, null, null
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
            val nameIdx = c.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            val hasPhoneIdx = c.getColumnIndexOrThrow(ContactsContract.Contacts.HAS_PHONE_NUMBER)
            while (c.moveToNext()) {
                val cid = c.getLong(idIdx)
                val hasPhone = c.getInt(hasPhoneIdx) > 0
                if (!hasPhone && cid !in contactsWithEmail) {
                    c.getString(nameIdx)?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }?.let {
                        existingNameOnly.add(it)
                    }
                }
            }
        }

        var added = 0
        var skipped = 0
        var batchErrors = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("display_name").trim()
            val phones = o.optJSONArray("phones") ?: JSONArray()
            val emails = o.optJSONArray("emails") ?: JSONArray()
            val addresses = o.optJSONArray("addresses") ?: JSONArray()

            val contactPhones = mutableListOf<String>()
            for (p in 0 until phones.length()) {
                val norm = normalizePhone(phones.optJSONObject(p)?.optString("number").orEmpty())
                if (norm.isNotBlank()) contactPhones.add(norm)
            }
            val contactEmails = mutableListOf<String>()
            for (e in 0 until emails.length()) {
                val em = emails.optJSONObject(e)?.optString("address")?.trim()?.lowercase(Locale.US).orEmpty()
                if (em.isNotBlank()) contactEmails.add(em)
            }

            val isDup = if (contactPhones.isNotEmpty() || contactEmails.isNotEmpty()) {
                contactPhones.any { it in existingPhones } || contactEmails.any { it in existingEmails }
            } else {
                name.isNotBlank() && name.lowercase(Locale.US) in existingNameOnly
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
            val givenName = o.optString("given_name")
            val middleName = o.optString("middle_name")
            val familyName = o.optString("family_name")
            if (name.isNotBlank() || givenName.isNotBlank() || middleName.isNotBlank() || familyName.isNotBlank()) {
                val fallbackDisplay = listOf(givenName, middleName, familyName).filter { it.isNotBlank() }.joinToString(" ")
                val nameOp = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name.ifBlank { fallbackDisplay })
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, givenName)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, familyName)
                if (middleName.isNotBlank()) {
                    nameOp.withValue(ContactsContract.CommonDataKinds.StructuredName.MIDDLE_NAME, middleName)
                }
                ops.add(nameOp.build())
            }
            for (p in 0 until phones.length()) {
                val po = phones.optJSONObject(p) ?: continue
                val num = po.optString("number")
                if (num.isBlank()) continue
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, num)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, po.optInt("type", 2))
                        .build()
                )
            }
            for (e in 0 until emails.length()) {
                val eo = emails.optJSONObject(e) ?: continue
                val addr = eo.optString("address")
                if (addr.isBlank()) continue
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, addr)
                        .withValue(ContactsContract.CommonDataKinds.Email.TYPE, eo.optInt("type", 1))
                        .build()
                )
            }
            for (a in 0 until addresses.length()) {
                val ao = addresses.optJSONObject(a) ?: continue
                val formatted = ao.optString("formatted")
                if (formatted.isBlank()) continue
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS, formatted)
                        .withValue(ContactsContract.CommonDataKinds.StructuredPostal.TYPE, ao.optInt("type", 1))
                        .build()
                )
            }
            val org = o.optString("org")
            val jobTitle = o.optString("title")
            if (org.isNotBlank() || jobTitle.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Organization.COMPANY, org)
                        .withValue(ContactsContract.CommonDataKinds.Organization.TITLE, jobTitle)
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
                val res = resolver.applyBatch(ContactsContract.AUTHORITY, ops)
                if (res.isEmpty() || res[0].uri == null) error("RawContact insert returned null URI")
                added++
                existingPhones.addAll(contactPhones)
                existingEmails.addAll(contactEmails)
                if (contactPhones.isEmpty() && contactEmails.isEmpty() && name.isNotBlank()) {
                    existingNameOnly.add(name.lowercase(Locale.US))
                }
            }.onFailure {
                batchErrors++
            }
        }
        if (added == 0 && skipped == 0 && batchErrors > 0) {
            error("ERR_CONTACTS_RESTORE: Contacts provider rejected all $batchErrors contact(s)")
        }
        return added to skipped
    }

    /**
     * Fallback vCard (`.vcf`) parser for restoring legacy backups where `contacts.json` was omitted.
     */
    fun parseVcfToJson(vcfText: String): JSONArray {
        val out = JSONArray()
        if (vcfText.isBlank()) return out

        // Unfold RFC 2425 / Quoted-Printable soft line wraps
        val unfolded = mutableListOf<String>()
        var qpContinuation = false
        for (rawLine in vcfText.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            if (qpContinuation && unfolded.isNotEmpty()) {
                val prev = unfolded.removeAt(unfolded.lastIndex).removeSuffix("=")
                unfolded.add(prev + rawLine)
                qpContinuation = rawLine.endsWith("=")
            } else if ((rawLine.startsWith(" ") || rawLine.startsWith("\t")) && unfolded.isNotEmpty()) {
                val prev = unfolded.removeAt(unfolded.lastIndex)
                unfolded.add(prev + rawLine.drop(1))
            } else {
                unfolded.add(rawLine)
                val header = rawLine.substringBefore(':', "")
                qpContinuation = header.contains("QUOTED-PRINTABLE", ignoreCase = true) && rawLine.endsWith("=")
            }
        }

        fun decodeVcfValue(params: String, rawVal: String): String {
            val unescaped = if (params.contains("QUOTED-PRINTABLE", ignoreCase = true)) {
                val bytes = java.io.ByteArrayOutputStream()
                var i = 0
                while (i < rawVal.length) {
                    if (rawVal[i] == '=' && i + 2 < rawVal.length) {
                        val hex = rawVal.substring(i + 1, i + 3)
                        val b = hex.toIntOrNull(16)
                        if (b != null) {
                            bytes.write(b)
                            i += 3
                            continue
                        }
                    }
                    bytes.write(rawVal[i].code)
                    i++
                }
                bytes.toByteArray().toString(Charsets.UTF_8)
            } else rawVal
            return unescaped
                .replace("\\n", "\n")
                .replace("\\N", "\n")
                .replace("\\,", ",")
                .replace("\\;", ";")
                .replace("\\\\", "\\")
                .trim()
        }

        var inCard = false
        var fn = ""
        var given = ""
        var middle = ""
        var family = ""
        var org = ""
        var title = ""
        var note = ""
        var phones = JSONArray()
        var emails = JSONArray()
        var addresses = JSONArray()

        for (line in unfolded) {
            val trimmed = line.trim()
            if (trimmed.equals("BEGIN:VCARD", ignoreCase = true)) {
                inCard = true
                fn = ""; given = ""; middle = ""; family = ""; org = ""; title = ""; note = ""
                phones = JSONArray(); emails = JSONArray(); addresses = JSONArray()
                continue
            }
            if (trimmed.equals("END:VCARD", ignoreCase = true)) {
                if (inCard && (fn.isNotBlank() || given.isNotBlank() || middle.isNotBlank() || family.isNotBlank() || phones.length() > 0 || emails.length() > 0)) {
                    val fallbackFn = listOf(given, middle, family).filter { it.isNotBlank() }.joinToString(" ")
                    out.put(JSONObject().apply {
                        put("display_name", fn.ifBlank { fallbackFn })
                        put("given_name", given)
                        if (middle.isNotBlank()) put("middle_name", middle)
                        put("family_name", family)
                        put("starred", false)
                        put("phones", phones)
                        put("emails", emails)
                        put("addresses", addresses)
                        if (org.isNotBlank()) put("org", org)
                        if (title.isNotBlank()) put("title", title)
                        if (note.isNotBlank()) put("note", note)
                    })
                }
                inCard = false
                continue
            }
            if (!inCard) continue
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val propAndParams = line.substring(0, colonIdx)
            val rawVal = line.substring(colonIdx + 1)
            val propName = propAndParams.substringBefore(';').substringAfterLast('.').uppercase(Locale.US)
            val params = propAndParams.substringAfter(';', "")

            when (propName) {
                "FN" -> fn = decodeVcfValue(params, rawVal)
                "N" -> {
                    val parts = rawVal.split(';')
                    family = decodeVcfValue(params, parts.getOrNull(0).orEmpty())
                    given = decodeVcfValue(params, parts.getOrNull(1).orEmpty())
                    middle = decodeVcfValue(params, parts.getOrNull(2).orEmpty())
                }
                "TEL" -> {
                    val num = decodeVcfValue(params, rawVal)
                    if (num.isNotBlank()) {
                        val type = when {
                            params.contains("HOME", ignoreCase = true) -> ContactsContract.CommonDataKinds.Phone.TYPE_HOME
                            params.contains("WORK", ignoreCase = true) -> ContactsContract.CommonDataKinds.Phone.TYPE_WORK
                            else -> ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                        }
                        phones.put(JSONObject().put("number", num).put("type", type))
                    }
                }
                "EMAIL" -> {
                    val em = decodeVcfValue(params, rawVal)
                    if (em.isNotBlank()) {
                        emails.put(JSONObject().put("address", em).put("type", ContactsContract.CommonDataKinds.Email.TYPE_HOME))
                    }
                }
                "ADR" -> {
                    val parts = rawVal.split(';').map { decodeVcfValue(params, it) }.filter { it.isNotBlank() }
                    if (parts.isNotEmpty()) {
                        addresses.put(JSONObject().put("formatted", parts.joinToString(", ")).put("type", 1))
                    }
                }
                "ORG" -> org = decodeVcfValue(params, rawVal.substringBefore(';'))
                "TITLE" -> title = decodeVcfValue(params, rawVal)
                "NOTE" -> note = decodeVcfValue(params, rawVal)
            }
        }
        return out
    }

    private fun normalizePhone(num: String): String = normalizePhoneKey(num)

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
        if (arr.length() == 0) return 0 to 0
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
        if (targetCalendarId < 0) {
            error("ERR_NO_WRITABLE_CALENDAR: No writable calendar account found on this device.")
        }

        val existingKeys = HashSet<String>()
        resolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART),
            "${CalendarContract.Events.DELETED} != 1", null, null
        )?.use { c ->
            while (c.moveToNext()) {
                existingKeys.add("${c.getString(0).orEmpty()}|${c.getLong(1)}")
            }
        }

        var added = 0
        var skipped = 0
        var insertErrors = 0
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
                val dur = o.optString("duration").trim()
                val rrule = o.optString("rrule").trim()
                if (rrule.isNotBlank()) {
                    // CalendarProvider2 strictly forbids DTEND on recurring events and requires DURATION.
                    put(CalendarContract.Events.RRULE, rrule)
                    val effectiveDur = dur.ifBlank {
                        val secs = ((dtEnd - dtStart) / 1000L).takeIf { it > 0L } ?: 3600L
                        "PT${secs}S"
                    }
                    put(CalendarContract.Events.DURATION, effectiveDur)
                } else {
                    put(CalendarContract.Events.DTEND, if (dtEnd > dtStart) dtEnd else dtStart + 3600_000L)
                }
                put(CalendarContract.Events.ALL_DAY, if (o.optBoolean("all_day", false)) 1 else 0)
                put(CalendarContract.Events.EVENT_TIMEZONE, o.optString("timezone").ifBlank { TimeZone.getDefault().id })
            }
            if (runCatching { resolver.insert(CalendarContract.Events.CONTENT_URI, cv) }.getOrNull() != null) {
                added++
                existingKeys.add(key)
            } else {
                insertErrors++
            }
        }
        if (added == 0 && skipped == 0 && insertErrors > 0) {
            error("ERR_CALENDAR_RESTORE: Calendar provider rejected all $insertErrors event(s)")
        }
        return added to skipped
    }


    @SuppressLint("MissingPermission")
    suspend fun exportWallpapers(stagingDir: File, pickedUri: Uri?, userId: Int = 0): Int = withContext(Dispatchers.IO) {
        val safeUserId = userId.coerceAtLeast(0)
        val homeFile = File(stagingDir, "home_wallpaper.png")
        val lockFile = File(stagingDir, "lock_wallpaper.png")
        var savedHome = false
        var savedLock = false

        fun writeDrawableToFile(dr: android.graphics.drawable.Drawable, dst: File): Boolean = runCatching {
            val bmp = if (dr is BitmapDrawable && dr.bitmap != null) {
                dr.bitmap
            } else {
                Bitmap.createBitmap(
                    dr.intrinsicWidth.takeIf { it > 0 }?.coerceIn(256, 2160) ?: 1080,
                    dr.intrinsicHeight.takeIf { it > 0 }?.coerceIn(256, 3840) ?: 1920,
                    Bitmap.Config.ARGB_8888
                ).also { b ->
                    val c = Canvas(b)
                    dr.setBounds(0, 0, c.width, c.height)
                    dr.draw(c)
                }
            }
            FileOutputStream(dst).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                fos.fd.sync()
            }
            dst.isFile && dst.length() > 0L
        }.getOrDefault(false)

        if (pickedUri != null) {
            runCatching {
                context.contentResolver.openInputStream(pickedUri)?.use { input ->
                    FileOutputStream(homeFile).use { out ->
                        input.copyTo(out)
                        out.fd.sync()
                    }
                    if (homeFile.isFile && homeFile.length() > 0L) savedHome = true
                }
            }
        }

        val wm = WallpaperManager.getInstance(context)
        val isLiveWallpaper = runCatching { wm.wallpaperInfo != null }.getOrDefault(false)

        if (!savedHome && safeUserId == 0 && !isLiveWallpaper && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)?.use { parcel ->
                    FileInputStream(parcel.fileDescriptor).use { fis ->
                        FileOutputStream(homeFile).use { fos ->
                            fis.copyTo(fos)
                            fos.fd.sync()
                        }
                    }
                    if (homeFile.isFile && homeFile.length() > 0L) savedHome = true
                }
            }
        }

        if (!savedLock && safeUserId == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                wm.getWallpaperFile(WallpaperManager.FLAG_LOCK)?.use { parcel ->
                    FileInputStream(parcel.fileDescriptor).use { fis ->
                        FileOutputStream(lockFile).use { fos ->
                            fis.copyTo(fos)
                            fos.fd.sync()
                        }
                    }
                    if (lockFile.isFile && lockFile.length() > 0L) savedLock = true
                }
            }
        }

        if (!savedHome || !savedLock) {
            runCatching {
                val backend = PrivilegeManager.resolveDaemonBackend(context)
                if (backend != null) {
                    val tmpWallDir = File(stagingDir, ".daemon_walls_${System.nanoTime()}").apply { mkdirs() }
                    try {
                        val r = RevDaemonClient.exportSystemWallpapersToDir(context, backend, safeUserId, tmpWallDir.absolutePath)
                        if (r.optBoolean("ok", false)) {
                            val dHome = File(tmpWallDir, "home_wallpaper.png")
                            if (!savedHome && dHome.isFile && dHome.length() > 0L) {
                                dHome.copyTo(homeFile, overwrite = true)
                                savedHome = homeFile.isFile && homeFile.length() > 0L
                            }
                            val dLock = File(tmpWallDir, "lock_wallpaper.png")
                            if (!savedLock && dLock.isFile && dLock.length() > 0L) {
                                dLock.copyTo(lockFile, overwrite = true)
                                savedLock = lockFile.isFile && lockFile.length() > 0L
                            }
                        }
                    } finally {
                        runCatching { tmpWallDir.deleteRecursively() }
                    }
                }
            }
        }

        // Swift SystemWallsHelper (Lb78;) parity: if static system wallpaper is unavailable
        // (e.g. live wallpaper active or unprivileged Android 13+), fall back to non-live drawable or built-in system wallpaper.
        if (!savedHome && safeUserId == 0) {
            val fallbackDrawable = if (!isLiveWallpaper) {
                runCatching { wm.peekDrawable() ?: wm.drawable }.getOrNull()
                    ?: runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) wm.getBuiltInDrawable(WallpaperManager.FLAG_SYSTEM)
                        else wm.builtInDrawable
                    }.getOrNull()
            } else {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) wm.getBuiltInDrawable(WallpaperManager.FLAG_SYSTEM)
                    else wm.builtInDrawable
                }.getOrNull()
            }
            if (fallbackDrawable != null && writeDrawableToFile(fallbackDrawable, homeFile)) {
                savedHome = true
            }
        }

        (if (savedHome) 1 else 0) + (if (savedLock) 1 else 0)
    }

    fun importWallpapers(stagingDir: File): Int {
        val wm = WallpaperManager.getInstance(context)
        var restored = 0
        val homeFile = File(stagingDir, "home_wallpaper.png")
        if (homeFile.isFile && homeFile.length() > 0L) {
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
        if (lockFile.isFile && lockFile.length() > 0L && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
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
