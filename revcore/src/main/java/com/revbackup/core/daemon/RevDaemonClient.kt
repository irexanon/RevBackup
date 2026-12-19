package com.revbackup.core.daemon

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.TransactionTooLargeException
import com.revbackup.core.ipc.IRevDaemon
import com.revbackup.core.ipc.IRevProgressCallback
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Typed coroutine Binder client for RevDaemon (libsu RootService or Shizuku UserService).
 * Exposes ONLY fixed, parameterized operations — no generic shell/execArgs.
 */
object RevDaemonClient {
    enum class Backend { ROOT, SHIZUKU }

    private const val MAX_INLINE_TEXT_CHARS = 192 * 1024

    private val bindMutex = Mutex()
    @Volatile private var activeBackend: Backend? = null
    @Volatile private var cachedDaemon: IRevDaemon? = null
    @Volatile private var cachedDaemonUid: Int = -1
    @Volatile private var lastBindErrorCode: String = "ERR_DAEMON_UNAVAILABLE"
    @Volatile private var lastBindErrorMessage: String = "Daemon unavailable"
    private var activeRootConn: ServiceConnection? = null
    private var activeShizukuConn: ServiceConnection? = null
    private var activeShizukuArgs: Shizuku.UserServiceArgs? = null
    private var activeBinder: IBinder? = null
    private var activeDeathRecipient: IBinder.DeathRecipient? = null

    private fun isBinderHealthy(binder: IBinder?): Boolean =
        binder != null && binder.isBinderAlive && runCatching { binder.pingBinder() }.getOrDefault(false)

    fun isBoundAndAlive(backend: Backend): Boolean {
        val current = cachedDaemon ?: return false
        return activeBackend == backend && isBinderHealthy(current.asBinder())
    }

    private fun progressCallback(
        onProgress: (Int, String, String, Long, Long) -> Unit
    ): IRevProgressCallback.Stub = object : IRevProgressCallback.Stub() {
        override fun onProgress(percent: Int, phase: String?, currentItem: String?, bytesDone: Long, totalBytes: Long) {
            onProgress(percent, phase.orEmpty(), currentItem.orEmpty(), bytesDone, totalBytes)
        }
    }

    private val isAndroidRuntime: Boolean =
        System.getProperty("java.vm.name").orEmpty().contains("Dalvik", ignoreCase = true)

