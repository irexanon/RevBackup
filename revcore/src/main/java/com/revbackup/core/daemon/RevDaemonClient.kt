package com.revbackup.core.daemon

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import com.revbackup.core.ipc.IRevDaemon
import com.revbackup.core.ipc.IRevProgressCallback
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * Typed coroutine Binder client for RevDaemon (libsu RootService or Shizuku UserService).
 * Exposes ONLY fixed, parameterized operations — no generic shell/execArgs.
 */
object RevDaemonClient {
    enum class Backend { ROOT, SHIZUKU }

    private val bindMutex = Mutex()
    @Volatile private var activeBackend: Backend? = null
    @Volatile private var cachedDaemon: IRevDaemon? = null
    private var activeRootConn: ServiceConnection? = null
    private var activeShizukuConn: ServiceConnection? = null
    private var activeShizukuArgs: Shizuku.UserServiceArgs? = null

    private fun progressCallback(
        onProgress: (Int, String, String, Long, Long) -> Unit
    ): IRevProgressCallback.Stub = object : IRevProgressCallback.Stub() {
        override fun onProgress(percent: Int, phase: String?, currentItem: String?, bytesDone: Long, totalBytes: Long) {
            onProgress(percent, phase.orEmpty(), currentItem.orEmpty(), bytesDone, totalBytes)
        }
    }

    suspend fun getOrBind(
        context: Context,
        backend: Backend,
        timeoutMs: Long = 10_000L
    ): IRevDaemon? = bindMutex.withLock {
        val current = cachedDaemon
        if (current != null && activeBackend == backend && current.asBinder().isBinderAlive) {
            return@withLock current
        }
        unbindLocked(context.applicationContext)
        val appCtx = context.applicationContext
        val deferred = CompletableDeferred<IRevDaemon?>()

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val iface = service?.let { IRevDaemon.Stub.asInterface(it) }
                if (iface != null) {
                    cachedDaemon = iface
                    activeBackend = backend
                    deferred.complete(iface)
                } else {
                    deferred.complete(null)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                cachedDaemon = null
                activeBackend = null
            }
        }

        withContext(Dispatchers.Main) {
            when (backend) {
                Backend.ROOT -> {
                    activeRootConn = conn
                    val intent = Intent(appCtx, RevRootService::class.java)
                    RootService.bind(intent, conn)
                }
                Backend.SHIZUKU -> {
                    val args = Shizuku.UserServiceArgs(ComponentName(appCtx, RevShizukuService::class.java))
                        .daemon(false)
                        .processNameSuffix("rev_shizuku")
                        .version(2)
                    activeShizukuArgs = args
                    activeShizukuConn = conn
                    Shizuku.bindUserService(args, conn)
                }
            }
        }

