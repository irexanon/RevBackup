package com.revbackup.core.cloud

import com.revbackup.core.security.RevSecurityGuards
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
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin HTTPS transport and safe archive/part splitter for [TelegramCloudClient].
 */
internal object TelegramApiTransport {
    private const val MAX_UNZIP_TOTAL_BYTES = 64L * 1024L * 1024L * 1024L // 64 GiB

    fun zipDirectoryContents(sourceDir: File, outZip: File) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
            val rootPath = sourceDir.canonicalPath
            sourceDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
                if (rel.isBlank()) return@forEach
                val entry = ZipEntry(rel).apply {
                    val mtime = f.lastModified()
                    if (mtime > 0L) time = mtime
                }
                zos.putNextEntry(entry)
                BufferedInputStream(FileInputStream(f)).use { it.copyTo(zos, 64 * 1024) }
                zos.closeEntry()
            }
        }
    }

    fun splitFileForUpload(zipFile: File, tempDir: File, baseName: String, maxPartBytes: Long): List<File> {
        val len = zipFile.length()
        if (len <= maxPartBytes) return listOf(zipFile)
        val parts = mutableListOf<File>()
        val buf = ByteArray(64 * 1024)
        BufferedInputStream(FileInputStream(zipFile)).use { input ->
            var partIdx = 1
            var remainingInPart = maxPartBytes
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
                        remainingInPart = maxPartBytes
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

    fun unzipSafely(zipFile: File, destDir: File) {
        val canonicalRoot = destDir.canonicalFile
        var totalExtracted = 0L
        val buf = ByteArray(64 * 1024)
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val entryTime = entry.time
                if (!entry.isDirectory) {
                    val resolved = RevSecurityGuards.requirePathUnderTarget(canonicalRoot, entry.name)
                    resolved.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(resolved)).use { out ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            totalExtracted += n
                            if (totalExtracted > MAX_UNZIP_TOTAL_BYTES) {
                                throw SecurityException("ERR_UNSAFE_ARCHIVE: Zip extraction exceeded 64 GiB safety ceiling")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    if (entryTime > 0L) {
                        runCatching { resolved.setLastModified(entryTime) }
                    }
                }
                zis.closeEntry()
            }
        }
    }

    fun apiGetJson(token: String, methodAndQuery: String): JSONObject {
        val conn = (URL(TelegramCloudClient.buildBotApiUrl(token, methodAndQuery)).openConnection() as HttpURLConnection).apply {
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

    fun apiPostForm(token: String, method: String, params: Map<String, String>): JSONObject {
        val conn = (URL(TelegramCloudClient.buildBotApiUrl(token, method)).openConnection() as HttpURLConnection).apply {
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

    fun apiUploadDocument(token: String, chatId: String, file: File, caption: String): JSONObject {
        val boundary = "----RevBackupBoundary${System.currentTimeMillis()}"
        val conn = (URL(TelegramCloudClient.buildBotApiUrl(token, "sendDocument")).openConnection() as HttpURLConnection).apply {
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

    fun downloadUrlToStream(urlStr: String, out: BufferedOutputStream) {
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
