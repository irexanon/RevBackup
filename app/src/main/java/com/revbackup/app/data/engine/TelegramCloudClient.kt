package com.revbackup.app.data.engine

import android.content.Context
import com.revbackup.app.data.model.TelegramBackupEntry
import com.revbackup.app.data.model.TelegramSessionState
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin HTTPS Telegram Bot API cloud vault transport.
 * Works across Standard, Shizuku, and Root modes without native blobs or external scripts.
 * Maintains a pinned `revbackup_index.json` catalog in the linked chat/channel so
 * backups can be listed and restored across reinstalls or devices.
 */
class TelegramCloudClient(private val context: Context) {

    companion object {
        const val MAX_PART_BYTES: Long = 45L * 1024L * 1024L // 45 MiB (Bot API upload limit is 50 MB)
        private const val INDEX_DOC_NAME = "revbackup_index.json"
        private const val CAPTION_TAG = "#revbackup"
        private val BOT_TOKEN_REGEX = Regex("""^\d{5,15}:[A-Za-z0-9_-]{20,}$""")

        fun isValidBotToken(raw: String): Boolean = BOT_TOKEN_REGEX.matches(raw.trim())

        fun normalizeChatId(raw: String): String {
            var v = raw.trim()
            if (v.isEmpty()) return ""
            v = v.removePrefix("https://t.me/").removePrefix("http://t.me/").removePrefix("t.me/")
            v = v.substringBefore('/').substringBefore('?').trim()
            if (v.isEmpty()) return ""
            if (v.startsWith("@")) return v
            if (v.matches(Regex("""^-?\d+$"""))) return v
            return "@$v"
        }

        fun maskBotToken(token: String): String {
            val t = token.trim()
            val colon = t.indexOf(':')
            if (colon <= 0 || t.length < colon + 8) return if (t.isBlank()) "" else "***"
            val idPart = t.substring(0, colon)
            val secretPart = t.substring(colon + 1)
            return "$idPart:${secretPart.take(3)}***${secretPart.takeLast(3)}"
        }

        fun buildBotApiUrl(token: String, method: String): String =
            "https://api.telegram.org/bot${token.trim()}/$method"

        fun buildFileDownloadUrl(token: String, filePath: String): String =
            "https://api.telegram.org/file/bot${token.trim()}/${filePath.trimStart('/')}"

        fun computePartCount(totalBytes: Long, maxPartBytes: Long = MAX_PART_BYTES): Int {
            if (totalBytes <= 0L) return 1
            return ((totalBytes + maxPartBytes - 1L) / maxPartBytes).toInt()
        }

        fun formatBackupCaption(name: String, sizeBytes: Long, partIndex: Int, totalParts: Int): String {
            val partTag = if (totalParts > 1) " [part $partIndex/$totalParts]" else ""
            return "$CAPTION_TAG $name$partTag (${LocalNativeEngine.formatBytes(sizeBytes)})"
        }

        fun sanitizeArchiveName(raw: String): String =
            raw.replace(Regex("""[^A-Za-z0-9._-]"""), "_").trim('_').ifBlank { "backup" }
    }

    private data class StoredSession(
        val botToken: String,
        val chatId: String,
        val botUsername: String,
        val channelDisplay: String
    )

    private val sessionFile: File
        get() = File(context.filesDir, "rev_telegram_session.json")

    private val indexFile: File
        get() = File(context.filesDir, "rev_telegram_index.json")

    fun isConnected(): Boolean = readStoredSession() != null

    private fun readStoredSession(): StoredSession? = runCatching {
        if (!sessionFile.exists()) return null
        val o = JSONObject(sessionFile.readText())
        val token = o.optString("bot_token", "")
        val chatId = o.optString("chat_id", "")
        if (!isValidBotToken(token) || chatId.isBlank()) return null
        StoredSession(
            botToken = token,
            chatId = chatId,
            botUsername = o.optString("bot_username", ""),
            channelDisplay = o.optString("channel_display", chatId)
        )
    }.getOrNull()

