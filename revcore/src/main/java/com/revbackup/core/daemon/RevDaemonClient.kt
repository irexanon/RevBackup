package com.revbackup.core.daemon

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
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
 * Unified AIDL Binder client connecting cleanly to RevRootService (libsu) or RevShizukuService (Shizuku).
 */
object RevDaemonClient {
    enum class Backend { ROOT, SHIZUKU }

    private val bindMutex = Mutex()
    @Volatile private var activeBackend: Backend? = null
    @Volatile private var cachedDaemon: IRevDaemon? = null
    private var activeRootConn: ServiceConnection? = null
    private var activeShizukuConn: ServiceConnection? = null
    private var activeShizukuArgs: Shizuku.UserServiceArgs? = null

    suspend fun getOrBind(
        context: Context,
        backend: Backend,
        timeoutMs: Long = 8_000L
    ): IRevDaemon? = bindMutex.withLock {
        val current = cachedDaemon
        if (current != null && activeBackend == backend && current.asBinder().isBinderAlive) {
            return@withLock current
        }
        unbindLocked(context)
        val appCtx = context.applicationContext
        val deferred = CompletableDeferred<IRevDaemon?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val daemon = IRevDaemon.Stub.asInterface(service)
                if (daemon != null) {
                    runCatching {
                        service?.linkToDeath({
                            cachedDaemon = null
                            activeBackend = null
                        }, 0)
                    }
                    cachedDaemon = daemon
                    activeBackend = backend
                }
                if (!deferred.isCompleted) deferred.complete(daemon)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                cachedDaemon = null
                activeBackend = null
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }
        withContext(Dispatchers.Main) {
            when (backend) {
                Backend.ROOT -> {
                    activeRootConn = conn
                    RootService.bind(Intent(appCtx, RevRootService::class.java), conn)
                }
                Backend.SHIZUKU -> {
                    val args = Shizuku.UserServiceArgs(ComponentName(appCtx, RevShizukuService::class.java))
                        .daemon(false)
                        .processNameSuffix("rev_shizuku")
                        .version(1)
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

    suspend fun ping(context: Context, backend: Backend): JSONObject? = withContext(Dispatchers.IO) {
        runCatching { getOrBind(context, backend)?.let { JSONObject(it.ping()) } }.getOrNull()
    }

    suspend fun forceStop(context: Context, backend: Backend, packageName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val d = getOrBind(context, backend) ?: error("ERR_DAEMON_UNAVAILABLE")
                val code = d.forceStop(packageName)
                if (code != 0) error("ERR_FORCE_STOP: Exit $code")
            }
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
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        val cb = object : IRevProgressCallback.Stub() {
            override fun onProgress(percent: Int, phase: String?, currentItem: String?, bytesDone: Long, totalBytes: Long) {
                onProgress(percent, phase.orEmpty(), currentItem.orEmpty(), bytesDone, totalBytes)
            }
        }
        JSONObject(d.packDirectory(sourceDir, outArchivePath, excludeCache, passphrase, cb))
    }

    suspend fun unpackDirectory(
        context: Context,
        backend: Backend,
        archivePath: String,
        targetDir: String,
        passphrase: String = "",
        onProgress: (Int, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        val cb = object : IRevProgressCallback.Stub() {
            override fun onProgress(percent: Int, phase: String?, currentItem: String?, bytesDone: Long, totalBytes: Long) {
                onProgress(percent, phase.orEmpty(), currentItem.orEmpty(), bytesDone, totalBytes)
            }
        }
        JSONObject(d.unpackDirectory(archivePath, targetDir, passphrase, cb))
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

    suspend fun execArgs(
        context: Context,
        backend: Backend,
        argv: List<String>,
        timeoutSec: Int = 30
    ): JSONObject = withContext(Dispatchers.IO) {
        val d = getOrBind(context, backend) ?: return@withContext JSONObject().put("exitCode", -1).put("output", "Daemon unavailable")
        JSONObject(d.execArgs(argv.toTypedArray(), timeoutSec))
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
        onProgress: (percent: Int, phase: String, item: String, done: Long, total: Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val daemon = getOrBind(context, backend)
            ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        val cb = object : IRevProgressCallback.Stub() {
            override fun onProgress(percent: Int, phase: String?, currentItem: String?, bytesDone: Long, totalBytes: Long) {
                onProgress(percent, phase.orEmpty(), currentItem.orEmpty(), bytesDone, totalBytes)
            }
        }
        JSONObject(
            daemon.backupAppDataTree(
                packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache, passphrase, cb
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
        passphrase: String = "",
        onProgress: (percent: Int, phase: String, item: String, done: Long, total: Long) -> Unit = { _, _, _, _, _ -> }
    ): JSONObject = withContext(Dispatchers.IO) {
        val daemon = getOrBind(context, backend)
            ?: return@withContext JSONObject().put("ok", false).put("code", "ERR_DAEMON_UNAVAILABLE")
        val cb = object : IRevProgressCallback.Stub() {
            override fun onProgress(percent: Int, phase: String?, currentItem: String?, bytesDone: Long, totalBytes: Long) {
                onProgress(percent, phase.orEmpty(), currentItem.orEmpty(), bytesDone, totalBytes)
            }
        }
        JSONObject(
            daemon.restoreAppDataTree(
                packageName, archivePath, targetDataDir, targetDeDataDir,
                targetUid, targetGid, cacheGid, restoreSelinux, passphrase, cb
            )
        )
    }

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
