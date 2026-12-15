package com.revbackup.core.cloud

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.CloudAppBackupEntry
import com.revbackup.core.model.CloudDiagnosticReport
import com.revbackup.core.model.CloudPathParser
import com.revbackup.core.model.DestinationConfig
import com.revbackup.core.model.RcloneBackupEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure Kotlin non-root cloud client supporting:
 * 1) WebDAV (Nextcloud, OwnCloud, Synology, Koofr, Box, NAS) via standard HTTP methods (OPTIONS/PROPFIND/MKCOL/PUT/GET/DELETE)
 * 2) Android SAF Cloud Folder Trees (Google Drive / OneDrive / Dropbox / Files document providers)
 */
class WebDavCloudClient(private val context: Context) {

    private fun buildBaseUrl(dest: DestinationConfig): String {
        val rawHost = dest.host.trim().trimEnd('/')
        val baseWithScheme = if (rawHost.startsWith("http://") || rawHost.startsWith("https://")) {
            rawHost
        } else {
            "https://$rawHost"
        }
        val cleanPath = dest.pathOrRemote.trim().trim('/')
        return if (cleanPath.isBlank()) baseWithScheme else "$baseWithScheme/$cleanPath"
    }

    private fun authHeader(username: String, password: String): String? {
        if (username.isBlank() && password.isBlank()) return null
        val token = Base64.encodeToString("$username:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $token"
    }

    private fun openConn(urlStr: String, method: String, auth: String?, timeoutMs: Int = 15000): HttpURLConnection {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            if (auth != null) setRequestProperty("Authorization", auth)
        }
        return conn
    }

    suspend fun testConnection(dest: DestinationConfig, password: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (dest.type == "saf") {
                val uri = Uri.parse(dest.pathOrRemote)
                val docId = DocumentsContract.getTreeDocumentId(uri)
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, docId)
                context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use {
                    return@runCatching "Cloud document folder connected & readable"
                } ?: error("Cannot access selected document folder")
            }

