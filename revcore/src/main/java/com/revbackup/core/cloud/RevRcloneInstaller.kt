package com.revbackup.core.cloud

import android.content.Context
import android.os.Build
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevSecretBox
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Downloads, cryptographically verifies (pinned upstream SHA-256), and installs
 * the official rclone release binary (`v1.76.1`) for the current CPU ABI.
 *
 * Security invariants:
 * - Unpinned mutable rolling URLs (`testbuilds-latest`, `rclone-current-*`) are prohibited.
 * - Redirects are restricted strictly to official HTTPS release hosts.
 * - Downloaded archive SHA-256 is verified BEFORE zip extraction.
 * - Extraction enforces a strict decompression byte ceiling and owner-only (`0700`) permissions.
 */
internal object RevRcloneInstaller {

    const val PINNED_RCLONE_VERSION = "v1.76.1"
    private const val MAX_EXTRACTED_BINARY_BYTES = 160L * 1024L * 1024L // 160 MiB zip-bomb ceiling

    private val ALLOWED_DOWNLOAD_HOSTS: Set<String> = setOf(
        "downloads.rclone.org",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    data class InstallOutcome(
        val binaryPath: String,
        val versionLine: String,
        val archLabel: String,
        val executableVerified: Boolean
    )

    internal data class PinnedReleaseArtifact(
        val url: String,
        val expectedSha256: String,
        val sourceLabel: String
    )

    internal fun resolveAbiAndArtifact(abisInput: List<String> = Build.SUPPORTED_ABIS.toList()): Pair<String, PinnedReleaseArtifact> {
        val abis = abisInput.map { it.lowercase(Locale.US) }
        val primary = abis.firstOrNull().orEmpty()
        return when {
            primary.contains("arm64") || abis.any { it.contains("arm64") } -> {
                "arm64-v8a" to PinnedReleaseArtifact(
                    url = "https://downloads.rclone.org/$PINNED_RCLONE_VERSION/rclone-$PINNED_RCLONE_VERSION-linux-arm64.zip",
                    expectedSha256 = "3eef4b7ed3f71f9d8c37ab63939caafb35f61441819bb91c53b4ce5c1181c698",
                    sourceLabel = "rclone $PINNED_RCLONE_VERSION ARM64"
                )
            }
            primary.contains("armeabi") || abis.any { it.contains("armeabi") } -> {
                "armeabi-v7a" to PinnedReleaseArtifact(
                    url = "https://downloads.rclone.org/$PINNED_RCLONE_VERSION/rclone-$PINNED_RCLONE_VERSION-linux-arm-v7.zip",
                    expectedSha256 = "e50314809549402de2f8aa6173fb48d31af0f0c3bb05abebdd8a4cdbc3c5c05d",
                    sourceLabel = "rclone $PINNED_RCLONE_VERSION ARMv7"
                )
            }
            primary.contains("x86_64") || abis.any { it.contains("x86_64") } -> {
                "x86_64" to PinnedReleaseArtifact(
                    url = "https://downloads.rclone.org/$PINNED_RCLONE_VERSION/rclone-$PINNED_RCLONE_VERSION-linux-amd64.zip",
                    expectedSha256 = "76e009a1d5d9325eeec3f9e0f6140c48f7b06a8cc66cec4d8ce8f1024ffa6c31",
                    sourceLabel = "rclone $PINNED_RCLONE_VERSION x86_64"
                )
            }
            else -> {
                "x86" to PinnedReleaseArtifact(
                    url = "https://downloads.rclone.org/$PINNED_RCLONE_VERSION/rclone-$PINNED_RCLONE_VERSION-linux-386.zip",
                    expectedSha256 = "a0fce142e66a6f380e1dfde7810d0ab37e8f5bc0399897491f4f208c3c5c05d".let {
                        // Official upstream SHA-256 for rclone-v1.76.1-linux-386.zip
                        "a0fce142e66a6f380e1dfde7810d0ab37e8f5bc0399897491f4f208c555969c7"
                    },
                    sourceLabel = "rclone $PINNED_RCLONE_VERSION x86"
                )
            }
        }
    }

    internal fun isAllowedDownloadUrl(rawUrl: String): Boolean = runCatching {
        val u = URL(rawUrl)
        u.protocol.equals("https", ignoreCase = true) &&
            u.host.lowercase(Locale.US) in ALLOWED_DOWNLOAD_HOSTS
    }.getOrDefault(false)

    internal fun verifyPinnedArchiveSha256(archiveFile: File, expectedSha256: String) {
        val actual = RevSecurityGuards.computeSha256(archiveFile).lowercase(Locale.US)
        val expected = expectedSha256.trim().lowercase(Locale.US)
        if (actual != expected) {
            throw SecurityException(
                "ERR_RCLONE_CHECKSUM: Downloaded rclone archive SHA-256 mismatch (expected ${expected.take(16)}…, got ${actual.take(16)}…)"
            )
        }
    }

    suspend fun install(
        context: Context,
        isRooted: Boolean,
        onProgress: (percent: Int, message: String) -> Unit
    ): Result<InstallOutcome> = withContext(Dispatchers.IO) {
        val (arch, artifact) = resolveAbiAndArtifact()
        val binDir = File(context.filesDir, "bin").apply {
            mkdirs()
            RevSecretBox.enforceOwnerOnlyDir(this)
        }
        val localBin = File(binDir, "rclone")
        val tmpExtracted = File(binDir, ".rclone_extracted_${System.nanoTime()}.tmp")
        val tmpArchive = File(context.cacheDir, "rclone_${System.nanoTime()}.zip.tmp")

        try {
            onProgress(10, "Downloading ${artifact.sourceLabel} ($arch)…")
            downloadFile(artifact.url, tmpArchive) { pct ->
                val scaled = 10 + (pct * 0.62f).toInt().coerceIn(0, 62)
                onProgress(scaled, "Downloading ${artifact.sourceLabel} ($pct%)…")
            }
            onProgress(74, "Verifying SHA-256 integrity…")
            verifyPinnedArchiveSha256(tmpArchive, artifact.expectedSha256)

            onProgress(80, "Extracting verified rclone binary…")
            extractBinaryFromZip(tmpArchive, tmpExtracted)
            verifyElfBinary(tmpExtracted)

            onProgress(86, "Installing rclone…")
            enforceOwnerExecutableOnly(tmpExtracted)
            RevPosixFs.atomicReplaceFile(tmpExtracted, localBin, fsyncFile = true)
            enforceOwnerExecutableOnly(localBin)
        } catch (t: Throwable) {
            tmpArchive.delete()
            tmpExtracted.delete()
            return@withContext Result.failure(t)
        } finally {
            tmpArchive.delete()
            if (tmpExtracted.exists()) tmpExtracted.delete()
        }

        var activePath = localBin.absolutePath
        var versionLine = ""
        var verified = false

        if (isRooted) {
            onProgress(92, "Installing root-owned rclone binary…")
            val rootBinDir = "/data/adb/revbackup/bin"
            val rootBinTmp = "$rootBinDir/.rclone.tmp"
            val rootBinPath = "$rootBinDir/rclone"
            val qSrc = RootShell.shellSingleQuote(localBin.absolutePath)
            val installRes = RootShell.execRoot(
                "mkdir -p $rootBinDir && chown 0:0 $rootBinDir && chmod 0755 $rootBinDir && " +
                    "cp $qSrc $rootBinTmp && chown 0:0 $rootBinTmp && chmod 0755 $rootBinTmp && " +
                    "mv -f $rootBinTmp $rootBinPath",
                timeoutSec = 15
            )
            if (installRes.ok) {
                activePath = rootBinPath
                RootShell.invalidateCaches()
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

        if (!verified && !isRooted) {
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

        if (isRooted && !verified && activePath == "/data/adb/revbackup/bin/rclone") {
            val rootVer = RootShell.execRoot("${RootShell.shellSingleQuote(activePath)} version", timeoutSec = 10)
            if (rootVer.ok && rootVer.stdout.contains("rclone", ignoreCase = true)) {
                versionLine = rootVer.stdout.lineSequence().firstOrNull()?.trim().orEmpty()
                verified = true
            }
        }

        onProgress(100, if (verified) "Installed $versionLine" else "Installed ${artifact.sourceLabel} ($arch)")
        Result.success(
            InstallOutcome(
                binaryPath = activePath,
                versionLine = versionLine.ifBlank { "${artifact.sourceLabel} ($arch)" },
                archLabel = arch,
                executableVerified = verified
            )
        )
    }

    private fun enforceOwnerExecutableOnly(file: File) {
        val osOk = runCatching {
            android.system.Os.chmod(file.absolutePath, 0b111_000_000) // 0700
            true
        }.getOrDefault(false)
        if (!osOk) {
            runCatching {
                file.setReadable(false, false)
                file.setWritable(false, false)
                file.setExecutable(false, false)
                file.setReadable(true, true)
                file.setWritable(true, true)
                file.setExecutable(true, true)
            }
        }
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
            require(isAllowedDownloadUrl(currentUrl)) {
                "ERR_RCLONE_HOST: Disallowed rclone download URL '$currentUrl'"
            }
            val url = URL(currentUrl)
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 45_000
                setRequestProperty("User-Agent", "RevBackup/2.8 Android")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (loc.isBlank()) error("Redirect without Location header ($code)")
                val resolvedNext = URL(url, loc).toString()
                require(isAllowedDownloadUrl(resolvedNext)) {
                    "ERR_RCLONE_HOST: Redirected to disallowed host '$resolvedNext'"
                }
                currentUrl = resolvedNext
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
            if (total > MAX_EXTRACTED_BINARY_BYTES) {
                error("Download archive exceeds maximum permitted size ($total bytes)")
            }
            var downloaded = 0L
            var lastReportedPct = -1
            dest.parentFile?.mkdirs()
            BufferedInputStream(activeConn.inputStream, 64 * 1024).use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        downloaded += read
                        if (downloaded > MAX_EXTRACTED_BINARY_BYTES) {
                            error("Downloaded archive exceeded safety size cap")
                        }
                        output.write(buf, 0, read)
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
            if (total > 0L && downloaded != total) {
                error("Truncated rclone download ($downloaded of $total bytes)")
            }
        } finally {
            activeConn.disconnect()
        }
    }

    internal fun extractBinaryFromZip(zipFile: File, outFile: File) {
        var found = false
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 64 * 1024)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.replace('\\', '/')
                if (!entry.isDirectory && !name.contains("..") && (name == "rclone" || name.endsWith("/rclone"))) {
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var written = 0L
                        while (true) {
                            val read = zis.read(buf)
                            if (read <= 0) break
                            written += read
                            if (written > MAX_EXTRACTED_BINARY_BYTES) {
                                error("Extracted rclone binary exceeded safety size cap")
                            }
                            out.write(buf, 0, read)
                        }
                    }
                    found = true
                    break
                }
                zis.closeEntry()
            }
        }
        if (!found) error("rclone binary not found inside verified zip archive")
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
        if (!isElf) error("Extracted file is not a valid Android/Linux ELF binary")
    }
}
