package com.revbackup.core.cloud

import com.revbackup.core.archive.RevPosixFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Multi-connection parallel HTTP Byte-Range cloud downloader (Swift Backup parity).
 *
 * Probes remote file capabilities via `HEAD` (or 1-byte `Range` fallback):
 * - When `Accept-Ranges: bytes` is advertised and `Content-Length >= minParallelBytes` (default 2 MiB),
 *   splits the payload into [maxSegments] concurrent `Range: bytes=start-end` slices written directly
 *   into pre-allocated non-overlapping regions of a temporary file, then atomically renames into place.
 * - Falls back seamlessly to a single streaming `GET` for small payloads or servers without range support.
 */
object SegmentedCloudDownloader {
    private const val DEFAULT_MIN_PARALLEL_BYTES = 2L * 1024L * 1024L // 2 MiB
    private const val DEFAULT_MAX_SEGMENTS = 4
    private const val BUFFER_BYTES = 128 * 1024
    private const val MAX_REDIRECTS = 5

    data class DownloadStats(
        val bytesDownloaded: Long,
        val segmentsUsed: Int,
        val rangeSupported: Boolean
    )

    private data class RemoteProbe(
        val contentLength: Long,
        val rangeSupported: Boolean
    )

    suspend fun downloadToFile(
        urlStr: String,
        outFile: File,
        authHeader: String? = null,
        maxSegments: Int = DEFAULT_MAX_SEGMENTS,
        minParallelBytes: Long = DEFAULT_MIN_PARALLEL_BYTES,
        timeoutMs: Int = 45_000
    ): DownloadStats = withContext(Dispatchers.IO) {
        outFile.parentFile?.mkdirs()
        val tmpFile = File(outFile.parentFile ?: outFile.absoluteFile.parentFile, ".${outFile.name}.part_${System.nanoTime()}")
        var succeeded = false
        try {
            val probe = probeRemote(urlStr, authHeader, timeoutMs)
            val segments = if (probe.rangeSupported && probe.contentLength >= minParallelBytes && maxSegments > 1) {
                maxSegments.coerceIn(2, 8)
            } else {
                1
            }

            val stats = if (segments > 1) {
                val rangeResult = runCatching {
                    downloadSegmented(urlStr, tmpFile, authHeader, probe.contentLength, segments, timeoutMs)
                }
                rangeResult.getOrElse {
                    // Server advertised ranges or failed mid-slice; cleanly retry via single stream
                    downloadSingleStream(urlStr, tmpFile, authHeader, timeoutMs)
                }
            } else {
                downloadSingleStream(urlStr, tmpFile, authHeader, timeoutMs)
            }

            RevPosixFs.atomicReplaceFile(tmpFile, outFile)
            succeeded = true
            stats
        } finally {
            if (!succeeded) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun openConnection(
        urlStr: String,
        method: String,
        authHeader: String?,
        timeoutMs: Int,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        var currentUrl = URL(urlStr)
        var currentAuth = authHeader?.takeIf { it.isNotBlank() }
        if (currentAuth != null) {
            WebDavCloudClient.requireSecureTransportForAuth(currentUrl.toString(), hasAuth = true)
        }
        var hops = 0
        while (true) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("Accept-Encoding", "identity")
                if (!currentAuth.isNullOrBlank()) {
                    setRequestProperty("Authorization", currentAuth)
                }
                extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            if (code !in setOf(301, 302, 303, 307, 308)) {
                return conn
            }
            val location = conn.getHeaderField("Location").orEmpty().trim()
            conn.disconnect()
            if (location.isBlank() || hops >= MAX_REDIRECTS) {
                error("Redirect failed or exceeded $MAX_REDIRECTS hops for $urlStr (HTTP $code)")
            }
            val nextUrl = URL(currentUrl, location)
            if (!currentAuth.isNullOrBlank()) {
                if (currentUrl.protocol.equals("https", ignoreCase = true) &&
                    !nextUrl.protocol.equals("https", ignoreCase = true)
                ) {
                    throw SecurityException("ERR_INSECURE_REDIRECT: Blocked HTTPS to HTTP downgrade redirect with credentials")
                }
                WebDavCloudClient.requireSecureTransportForAuth(nextUrl.toString(), hasAuth = true)
                if (!currentUrl.authority.equals(nextUrl.authority, ignoreCase = true)) {
                    currentAuth = null
                }
            }
            currentUrl = nextUrl
            hops++
        }
    }

    private fun probeRemote(urlStr: String, authHeader: String?, timeoutMs: Int): RemoteProbe {
        return runCatching {
            val head = openConnection(urlStr, "HEAD", authHeader, timeoutMs)
            val code = head.responseCode
            val len = head.contentLengthLong
            val acceptRanges = head.getHeaderField("Accept-Ranges").orEmpty()
            head.disconnect()
            if (code in 200..299 && len > 0L) {
                if (acceptRanges.contains("bytes", ignoreCase = true)) {
                    return@runCatching RemoteProbe(len, true)
                }
                // Some WebDAV servers omit Accept-Ranges on HEAD; verify with a 1-byte Range probe
                val probeConn = openConnection(
                    urlStr, "GET", authHeader, timeoutMs,
                    extraHeaders = mapOf("Range" to "bytes=0-0")
                )
                val pCode = probeConn.responseCode
                val contentRange = probeConn.getHeaderField("Content-Range").orEmpty()
                runCatching { probeConn.inputStream?.close() }
                probeConn.disconnect()
                val totalFromRange = contentRange.substringAfter('/', "").trim().toLongOrNull() ?: len
                if (pCode == HttpURLConnection.HTTP_PARTIAL && totalFromRange > 0L) {
                    RemoteProbe(totalFromRange, true)
                } else {
                    RemoteProbe(len, false)
                }
            } else {
                RemoteProbe(-1L, false)
            }
        }.getOrDefault(RemoteProbe(-1L, false))
    }

    private suspend fun downloadSegmented(
        urlStr: String,
        tmpFile: File,
        authHeader: String?,
        totalLength: Long,
        segments: Int,
        timeoutMs: Int
    ): DownloadStats = coroutineScope {
        RandomAccessFile(tmpFile, "rw").use { raf ->
            raf.setLength(totalLength)
        }
        val chunkSize = totalLength / segments
        val tasks = (0 until segments).map { idx ->
            val start = idx * chunkSize
            val end = if (idx == segments - 1) totalLength - 1L else ((idx + 1) * chunkSize) - 1L
            async(Dispatchers.IO) {
                downloadSlice(urlStr, tmpFile, authHeader, start, end, timeoutMs)
            }
        }
        val totalRead = tasks.awaitAll().sum()
        if (totalRead != totalLength) {
            error("Segmented download length mismatch: expected $totalLength, got $totalRead")
        }
        DownloadStats(bytesDownloaded = totalRead, segmentsUsed = segments, rangeSupported = true)
    }

    private suspend fun downloadSlice(
        urlStr: String,
        tmpFile: File,
        authHeader: String?,
        startInclusive: Long,
        endInclusive: Long,
        timeoutMs: Int
    ): Long = coroutineScope {
        val expectedBytes = (endInclusive - startInclusive) + 1L
        val conn = openConnection(
            urlStr, "GET", authHeader, timeoutMs,
            extraHeaders = mapOf("Range" to "bytes=$startInclusive-$endInclusive")
        )
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_PARTIAL) {
                error("Server did not honor byte range ($startInclusive-$endInclusive): HTTP $code")
            }
            var written = 0L
            val buf = ByteArray(BUFFER_BYTES)
            BufferedInputStream(conn.inputStream, BUFFER_BYTES).use { input ->
                RandomAccessFile(tmpFile, "rw").use { raf ->
                    raf.seek(startInclusive)
                    while (written < expectedBytes) {
                        ensureActive()
                        val maxToRead = minOf(buf.size.toLong(), expectedBytes - written).toInt()
                        val n = input.read(buf, 0, maxToRead)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        written += n
                    }
                }
            }
            if (written != expectedBytes) {
                error("Incomplete slice ($startInclusive-$endInclusive): read $written of $expectedBytes")
            }
            written
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadSingleStream(
        urlStr: String,
        tmpFile: File,
        authHeader: String?,
        timeoutMs: Int
    ): DownloadStats {
        val conn = openConnection(urlStr, "GET", authHeader, timeoutMs)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("HTTP $code downloading $urlStr")
            }
            val expectedLen = conn.contentLengthLong
            var total = 0L
            val buf = ByteArray(BUFFER_BYTES)
            BufferedInputStream(conn.inputStream, BUFFER_BYTES).use { input ->
                BufferedOutputStream(FileOutputStream(tmpFile), BUFFER_BYTES).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        total += n
                    }
                }
            }
            if (expectedLen > 0L && total != expectedLen) {
                error("Incomplete download for $urlStr: expected $expectedLen bytes, got $total")
            }
            return DownloadStats(bytesDownloaded = total, segmentsUsed = 1, rangeSupported = false)
        } finally {
            conn.disconnect()
        }
    }
}