        val bound = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (bound == null) unbindLocked(appCtx)
        bound
    }

    private suspend fun <T> callDaemon(
        context: Context,
        backend: Backend,
        defaultValue: T,
        block: (IRevDaemon) -> T
    ): T = withContext(Dispatchers.IO) {
        for (attempt in 0..1) {
            val daemon = getOrBind(context, backend) ?: return@withContext defaultValue
            try {
                return@withContext block(daemon)
            } catch (e: DeadObjectException) {
                unbind(context)
                if (attempt == 1) return@withContext defaultValue
            } catch (e: RemoteException) {
                unbind(context)
                if (attempt == 1) return@withContext defaultValue
            }
        }
        defaultValue
    }

    private suspend fun callDaemonJson(
        context: Context,
        backend: Backend,
        fallbackCode: String = "ERR_DAEMON_UNAVAILABLE",
        block: (IRevDaemon) -> String
    ): JSONObject = withContext(Dispatchers.IO) {
        for (attempt in 0..1) {
            val daemon = getOrBind(context, backend)
                ?: return@withContext JSONObject().put("ok", false).put("code", fallbackCode)
            try {
                return@withContext JSONObject(block(daemon))
            } catch (e: DeadObjectException) {
                unbind(context)
                if (attempt == 1) return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_DEAD")
            } catch (e: RemoteException) {
                unbind(context)
                if (attempt == 1) return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_REMOTE")
            }
        }
        JSONObject().put("ok", false).put("code", fallbackCode)
    }

    private suspend fun callDaemonBoolean(
        context: Context,
        backend: Backend,
        block: (IRevDaemon) -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        for (attempt in 0..1) {
            val daemon = getOrBind(context, backend) ?: return@withContext false
            try {
                return@withContext block(daemon)
            } catch (e: DeadObjectException) {
                unbind(context)
                if (attempt == 1) return@withContext false
            } catch (e: RemoteException) {
                unbind(context)
                if (attempt == 1) return@withContext false
            }
        }
        false
    }

    suspend fun ping(context: Context, backend: Backend): JSONObject? = withContext(Dispatchers.IO) {
        val res = callDaemonJson(context, backend) { it.ping() }
        if (res.optBoolean("ok", false)) res else null
    }

    suspend fun forceStop(context: Context, backend: Backend, packageName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val d = getOrBind(context, backend) ?: error("ERR_DAEMON_UNAVAILABLE")
                val code = d.forceStop(packageName)
                if (code != 0) error("ERR_FORCE_STOP: Exit $code")
            }
        }

    suspend fun queryPackageState(context: Context, backend: Backend, packageName: String, userId: Int): JSONObject =
        withContext(Dispatchers.IO) {
            val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
            runCatching { JSONObject(d.queryPackageState(packageName, userId)) }.getOrElse { JSONObject().put("ok", false) }
        }

    suspend fun listDir(context: Context, backend: Backend, path: String): JSONObject =
        withContext(Dispatchers.IO) {
            val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
            runCatching { JSONObject(d.listDir(path)) }.getOrElse { JSONObject().put("ok", false) }
        }

    suspend fun measurePathBytes(context: Context, backend: Backend, path: String): Long =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.measurePathBytes(path) ?: 0L }.getOrDefault(0L)
        }

    suspend fun readTextFile(context: Context, backend: Backend, path: String): String =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.readTextFile(path).orEmpty() }.getOrDefault("")
        }

    suspend fun writeTextFile(context: Context, backend: Backend, path: String, content: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.writeTextFile(path, content) ?: false }.getOrDefault(false)
        }

    suspend fun mkdirs(context: Context, backend: Backend, path: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.mkdirs(path) ?: false }.getOrDefault(false)
        }

    suspend fun deletePath(context: Context, backend: Backend, path: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.deletePath(path) ?: false }.getOrDefault(false)
        }

    suspend fun packDirectory(
        context: Context,
        backend: Backend,
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean = true,
        passphrase: String = "",
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        callDaemonJson(context, backend) { d ->
            if (includeGlobs.isEmpty() && excludeGlobs.isEmpty()) {
                d.packDirectory(sourceDir, outArchivePath, excludeCache, passphrase, progressCallback(onProgress))
            } else {
                d.packDirectoryFiltered(
                    sourceDir, outArchivePath, excludeCache,
                    includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                    passphrase, progressCallback(onProgress)
                )
            }
        }
    }

    suspend fun unpackDirectory(
        context: Context,
        backend: Backend,
        archivePath: String,
        targetDir: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        callDaemonJson(context, backend) { d ->
            d.unpackDirectory(archivePath, targetDir, passphrase, progressCallback(onProgress))
        }
    }

    suspend fun installApks(
        context: Context,
        backend: Backend,
        packageName: String,
        apkPaths: List<String>,
        installerPackage: String = ""
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false).put("message", "Daemon unavailable")
        JSONObject(d.installApks(packageName, apkPaths.toTypedArray(), installerPackage))
    }

    suspend fun setInstallSource(
        context: Context,
        backend: Backend,
        packageName: String,
        installerPackage: String
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false).put("message", "Daemon unavailable")
        JSONObject(d.setInstallSource(packageName, installerPackage))
    }

    suspend fun listUsers(context: Context, backend: Backend): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
        JSONObject(d.listUsers())
    }

    suspend fun getAppOps(context: Context, backend: Backend, packageName: String): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
        JSONObject(d.getAppOps(packageName))
    }

    suspend fun readPackageSsaid(context: Context, backend: Backend, packageName: String, userId: Int): JSONObject =
        withContext(Dispatchers.IO) {
            val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
            JSONObject(d.readPackageSsaid(packageName, userId))
        }

    suspend fun writePackageSsaid(context: Context, backend: Backend, packageName: String, userId: Int, ssaidHex: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.writePackageSsaid(packageName, userId, ssaidHex) ?: false }.getOrDefault(false)
        }

    suspend fun getNetpolicy(context: Context, backend: Backend, uid: Int): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
        JSONObject(d.getNetpolicy(uid))
    }

    suspend fun setNetpolicy(context: Context, backend: Backend, uid: Int, restrictBackground: Boolean, whitelist: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.setNetpolicy(uid, restrictBackground, whitelist) ?: false }.getOrDefault(false)
        }

    suspend fun getBatteryWhitelist(context: Context, backend: Backend, packageName: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.getBatteryWhitelist(packageName) ?: false }.getOrDefault(false)
        }

    suspend fun setBatteryWhitelist(context: Context, backend: Backend, packageName: String, whitelisted: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.setBatteryWhitelist(packageName, whitelisted) ?: false }.getOrDefault(false)
        }

    suspend fun getNotificationPolicy(context: Context, backend: Backend, packageName: String): JSONObject =
        withContext(Dispatchers.IO) {
            val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
            JSONObject(d.getNotificationPolicy(packageName))
        }

    suspend fun setNotificationPolicy(context: Context, backend: Backend, packageName: String, allowed: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.setNotificationPolicy(packageName, allowed) ?: false }.getOrDefault(false)
        }

    suspend fun getSystemSetting(context: Context, backend: Backend, namespace: String, key: String): JSONObject =
        withContext(Dispatchers.IO) {
            val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
            JSONObject(d.getSystemSetting(namespace, key))
        }

    suspend fun listSystemSettings(context: Context, backend: Backend, namespace: String): JSONObject =
        withContext(Dispatchers.IO) {
            val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
            JSONObject(d.listSystemSettings(namespace))
        }

    suspend fun putSystemSetting(context: Context, backend: Backend, namespace: String, key: String, value: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.putSystemSetting(namespace, key, value) ?: false }.getOrDefault(false)
        }

    suspend fun deleteSystemSetting(context: Context, backend: Backend, namespace: String, key: String): Boolean =
        callDaemon(context, backend, false) { it.deleteSystemSetting(namespace, key) }

    suspend fun getDeviceConfig(context: Context, backend: Backend, namespace: String, key: String): JSONObject =
        callDaemonJson(context, backend) { it.getDeviceConfig(namespace, key) }

    suspend fun putDeviceConfig(context: Context, backend: Backend, namespace: String, key: String, value: String): Boolean =
        callDaemon(context, backend, false) { it.putDeviceConfig(namespace, key, value) }

    suspend fun deleteDeviceConfig(context: Context, backend: Backend, namespace: String, key: String): Boolean =
        callDaemon(context, backend, false) { it.deleteDeviceConfig(namespace, key) }

    suspend fun backupSystemPhoneData(
        context: Context,
        backend: Backend,
        category: String,
        outArchivePath: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        JSONObject(d.backupSystemPhoneData(category, outArchivePath, passphrase, progressCallback(onProgress)))
    }

    suspend fun restoreSystemPhoneData(
        context: Context,
        backend: Backend,
        category: String,
        archivePath: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        JSONObject(d.restoreSystemPhoneData(category, archivePath, passphrase, progressCallback(onProgress)))
    }

    suspend fun listSysMountEntries(context: Context, backend: Backend): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
        JSONObject(d.listSysMountEntries())
    }

    suspend fun mountSystemApp(
        context: Context,
        backend: Backend,
        packageName: String,
        apkPath: String,
        splitPaths: List<String>,
        privApp: Boolean
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
        JSONObject(d.mountSystemApp(packageName, apkPath, splitPaths.toTypedArray(), privApp))
    }

    suspend fun unmountSystemApp(context: Context, backend: Backend, packageName: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.unmountSystemApp(packageName) ?: false }.getOrDefault(false)
        }

    suspend fun runSysMountMaintenance(context: Context, backend: Backend): JSONObject =
        withContext(Dispatchers.IO) {
            val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false)
            JSONObject(d.runSysMountMaintenance())
        }

    suspend fun runRclone(
        context: Context,
        backend: Backend,
        configPath: String,
        args: List<String>,
        timeoutSec: Int = 60
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("exitCode", -1).put("output", "Daemon unavailable")
        JSONObject(d.runRclone(configPath, args.toTypedArray(), timeoutSec))
    }

    suspend fun backupAppDataTree(
        context: Context,
        backend: Backend,
        packageName: String,
        sourceDataDir: String,
        sourceDeDataDir: String,
        outArchivePath: String,
        excludeCache: Boolean = true,
        passphrase: String = "",
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        onProgress: (percent: Int, phase: String, item: String, done: Long, total: Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        callDaemonJson(context, backend) { daemon ->
            if (includeGlobs.isEmpty() && excludeGlobs.isEmpty()) {
                daemon.backupAppDataTree(
                    packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache, passphrase, progressCallback(onProgress)
                )
            } else {
                daemon.backupAppDataTreeFiltered(
                    packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache,
                    includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                    passphrase, progressCallback(onProgress)
                )
            }
        }
    }

    suspend fun backupAdbSubtree(
        context: Context,
        backend: Backend,
        adbSourcePath: String,
        outArchivePath: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val daemon = getOrBind(context, backend)
            ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        JSONObject(daemon.backupAdbSubtree(adbSourcePath, outArchivePath, passphrase, progressCallback(onProgress)))
    }

    suspend fun restoreAdbSubtree(
        context: Context,
        backend: Backend,
        archivePath: String,
        adbTargetPath: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val daemon = getOrBind(context, backend)
            ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        JSONObject(daemon.restoreAdbSubtree(archivePath, adbTargetPath, passphrase, progressCallback(onProgress)))
    }

    suspend fun readNotificationPolicyXml(context: Context, backend: Backend): String = withContext(Dispatchers.IO) {
        runCatching { getOrBind(context, backend)?.readNotificationPolicyXml().orEmpty() }.getOrDefault("")
    }

    suspend fun writeNotificationPolicyPackage(context: Context, backend: Backend, packageName: String, packageBlockXml: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { getOrBind(context, backend)?.writeNotificationPolicyPackage(packageName, packageBlockXml) ?: false }.getOrDefault(false)
        }

    suspend fun createDaemonSnapshot(
        context: Context,
        backend: Backend,
        sourceDir: String,
        repoDir: String,
        excludeCache: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        passphrase: String = "",
        dryRun: Boolean = false,
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend)
            ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        JSONObject(
            d.createDaemonSnapshot(
                sourceDir, repoDir, excludeCache,
                includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                passphrase, dryRun, progressCallback(onProgress)
            )
        )
    }

    suspend fun restoreDaemonSnapshot(
        context: Context,
        backend: Backend,
        repoDir: String,
        snapshotId: String,
        targetDir: String,
        targetUid: Int,
        targetGid: Int = targetUid,
        restoreSelinux: Boolean = true,
        cleanRestore: Boolean = false,
        passphrase: String = ""
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend)
            ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        JSONObject(
            d.restoreDaemonSnapshot(
                repoDir, snapshotId, targetDir, targetUid, targetGid, restoreSelinux, cleanRestore, passphrase
            )
        )
    }

    suspend fun syncDaemonMirror(
        context: Context,
        backend: Backend,
        sourceDir: String,
        mirrorDir: String,
        excludeCache: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        deleteExtraneous: Boolean = true,
        dryRun: Boolean = false,
        targetUid: Int = -1,
        targetGid: Int = -1,
        restoreSelinux: Boolean = true
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend)
            ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        JSONObject(
            d.syncDaemonMirror(
                sourceDir, mirrorDir, excludeCache,
                includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                deleteExtraneous, dryRun, targetUid, targetGid, restoreSelinux
            )
        )
    }

    suspend fun restoreAppDataTree(
        context: Context,
        backend: Backend,
        packageName: String,
        archivePath: String,
        targetDataDir: String,
        targetDeDataDir: String,
        targetUid: Int,
        targetGid: Int = targetUid,
        cacheGid: Int = -1,
        restoreSelinux: Boolean = true,
        cleanRestore: Boolean = false,
        passphrase: String = "",
        onProgress: (percent: Int, phase: String, item: String, done: Long, total: Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        callDaemonJson(context, backend) { daemon ->
            daemon.restoreAppDataTree(
                packageName, archivePath, targetDataDir, targetDeDataDir,
                targetUid, targetGid, cacheGid, restoreSelinux, cleanRestore, passphrase, progressCallback(onProgress)
            )
        }
    }

    suspend fun getAppLocales(context: Context, backend: Backend, packageName: String, userId: Int): JSONObject =
        callDaemonJson(context, backend) { it.getAppLocales(packageName, userId) }

    suspend fun setAppLocales(context: Context, backend: Backend, packageName: String, userId: Int, localesCsv: String): Boolean =
        callDaemonBoolean(context, backend) { it.setAppLocales(packageName, userId, localesCsv) }

    suspend fun getNotificationChannelState(context: Context, backend: Backend, packageName: String, userId: Int): JSONObject =
        callDaemonJson(context, backend) { it.getNotificationChannelState(packageName, userId) }

    suspend fun setNotificationBubblePreference(context: Context, backend: Backend, packageName: String, userId: Int, bubblePref: Int): Boolean =
        callDaemonBoolean(context, backend) { it.setNotificationBubblePreference(packageName, userId, bubblePref) }

    suspend fun unbind(context: Context) = bindMutex.withLock {
        unbindLocked(context.applicationContext)
    }

    private suspend fun unbindLocked(appCtx: Context) {
        withContext(Dispatchers.Main) {
            activeRootConn?.let { conn ->
                runCatching { RootService.unbind(conn) }
                activeRootConn = null
            }
            val sArgs = activeShizukuArgs
            val sConn = activeShizukuConn
            if (sArgs != null && sConn != null) {
                runCatching { Shizuku.unbindUserService(sArgs, sConn, true) }
            }
            activeShizukuArgs = null
            activeShizukuConn = null
        }
        cachedDaemon = null
        activeBackend = null
    }
}
