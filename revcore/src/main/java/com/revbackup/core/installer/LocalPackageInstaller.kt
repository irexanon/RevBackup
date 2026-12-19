package com.revbackup.core.installer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.revbackup.core.api.EngineEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream

class LocalPackageInstaller(private val env: EngineEnvironment) {
    private val context: Context get() = env.appContext

    fun canInstallPackages(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }

    fun isPackageInstalled(packageName: String, expectedVersionCode: Long = -1L): Boolean {
        return runCatching {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
            expectedVersionCode <= 0L || vc == expectedVersionCode
        }.getOrDefault(false)
    }

    private suspend fun awaitVerifiedInstall(packageName: String, expectedVersionCode: Long): Boolean {
        repeat(6) { attempt ->
            if (isPackageInstalled(packageName, expectedVersionCode)) return true
            if (attempt < 5) delay(250L)
        }
        return false
    }

    private fun buildSessionParams(
        packageName: String,
        totalSize: Long,
        installerPackage: String = ""
    ): PackageInstaller.SessionParams = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(packageName)
        if (totalSize > 0L) setSize(totalSize)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            runCatching { setInstallReason(PackageManager.INSTALL_REASON_USER) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && installerPackage.isNotBlank()) {
            runCatching { setInstallerPackageName(installerPackage) }
        }
    }

    private suspend fun commitAndAwaitSession(
        packageName: String,
        sessionId: Int,
        session: PackageInstaller.Session,
        expectedVersionCode: Long,
        wasAlreadyAtExpectedVersion: Boolean,
        itemCount: Int,
        onProgress: (percent: Int, phase: String, item: String) -> Unit,
        timingsOut: MutableMap<String, Long>?
    ): String {
        val receiverCls = env.installResultReceiverClass
        val callbackIntent = (if (receiverCls != null) Intent(context, receiverCls) else Intent().setPackage(context.packageName)).apply {
            action = "${env.installResultActionPrefix}.$sessionId"
            putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, packageName)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
            putExtra("rev_session_id", sessionId)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)

        return coroutineScope {
            val sessionEvents = Channel<InstallSessionEvent>(Channel.UNLIMITED)
            val collectorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                InstallResultBus.events
                    .filter { ev ->
                        ev.sessionId == sessionId || (ev.sessionId == -1 && ev.packageName == packageName)
                    }
                    .collect { ev -> sessionEvents.trySend(ev) }
            }
            try {
                val commitStartNs = System.nanoTime()
                onProgress(90, "awaiting-install", packageName)
                session.commit(pendingIntent.intentSender)
                runCatching { session.close() }

                val firstEvent = withTimeoutOrNull(15_000L) {
                    sessionEvents.receive()
                }
                val terminalEvent = if (firstEvent != null && firstEvent.isPendingUserAction) {
                    withTimeoutOrNull(90_000L) {
                        var ev = sessionEvents.receive()
                        while (ev.isPendingUserAction) {
                            ev = sessionEvents.receive()
                        }
                        ev
                    }
                } else {
                    firstEvent
                }
                timingsOut?.put("session_commit", (System.nanoTime() - commitStartNs) / 1_000_000L)

                if (terminalEvent != null) {
                    if (terminalEvent.status != PackageInstaller.STATUS_SUCCESS) {
                        error("ERR_INSTALL: ${terminalEvent.message}")
                    }
                    if (!awaitVerifiedInstall(packageName, expectedVersionCode)) {
                        error("ERR_INSTALL_UNVERIFIED: Installer reported success for $packageName, but package could not be verified via PackageManager.")
                    }
                    return@coroutineScope "Restored & installed $packageName ($itemCount APK file(s))."
                }

                if (!wasAlreadyAtExpectedVersion && isPackageInstalled(packageName, expectedVersionCode)) {
                    return@coroutineScope "Restored & installed $packageName ($itemCount APK file(s))."
                }
                error("ERR_INSTALL_TIMEOUT: Installation of $packageName timed out or was not confirmed.")
            } finally {
                collectorJob.cancel()
                sessionEvents.close()
            }
        }
    }

    /**
     * Phase 2 fast path: streams base + split APK entries straight from a [java.util.zip.ZipInputStream]
     * into [PackageInstaller.Session.openWrite] using 256 KiB buffers — zero temp APK files on disk!
     */
    suspend fun installApksFromZipStream(
        packageName: String,
        zipInputStream: java.util.zip.ZipInputStream,
        totalSizeHint: Long = -1L,
        installerPackage: String = "",
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> },
        expectedVersionCode: Long = -1L,
        timingsOut: MutableMap<String, Long>? = null,
        afterStreamDrain: (() -> Unit)? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val res = runCatching {
            if (!canInstallPackages()) {
                openInstallPermissionSettings()
                error("ERR_INSTALL_PERMISSION: Enable 'Install unknown apps' for RevBackup, then tap Restore again.")
            }
            val wasAlreadyAtExpectedVersion = isPackageInstalled(packageName, expectedVersionCode)
            val installer = context.packageManager.packageInstaller
            val params = buildSessionParams(packageName, totalSizeHint, installerPackage)

            val createStartNs = System.nanoTime()
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            timingsOut?.put("session_create", (System.nanoTime() - createStartNs) / 1_000_000L)
            var committed = false
            try {
                val writeStartNs = System.nanoTime()
                val buf = ByteArray(STREAM_BUFFER_SIZE)
                var apkCount = 0
                var writtenBytes = 0L
                var entry = zipInputStream.nextEntry
                while (entry != null) {
                    val rawName = entry.name
                    if (rawName.startsWith("/") || rawName.contains("..")) {
                        error("ERR_UNSAFE_ARCHIVE: Unsafe entry '$rawName'")
                    }
                    if (!entry.isDirectory && rawName.endsWith(".apk", ignoreCase = true)) {
                        val safeName = File(rawName).name.ifBlank { "split_$apkCount.apk" }
                        val entrySize = if (entry.size > 0L) entry.size else -1L
                        onProgress(65 + (apkCount * 4).coerceAtMost(20), "streaming-apk", safeName)
                        session.openWrite("${apkCount}_$safeName", 0, entrySize).use { out ->
                            while (true) {
                                val n = zipInputStream.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                writtenBytes += n
                            }
                            session.fsync(out)
                        }
                        apkCount++
                    }
                    zipInputStream.closeEntry()
                    entry = zipInputStream.nextEntry
                }
                afterStreamDrain?.invoke()
                timingsOut?.put("session_write", (System.nanoTime() - writeStartNs) / 1_000_000L)
                timingsOut?.put("bytes", writtenBytes)
                if (apkCount == 0) {
                    error("ERR_NO_APK: No APK entries found in archive stream")
                }
                committed = true
                commitAndAwaitSession(
                    packageName = packageName,
                    sessionId = sessionId,
                    session = session,
                    expectedVersionCode = expectedVersionCode,
                    wasAlreadyAtExpectedVersion = wasAlreadyAtExpectedVersion,
                    itemCount = apkCount,
                    onProgress = onProgress,
                    timingsOut = timingsOut
                )
            } catch (t: Throwable) {
                if (!committed) {
                    runCatching { session.abandon() }
                } else {
                    runCatching { session.close() }
                }
                throw t
            }
        }
        res.onFailure { if (it is CancellationException) throw it }
        res
    }

    /**
     * Streams base + split APK byte payloads straight into [PackageInstaller.Session.openWrite]
     * without writing temporary APK files to disk.
     */
    suspend fun installApksFromByteEntries(
        packageName: String,
        apks: List<Pair<String, ByteArray>>,
        installerPackage: String = "",
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> },
        expectedVersionCode: Long = -1L,
        timingsOut: MutableMap<String, Long>? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val res = runCatching {
            val valid = apks
                .filter { (name, bytes) -> name.endsWith(".apk", ignoreCase = true) && bytes.isNotEmpty() }
                .sortedWith(
                    compareBy<Pair<String, ByteArray>> { (name, _) ->
                        val n = name.lowercase()
                        if (n == "base.apk" || n == "base-master.apk" || n.startsWith("base_")) 0 else 1
                    }.thenBy { it.first }
                )
            if (valid.isEmpty()) error("ERR_NO_APK: No APK entries found inside SBA archive")

            if (!canInstallPackages()) {
                openInstallPermissionSettings()
                error("ERR_INSTALL_PERMISSION: Enable 'Install unknown apps' for RevBackup, then tap Restore again.")
            }

            val wasAlreadyAtExpectedVersion = isPackageInstalled(packageName, expectedVersionCode)
            val installer = context.packageManager.packageInstaller
            val totalSize = valid.sumOf { it.second.size.toLong() }.coerceAtLeast(1L)
            val params = buildSessionParams(packageName, totalSize, installerPackage)

            val createStartNs = System.nanoTime()
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            timingsOut?.put("session_create", (System.nanoTime() - createStartNs) / 1_000_000L)
            var committed = false
            try {
                val writeStartNs = System.nanoTime()
                var writtenBytes = 0L
                valid.forEachIndexed { index, (rawName, bytes) ->
                    val safeName = File(rawName).name.ifBlank { "split_$index.apk" }
                    onProgress(65 + ((index * 20) / valid.size.coerceAtLeast(1)), "streaming-apk", safeName)
                    session.openWrite("${index}_$safeName", 0, bytes.size.toLong()).use { out ->
                        var off = 0
                        while (off < bytes.size) {
                            val take = minOf(STREAM_BUFFER_SIZE, bytes.size - off)
                            out.write(bytes, off, take)
                            off += take
                            writtenBytes += take
                        }
                        session.fsync(out)
                    }
                }
                timingsOut?.put("session_write", (System.nanoTime() - writeStartNs) / 1_000_000L)
                timingsOut?.put("bytes", writtenBytes)
                committed = true
                commitAndAwaitSession(
                    packageName = packageName,
                    sessionId = sessionId,
                    session = session,
                    expectedVersionCode = expectedVersionCode,
                    wasAlreadyAtExpectedVersion = wasAlreadyAtExpectedVersion,
                    itemCount = valid.size,
                    onProgress = onProgress,
                    timingsOut = timingsOut
                )
            } catch (t: Throwable) {
                if (!committed) {
                    runCatching { session.abandon() }
                } else {
                    runCatching { session.close() }
                }
                throw t
            }
        }
        res.onFailure { if (it is CancellationException) throw it }
        res
    }

    /**
     * Stages and commits base + split APK files via Android's standard PackageInstaller session.
     * Subscribes to [InstallResultBus] before committing, correlates events by [sessionId],
     * verifies completion via [PackageManager], and fails cleanly on timeout or unverified install.
     */
    suspend fun installApks(
        packageName: String,
        apkFiles: List<File>,
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> },
        expectedVersionCode: Long = -1L,
        installerPackage: String = "",
        timingsOut: MutableMap<String, Long>? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val res = runCatching {
            val validApks = apkFiles
                .filter { it.exists() && it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
                .sortedWith(
                    compareBy<File> {
                        val n = it.name.lowercase()
                        if (n == "base.apk" || n == "base-master.apk" || n.startsWith("base_")) 0 else 1
                    }.thenBy { it.name }
                )
            if (validApks.isEmpty()) error("ERR_NO_APK: No APK files found inside backup archive")

            if (!canInstallPackages()) {
                openInstallPermissionSettings()
                error("ERR_INSTALL_PERMISSION: Enable 'Install unknown apps' for RevBackup, then tap Restore again.")
            }

            val wasAlreadyAtExpectedVersion = isPackageInstalled(packageName, expectedVersionCode)
            val installer = context.packageManager.packageInstaller
            val totalSize = validApks.sumOf { it.length() }.coerceAtLeast(1L)
            val params = buildSessionParams(packageName, totalSize, installerPackage)

            val createStartNs = System.nanoTime()
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            timingsOut?.put("session_create", (System.nanoTime() - createStartNs) / 1_000_000L)
            var committed = false
            try {
                val writeStartNs = System.nanoTime()
                var writtenBytes = 0L
                val buf = ByteArray(STREAM_BUFFER_SIZE)
                validApks.forEachIndexed { index, apk ->
                    onProgress(65 + ((index * 20) / validApks.size.coerceAtLeast(1)), "staging-apk", apk.name)
                    session.openWrite(apk.name, 0, apk.length()).use { out ->
                        BufferedInputStream(FileInputStream(apk), STREAM_BUFFER_SIZE).use { input ->
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                writtenBytes += read
                            }
                        }
                        session.fsync(out)
                    }
                }
                timingsOut?.put("session_write", (System.nanoTime() - writeStartNs) / 1_000_000L)
                timingsOut?.put("bytes", writtenBytes)

                committed = true
                commitAndAwaitSession(
                    packageName = packageName,
                    sessionId = sessionId,
                    session = session,
                    expectedVersionCode = expectedVersionCode,
                    wasAlreadyAtExpectedVersion = wasAlreadyAtExpectedVersion,
                    itemCount = validApks.size,
                    onProgress = onProgress,
                    timingsOut = timingsOut
                )
            } catch (t: Throwable) {
                if (!committed) {
                    runCatching { session.abandon() }
                } else {
                    runCatching { session.close() }
                }
                throw t
            }
        }
        res.onFailure { if (it is CancellationException) throw it }
        res
    }

    /**
     * Streams raw APK files (such as Swift-layout `<pkg>.app` which lacks a `.apk` extension)
     * straight into [PackageInstaller.Session.openWrite] with zero temp copies.
     */
    suspend fun installRawApkFiles(
        packageName: String,
        apkEntries: List<Pair<String, File>>,
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> },
        expectedVersionCode: Long = -1L,
        installerPackage: String = "",
        timingsOut: MutableMap<String, Long>? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val res = runCatching {
            val valid = apkEntries
                .filter { (_, f) -> f.exists() && f.isFile && f.length() > 0L }
                .sortedWith(
                    compareBy<Pair<String, File>> { (label, _) ->
                        val n = label.lowercase()
                        if (n == "base.apk" || n == "base-master.apk" || n.startsWith("base_")) 0 else 1
                    }.thenBy { it.first }
                )
            if (valid.isEmpty()) error("ERR_NO_APK: No valid raw APK files found")
            if (!canInstallPackages()) {
                openInstallPermissionSettings()
                error("ERR_INSTALL_PERMISSION: Enable 'Install unknown apps' for RevBackup, then tap Restore again.")
            }

            val wasAlreadyAtExpectedVersion = isPackageInstalled(packageName, expectedVersionCode)
            val installer = context.packageManager.packageInstaller
            val totalSize = valid.sumOf { it.second.length() }.coerceAtLeast(1L)
            val params = buildSessionParams(packageName, totalSize, installerPackage)

            val createStartNs = System.nanoTime()
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            timingsOut?.put("session_create", (System.nanoTime() - createStartNs) / 1_000_000L)
            var committed = false
            try {
                val writeStartNs = System.nanoTime()
                var writtenBytes = 0L
                val buf = ByteArray(STREAM_BUFFER_SIZE)
                valid.forEachIndexed { index, (label, file) ->
                    val safeName = label.substringAfterLast('/').ifBlank { "base_$index.apk" }
                    onProgress(65 + ((index * 20) / valid.size.coerceAtLeast(1)), "streaming-apk", safeName)
                    session.openWrite("${index}_$safeName", 0, file.length()).use { out ->
                        BufferedInputStream(FileInputStream(file), STREAM_BUFFER_SIZE).use { input ->
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                writtenBytes += read
                            }
                        }
                        session.fsync(out)
                    }
                }
                timingsOut?.put("session_write", (System.nanoTime() - writeStartNs) / 1_000_000L)
                timingsOut?.put("bytes", writtenBytes)
                committed = true
                commitAndAwaitSession(
                    packageName = packageName,
                    sessionId = sessionId,
                    session = session,
                    expectedVersionCode = expectedVersionCode,
                    wasAlreadyAtExpectedVersion = wasAlreadyAtExpectedVersion,
                    itemCount = valid.size,
                    onProgress = onProgress,
                    timingsOut = timingsOut
                )
            } catch (t: Throwable) {
                if (!committed) {
                    runCatching { session.abandon() }
                } else {
                    runCatching { session.close() }
                }
                throw t
            }
        }
        res.onFailure { if (it is CancellationException) throw it }
        res
    }

    companion object {
        const val STREAM_BUFFER_SIZE = 256 * 1024
    }
}
