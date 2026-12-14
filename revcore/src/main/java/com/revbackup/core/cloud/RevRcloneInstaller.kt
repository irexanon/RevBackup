package com.revbackup.core.cloud

import android.content.Context
import android.os.Build
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.privilege.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Downloads, verifies, and installs the official rclone binary for the current CPU ABI.
 * Prefers official Android API-21+ builds from beta.rclone.org (native Android DNS/Bionic),
 * falling back to official static Linux builds from downloads.rclone.org.
 */
internal object RevRcloneInstaller {

    data class InstallOutcome(
        val binaryPath: String,
        val versionLine: String,
        val archLabel: String,
        val executableVerified: Boolean
    )

    private data class CandidateUrl(
        val url: String,
        val isZip: Boolean,
        val sourceLabel: String
    )

    private fun resolveAbiAndUrls(): Pair<String, List<CandidateUrl>> {
        val abis = Build.SUPPORTED_ABIS.map { it.lowercase() }
        val primary = abis.firstOrNull().orEmpty()
        return when {
            primary.contains("arm64") || abis.any { it.contains("arm64") } -> {
                "arm64-v8a" to listOf(
                    CandidateUrl(
                        "https://beta.rclone.org/test/testbuilds-latest/rclone-android-21-armv8a.gz",
                        isZip = false,
                        sourceLabel = "rclone Android ARM64"
                    ),
                    CandidateUrl(
                        "https://downloads.rclone.org/rclone-current-linux-arm64.zip",
                        isZip = true,
                        sourceLabel = "rclone Linux ARM64"
                    )
                )
            }
            primary.contains("armeabi") || abis.any { it.contains("armeabi") } -> {
                "armeabi-v7a" to listOf(
                    CandidateUrl(
                        "https://beta.rclone.org/test/testbuilds-latest/rclone-android-21-armv7a.gz",
                        isZip = false,
                        sourceLabel = "rclone Android ARMv7"
                    ),
                    CandidateUrl(
                        "https://downloads.rclone.org/rclone-current-linux-arm-v7.zip",
                        isZip = true,
                        sourceLabel = "rclone Linux ARMv7"
                    )
                )
            }
            primary.contains("x86_64") || abis.any { it.contains("x86_64") } -> {
                "x86_64" to listOf(
                    CandidateUrl(
                        "https://beta.rclone.org/test/testbuilds-latest/rclone-android-21-x64.gz",
                        isZip = false,
                        sourceLabel = "rclone Android x86_64"
                    ),
                    CandidateUrl(
                        "https://downloads.rclone.org/rclone-current-linux-amd64.zip",
                        isZip = true,
                        sourceLabel = "rclone Linux x86_64"
                    )
                )
            }
            else -> {
                "x86" to listOf(
                    CandidateUrl(
                        "https://beta.rclone.org/test/testbuilds-latest/rclone-android-21-x86.gz",
                        isZip = false,
                        sourceLabel = "rclone Android x86"
                    ),
                    CandidateUrl(
                        "https://downloads.rclone.org/rclone-current-linux-386.zip",
                        isZip = true,
                        sourceLabel = "rclone Linux x86"
                    )
                )
            }
        }
    }

