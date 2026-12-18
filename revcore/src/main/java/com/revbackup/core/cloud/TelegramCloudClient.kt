package com.revbackup.core.cloud

import android.content.Context
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevSecretBox
import com.revbackup.core.model.TelegramBackupEntry
import com.revbackup.core.model.TelegramSessionState
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin HTTPS Telegram Bot API cloud vault transport.
 * Works across Standard, Shizuku, and Root modes without native blobs or external scripts.
 * Maintains a pinned `revbackup_index.json` catalog in the linked chat/channel so
 * backups can be listed and restored across reinstalls or devices.
 */
class TelegramCloudClient(private val context: Context) {

    companion object {
        // Telegram Bot API sendDocument supports 50 MB, but getFile has a hard 20 MB download limit.
        // 19 MiB ensures every uploaded part can be cleanly downloaded and reassembled via getFile.
        const val MAX_PART_BYTES: Long = 19L * 1024L * 1024L
        private const val SESSION_AAD = "telegram_session_v1"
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
            return "$CAPTION_TAG $name$partTag (${com.revbackup.core.api.RevFormatters.formatBytes(sizeBytes)})"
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
        val raw = RevSecretBox.readSecretFile(
            target = sessionFile,
            fallbackRootDir = context.filesDir,
            aad = SESSION_AAD,
            autoMigratePlaintext = true
        )
        if (raw.isBlank()) return null
        val o = JSONObject(raw)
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
        RevSecretBox.writeSecretFile(
            target = sessionFile,
            plaintext = o.toString(2),
            fallbackRootDir = context.filesDir,
            aad = SESSION_AAD
        )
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
            val resp = TelegramApiTransport.apiGetJson(token, "getUpdates?limit=30")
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
            val meResp = TelegramApiTransport.apiGetJson(token, "getMe")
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
            val chatResp = TelegramApiTransport.apiGetJson(token, "getChat?chat_id=$encodedChat")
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
            TelegramApiTransport.apiGetJson(s.botToken, "getMe")
            val encodedChat = URLEncoder.encode(s.chatId, "UTF-8")
            val chatResp = TelegramApiTransport.apiGetJson(s.botToken, "getChat?chat_id=$encodedChat")
            val chatObj = chatResp.getJSONObject("result")
            val title = chatObj.optString("title").ifBlank { s.channelDisplay }
            "Connected to Telegram (@${s.botUsername} -> $title)"
        }
    }

    suspend fun logout(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            RevSecretBox.secureZeroAndDelete(sessionFile)
            RevSecretBox.secureZeroAndDelete(indexFile)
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
                TelegramApiTransport.zipDirectoryContents(localDir, bundleZip)
                val totalBytes = bundleZip.length().coerceAtLeast(1L)

                val partFiles = TelegramApiTransport.splitFileForUpload(bundleZip, tempDir, baseArchiveName, MAX_PART_BYTES)
                val uploadedMessageIds = mutableListOf<String>()
                val uploadedFileIds = mutableListOf<String>()

                partFiles.forEachIndexed { idx, partFile ->
                    val caption = formatBackupCaption(displayRef, totalBytes, idx + 1, partFiles.size)
                    val msgObj = TelegramApiTransport.apiUploadDocument(s.botToken, s.chatId, partFile, caption)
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
            val chatResp = TelegramApiTransport.apiGetJson(s.botToken, "getChat?chat_id=$encodedChat")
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
                        val fileInfo = TelegramApiTransport.apiGetJson(s.botToken, "getFile?file_id=${URLEncoder.encode(fid, "UTF-8")}")
                            .getJSONObject("result")
                        val filePath = fileInfo.optString("file_path")
                        require(filePath.isNotBlank()) { "Telegram did not return file_path for file_id=$fid" }
                        TelegramApiTransport.downloadUrlToStream(buildFileDownloadUrl(s.botToken, filePath), out)
                    }
                }

                val canonicalRoot = targetLocalRoot.canonicalFile
                val subParts = entry.name.trim('/').split('/').filter { it.isNotBlank() }
                val relPath = if (subParts.size >= 2) {
                    subParts.joinToString("/")
                } else {
                    val safeSub = RevSecurityGuards.sanitizeArchiveEntry(entry.subFolder.ifBlank { "apps" }) ?: "apps"
                    "$safeSub/${sanitizeArchiveName(entry.name)}"
                }
                val destDir = RevSecurityGuards.requirePathUnderTarget(canonicalRoot, relPath).apply { mkdirs() }

                TelegramApiTransport.unzipSafely(mergedZip, destDir)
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
                    TelegramApiTransport.apiPostForm(s.botToken, "deleteMessage", mapOf("chat_id" to s.chatId, "message_id" to mid))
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
            val fileInfo = TelegramApiTransport.apiGetJson(session.botToken, "getFile?file_id=${URLEncoder.encode(fid, "UTF-8")}")
                .optJSONObject("result") ?: return
            val filePath = fileInfo.optString("file_path")
            if (filePath.isBlank()) return
            val tmp = File(context.cacheDir, "tg_idx_${System.currentTimeMillis()}.json")
            try {
                BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                    TelegramApiTransport.downloadUrlToStream(buildFileDownloadUrl(session.botToken, filePath), out)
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
                val msgObj = TelegramApiTransport.apiUploadDocument(
                    session.botToken,
                    session.chatId,
                    tmp,
                    "RevBackup cloud index (${entries.size} entries)"
                )
                val msgId = msgObj.opt("message_id")?.toString().orEmpty()
                if (msgId.isNotBlank()) {
                    runCatching {
                        TelegramApiTransport.apiPostForm(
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
        indexFile.parentFile?.mkdirs()
        val tmp = File(indexFile.parentFile, ".${indexFile.name}.${System.nanoTime()}.tmp")
        tmp.writeText(serializeIndexJson(entries), Charsets.UTF_8)
        RevPosixFs.atomicReplaceFile(tmp, indexFile)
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

}
