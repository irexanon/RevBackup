package com.revbackup.core.cloud

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.model.CloudDiagnosticReport
import com.revbackup.core.model.DestinationConfig
import com.revbackup.core.model.RcloneBackupEntry
import com.revbackup.core.security.RevSecurityGuards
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
import java.util.Locale

/**
 * Pure Kotlin non-root cloud client supporting:
 * 1) WebDAV (Nextcloud, OwnCloud, Synology, Koofr, Box, NAS) via standard HTTP methods (OPTIONS/PROPFIND/MKCOL/PUT/GET/DELETE)
 * 2) Android SAF Cloud Folder Trees (Google Drive / OneDrive / Dropbox / Files document providers)
 */
class WebDavCloudClient(private val context: Context) {

    companion object {
        private const val MAX_REDIRECTS = 5
        private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        fun isLoopbackHost(host: String): Boolean {
            val clean = host.trim().lowercase(Locale.US)
            return clean == "localhost" ||
                clean == "127.0.0.1" ||
                clean == "::1" ||
                clean == "[::1]" ||
                clean == "10.0.2.2"
        }

        fun requireSecureTransportForAuth(urlStr: String, hasAuth: Boolean) {
            if (!hasAuth) return
            val url = URL(urlStr)
            if (url.protocol.equals("http", ignoreCase = true) && !isLoopbackHost(url.host)) {
                throw SecurityException(
                    "ERR_INSECURE_WEBDAV: Refusing to send Basic credentials over cleartext HTTP to '${url.host}'. Use HTTPS."
                )
            }
        }

        fun encodeBase64NoWrap(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
            var i = 0
            while (i < bytes.size) {
                val b0 = bytes[i].toInt() and 0xFF
                val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
                val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                sb.append(BASE64_ALPHABET[(triple ushr 18) and 0x3F])
                sb.append(BASE64_ALPHABET[(triple ushr 12) and 0x3F])
                sb.append(if (i + 1 < bytes.size) BASE64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
                sb.append(if (i + 2 < bytes.size) BASE64_ALPHABET[triple and 0x3F] else '=')
                i += 3
            }
            return sb.toString()
        }

        fun buildBasicAuthHeader(username: String, password: String): String? {
            if (username.isBlank() && password.isBlank()) return null
            val token = encodeBase64NoWrap("$username:$password".toByteArray(Charsets.UTF_8))
            return "Basic $token"
        }
    }

    private fun buildBaseUrl(dest: DestinationConfig): String {
        val rawHost = dest.host.trim().trimEnd('/')
        val baseWithScheme = if (rawHost.startsWith("http://", ignoreCase = true) ||
            rawHost.startsWith("https://", ignoreCase = true)
        ) {
            rawHost
        } else {
            "https://$rawHost"
        }
        val cleanPath = dest.pathOrRemote.trim().trim('/')
        return if (cleanPath.isBlank()) baseWithScheme else "$baseWithScheme/$cleanPath"
    }

    private fun authHeader(username: String, password: String): String? =
        buildBasicAuthHeader(username, password)

    private fun openConn(
        urlStr: String,
        method: String,
        auth: String?,
        timeoutMs: Int = 15000,
        headers: Map<String, String> = emptyMap(),
        requestBody: ByteArray? = null
    ): HttpURLConnection {
        var currentUrl = URL(urlStr)
        var currentAuth = auth?.takeIf { it.isNotBlank() }
        if (currentAuth != null) {
            requireSecureTransportForAuth(currentUrl.toString(), hasAuth = true)
        }
        var hops = 0
        while (true) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                if (!currentAuth.isNullOrBlank()) setRequestProperty("Authorization", currentAuth)
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (requestBody != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(requestBody.size)
                }
            }
            if (requestBody != null) {
                conn.outputStream.use { it.write(requestBody) }
            }
            val code = conn.responseCode
            if (code !in setOf(301, 302, 303, 307, 308)) {
                return conn
            }
            val loc = conn.getHeaderField("Location").orEmpty().trim()
            conn.disconnect()
            if (loc.isBlank() || hops >= MAX_REDIRECTS) {
                error("WebDAV redirect failed or exceeded $MAX_REDIRECTS hops (HTTP $code)")
            }
            val nextUrl = URL(currentUrl, loc)
            if (!currentAuth.isNullOrBlank()) {
                if (currentUrl.protocol.equals("https", ignoreCase = true) &&
                    !nextUrl.protocol.equals("https", ignoreCase = true)
                ) {
                    throw SecurityException("ERR_INSECURE_REDIRECT: Blocked HTTPS to HTTP downgrade redirect with WebDAV credentials")
                }
                requireSecureTransportForAuth(nextUrl.toString(), hasAuth = true)
                if (!currentUrl.authority.equals(nextUrl.authority, ignoreCase = true)) {
                    currentAuth = null
                }
            }
            currentUrl = nextUrl
            hops++
        }
    }

    private fun openStreamingPutConn(
        urlStr: String,
        auth: String?,
        contentLength: Long,
        timeoutMs: Int = 60_000
    ): HttpURLConnection {
        requireSecureTransportForAuth(urlStr, hasAuth = !auth.isNullOrBlank())
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "application/octet-stream")
            if (!auth.isNullOrBlank()) setRequestProperty("Authorization", auth)
            setFixedLengthStreamingMode(contentLength)
        }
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
            requireSecureTransportForAuth(baseUrl, hasAuth = !auth.isNullOrBlank())
            ensureRemoteDir(baseUrl, auth)
            val conn = openConn("$baseUrl/", "PROPFIND", auth, headers = mapOf("Depth" to "0"))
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
                protocol = if (baseUrl.startsWith("https://", ignoreCase = true)) "WebDAV (HTTPS/TLS)" else "WebDAV (HTTP)",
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
                protocol = if (baseUrl.startsWith("https://", ignoreCase = true)) "WebDAV (HTTPS/TLS)" else "WebDAV (HTTP)",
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
            val safePkg = RevSecurityGuards.sanitizeArchiveEntry(pkgName)
                ?: error("Invalid package folder name: $pkgName")
            if (dest.type == "saf") {
                return@runCatching uploadToSafTree(Uri.parse(dest.pathOrRemote), safePkg, backupDir)
            }
            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            requireSecureTransportForAuth(baseUrl, hasAuth = !auth.isNullOrBlank())
            val pkgUrl = "$baseUrl/$safePkg"
            val instUrl = "$pkgUrl/${backupDir.name}"
            val ensuredDirs = HashSet<String>()
            fun ensureCached(url: String) {
                val clean = url.trimEnd('/')
                if (ensuredDirs.add(clean)) {
                    ensureRemoteDir(clean, auth)
                }
            }
            ensureCached(baseUrl)
            ensureCached(pkgUrl)
            ensureCached(instUrl)

            val allFiles = backupDir.walkTopDown().filter { it.isFile }.toList()
            for (file in allFiles) {
                val rel = file.relativeTo(backupDir).invariantSeparatorsPath
                val safeRel = RevSecurityGuards.sanitizeArchiveEntry(rel) ?: continue
                val segments = safeRel.split('/')
                if (segments.size > 1) {
                    var curUrl = instUrl
                    for (seg in segments.dropLast(1)) {
                        curUrl = "$curUrl/$seg"
                        ensureCached(curUrl)
                    }
                }
                val timeoutMs = (45_000L + (file.length() / (256L * 1024L)) * 1_000L)
                    .coerceIn(45_000L, 1_800_000L).toInt()
                val putConn = openStreamingPutConn("$instUrl/$safeRel", auth, file.length(), timeoutMs)
                BufferedOutputStream(putConn.outputStream).use { out ->
                    BufferedInputStream(FileInputStream(file)).use { it.copyTo(out, 64 * 1024) }
                }
                val code = putConn.responseCode
                putConn.disconnect()
                if (code !in 200..299) {
                    error("Upload failed for $safeRel (HTTP $code)")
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
        requireSecureTransportForAuth(baseUrl, hasAuth = !auth.isNullOrBlank())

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
            val cleanRef = RevSecurityGuards.sanitizeArchiveEntry(rref.trim('/'))
                ?: error("Invalid remote backup reference")
            val parts = cleanRef.split('/').filter { it.isNotBlank() }
            if (parts.size < 2) error("Invalid remote backup reference")
            val pkg = parts[0]
            val inst = parts[1]
            val canonicalTargetRoot = targetLocalRoot.canonicalFile
            val localInstDir = RevSecurityGuards.requirePathUnderTarget(canonicalTargetRoot, "$pkg/$inst")
            val stageDir = File(
                localInstDir.parentFile ?: canonicalTargetRoot,
                ".${localInstDir.name}.webdav_pull_${System.nanoTime()}"
            ).apply { mkdirs() }

            var succeeded = false
            try {
                if (dest.type == "saf") {
                    pullFromSafTree(Uri.parse(dest.pathOrRemote), pkg, inst, stageDir)
                    if (!File(stageDir, "manifest.json").isFile) {
                        error("Remote SAF backup snapshot '$pkg/$inst' is missing manifest.json")
                    }
                    swapDirectoryAtomically(stageDir, localInstDir)
                    succeeded = true
                    return@runCatching localInstDir
                }

                val baseUrl = buildBaseUrl(dest)
                val auth = authHeader(dest.username, password)
                requireSecureTransportForAuth(baseUrl, hasAuth = !auth.isNullOrBlank())
                val instUrl = "$baseUrl/$pkg/$inst"

                val manifestUrl = "$instUrl/manifest.json"
                val mfFile = File(stageDir, "manifest.json")
                downloadUrlToFile(manifestUrl, auth, mfFile)
                val mf = JSONObject(mfFile.readText(Charsets.UTF_8))

                // Collect all archive parts referenced in manifest (UnifiedManifest parts[] + items_meta + legacy archive_file)
                val filesToFetch = linkedSetOf<String>()
                fun addSafeRelative(rawName: String) {
                    val safe = RevSecurityGuards.sanitizeArchiveEntry(rawName.trim()) ?: return
                    RevSecurityGuards.requirePathUnderTarget(stageDir.canonicalFile, safe)
                    filesToFetch.add(safe)
                }

                addSafeRelative(mf.optString("archive_file", ""))
                val partsArr = mf.optJSONArray("parts")
                if (partsArr != null) {
                    for (i in 0 until partsArr.length()) {
                        val pObj = partsArr.optJSONObject(i) ?: continue
                        addSafeRelative(pObj.optString("archive_file", pObj.optString("archiveFile", "")))
                    }
                }
                val itemsMeta = mf.optJSONArray("items_meta")
                if (itemsMeta != null) {
                    for (i in 0 until itemsMeta.length()) {
                        val iObj = itemsMeta.optJSONObject(i) ?: continue
                        addSafeRelative(iObj.optString("archive", iObj.optString("archive_file", "")))
                    }
                }
                if (filesToFetch.isEmpty() && mf.optString("mode", "full") == "full") {
                    addSafeRelative("apk.zip")
                }

                for (fileName in filesToFetch) {
                    val outFile = RevSecurityGuards.requirePathUnderTarget(stageDir.canonicalFile, fileName)
                    downloadUrlToFile("$instUrl/$fileName", auth, outFile)
                }

                // Pull sealed metadata sidecar (meta.rvb2 / custom sealed_meta_file / legacy .manifest.rvb2) and cached icon
                val sealedRequired = mf.optBoolean("metadata_sealed", false)
                val configuredSealed = mf.optString("sealed_meta_file", RevSealedMetadata.SEALED_META_FILE)
                    .trim()
                    .ifBlank { RevSealedMetadata.SEALED_META_FILE }
                val safeSealedName = RevSecurityGuards.sanitizeArchiveEntry(configuredSealed)
                    ?: error("ERR_SEALED_META: Unsafe sealed_meta_file path in remote manifest")

                val optionalSidecars = linkedSetOf(
                    safeSealedName,
                    RevSealedMetadata.SEALED_META_FILE,
                    ".manifest.rvb2",
                    "icon.png"
                )
                for (optionalName in optionalSidecars) {
                    val safeOpt = RevSecurityGuards.sanitizeArchiveEntry(optionalName) ?: continue
                    val outOpt = RevSecurityGuards.requirePathUnderTarget(stageDir.canonicalFile, safeOpt)
                    runCatching {
                        downloadUrlToFile("$instUrl/$safeOpt", auth, outOpt)
                    }
                }
                if (sealedRequired && !RevSecurityGuards.requirePathUnderTarget(stageDir.canonicalFile, safeSealedName).isFile) {
                    error("ERR_SEALED_META_MISSING: Sealed metadata sidecar '$safeSealedName' missing on WebDAV server")
                }

                swapDirectoryAtomically(stageDir, localInstDir)
                succeeded = true
                localInstDir
            } finally {
                if (!succeeded && stageDir.exists()) {
                    runCatching { stageDir.deleteRecursively() }
                }
            }
        }
    }

    private fun swapDirectoryAtomically(stageDir: File, targetDir: File) {
        targetDir.parentFile?.mkdirs()
        val backupExisting = if (targetDir.exists()) {
            File(targetDir.parentFile, ".${targetDir.name}.old_${System.nanoTime()}").also { bak ->
                if (!targetDir.renameTo(bak)) {
                    targetDir.deleteRecursively()
                }
            }
        } else null

        if (!stageDir.renameTo(targetDir)) {
            stageDir.copyRecursively(targetDir, overwrite = true)
            stageDir.deleteRecursively()
        }
        backupExisting?.takeIf { it.exists() }?.deleteRecursively()
    }

    suspend fun deleteBackup(dest: DestinationConfig, password: String, rref: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val cleanRef = RevSecurityGuards.sanitizeArchiveEntry(rref.trim('/')) ?: return@runCatching false
            val parts = cleanRef.split('/').filter { it.isNotBlank() }
            if (parts.size < 2) return@runCatching false
            if (dest.type == "saf") {
                return@runCatching deleteFromSafTree(Uri.parse(dest.pathOrRemote), parts[0], parts[1])
            }
            val baseUrl = buildBaseUrl(dest)
            val auth = authHeader(dest.username, password)
            requireSecureTransportForAuth(baseUrl, hasAuth = !auth.isNullOrBlank())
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
        if (href.startsWith("http://", ignoreCase = true) || href.startsWith("https://", ignoreCase = true)) return href
        val u = URL(baseUrl)
        return "${u.protocol}://${u.authority}/${href.trimStart('/')}"
    }

    private fun propfindDirs(dirUrl: String, auth: String?): List<String> {
        return runCatching {
            val cleanBase = dirUrl.trimEnd('/') + "/"
            val body = """<?xml version="1.0" encoding="utf-8" ?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
                .toByteArray(Charsets.UTF_8)
            val conn = openConn(
                urlStr = cleanBase,
                method = "PROPFIND",
                auth = auth,
                headers = mapOf(
                    "Depth" to "1",
                    "Content-Type" to "application/xml; charset=utf-8"
                ),
                requestBody = body
            )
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
                        tag = parser.name.lowercase(Locale.US)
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
                        if (parser.name.lowercase(Locale.US) == "response") {
                            val normalizedBasePath = URL(cleanBase).path.trimEnd('/')
                            val normalizedHrefPath = runCatching {
                                URL(resolveHrefUrl(cleanBase, currentHref)).path.trimEnd('/')
                            }.getOrDefault(currentHref.trimEnd('/'))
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
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val pkgDocId = findOrCreateSafDir(treeUri, rootDocId, pkgName)
            ?: error("Cannot create $pkgName folder in cloud location")
        val instDocId = findOrCreateSafDir(treeUri, pkgDocId, backupDir.name)
            ?: error("Cannot create snapshot folder")
        uploadDirContentsToSaf(treeUri, instDocId, backupDir)
        return "Synced ${backupDir.name} to cloud folder"
    }

    private fun uploadDirContentsToSaf(treeUri: Uri, parentDocId: String, localDir: File) {
        val resolver = context.contentResolver
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        localDir.listFiles()?.forEach { entry ->
            if (entry.isDirectory) {
                val childDirId = findOrCreateSafDir(treeUri, parentDocId, entry.name)
                    ?: error("Cannot create subfolder ${entry.name} in SAF destination")
                uploadDirContentsToSaf(treeUri, childDirId, entry)
            } else if (entry.isFile) {
                val existing = findSafChild(treeUri, parentDocId, entry.name)
                val docUri = existing ?: DocumentsContract.createDocument(
                    resolver, parentUri, "application/octet-stream", entry.name
                )
                if (docUri != null) {
                    resolver.openOutputStream(docUri, "wt")?.use { out ->
                        FileInputStream(entry).use { it.copyTo(out, 64 * 1024) }
                    }
                }
            }
        }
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
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val pkgDocId = listSafDirs(treeUri, rootDocId).firstOrNull { it.first == pkg }?.second
            ?: error("Remote package folder missing")
        val instDocId = listSafDirs(treeUri, pkgDocId).firstOrNull { it.first == inst }?.second
            ?: error("Remote snapshot folder missing")
        pullSafDirContents(treeUri, instDocId, targetDir.canonicalFile, "")
    }

    private fun pullSafDirContents(treeUri: Uri, parentDocId: String, canonicalRoot: File, relPrefix: String) {
        val resolver = context.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val cid = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                val childRel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
                val destFile = RevSecurityGuards.requirePathUnderTarget(canonicalRoot, childRel)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    destFile.mkdirs()
                    pullSafDirContents(treeUri, cid, canonicalRoot, childRel)
                } else {
                    destFile.parentFile?.mkdirs()
                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cid)
                    resolver.openInputStream(fileUri)?.use { input ->
                        FileOutputStream(destFile).use { input.copyTo(it, 64 * 1024) }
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
            DocumentsContract.deleteDocument(
                context.contentResolver,
                DocumentsContract.buildDocumentUriUsingTree(treeUri, instDocId)
            )
        }.getOrDefault(false)
    }

    private fun listSafDirs(treeUri: Uri, parentDocId: String): List<Pair<String, String>> {
        val res = mutableListOf<Pair<String, String>>()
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
            DocumentsContract.createDocument(
                context.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name
            )
        }.getOrNull() ?: return null
        return DocumentsContract.getDocumentId(created)
    }
}