    suspend fun install(
        context: Context,
        isRooted: Boolean,
        onProgress: (percent: Int, message: String) -> Unit
    ): Result<InstallOutcome> = withContext(Dispatchers.IO) {
        val (arch, candidates) = resolveAbiAndUrls()
        val binDir = File(context.filesDir, "bin").apply { mkdirs() }
        val localBin = File(binDir, "rclone")
        val tmpExtracted = File(context.cacheDir, "rclone_extracted.tmp")
        val tmpArchive = File(context.cacheDir, "rclone_download.tmp")

        var lastError: Throwable? = null
        var extractedOk = false
        var usedLabel = arch

        for (candidate in candidates) {
            onProgress(10, "Downloading ${candidate.sourceLabel} ($arch)…")
            val dlRes = runCatching {
                downloadFile(candidate.url, tmpArchive) { pct ->
                    val scaled = 10 + (pct * 0.65f).toInt().coerceIn(0, 65)
                    onProgress(scaled, "Downloading ${candidate.sourceLabel} ($pct%)…")
                }
                onProgress(78, "Extracting rclone binary…")
                if (candidate.isZip) {
                    extractBinaryFromZip(tmpArchive, tmpExtracted)
                } else {
                    extractBinaryFromGzip(tmpArchive, tmpExtracted)
                }
                verifyElfBinary(tmpExtracted)
                usedLabel = candidate.sourceLabel
            }
            if (dlRes.isSuccess) {
                extractedOk = true
                break
            } else {
                lastError = dlRes.exceptionOrNull()
            }
        }

        tmpArchive.delete()

        if (!extractedOk) {
            tmpExtracted.delete()
            return@withContext Result.failure(
                lastError ?: IllegalStateException("Failed to download rclone for $arch")
            )
        }

        onProgress(86, "Installing rclone…")
        if (localBin.exists()) localBin.delete()
        if (!tmpExtracted.renameTo(localBin)) {
            tmpExtracted.copyTo(localBin, overwrite = true)
            tmpExtracted.delete()
        }
        localBin.setReadable(true, false)
        localBin.setExecutable(true, false)

        var activePath = localBin.absolutePath
        var versionLine = ""
        var verified = false

        if (isRooted) {
            onProgress(92, "Configuring root permissions for rclone…")
            val rootBinDir = "/data/adb/revbackup/bin"
            val rootBinPath = "$rootBinDir/rclone"
            val qSrc = RootShell.shellSingleQuote(localBin.absolutePath)
            val installRes = RootShell.execRoot(
                "mkdir -p $rootBinDir && cp $qSrc $rootBinPath && chmod 0755 $rootBinPath && chown 0:0 $rootBinPath",
                timeoutSec = 15
            )
            if (installRes.ok) {
                activePath = rootBinPath
                val verDaemon = RevDaemonClient.runRclone(
                    context, RevDaemonClient.Backend.ROOT, "", listOf("version"), 15
                )
                val out = verDaemon.optString("output")
                if (verDaemon.optInt("exitCode", -1) == 0 && out.contains("rclone", ignoreCase = true)) {
                    versionLine = out.lineSequence().firstOrNull()?.trim().orEmpty()
                    verified = true
                }
            }
        }

        if (!verified) {
            // Try direct execution for non-root or fallback root check
            val directRes = runCatching {
                val pb = ProcessBuilder(localBin.absolutePath, "version").redirectErrorStream(true)
                pb.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
                val proc = pb.start()
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                val code = proc.waitFor()
                code to text
            }.getOrNull()
            if (directRes != null && directRes.first == 0 && directRes.second.contains("rclone", ignoreCase = true)) {
                versionLine = directRes.second.lineSequence().firstOrNull()?.trim().orEmpty()
                verified = true
            }
        }

        if (isRooted && !verified) {
            val rootVer = RootShell.execRoot("${RootShell.shellSingleQuote(activePath)} version", timeoutSec = 10)
            if (rootVer.ok && rootVer.stdout.contains("rclone", ignoreCase = true)) {
                versionLine = rootVer.stdout.lineSequence().firstOrNull()?.trim().orEmpty()
                verified = true
            }
        }

        onProgress(100, if (verified) "Installed $versionLine" else "Installed rclone binary ($arch)")
        Result.success(
            InstallOutcome(
                binaryPath = activePath,
                versionLine = versionLine.ifBlank { "$usedLabel ($arch)" },
                archLabel = arch,
                executableVerified = verified
            )
        )
    }

    private fun downloadFile(
        urlString: String,
        dest: File,
        onPercent: (Int) -> Unit
    ) {
        var currentUrl = urlString
        var conn: HttpURLConnection? = null
        var redirects = 0
        while (redirects < 6) {
            val url = URL(currentUrl)
            require(url.protocol.equals("https", ignoreCase = true)) { "Only HTTPS downloads are allowed" }
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 45_000
                setRequestProperty("User-Agent", "RevBackup/2.7 Android")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (loc.isBlank()) error("Redirect without Location header ($code)")
                currentUrl = URL(url, loc).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                error("Download failed with HTTP $code")
            }
            break
        }
        val activeConn = conn ?: error("Unable to open download connection")
        try {
            val total = activeConn.contentLengthLong
            var downloaded = 0L
            var lastReportedPct = -1
            dest.parentFile?.mkdirs()
            BufferedInputStream(activeConn.inputStream, 64 * 1024).use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct && (pct % 5 == 0 || pct == 100)) {
                                lastReportedPct = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
            if (downloaded < 1024 * 1024L) {
                error("Downloaded archive too small ($downloaded bytes)")
            }
        } finally {
            activeConn.disconnect()
        }
    }

    private fun extractBinaryFromGzip(gzFile: File, outFile: File) {
        GZIPInputStream(BufferedInputStream(FileInputStream(gzFile), 64 * 1024)).use { gz ->
            FileOutputStream(outFile).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = gz.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
            }
        }
    }

    private fun extractBinaryFromZip(zipFile: File, outFile: File) {
        var found = false
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 64 * 1024)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.replace('\\', '/')
                if (!entry.isDirectory && !name.contains("..") && (name == "rclone" || name.endsWith("/rclone"))) {
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = zis.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                        }
                    }
                    found = true
                    break
                }
                zis.closeEntry()
            }
        }
        if (!found) error("rclone binary not found inside downloaded zip archive")
    }

    private fun verifyElfBinary(file: File) {
        if (!file.exists() || file.length() < 1024 * 1024L) {
            error("Extracted rclone binary is invalid or incomplete")
        }
        val magic = ByteArray(4)
        FileInputStream(file).use { it.read(magic) }
        val isElf = magic[0] == 0x7F.toByte() &&
            magic[1] == 'E'.code.toByte() &&
            magic[2] == 'L'.code.toByte() &&
            magic[3] == 'F'.code.toByte()
        if (!isElf) error("Downloaded file is not a valid Android/Linux ELF binary")
    }
}