            if (dest.host.isBlank()) error("Server URL is empty")
            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            ensureRemoteDir(baseUrl, auth)
            val conn = openConn("$baseUrl/", "PROPFIND", auth).apply {
                setRequestProperty("Depth", "0")
            }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299 || code == 207) {
                "WebDAV connected (HTTP $code)"
            } else {
                error("HTTP $code from WebDAV server")
            }
        }
    }


    suspend fun diagnoseConnection(dest: DestinationConfig, password: String): CloudDiagnosticReport = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (dest.type == "saf") {
            return@withContext runCatching {
                val uri = Uri.parse(dest.pathOrRemote)
                val docId = DocumentsContract.getTreeDocumentId(uri)
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, docId)
                val readable = context.contentResolver.query(
                    children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null
                )?.use { true } ?: false
                CloudDiagnosticReport(
                    destId = dest.id,
                    reachable = readable,
                    authenticated = readable,
                    latencyMs = System.currentTimeMillis() - started,
                    protocol = "Android SAF",
                    detail = if (readable) "Document tree accessible" else "Persisted SAF permission missing or revoked"
                )
            }.getOrElse { err ->
                CloudDiagnosticReport(
                    destId = dest.id,
                    reachable = false,
                    authenticated = false,
                    latencyMs = System.currentTimeMillis() - started,
                    protocol = "Android SAF",
                    detail = err.message ?: "SAF tree inaccessible"
                )
            }
        }
        if (dest.host.isBlank()) {
            return@withContext CloudDiagnosticReport(
                destId = dest.id,
                reachable = false,
                authenticated = false,
                latencyMs = 0L,
                protocol = "WebDAV",
                detail = "Host URL is empty"
            )
        }
        val baseUrl = buildBaseUrl(dest)
        val auth = authHeader(dest.username, password)
        runCatching {
            val conn = openConn("$baseUrl/", "OPTIONS", auth, timeoutMs = 12_000)
            val code = conn.responseCode
            val davHeader = conn.getHeaderField("DAV").orEmpty()
            val serverHeader = conn.getHeaderField("Server").orEmpty()
            conn.disconnect()
            val latency = System.currentTimeMillis() - started
            val reachable = code in 100..599
            val authed = code in 200..299 || code == 207
            val banner = listOfNotNull(
                serverHeader.takeIf { it.isNotBlank() },
                davHeader.takeIf { it.isNotBlank() }?.let { "DAV $it" }
            ).joinToString(" · ")
            CloudDiagnosticReport(
                destId = dest.id,
                reachable = reachable,
                authenticated = authed,
                latencyMs = latency,
                protocol = if (baseUrl.startsWith("https://")) "WebDAV (HTTPS/TLS)" else "WebDAV (HTTP)",
                serverBanner = banner,
                detail = when {
                    authed -> "HTTP $code OK (${latency}ms)"
                    code == 401 || code == 403 -> "Authentication rejected (HTTP $code)"
                    else -> "Server responded with HTTP $code"
                }
            )
        }.getOrElse { err ->
            CloudDiagnosticReport(
                destId = dest.id,
                reachable = false,
                authenticated = false,
                latencyMs = System.currentTimeMillis() - started,
                protocol = if (baseUrl.startsWith("https://")) "WebDAV (HTTPS/TLS)" else "WebDAV (HTTP)",
                detail = err.message ?: "Connection failed"
            )
        }
    }

    suspend fun uploadBackupDir(
        dest: DestinationConfig,
        password: String,
        pkgName: String,
        backupDir: File
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (dest.type == "saf") {
                return@runCatching uploadToSafTree(Uri.parse(dest.pathOrRemote), pkgName, backupDir)
            }
            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            val pkgUrl = "$baseUrl/$pkgName"
            val instUrl = "$pkgUrl/${backupDir.name}"
            ensureRemoteDir(baseUrl, auth)
            ensureRemoteDir(pkgUrl, auth)
            ensureRemoteDir(instUrl, auth)

            val files = backupDir.listFiles()?.filter { it.isFile }.orEmpty()
            files.forEach { file ->
                val putConn = openConn("$instUrl/${file.name}", "PUT", auth, timeoutMs = 45000).apply {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/octet-stream")
                    setFixedLengthStreamingMode(file.length())
                }
                BufferedOutputStream(putConn.outputStream).use { out ->
                    BufferedInputStream(FileInputStream(file)).use { it.copyTo(out, 64 * 1024) }
                }
                val code = putConn.responseCode
                putConn.disconnect()
                if (code !in 200..299) {
                    error("Upload failed for ${file.name} (HTTP $code)")
                }
            }
            "Uploaded ${backupDir.name} to ${dest.name}"
        }
    }

    suspend fun listBackups(dest: DestinationConfig, password: String): List<RcloneBackupEntry> = withContext(Dispatchers.IO) {
        listCloudAppBackups(dest, password).map { entry ->
            RcloneBackupEntry(
                destId = entry.destId,
                rref = entry.rref,
                packageName = entry.packageName,
                timestampVersion = entry.timestampVersion
            )
        }
    }

    suspend fun listCloudAppBackups(dest: DestinationConfig, password: String): List<CloudAppBackupEntry> = withContext(Dispatchers.IO) {
        if (dest.type == "saf") {
            return@withContext listSafTreeCloudBackups(dest, Uri.parse(dest.pathOrRemote))
        }
        if (dest.host.isBlank()) return@withContext emptyList()
        val baseUrl = buildBaseUrl(dest)
        val auth = authHeader(dest.username, password)

        val topDirs = propfindDirs("$baseUrl/", auth)
        val out = mutableListOf<CloudAppBackupEntry>()
        for (topHref in topDirs) {
            val topSlug = topHref.trimEnd('/').substringAfterLast('/')
            if (topSlug.isBlank() || topSlug.startsWith(".") || topSlug.startsWith("_")) continue
            val topUrl = resolveHrefUrl(baseUrl, topHref)
            val level2Dirs = propfindDirs(topUrl, auth)
            if (CloudPathParser.isPackageLike(topSlug)) {
                for (instHref in level2Dirs) {
                    val instSlug = instHref.trimEnd('/').substringAfterLast('/')
                    if (instSlug.isBlank() || instSlug == topSlug) continue
                    val entry = CloudAppBackupEntry(
                        destId = dest.id,
                        destName = dest.name,
                        destType = dest.type,
                        rref = "$topSlug/$instSlug",
                        deviceFolder = "",
                        packageName = topSlug,
                        timestampVersion = instSlug
                    )
                    out.add(tryEnrichWebDavEntry(resolveHrefUrl(baseUrl, instHref), auth, entry))
                }
            } else {
                // Device-scoped folder: <device>/<pkg>/<inst> or devices/<device>/<pkg>/<inst>
                for (l2Href in level2Dirs) {
                    val l2Slug = l2Href.trimEnd('/').substringAfterLast('/')
                    if (l2Slug.isBlank() || l2Slug == topSlug || l2Slug.startsWith(".")) continue
                    val l2Url = resolveHrefUrl(baseUrl, l2Href)
                    val level3Dirs = propfindDirs(l2Url, auth)
                    if (CloudPathParser.isPackageLike(l2Slug)) {
                        for (instHref in level3Dirs) {
                            val instSlug = instHref.trimEnd('/').substringAfterLast('/')
                            if (instSlug.isBlank() || instSlug == l2Slug) continue
                            val rawRef = "$topSlug/$l2Slug/$instSlug"
                            val parsed = CloudPathParser.parseRemoteRef(rawRef) ?: continue
                            val entry = CloudAppBackupEntry(
                                destId = dest.id,
                                destName = dest.name,
                                destType = dest.type,
                                rref = rawRef,
                                deviceFolder = parsed.deviceFolder,
                                packageName = parsed.packageName,
                                timestampVersion = parsed.timestampVersion
                            )
                            out.add(tryEnrichWebDavEntry(resolveHrefUrl(baseUrl, instHref), auth, entry))
                        }
                    } else if (topSlug.equals("devices", ignoreCase = true) || l2Slug.equals("apps", ignoreCase = true)) {
                        for (l3Href in level3Dirs) {
                            val l3Slug = l3Href.trimEnd('/').substringAfterLast('/')
                            if (!CloudPathParser.isPackageLike(l3Slug)) continue
                            val instDirs = propfindDirs(resolveHrefUrl(baseUrl, l3Href), auth)
                            for (instHref in instDirs) {
                                val instSlug = instHref.trimEnd('/').substringAfterLast('/')
                                if (instSlug.isBlank() || instSlug == l3Slug) continue
                                val rawRef = "$topSlug/$l2Slug/$l3Slug/$instSlug"
                                val parsed = CloudPathParser.parseRemoteRef(rawRef) ?: continue
                                val entry = CloudAppBackupEntry(
                                    destId = dest.id,
                                    destName = dest.name,
                                    destType = dest.type,
                                    rref = rawRef,
                                    deviceFolder = parsed.deviceFolder,
                                    packageName = parsed.packageName,
                                    timestampVersion = parsed.timestampVersion
                                )
                                out.add(tryEnrichWebDavEntry(resolveHrefUrl(baseUrl, instHref), auth, entry))
                            }
                        }
                    }
                }
            }
        }
        out.sortedByDescending { it.timestampVersion }
    }

    private fun tryEnrichWebDavEntry(instUrl: String, auth: String?, entry: CloudAppBackupEntry): CloudAppBackupEntry {
        val text = runCatching {
            val conn = openConn("${instUrl.trimEnd('/')}/manifest.json", "GET", auth, timeoutMs = 8000)
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return@runCatching null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            body
        }.getOrNull() ?: return entry
        return CloudPathParser.enrichEntryFromManifest(entry, text)
    }

    suspend fun pullBackup(
        dest: DestinationConfig,
        password: String,
        rref: String,
        targetLocalRoot: File,
        selectedItems: Set<BackupItemType> = emptySet()
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanRef = rref.trim('/')
            val parts = cleanRef.split('/').filter { it.isNotBlank() }
            if (parts.size < 2) error("Invalid remote backup reference")
            val parsed = CloudPathParser.parseRemoteRef(cleanRef)
            val pkg = parsed?.packageName ?: parts[parts.size - 2]
            val inst = parsed?.timestampVersion ?: parts.last()
            val localInstDir = File(File(targetLocalRoot, pkg), inst).apply { mkdirs() }

            if (dest.type == "saf") {
                pullFromSafTree(Uri.parse(dest.pathOrRemote), parts, localInstDir, selectedItems)
                return@runCatching localInstDir
            }

            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            val instUrl = "$baseUrl/${parts.joinToString("/")}"

            val manifestUrl = "$instUrl/manifest.json"
            val mfFile = File(localInstDir, "manifest.json")
            downloadUrlToFile(manifestUrl, auth, mfFile)
            val mf = JSONObject(mfFile.readText())
            val remoteFiles = propfindFiles("$instUrl/", auth)
            val wantedFiles = CloudPathParser.selectFilesForParts(mf, selectedItems, remoteFiles)
            for (fileName in wantedFiles) {
                if (fileName == "manifest.json") continue
                val targetFile = File(localInstDir, fileName)
                runCatching {
                    downloadUrlToFile("$instUrl/$fileName", auth, targetFile)
                }.onFailure { err ->
                    // Required archives fail loudly; optional sidecar metadata files can be absent on older backups
                    if (fileName.endsWith(".zip") || fileName.endsWith(".tar") || fileName.endsWith(".zst") ||
                        fileName.endsWith(".lz4") || fileName.endsWith(".gz") || fileName.endsWith(".rvb2") ||
                        fileName.endsWith(".enc")
                    ) {
                        throw err
                    }
                }
            }
            localInstDir
        }
    }

    suspend fun deleteBackup(dest: DestinationConfig, password: String, rref: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val parts = rref.trim('/').split('/').filter { it.isNotBlank() }
            if (parts.size < 2) return@runCatching false
            if (dest.type == "saf") {
                return@runCatching deleteFromSafTree(Uri.parse(dest.pathOrRemote), parts)
            }
            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            val conn = openConn("$baseUrl/${parts.joinToString("/")}/", "DELETE", auth)
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299 || code == 404
        }.getOrDefault(false)
    }

    private fun propfindFiles(dirUrl: String, auth: String?): List<String> {
        return runCatching {
            val cleanBase = dirUrl.trimEnd('/') + "/"
            val conn = openConn(cleanBase, "PROPFIND", auth).apply {
                setRequestProperty("Depth", "1")
                setRequestProperty("Content-Type", "application/xml; charset=utf-8")
                doOutput = true
            }
            val body = """<?xml version="1.0" encoding="utf-8" ?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299 && code != 207) {
                conn.disconnect()
                return@runCatching emptyList()
            }
            val xmlText = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
            val parser = factory.newPullParser().apply { setInput(StringReader(xmlText)) }
            val files = mutableListOf<String>()
            var currentHref = ""
            var isCollection = false
            var tag = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        tag = parser.name.lowercase()
                        if (tag == "response") {
                            currentHref = ""
                            isCollection = false
                        } else if (tag == "collection") {
                            isCollection = true
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (tag == "href") currentHref = parser.text.trim()
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.lowercase() == "response") {
                            if (!isCollection && currentHref.isNotBlank()) {
                                val name = currentHref.trimEnd('/').substringAfterLast('/')
                                if (name.isNotBlank()) files.add(name)
                            }
                        }
                        tag = ""
                    }
                }
                event = parser.next()
            }
            files
        }.getOrDefault(emptyList())
    }

    private fun downloadUrlToFile(urlStr: String, auth: String?, outFile: File) {
        val conn = openConn(urlStr, "GET", auth, timeoutMs = 45000)
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            error("HTTP $code downloading $urlStr")
        }
        BufferedInputStream(conn.inputStream).use { input ->
            BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                input.copyTo(output, 64 * 1024)
            }
        }
        conn.disconnect()
    }

    private fun ensureRemoteDir(dirUrl: String, auth: String?) {
        val conn = openConn("${dirUrl.trimEnd('/')}/", "MKCOL", auth)
        runCatching { conn.responseCode }
        conn.disconnect()
    }

    private fun resolveHrefUrl(baseUrl: String, href: String): String {
        if (href.startsWith("http://") || href.startsWith("https://")) return href
        val u = URL(baseUrl)
        return "${u.protocol}://${u.authority}/${href.trimStart('/')}"
    }

    private fun propfindDirs(dirUrl: String, auth: String?): List<String> {
        return runCatching {
            val cleanBase = dirUrl.trimEnd('/') + "/"
            val conn = openConn(cleanBase, "PROPFIND", auth).apply {
                setRequestProperty("Depth", "1")
                setRequestProperty("Content-Type", "application/xml; charset=utf-8")
                doOutput = true
            }
            val body = """<?xml version="1.0" encoding="utf-8" ?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299 && code != 207) {
                conn.disconnect()
                return@runCatching emptyList()
            }
            val xmlText = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
            val parser = factory.newPullParser().apply { setInput(StringReader(xmlText)) }
            val hrefs = mutableListOf<String>()
            var currentHref = ""
            var isCollection = false
            var tag = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        tag = parser.name.lowercase()
                        if (tag == "response") {
                            currentHref = ""
                            isCollection = false
                        } else if (tag == "collection") {
                            isCollection = true
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (tag == "href") {
                            currentHref = parser.text.trim()
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.lowercase() == "response") {
                            val normalizedBasePath = URL(cleanBase).path.trimEnd('/')
                            val normalizedHrefPath = runCatching { URL(resolveHrefUrl(cleanBase, currentHref)).path.trimEnd('/') }.getOrDefault(currentHref.trimEnd('/'))
                            if (isCollection && currentHref.isNotBlank() && normalizedHrefPath != normalizedBasePath) {
                                hrefs.add(currentHref)
                            }
                        }
                        tag = ""
                    }
                }
                event = parser.next()
            }
            hrefs
        }.getOrDefault(emptyList())
    }

    // ---- SAF Cloud Provider Helpers (Google Drive / OneDrive / Local Folder via Files app) ----

    private fun uploadToSafTree(treeUri: Uri, pkgName: String, backupDir: File): String {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val pkgDocId = findOrCreateSafDir(treeUri, rootDocId, pkgName) ?: error("Cannot create $pkgName folder in cloud location")
        val instDocId = findOrCreateSafDir(treeUri, pkgDocId, backupDir.name) ?: error("Cannot create snapshot folder")
        val instUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, instDocId)
        backupDir.listFiles()?.filter { it.isFile }?.forEach { file ->
            val existing = findSafChild(treeUri, instDocId, file.name)
            val docUri = existing ?: DocumentsContract.createDocument(resolver, instUri, "application/octet-stream", file.name)
            if (docUri != null) {
                resolver.openOutputStream(docUri, "wt")?.use { out ->
                    FileInputStream(file).use { it.copyTo(out, 64 * 1024) }
                }
            }
        }
        return "Synced ${backupDir.name} to cloud folder"
    }

    private fun listSafTreeCloudBackups(dest: DestinationConfig, treeUri: Uri): List<CloudAppBackupEntry> {
        val out = mutableListOf<CloudAppBackupEntry>()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        listSafDirs(treeUri, rootDocId).forEach { (topName, topDocId) ->
            if (topName.startsWith(".") || topName.startsWith("_")) return@forEach
            if (CloudPathParser.isPackageLike(topName)) {
                listSafDirs(treeUri, topDocId).forEach { (instName, instDocId) ->
                    val base = CloudAppBackupEntry(
                        destId = dest.id,
                        destName = dest.name,
                        destType = dest.type,
                        rref = "$topName/$instName",
                        deviceFolder = "",
                        packageName = topName,
                        timestampVersion = instName
                    )
                    out.add(tryEnrichSafEntry(treeUri, instDocId, base))
                }
            } else {
                listSafDirs(treeUri, topDocId).forEach { (l2Name, l2DocId) ->
                    if (l2Name.startsWith(".")) return@forEach
                    if (CloudPathParser.isPackageLike(l2Name)) {
                        listSafDirs(treeUri, l2DocId).forEach { (instName, instDocId) ->
                            val rawRef = "$topName/$l2Name/$instName"
                            val parsed = CloudPathParser.parseRemoteRef(rawRef) ?: return@forEach
                            val base = CloudAppBackupEntry(
                                destId = dest.id,
                                destName = dest.name,
                                destType = dest.type,
                                rref = rawRef,
                                deviceFolder = parsed.deviceFolder,
                                packageName = parsed.packageName,
                                timestampVersion = parsed.timestampVersion
                            )
                            out.add(tryEnrichSafEntry(treeUri, instDocId, base))
                        }
                    } else if (topName.equals("devices", ignoreCase = true) || l2Name.equals("apps", ignoreCase = true)) {
                        listSafDirs(treeUri, l2DocId).forEach { (l3Name, l3DocId) ->
                            if (!CloudPathParser.isPackageLike(l3Name)) return@forEach
                            listSafDirs(treeUri, l3DocId).forEach { (instName, instDocId) ->
                                val rawRef = "$topName/$l2Name/$l3Name/$instName"
                                val parsed = CloudPathParser.parseRemoteRef(rawRef) ?: return@forEach
                                val base = CloudAppBackupEntry(
                                    destId = dest.id,
                                    destName = dest.name,
                                    destType = dest.type,
                                    rref = rawRef,
                                    deviceFolder = parsed.deviceFolder,
                                    packageName = parsed.packageName,
                                    timestampVersion = parsed.timestampVersion
                                )
                                out.add(tryEnrichSafEntry(treeUri, instDocId, base))
                            }
                        }
                    }
                }
            }
        }
        return out.sortedByDescending { it.timestampVersion }
    }

    private fun tryEnrichSafEntry(treeUri: Uri, instDocId: String, base: CloudAppBackupEntry): CloudAppBackupEntry {
        val mfUri = findSafChild(treeUri, instDocId, "manifest.json") ?: return base
        val text = runCatching {
            context.contentResolver.openInputStream(mfUri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull() ?: return base
        return CloudPathParser.enrichEntryFromManifest(base, text)
    }

    private fun resolveSafPathDocId(treeUri: Uri, segments: List<String>): String? {
        var cur = DocumentsContract.getTreeDocumentId(treeUri)
        for (seg in segments) {
            cur = listSafDirs(treeUri, cur).firstOrNull { it.first == seg }?.second ?: return null
        }
        return cur
    }

    private fun pullFromSafTree(
        treeUri: Uri,
        pathSegments: List<String>,
        targetDir: File,
        selectedItems: Set<BackupItemType> = emptySet()
    ) {
        val resolver = context.contentResolver
        val instDocId = resolveSafPathDocId(treeUri, pathSegments)
            ?: error("Remote backup folder missing (${pathSegments.joinToString("/")})")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, instDocId)
        val childFiles = mutableListOf<Pair<String, String>>()
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val cid = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                if (mime != DocumentsContract.Document.MIME_TYPE_DIR) {
                    childFiles.add(name to cid)
                }
            }
        }
        // Always copy manifest.json first so selective-part filtering works accurately
        val mfPair = childFiles.firstOrNull { it.first == "manifest.json" }
        var wantedNames: Set<String>? = null
        if (mfPair != null) {
            val mfUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, mfPair.second)
            val mfFile = File(targetDir, "manifest.json")
            resolver.openInputStream(mfUri)?.use { input ->
                FileOutputStream(mfFile).use { input.copyTo(it, 64 * 1024) }
            }
            if (selectedItems.isNotEmpty()) {
                runCatching {
                    val mfJson = JSONObject(mfFile.readText())
                    wantedNames = CloudPathParser.selectFilesForParts(mfJson, selectedItems, childFiles.map { it.first })
                }
            }
        }
        for ((name, cid) in childFiles) {
            if (name == "manifest.json" && mfPair != null) continue
            val filterSet = wantedNames
            if (filterSet != null && name !in filterSet) continue
            val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cid)
            resolver.openInputStream(fileUri)?.use { input ->
                FileOutputStream(File(targetDir, name)).use { input.copyTo(it, 64 * 1024) }
            }
        }
    }

    private fun deleteFromSafTree(treeUri: Uri, pathSegments: List<String>): Boolean {
        val instDocId = resolveSafPathDocId(treeUri, pathSegments) ?: return false
        return runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(treeUri, instDocId))
        }.getOrDefault(false)
    }

    private fun listSafDirs(treeUri: Uri, parentDocId: String): List<Pair<String, String>> {
        val res = mutableListOf<Pair<String, String>>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    res.add((c.getString(1) ?: continue) to (c.getString(0) ?: continue))
                }
            }
        }
        return res
    }

    private fun findSafChild(treeUri: Uri, parentDocId: String, name: String): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
            }
        }
        return null
    }

    private fun findOrCreateSafDir(treeUri: Uri, parentDocId: String, name: String): String? {
        listSafDirs(treeUri, parentDocId).firstOrNull { it.first == name }?.let { return it.second }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val created = runCatching {
            DocumentsContract.createDocument(context.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name)
        }.getOrNull() ?: return null
        return DocumentsContract.getDocumentId(created)
    }
}
