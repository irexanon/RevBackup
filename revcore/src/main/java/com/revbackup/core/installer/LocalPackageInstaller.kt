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

    /**
     * Stages and commits base + split APK files via Android's standard PackageInstaller session.
     * Subscribes to [InstallResultBus] before committing, correlates events by [sessionId],
     * verifies completion via [PackageManager], and fails cleanly on timeout or unverified install.
     */
    suspend fun installApks(
        packageName: String,
        apkFiles: List<File>,
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> },
        expectedVersionCode: Long = -1L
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
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(packageName)
                setSize(totalSize)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }

            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            var committed = false
            try {
                var writtenBytes = 0L
                val buf = ByteArray(64 * 1024)
                validApks.forEachIndexed { index, apk ->
                    onProgress(65 + ((index * 20) / validApks.size.coerceAtLeast(1)), "staging-apk", apk.name)
                    session.openWrite(apk.name, 0, apk.length()).use { out ->
                        BufferedInputStream(FileInputStream(apk)).use { input ->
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

                coroutineScope {
                    val sessionEvents = Channel<InstallSessionEvent>(Channel.UNLIMITED)
                    val collectorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                        InstallResultBus.events
                            .filter { ev ->
                                ev.sessionId == sessionId || (ev.sessionId == -1 && ev.packageName == packageName)
                            }
                            .collect { ev -> sessionEvents.trySend(ev) }
                    }
                    try {
                        onProgress(90, "awaiting-install", packageName)
                        session.commit(pendingIntent.intentSender)
                        committed = true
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

                        if (terminalEvent != null) {
                            if (terminalEvent.status != PackageInstaller.STATUS_SUCCESS) {
                                error("ERR_INSTALL: ${terminalEvent.message}")
                            }
                            if (!awaitVerifiedInstall(packageName, expectedVersionCode)) {
                                error("ERR_INSTALL_UNVERIFIED: Installer reported success for $packageName, but package could not be verified via PackageManager.")
                            }
                            return@coroutineScope "Restored & installed $packageName (${validApks.size} APK file(s))."
                        }

                        if (!wasAlreadyAtExpectedVersion && isPackageInstalled(packageName, expectedVersionCode)) {
                            return@coroutineScope "Restored & installed $packageName (${validApks.size} APK file(s))."
                        }
                        error("ERR_INSTALL_TIMEOUT: Installation of $packageName timed out or was not confirmed.")
                    } finally {
                        collectorJob.cancel()
                        sessionEvents.close()
                    }
                }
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
}
