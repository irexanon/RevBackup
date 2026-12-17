package com.revbackup.core.cloud

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import com.revbackup.core.model.CloudDiagnosticReport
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
        if (dest.type == "saf") {
            return@withContext listSafTreeBackups(dest.id, Uri.parse(dest.pathOrRemote))
        }
        if (dest.host.isBlank()) return@withContext emptyList()
        val baseUrl = buildBaseUrl(dest)
        val auth = authHeader(dest.username, password)

        val pkgDirs = propfindDirs("$baseUrl/", auth)
        val out = mutableListOf<RcloneBackupEntry>()
        for (pkgHref in pkgDirs) {
            val pkgSlug = pkgHref.trimEnd('/').substringAfterLast('/')
            if (pkgSlug.isBlank() || pkgSlug.startsWith(".")) continue
            val instDirs = propfindDirs(resolveHrefUrl(baseUrl, pkgHref), auth)
            for (instHref in instDirs) {
                val instSlug = instHref.trimEnd('/').substringAfterLast('/')
                if (instSlug.isBlank() || instSlug == pkgSlug) continue
                out.add(
                    RcloneBackupEntry(
                        destId = dest.id,
                        rref = "$pkgSlug/$instSlug",
                        packageName = pkgSlug,
                        timestampVersion = instSlug
                    )
                )
            }
        }
        out.sortedByDescending { it.timestampVersion }
    }

    suspend fun pullBackup(
        dest: DestinationConfig,
        password: String,
        rref: String,
        targetLocalRoot: File
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanRef = rref.trim('/')
            val parts = cleanRef.split('/').filter { it.isNotBlank() }
            if (parts.size < 2) error("Invalid remote backup reference")
            val pkg = parts[0]
            val inst = parts[1]
            val localInstDir = File(File(targetLocalRoot, pkg), inst).apply { mkdirs() }

            if (dest.type == "saf") {
                pullFromSafTree(Uri.parse(dest.pathOrRemote), pkg, inst, localInstDir)
                return@runCatching localInstDir
            }

            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            val instUrl = "$baseUrl/$pkg/$inst"

            val manifestUrl = "$instUrl/manifest.json"
            val mfFile = File(localInstDir, "manifest.json")
            downloadUrlToFile(manifestUrl, auth, mfFile)
            val mf = JSONObject(mfFile.readText())

            // Collect all archive parts referenced in manifest (UnifiedManifest parts[] + legacy archive_file)
            val filesToFetch = linkedSetOf<String>()
            val legacyArchive = mf.optString("archive_file", "").trim()
            if (legacyArchive.isNotBlank()) filesToFetch.add(legacyArchive)
            val partsArr = mf.optJSONArray("parts")
            if (partsArr != null) {
                for (i in 0 until partsArr.length()) {
                    val pObj = partsArr.optJSONObject(i) ?: continue
                    val arch = pObj.optString("archive_file", pObj.optString("archiveFile", "")).trim()
                    if (arch.isNotBlank() && !arch.contains('/') && !arch.contains("..")) {
                        filesToFetch.add(arch)
                    }
                }
            }
            if (filesToFetch.isEmpty()) {
                filesToFetch.add("apk.zip")
            }
            for (fileName in filesToFetch) {
                downloadUrlToFile("$instUrl/$fileName", auth, File(localInstDir, fileName))
            }
            // Pull optional sealed metadata & cached icon if present on remote
            for (optionalName in listOf(".manifest.rvb2", "icon.png")) {
                runCatching {
                    downloadUrlToFile("$instUrl/$optionalName", auth, File(localInstDir, optionalName))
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
                return@runCatching deleteFromSafTree(Uri.parse(dest.pathOrRemote), parts[0], parts[1])
            }
            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            val conn = openConn("$baseUrl/${parts[0]}/${parts[1]}/", "DELETE", auth)
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299 || code == 404
        }.getOrDefault(false)
    }

    private suspend fun downloadUrlToFile(urlStr: String, auth: String?, outFile: File) {
        SegmentedCloudDownloader.downloadToFile(
            urlStr = urlStr,
            outFile = outFile,
            authHeader = auth,
            timeoutMs = 45_000
        )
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

    private fun listSafTreeBackups(destId: String, treeUri: Uri): List<RcloneBackupEntry> {
        val out = mutableListOf<RcloneBackupEntry>()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        listSafDirs(treeUri, rootDocId).forEach { (pkgName, pkgDocId) ->
            if (!pkgName.startsWith(".")) {
                listSafDirs(treeUri, pkgDocId).forEach { (instName, _) ->
                    out.add(RcloneBackupEntry(destId, "$pkgName/$instName", pkgName, instName))
                }
            }
        }
        return out.sortedByDescending { it.timestampVersion }
    }

    private fun pullFromSafTree(treeUri: Uri, pkg: String, inst: String, targetDir: File) {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val pkgDocId = listSafDirs(treeUri, rootDocId).firstOrNull { it.first == pkg }?.second ?: error("Remote package folder missing")
        val instDocId = listSafDirs(treeUri, pkgDocId).firstOrNull { it.first == inst }?.second ?: error("Remote snapshot folder missing")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, instDocId)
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
                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cid)
                    resolver.openInputStream(fileUri)?.use { input ->
                        FileOutputStream(File(targetDir, name)).use { input.copyTo(it, 64 * 1024) }
                    }
                }
            }
        }
    }

    private fun deleteFromSafTree(treeUri: Uri, pkg: String, inst: String): Boolean {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val pkgDocId = listSafDirs(treeUri, rootDocId).firstOrNull { it.first == pkg }?.second ?: return false
        val instDocId = listSafDirs(treeUri, pkgDocId).firstOrNull { it.first == inst }?.second ?: return false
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