    suspend fun getOrBind(
        context: Context,
        backend: Backend,
        timeoutMs: Long = 10_000L
    ): IRevDaemon? = bindMutex.withLock {
        if (!isAndroidRuntime) {
            lastBindErrorCode = "ERR_DAEMON_UNAVAILABLE"
            lastBindErrorMessage = "Non-Android JVM runtime"
            return@withLock null
        }
        val current = cachedDaemon
        if (current != null && activeBackend == backend && isBinderHealthy(current.asBinder())) {
            return@withLock current
        }
        when (backend) {
            Backend.ROOT -> if (com.revbackup.core.privilege.RootShell.probeRootBackend() == com.revbackup.core.model.RootBackend.NONE) {
                lastBindErrorCode = "ERR_DAEMON_UNAVAILABLE"
                lastBindErrorMessage = "RootService is unavailable (root access not granted)"
                return@withLock null
            }
            Backend.SHIZUKU -> if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                lastBindErrorCode = "ERR_DAEMON_UNAVAILABLE"
                lastBindErrorMessage = "Shizuku service is not running"
                return@withLock null
            }
        }
        unbindLocked(context.applicationContext)
        val appCtx = context.applicationContext
        val deferred = CompletableDeferred<IRevDaemon?>()
        val expired = AtomicBoolean(false)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (expired.get() || !isBinderHealthy(service)) {
                    deferred.complete(null)
                    return
                }
                val iface = service?.let { IRevDaemon.Stub.asInterface(it) }
                if (iface != null) {
                    val death = IBinder.DeathRecipient {
                        if (cachedDaemon === iface) {
                            cachedDaemon = null
                            activeBackend = null
                        }
                    }
                    runCatching { service.linkToDeath(death, 0) }
                    activeBinder = service
                    activeDeathRecipient = death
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

        try {
            withContext(Dispatchers.Main.immediate) {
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
        } catch (ce: CancellationException) {
            expired.set(true)
            unbindLocked(appCtx)
            throw ce
        } catch (e: Throwable) {
            expired.set(true)
            unbindLocked(appCtx)
            lastBindErrorCode = "ERR_DAEMON_BIND_FAILED"
            lastBindErrorMessage = "${backend.name} daemon bind failed: ${e.message ?: e.javaClass.simpleName}"
            return@withLock null
        }

        val bound = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (bound == null) {
            expired.set(true)
            unbindLocked(appCtx)
            lastBindErrorCode = "ERR_DAEMON_BIND_TIMEOUT"
            lastBindErrorMessage = "${if (backend == Backend.ROOT) "RootService" else "Shizuku"} handshake timed out after ${timeoutMs}ms"
        }
        bound
    }

    private suspend fun <T> callDaemon(
        context: Context,
        backend: Backend,
        defaultValue: T,
        allowRetryOnDisconnect: Boolean = true,
        block: (IRevDaemon) -> T
    ): T = withContext(Dispatchers.IO) {
        val maxAttempt = if (allowRetryOnDisconnect) 1 else 0
        for (attempt in 0..maxAttempt) {
            coroutineContext.ensureActive()
            val daemon = getOrBind(context, backend) ?: return@withContext defaultValue
            try {
                return@withContext block(daemon)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: TransactionTooLargeException) {
                return@withContext defaultValue
            } catch (e: DeadObjectException) {
                unbind(context)
                if (attempt == maxAttempt) return@withContext defaultValue
                coroutineContext.ensureActive()
            } catch (e: RemoteException) {
                if (!isBinderHealthy(daemon.asBinder())) {
                    unbind(context)
                    if (attempt == maxAttempt) return@withContext defaultValue
                    coroutineContext.ensureActive()
                } else {
                    return@withContext defaultValue
                }
            } catch (e: SecurityException) {
                return@withContext defaultValue
            } catch (e: Exception) {
                return@withContext defaultValue
            }
        }
        defaultValue
    }

    private suspend fun callDaemonJson(
        context: Context,
        backend: Backend,
        fallbackCode: String = "ERR_DAEMON_UNAVAILABLE",
        allowRetryOnDisconnect: Boolean = true,
        block: (IRevDaemon) -> String
    ): JSONObject = withContext(Dispatchers.IO) {
        val maxAttempt = if (allowRetryOnDisconnect) 1 else 0
        for (attempt in 0..maxAttempt) {
            coroutineContext.ensureActive()
            val daemon = getOrBind(context, backend)
                ?: return@withContext JSONObject()
                    .put("ok", false)
                    .put("code", if (lastBindErrorCode.isNotBlank()) lastBindErrorCode else fallbackCode)
                    .put("message", lastBindErrorMessage.ifBlank { "Daemon unavailable" })
            try {
                return@withContext JSONObject(block(daemon))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: TransactionTooLargeException) {
                return@withContext JSONObject()
                    .put("ok", false)
                    .put("code", "ERR_BINDER_PAYLOAD_TOO_LARGE")
                    .put("message", e.message ?: "Binder transaction exceeded 1 MiB payload limit")
            } catch (e: DeadObjectException) {
                unbind(context)
                if (attempt == maxAttempt) {
                    return@withContext JSONObject()
                        .put("ok", false)
                        .put("code", "ERR_DAEMON_DEAD")
                        .put("message", e.message ?: "Daemon disconnected during IPC")
                }
                coroutineContext.ensureActive()
            } catch (e: RemoteException) {
                val binderDead = !isBinderHealthy(daemon.asBinder())
                if (binderDead) {
                    unbind(context)
                    if (attempt == maxAttempt) {
                        return@withContext JSONObject()
                            .put("ok", false)
                            .put("code", "ERR_DAEMON_DEAD")
                            .put("message", e.message ?: "Daemon disconnected during IPC")
                    }
                    coroutineContext.ensureActive()
                } else {
                    return@withContext JSONObject()
                        .put("ok", false)
                        .put("code", "ERR_DAEMON_REMOTE")
                        .put("message", e.message ?: "Daemon remote error")
                }
            } catch (e: SecurityException) {
                return@withContext JSONObject()
                    .put("ok", false)
                    .put("code", "ERR_UNAUTHORIZED_CALLER")
                    .put("message", e.message ?: "Daemon caller unauthorized")
            } catch (e: Exception) {
                return@withContext JSONObject()
                    .put("ok", false)
                    .put("code", "ERR_DAEMON_JSON")
                    .put("message", e.message ?: "Invalid daemon response")
            }
        }
        JSONObject().put("ok", false).put("code", fallbackCode).put("message", lastBindErrorMessage.ifBlank { "Daemon unavailable" })
    }

    private suspend fun callDaemonBoolean(
        context: Context,
        backend: Backend,
        block: (IRevDaemon) -> Boolean
    ): Boolean = callDaemon(context, backend, false, block = block)

    suspend fun ping(context: Context, backend: Backend): JSONObject? = withContext(Dispatchers.IO) {
        val res = callDaemonJson(context, backend) { it.ping() }
        if (res.optBoolean("ok", false)) {
            val uid = res.optInt("uid", -1)
            if (uid >= 0) cachedDaemonUid = uid
            res
        } else {
            null
        }
    }

    suspend fun isDaemonRootUid(context: Context, backend: Backend): Boolean = withContext(Dispatchers.IO) {
        if (backend == Backend.ROOT) return@withContext true
        if (cachedDaemonUid >= 0 && isBoundAndAlive(backend)) {
            return@withContext cachedDaemonUid == 0
        }
        val uid = ping(context, backend)?.optInt("uid", -1) ?: -1
        uid == 0
    }

    suspend fun forceStop(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int = 0
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val code = callDaemon(context, backend, Int.MIN_VALUE) { d ->
            if (userId > 0) d.forceStopUser(packageName, userId) else d.forceStop(packageName)
        }
        when (code) {
            0 -> Result.success(Unit)
            Int.MIN_VALUE -> Result.failure(IllegalStateException("ERR_DAEMON_UNAVAILABLE"))
            else -> Result.failure(IllegalStateException("ERR_FORCE_STOP: Exit $code"))
        }
    }

    suspend fun queryPackageState(context: Context, backend: Backend, packageName: String, userId: Int): JSONObject =
        callDaemonJson(context, backend) { it.queryPackageState(packageName, userId) }

    suspend fun listDir(context: Context, backend: Backend, path: String): JSONObject =
        callDaemonJson(context, backend) { it.listDir(path) }

    suspend fun measurePathBytes(context: Context, backend: Backend, path: String): Long =
        callDaemon(context, backend, 0L) { it.measurePathBytes(path) }

    suspend fun readTextFile(context: Context, backend: Backend, path: String): String = withContext(Dispatchers.IO) {
        val inline = callDaemon(context, backend, "") { it.readTextFile(path).orEmpty() }
        if (inline.isNotEmpty()) return@withContext inline
        val pfd = openFileDescriptor(context, backend, path, "r") ?: return@withContext ""
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
    }

    suspend fun writeTextFile(context: Context, backend: Backend, path: String, content: String): Boolean = withContext(Dispatchers.IO) {
        if (content.length <= MAX_INLINE_TEXT_CHARS) {
            return@withContext callDaemonBoolean(context, backend) { it.writeTextFile(path, content) }
        }
        val pfd = openFileDescriptor(context, backend, path, "wt") ?: return@withContext false
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { rawOut ->
                rawOut.writer(Charsets.UTF_8).use { w ->
                    w.write(content)
                    w.flush()
                }
                runCatching { pfd.fileDescriptor.sync() }
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun mkdirs(context: Context, backend: Backend, path: String): Boolean =
        callDaemonBoolean(context, backend) { it.mkdirs(path) }

    suspend fun deletePath(context: Context, backend: Backend, path: String): Boolean =
        callDaemonBoolean(context, backend) { it.deletePath(path) }

    suspend fun packDirectory(
        context: Context,
        backend: Backend,
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean = true,
        passphrase: String = "",
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        codecSpec: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend) { d ->
        when {
            codecSpec.isNotBlank() -> d.packDirectoryWithCodec(
                sourceDir, outArchivePath, excludeCache,
                includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                passphrase, codecSpec, progressCallback(onProgress)
            )
            includeGlobs.isEmpty() && excludeGlobs.isEmpty() ->
                d.packDirectory(sourceDir, outArchivePath, excludeCache, passphrase, progressCallback(onProgress))
            else -> d.packDirectoryFiltered(
                sourceDir, outArchivePath, excludeCache,
                includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                passphrase, progressCallback(onProgress)
            )
        }
    }

    suspend fun unpackDirectory(
        context: Context,
        backend: Backend,
        archivePath: String,
        targetDir: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.unpackDirectory(archivePath, targetDir, passphrase, progressCallback(onProgress))
    }

    suspend fun installApks(
        context: Context,
        backend: Backend,
        packageName: String,
        apkPaths: List<String>,
        installerPackage: String = "",
        userId: Int = 0,
        allowDowngrade: Boolean = false,
        grantRuntimePermissions: Boolean = false
    ): JSONObject = callDaemonJson(context, backend) { d ->
        if (userId != 0 || allowDowngrade || grantRuntimePermissions) {
            d.installApksWithOptions(
                packageName,
                apkPaths.toTypedArray(),
                installerPackage,
                userId,
                allowDowngrade,
                grantRuntimePermissions
            )
        } else {
            d.installApks(packageName, apkPaths.toTypedArray(), installerPackage)
        }
    }

    suspend fun uninstallPackageKeepData(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int = 0
    ): Int = callDaemon(context, backend, -1) { it.uninstallPackageKeepData(packageName, userId) }

    suspend fun setInstallSource(
        context: Context,
        backend: Backend,
        packageName: String,
        installerPackage: String
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.setInstallSource(packageName, installerPackage)
    }

    suspend fun grantPermission(
        context: Context,
        backend: Backend,
        packageName: String,
        permission: String,
        userId: Int = 0
    ): Int = callDaemon(context, backend, -1) { d ->
        if (userId > 0) d.grantPermissionForUser(packageName, permission, userId)
        else d.grantPermission(packageName, permission)
    }

    suspend fun revokePermission(
        context: Context,
        backend: Backend,
        packageName: String,
        permission: String,
        userId: Int = 0
    ): Int = callDaemon(context, backend, -1) { d ->
        if (userId > 0) d.revokePermissionForUser(packageName, permission, userId)
        else d.revokePermission(packageName, permission)
    }

    suspend fun setAppOp(
        context: Context,
        backend: Backend,
        packageName: String,
        op: String,
        mode: String,
        userId: Int = 0,
        uidMode: Boolean = false
    ): Int = callDaemon(context, backend, -1) { d ->
        if (userId > 0 || uidMode) d.setAppOpForUser(packageName, op, mode, userId, uidMode)
        else d.setAppOp(packageName, op, mode)
    }

    suspend fun listUsers(context: Context, backend: Backend): JSONObject =
        callDaemonJson(context, backend) { it.listUsers() }

    suspend fun getAppOps(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int = 0
    ): JSONObject = callDaemonJson(context, backend) { d ->
        if (userId > 0) d.getAppOpsForUser(packageName, userId) else d.getAppOps(packageName)
    }

    suspend fun readPackageSsaid(context: Context, backend: Backend, packageName: String, userId: Int): JSONObject =
        callDaemonJson(context, backend) { it.readPackageSsaid(packageName, userId) }

    suspend fun writePackageSsaid(context: Context, backend: Backend, packageName: String, userId: Int, ssaidHex: String): Boolean =
        callDaemonBoolean(context, backend) { it.writePackageSsaid(packageName, userId, ssaidHex) }

    suspend fun getNetpolicy(context: Context, backend: Backend, uid: Int): JSONObject =
        callDaemonJson(context, backend) { it.getNetpolicy(uid) }

    suspend fun setNetpolicy(context: Context, backend: Backend, uid: Int, restrictBackground: Boolean, whitelist: Boolean): Boolean =
        callDaemonBoolean(context, backend) { it.setNetpolicy(uid, restrictBackground, whitelist) }

    suspend fun setUidNetpolicyMask(context: Context, backend: Backend, uid: Int, policyMask: Int): Boolean =
        callDaemonBoolean(context, backend) { it.setUidNetpolicyMask(uid, policyMask) }

    suspend fun setPackageEnabledState(context: Context, backend: Backend, packageName: String, userId: Int, enabledState: Int): Boolean =
        callDaemonBoolean(context, backend) { it.setPackageEnabledState(packageName, userId, enabledState) }

    suspend fun restoreVerifierGuardIfNeeded(context: Context, backend: Backend): Boolean =
        callDaemonBoolean(context, backend) { it.restoreVerifierGuardIfNeeded() }

    suspend fun beginBatchVerifierGuard(context: Context, backend: Backend): Boolean =
        callDaemonBoolean(context, backend) { it.beginBatchVerifierGuard() }

    suspend fun endBatchVerifierGuard(context: Context, backend: Backend): Boolean =
        callDaemonBoolean(context, backend) { it.endBatchVerifierGuard() }

    suspend fun applyPermissionsAndAppOpsBatch(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int,
        grantPerms: List<String>,
        revokePerms: List<String>,
        pkgOps: List<String>,
        uidOps: List<String>
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.applyPermissionsAndAppOpsBatch(
            packageName,
            userId,
            grantPerms.toTypedArray(),
            revokePerms.toTypedArray(),
            pkgOps.toTypedArray(),
            uidOps.toTypedArray()
        )
    }

    suspend fun getBatteryWhitelist(context: Context, backend: Backend, packageName: String): Boolean =
        callDaemonBoolean(context, backend) { it.getBatteryWhitelist(packageName) }

    suspend fun setBatteryWhitelist(context: Context, backend: Backend, packageName: String, whitelisted: Boolean): Boolean =
        callDaemonBoolean(context, backend) { it.setBatteryWhitelist(packageName, whitelisted) }

    suspend fun getNotificationPolicy(context: Context, backend: Backend, packageName: String): JSONObject =
        callDaemonJson(context, backend) { it.getNotificationPolicy(packageName) }

    suspend fun setNotificationPolicy(context: Context, backend: Backend, packageName: String, allowed: Boolean): Boolean =
        callDaemonBoolean(context, backend) { it.setNotificationPolicy(packageName, allowed) }

    suspend fun getSystemSetting(context: Context, backend: Backend, namespace: String, key: String): JSONObject =
        callDaemonJson(context, backend) { it.getSystemSetting(namespace, key) }

    suspend fun listSystemSettings(context: Context, backend: Backend, namespace: String): JSONObject =
        callDaemonJson(context, backend) { it.listSystemSettings(namespace) }

    suspend fun putSystemSetting(context: Context, backend: Backend, namespace: String, key: String, value: String): Boolean =
        callDaemonBoolean(context, backend) { it.putSystemSetting(namespace, key, value) }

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
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.backupSystemPhoneData(category, outArchivePath, passphrase, progressCallback(onProgress))
    }

    suspend fun restoreSystemPhoneData(
        context: Context,
        backend: Backend,
        category: String,
        archivePath: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.restoreSystemPhoneData(category, archivePath, passphrase, progressCallback(onProgress))
    }

    suspend fun listSysMountEntries(context: Context, backend: Backend): JSONObject =
        callDaemonJson(context, backend) { it.listSysMountEntries() }

    suspend fun mountSystemApp(
        context: Context,
        backend: Backend,
        packageName: String,
        apkPath: String,
        splitPaths: List<String>,
        privApp: Boolean
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.mountSystemApp(packageName, apkPath, splitPaths.toTypedArray(), privApp)
    }

    suspend fun unmountSystemApp(context: Context, backend: Backend, packageName: String): Boolean =
        callDaemonBoolean(context, backend) { it.unmountSystemApp(packageName) }

    suspend fun runSysMountMaintenance(context: Context, backend: Backend): JSONObject =
        callDaemonJson(context, backend) { it.runSysMountMaintenance() }

    suspend fun runRclone(
        context: Context,
        backend: Backend,
        configPath: String,
        args: List<String>,
        timeoutSec: Int = 60
    ): JSONObject = callDaemon(
        context,
        backend,
        JSONObject().put("exitCode", -1).put("output", "Daemon unavailable")
    ) { d ->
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
        codecSpec: String = "",
        onProgress: (percent: Int, phase: String, item: String, done: Long, total: Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend) { daemon ->
        when {
            codecSpec.isNotBlank() -> daemon.backupAppDataTreeWithCodec(
                packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache,
                includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                passphrase, codecSpec, progressCallback(onProgress)
            )
            includeGlobs.isEmpty() && excludeGlobs.isEmpty() -> daemon.backupAppDataTree(
                packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache, passphrase, progressCallback(onProgress)
            )
            else -> daemon.backupAppDataTreeFiltered(
                packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache,
                includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
                passphrase, progressCallback(onProgress)
            )
        }
    }

    suspend fun backupAdbSubtree(
        context: Context,
        backend: Backend,
        adbSourcePath: String,
        outArchivePath: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend) { daemon ->
        daemon.backupAdbSubtree(adbSourcePath, outArchivePath, passphrase, progressCallback(onProgress))
    }

    suspend fun restoreAdbSubtree(
        context: Context,
        backend: Backend,
        archivePath: String,
        adbTargetPath: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend) { daemon ->
        daemon.restoreAdbSubtree(archivePath, adbTargetPath, passphrase, progressCallback(onProgress))
    }

    suspend fun readNotificationPolicyXml(context: Context, backend: Backend): String =
        callDaemon(context, backend, "") { it.readNotificationPolicyXml().orEmpty() }

    suspend fun writeNotificationPolicyPackage(context: Context, backend: Backend, packageName: String, packageBlockXml: String): Boolean =
        callDaemonBoolean(context, backend) { it.writeNotificationPolicyPackage(packageName, packageBlockXml) }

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
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.createDaemonSnapshot(
            sourceDir, repoDir, excludeCache,
            includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
            passphrase, dryRun, progressCallback(onProgress)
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
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.restoreDaemonSnapshot(
            repoDir, snapshotId, targetDir, targetUid, targetGid, restoreSelinux, cleanRestore, passphrase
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
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.syncDaemonMirror(
            sourceDir, mirrorDir, excludeCache,
            includeGlobs.toTypedArray(), excludeGlobs.toTypedArray(),
            deleteExtraneous, dryRun, targetUid, targetGid, restoreSelinux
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
        expectedSha256: String = "",
        onProgress: (percent: Int, phase: String, item: String, done: Long, total: Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend) { daemon ->
        if (expectedSha256.isNotBlank()) {
            daemon.restoreAppDataTreeWithChecksum(
                packageName, archivePath, expectedSha256, targetDataDir, targetDeDataDir,
                targetUid, targetGid, cacheGid, restoreSelinux, cleanRestore, passphrase, progressCallback(onProgress)
            )
        } else {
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

    suspend fun openFileDescriptor(
        context: Context,
        backend: Backend,
        path: String,
        mode: String = "r"
    ): ParcelFileDescriptor? = callDaemon<ParcelFileDescriptor?>(context, backend, null) { d ->
        d.openFileDescriptor(path, mode)
    }

    suspend fun packArchiveToFd(
        context: Context,
        backend: Backend,
        requestJson: String,
        outFd: ParcelFileDescriptor,
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend, allowRetryOnDisconnect = false) { d ->
        d.packArchiveToFd(requestJson, outFd, progressCallback(onProgress))
    }

    suspend fun unpackArchiveFromFd(
        context: Context,
        backend: Backend,
        inFd: ParcelFileDescriptor,
        requestJson: String,
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = callDaemonJson(context, backend, allowRetryOnDisconnect = false) { d ->
        d.unpackArchiveFromFd(inFd, requestJson, progressCallback(onProgress))
    }

    suspend fun listArchiveEntriesPage(
        context: Context,
        backend: Backend,
        archivePath: String,
        passphrase: String = "",
        offset: Int = 0,
        limit: Int = 250
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.listArchiveEntriesPage(archivePath, passphrase, offset, limit)
    }

    suspend fun ensureSmsPermissionAllowlisted(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int = 0
    ): Boolean = callDaemonBoolean(context, backend) { d ->
        d.ensureSmsPermissionAllowlisted(packageName, userId)
    }

    suspend fun setDefaultSmsRoleHolder(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int = 0
    ): Boolean = callDaemonBoolean(context, backend) { d ->
        d.setDefaultSmsRoleHolder(packageName, userId)
    }

    suspend fun readPrivilegedWifiNetworks(
        context: Context,
        backend: Backend
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.readPrivilegedWifiNetworks()
    }

    suspend fun exportSystemWallpapersToDir(
        context: Context,
        backend: Backend,
        userId: Int,
        destDir: String
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.exportSystemWallpapersToDir(userId, destDir)
    }

    suspend fun inspectInstallVerifierState(
        context: Context,
        backend: Backend
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.inspectInstallVerifierState()
    }

    suspend fun readNotificationPolicyPackage(
        context: Context,
        backend: Backend,
        packageName: String
    ): String = callDaemon(context, backend, "") { d ->
        d.readNotificationPolicyPackage(packageName).orEmpty()
    }

    suspend fun backupArtProfiles(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int,
        outArchivePath: String,
        passphrase: String = ""
    ): JSONObject = callDaemonJson(context, backend) { d ->
        d.backupArtProfiles(packageName, userId, outArchivePath, passphrase)
    }

    suspend fun restoreArtProfiles(
        context: Context,
        backend: Backend,
        packageName: String,
        userId: Int,
        targetUid: Int,
        archivePath: String,
        passphrase: String = "",
        expectedSha256: String = ""
    ): JSONObject = callDaemonJson(context, backend) { d ->
        if (expectedSha256.isNotBlank()) {
            d.restoreArtProfilesWithChecksum(packageName, userId, targetUid, archivePath, expectedSha256, passphrase)
        } else {
            d.restoreArtProfiles(packageName, userId, targetUid, archivePath, passphrase)
        }
    }

    suspend fun unbind(context: Context) = bindMutex.withLock {
        unbindLocked(context.applicationContext)
    }

    private suspend fun unbindLocked(appCtx: Context) {
        val prevBinder = activeBinder
        val prevDeath = activeDeathRecipient
        if (prevBinder != null && prevDeath != null) {
            runCatching { prevBinder.unlinkToDeath(prevDeath, 0) }
        }
        activeBinder = null
        activeDeathRecipient = null
        if (activeRootConn != null || activeShizukuConn != null || activeShizukuArgs != null) {
            withContext(Dispatchers.Main.immediate) {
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
        }
        cachedDaemon = null
        cachedDaemonUid = -1
        activeBackend = null
    }
}
