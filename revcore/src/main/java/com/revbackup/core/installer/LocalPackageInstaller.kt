package com.revbackup.core.installer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.revbackup.core.api.EngineEnvironment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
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

    /**
     * Stages and commits base + split APK files via Android's standard PackageInstaller session.
     * Awaits the OS install prompt / completion status cleanly without requiring root.
     */
    suspend fun installApks(
        packageName: String,
        apkFiles: List<File>,
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> }
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validApks = apkFiles.filter { it.exists() && it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
            if (validApks.isEmpty()) error("ERR_NO_APK: No APK files found inside backup archive")

            if (!canInstallPackages()) {
                openInstallPermissionSettings()
                error("ERR_INSTALL_PERMISSION: Enable 'Install unknown apps' for RevBackup, then tap Restore again.")
            }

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
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)

                onProgress(90, "awaiting-install", packageName)
                session.commit(pendingIntent.intentSender)

                val firstEvent = withTimeoutOrNull(5000L) {
                    InstallResultBus.events.filter { it.packageName == packageName || it.packageName.isBlank() }.first()
                }
                if (firstEvent != null && firstEvent.isPendingUserAction) {
                    val finalEvent = withTimeoutOrNull(60_000L) {
                        InstallResultBus.events.filter {
                            !it.isPendingUserAction && (it.packageName == packageName || it.packageName.isBlank())
                        }.first()
                    }
                    if (finalEvent == null) {
                        return@runCatching "Installer prompt opened for $packageName."
                    }
                    if (finalEvent.status == PackageInstaller.STATUS_SUCCESS) {
                        return@runCatching "Restored & installed $packageName (${validApks.size} APK file(s))."
                    }
                    error("ERR_INSTALL: ${finalEvent.message}")
                } else if (firstEvent != null) {
                    if (firstEvent.status == PackageInstaller.STATUS_SUCCESS) {
                        return@runCatching "Restored & installed $packageName (${validApks.size} APK file(s))."
                    }
                    error("ERR_INSTALL: ${firstEvent.message}")
                }

                "Submitted install session for $packageName (${validApks.size} APK file(s))."
            } catch (t: Throwable) {
                runCatching { session.abandon() }
                throw t
            }
        }
    }
}