    private fun saveStoredSession(session: StoredSession) {
        val o = JSONObject()
            .put("bot_token", session.botToken)
            .put("chat_id", session.chatId)
            .put("bot_username", session.botUsername)
            .put("channel_display", session.channelDisplay)
        val tmp = File(sessionFile.parentFile, "${sessionFile.name}.tmp")
        tmp.writeText(o.toString(2))
        tmp.renameTo(sessionFile)
    }

    fun loadSession(): TelegramSessionState {
        val stored = readStoredSession() ?: return TelegramSessionState()
        return TelegramSessionState(
            loggedIn = true,
            userDisplay = if (stored.botUsername.isNotBlank()) "@${stored.botUsername}" else "Telegram Bot",
            channelDisplay = stored.channelDisplay,
            botTokenMask = maskBotToken(stored.botToken),
            chatId = stored.chatId
        )
    }

    suspend fun detectChatFromUpdates(botToken: String): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val token = botToken.trim()
            require(isValidBotToken(token)) { "Invalid Telegram Bot Token format (expected 123456:ABC...)." }
            val resp = apiGetJson(token, "getUpdates?limit=30")
            val updates = resp.optJSONArray("result") ?: JSONArray()
            for (i in updates.length() - 1 downTo 0) {
                val u = updates.optJSONObject(i) ?: continue
                val chat = u.optJSONObject("channel_post")?.optJSONObject("chat")
                    ?: u.optJSONObject("message")?.optJSONObject("chat")
                    ?: u.optJSONObject("edited_message")?.optJSONObject("chat")
                    ?: u.optJSONObject("my_chat_member")?.optJSONObject("chat")
                    ?: continue
                val id = chat.opt("id")?.toString()?.trim().orEmpty()
                if (id.isBlank()) continue
                val title = chat.optString("title").ifBlank {
                    chat.optString("username").takeIf { it.isNotBlank() }?.let { "@$it" }
                        ?: listOf(chat.optString("first_name"), chat.optString("last_name"))
                            .filter { it.isNotBlank() }.joinToString(" ").ifBlank { id }
                }
                return@runCatching id to title
            }
            error("No recent chats found. Send /start to your bot or post a message in your channel first.")
        }
    }

    suspend fun connectBot(botToken: String, chatIdInput: String): Result<TelegramSessionState> = withContext(Dispatchers.IO) {
        runCatching {
            val token = botToken.trim()
            require(isValidBotToken(token)) { "Invalid Telegram Bot Token format from @BotFather." }
            val meResp = apiGetJson(token, "getMe")
            val me = meResp.getJSONObject("result")
            val botUsername = me.optString("username", "").ifBlank { me.optString("first_name", "RevBackupBot") }

            val resolvedChatId = if (chatIdInput.isNotBlank()) {
                normalizeChatId(chatIdInput)
            } else {
                detectChatFromUpdates(token).getOrElse {
                    error("Send /start to @$botUsername (or post in your channel where the bot is admin), then tap Detect Chat or enter @channel / -100... ID.")
                }.first
            }

            val encodedChat = URLEncoder.encode(resolvedChatId, "UTF-8")
            val chatResp = apiGetJson(token, "getChat?chat_id=$encodedChat")
            val chatObj = chatResp.getJSONObject("result")
            val canonicalChatId = chatObj.opt("id")?.toString()?.ifBlank { resolvedChatId } ?: resolvedChatId
            val channelTitle = chatObj.optString("title").ifBlank {
                chatObj.optString("username").takeIf { it.isNotBlank() }?.let { "@$it" }
                    ?: listOf(chatObj.optString("first_name"), chatObj.optString("last_name"))
                        .filter { it.isNotBlank() }.joinToString(" ").ifBlank { canonicalChatId }
            }

            val stored = StoredSession(
                botToken = token,
                chatId = canonicalChatId,
                botUsername = botUsername,
                channelDisplay = channelTitle
            )
            saveStoredSession(stored)

            // Sync remote pinned catalog if already present in this chat/channel
            syncCatalogFromPinnedMessage(stored, chatObj)

            loadSession()
        }
    }

    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val s = readStoredSession() ?: error("Telegram Cloud is not connected.")
            apiGetJson(s.botToken, "getMe")
            val encodedChat = URLEncoder.encode(s.chatId, "UTF-8")
            val chatResp = apiGetJson(s.botToken, "getChat?chat_id=$encodedChat")
            val chatObj = chatResp.getJSONObject("result")
            val title = chatObj.optString("title").ifBlank { s.channelDisplay }
            "Connected to Telegram (@${s.botUsername} -> $title)"
        }
    }

    suspend fun logout(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            sessionFile.delete()
            indexFile.delete()
            true
        }.getOrDefault(false)
    }

    suspend fun uploadBackupDir(subFolder: String, localDir: File): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val s = readStoredSession() ?: error("Telegram Cloud is not connected.")
            require(localDir.exists() && localDir.isDirectory) { "Backup folder missing: ${localDir.absolutePath}" }

            val cleanSub = subFolder.trim('/').ifBlank { "apps" }
            val instName = localDir.name.ifBlank { "snapshot" }
            val displayRef = "$cleanSub/$instName"
            val baseArchiveName = "${sanitizeArchiveName(cleanSub)}__${sanitizeArchiveName(instName)}.revtg.zip"

            val tempDir = File(context.cacheDir, "tg_up_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val bundleZip = File(tempDir, baseArchiveName)
                zipDirectoryContents(localDir, bundleZip)
                val totalBytes = bundleZip.length().coerceAtLeast(1L)

                val partFiles = splitFileForUpload(bundleZip, tempDir, baseArchiveName)
                val uploadedMessageIds = mutableListOf<String>()
                val uploadedFileIds = mutableListOf<String>()

                partFiles.forEachIndexed { idx, partFile ->
                    val caption = formatBackupCaption(displayRef, totalBytes, idx + 1, partFiles.size)
                    val msgObj = apiUploadDocument(s.botToken, s.chatId, partFile, caption)
                    val msgId = msgObj.opt("message_id")?.toString().orEmpty()
                    val docId = msgObj.optJSONObject("document")?.optString("file_id").orEmpty()
                    if (msgId.isNotBlank()) uploadedMessageIds.add(msgId)
                    if (docId.isNotBlank()) uploadedFileIds.add(docId)
                }

                val isoNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.format(Date())

                val entry = TelegramBackupEntry(
                    messageId = uploadedMessageIds.firstOrNull().orEmpty(),
                    name = displayRef,
                    sizeBytes = totalBytes,
                    date = isoNow,
                    fileId = uploadedFileIds.firstOrNull().orEmpty(),
                    subFolder = cleanSub,
                    partMessageIds = uploadedMessageIds,
                    partFileIds = uploadedFileIds
                )

                val existing = readLocalIndex().filterNot { it.name == displayRef && it.messageId == entry.messageId }
                val updated = listOf(entry) + existing
                writeLocalIndex(updated)
                pushAndPinIndex(s, updated)

                "Uploaded $displayRef (${partFiles.size} part${if (partFiles.size == 1) "" else "s"}) to Telegram"
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    suspend fun listBackups(): List<TelegramBackupEntry> = withContext(Dispatchers.IO) {
        val s = readStoredSession() ?: return@withContext emptyList()
        runCatching {
            val encodedChat = URLEncoder.encode(s.chatId, "UTF-8")
            val chatResp = apiGetJson(s.botToken, "getChat?chat_id=$encodedChat")
            val chatObj = chatResp.optJSONObject("result")
            if (chatObj != null) {
                syncCatalogFromPinnedMessage(s, chatObj)
            }
        }
        readLocalIndex().sortedByDescending { it.date }
    }

    suspend fun pullBackup(entry: TelegramBackupEntry, targetLocalRoot: File): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val s = readStoredSession() ?: error("Telegram Cloud is not connected.")
            val partIds = entry.partFileIds.ifEmpty {
                listOfNotNull(entry.fileId.takeIf { it.isNotBlank() })
            }
            require(partIds.isNotEmpty()) { "Backup '${entry.name}' has no downloadable Telegram file_id." }

            val tempDir = File(context.cacheDir, "tg_dl_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val mergedZip = File(tempDir, "bundle.zip")
                BufferedOutputStream(FileOutputStream(mergedZip)).use { out ->
                    for (fid in partIds) {
                        val fileInfo = apiGetJson(s.botToken, "getFile?file_id=${URLEncoder.encode(fid, "UTF-8")}")
                            .getJSONObject("result")
                        val filePath = fileInfo.optString("file_path")
                        require(filePath.isNotBlank()) { "Telegram did not return file_path for file_id=$fid" }
                        downloadUrlToStream(buildFileDownloadUrl(s.botToken, filePath), out)
                    }
                }

                val subParts = entry.name.trim('/').split('/').filter { it.isNotBlank() }
                val destDir = if (subParts.size >= 2) {
                    File(File(targetLocalRoot, subParts.dropLast(1).joinToString("/")), subParts.last())
                } else {
                    File(File(targetLocalRoot, entry.subFolder.ifBlank { "apps" }), sanitizeArchiveName(entry.name))
                }.apply { mkdirs() }

                unzipSafely(mergedZip, destDir)
                destDir
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    suspend fun deleteBackup(messageId: String): Boolean = withContext(Dispatchers.IO) {
        val s = readStoredSession() ?: return@withContext false
        runCatching {
            val current = readLocalIndex()
            val target = current.firstOrNull { it.messageId == messageId || it.partMessageIds.contains(messageId) }
            val msgIdsToDelete = target?.partMessageIds?.ifEmpty { listOf(messageId) } ?: listOf(messageId)

            for (mid in msgIdsToDelete) {
                if (mid.isBlank()) continue
                runCatching {
                    apiPostForm(s.botToken, "deleteMessage", mapOf("chat_id" to s.chatId, "message_id" to mid))
                }
            }

            val updated = current.filterNot { it.messageId == messageId || it.partMessageIds.contains(messageId) }
            writeLocalIndex(updated)
            runCatching { pushAndPinIndex(s, updated) }
            true
        }.getOrDefault(false)
    }

    private fun syncCatalogFromPinnedMessage(session: StoredSession, chatObj: JSONObject) {
        runCatching {
            val pinned = chatObj.optJSONObject("pinned_message") ?: return
            val doc = pinned.optJSONObject("document") ?: return
            if (doc.optString("file_name") != INDEX_DOC_NAME) return
            val fid = doc.optString("file_id")
            if (fid.isBlank()) return
            val fileInfo = apiGetJson(session.botToken, "getFile?file_id=${URLEncoder.encode(fid, "UTF-8")}")
                .optJSONObject("result") ?: return
            val filePath = fileInfo.optString("file_path")
            if (filePath.isBlank()) return
            val tmp = File(context.cacheDir, "tg_idx_${System.currentTimeMillis()}.json")
            try {
                BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                    downloadUrlToStream(buildFileDownloadUrl(session.botToken, filePath), out)
                }
                val remoteEntries = parseIndexJson(tmp.readText())
                val localEntries = readLocalIndex()
                val merged = (remoteEntries + localEntries)
                    .distinctBy { "${it.messageId}:${it.name}" }
                    .sortedByDescending { it.date }
                if (merged.isNotEmpty()) writeLocalIndex(merged)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun pushAndPinIndex(session: StoredSession, entries: List<TelegramBackupEntry>) {
        runCatching {
            val tmp = File(context.cacheDir, INDEX_DOC_NAME)
            tmp.writeText(serializeIndexJson(entries))
            try {
                val msgObj = apiUploadDocument(
                    session.botToken,
                    session.chatId,
                    tmp,
                    "RevBackup cloud index (${entries.size} entries)"
                )
                val msgId = msgObj.opt("message_id")?.toString().orEmpty()
                if (msgId.isNotBlank()) {
                    runCatching {
                        apiPostForm(
                            session.botToken,
                            "pinChatMessage",
                            mapOf(
                                "chat_id" to session.chatId,
                                "message_id" to msgId,
                                "disable_notification" to "true"
                            )
                        )
                    }
                }
            } finally {
                tmp.delete()
            }
        }
    }

    private fun readLocalIndex(): List<TelegramBackupEntry> = runCatching {
        if (!indexFile.exists()) return emptyList()
        parseIndexJson(indexFile.readText())
    }.getOrDefault(emptyList())

    private fun writeLocalIndex(entries: List<TelegramBackupEntry>) {
        val tmp = File(indexFile.parentFile, "${indexFile.name}.tmp")
        tmp.writeText(serializeIndexJson(entries))
        tmp.renameTo(indexFile)
    }

    private fun parseIndexJson(raw: String): List<TelegramBackupEntry> {
        val arr = JSONObject(raw).optJSONArray("entries") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val msgIdsArr = o.optJSONArray("part_message_ids")
            val fileIdsArr = o.optJSONArray("part_file_ids")
            val msgIds = if (msgIdsArr != null) (0 until msgIdsArr.length()).map { msgIdsArr.optString(it) }.filter { it.isNotBlank() } else emptyList()
            val fileIds = if (fileIdsArr != null) (0 until fileIdsArr.length()).map { fileIdsArr.optString(it) }.filter { it.isNotBlank() } else emptyList()
            TelegramBackupEntry(
                messageId = o.optString("message_id"),
                name = o.optString("name"),
                sizeBytes = o.optLong("size_bytes", 0L),
                date = o.optString("date"),
                fileId = o.optString("file_id", fileIds.firstOrNull().orEmpty()),
                subFolder = o.optString("sub_folder", "apps"),
                partMessageIds = msgIds,
                partFileIds = fileIds
            )
        }
    }

    private fun serializeIndexJson(entries: List<TelegramBackupEntry>): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("message_id", e.messageId)
                    .put("name", e.name)
                    .put("size_bytes", e.sizeBytes)
                    .put("date", e.date)
                    .put("file_id", e.fileId)
                    .put("sub_folder", e.subFolder)
                    .put("part_message_ids", JSONArray(e.partMessageIds))
                    .put("part_file_ids", JSONArray(e.partFileIds))
            )
        }
        return JSONObject().put("version", 1).put("entries", arr).toString(2)
    }

    private fun zipDirectoryContents(sourceDir: File, outZip: File) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
            val rootPath = sourceDir.canonicalPath
            sourceDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
                if (rel.isBlank()) return@forEach
                zos.putNextEntry(ZipEntry(rel))
                BufferedInputStream(FileInputStream(f)).use { it.copyTo(zos, 64 * 1024) }
                zos.closeEntry()
            }
        }
    }

    private fun splitFileForUpload(zipFile: File, tempDir: File, baseName: String): List<File> {
        val len = zipFile.length()
        if (len <= MAX_PART_BYTES) return listOf(zipFile)
        val parts = mutableListOf<File>()
        val buf = ByteArray(64 * 1024)
        BufferedInputStream(FileInputStream(zipFile)).use { input ->
            var partIdx = 1
            var remainingInPart = MAX_PART_BYTES
            var currentFile = File(tempDir, "$baseName.part${partIdx.toString().padStart(3, '0')}")
            var out = BufferedOutputStream(FileOutputStream(currentFile))
            parts.add(currentFile)
            try {
                while (true) {
                    val toRead = minOf(buf.size.toLong(), remainingInPart).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remainingInPart -= n
                    if (remainingInPart == 0L) {
                        out.close()
                        partIdx++
                        remainingInPart = MAX_PART_BYTES
                        currentFile = File(tempDir, "$baseName.part${partIdx.toString().padStart(3, '0')}")
                        out = BufferedOutputStream(FileOutputStream(currentFile))
                        parts.add(currentFile)
                    }
                }
            } finally {
                runCatching { out.close() }
            }
        }
        return parts.filter { it.exists() && it.length() > 0L }
    }

    private fun unzipSafely(zipFile: File, destDir: File) {
        val canonicalRoot = destDir.canonicalFile
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    val resolved = RevSecurityGuards.requirePathUnderTarget(canonicalRoot, entry.name)
                    resolved.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(resolved)).use { out ->
                        zis.copyTo(out, 64 * 1024)
                    }
                }
                zis.closeEntry()
            }
        }
    }

    private fun apiGetJson(token: String, methodAndQuery: String): JSONObject {
        val conn = (URL(buildBotApiUrl(token, methodAndQuery)).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20000
            readTimeout = 30000
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.readText().orEmpty()
            val obj = JSONObject(body.ifBlank { "{}" })
            if (code !in 200..299 || !obj.optBoolean("ok", false)) {
                error(obj.optString("description").ifBlank { "Telegram API HTTP $code" })
            }
            obj
        } finally {
            conn.disconnect()
        }
    }

    private fun apiPostForm(token: String, method: String, params: Map<String, String>): JSONObject {
        val conn = (URL(buildBotApiUrl(token, method)).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
        }
        return try {
            val encoded = params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            conn.outputStream.use { it.write(encoded.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.readText().orEmpty()
            val obj = JSONObject(body.ifBlank { "{}" })
            if (code !in 200..299 || !obj.optBoolean("ok", false)) {
                error(obj.optString("description").ifBlank { "Telegram API HTTP $code" })
            }
            obj
        } finally {
            conn.disconnect()
        }
    }

    private fun apiUploadDocument(token: String, chatId: String, file: File, caption: String): JSONObject {
        val boundary = "----RevBackupBoundary${System.currentTimeMillis()}"
        val conn = (URL(buildBotApiUrl(token, "sendDocument")).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30000
            readTimeout = 120000
            doOutput = true
            setChunkedStreamingMode(64 * 1024)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        return try {
            BufferedOutputStream(conn.outputStream).use { out ->
                val writer = PrintWriter(OutputStreamWriter(out, Charsets.UTF_8), true)
                fun writeTextPart(name: String, value: String) {
                    writer.append("--$boundary\r\n")
                    writer.append("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                    writer.append("$value\r\n")
                    writer.flush()
                }
                writeTextPart("chat_id", chatId)
                writeTextPart("caption", caption)
                writer.append("--$boundary\r\n")
                writer.append("Content-Disposition: form-data; name=\"document\"; filename=\"${file.name}\"\r\n")
                writer.append("Content-Type: application/octet-stream\r\n\r\n")
                writer.flush()
                BufferedInputStream(FileInputStream(file)).use { it.copyTo(out, 64 * 1024) }
                out.flush()
                writer.append("\r\n--$boundary--\r\n")
                writer.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.readText().orEmpty()
            val obj = JSONObject(body.ifBlank { "{}" })
            if (code !in 200..299 || !obj.optBoolean("ok", false)) {
                error(obj.optString("description").ifBlank { "Telegram upload HTTP $code" })
            }
            obj.getJSONObject("result")
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadUrlToStream(urlStr: String, out: BufferedOutputStream) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 30000
            readTimeout = 120000
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code downloading Telegram file")
            BufferedInputStream(conn.inputStream).use { it.copyTo(out, 64 * 1024) }
        } finally {
            conn.disconnect()
        }
    }
}
