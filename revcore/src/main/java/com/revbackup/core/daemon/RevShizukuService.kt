package com.revbackup.core.daemon

import android.content.Context
import androidx.annotation.Keep
import com.revbackup.core.ipc.IRevDaemon
import com.revbackup.core.ipc.IRevProgressCallback

/**
 * Shizuku UserService hosting RevDaemonImpl inside uid 2000 (or uid 0 when Shizuku runs as root).
 */
@Keep
class RevShizukuService : IRevDaemon.Stub {
    private val delegate = RevDaemonImpl("shizuku")

    @Suppress("unused")
    constructor()

    @Suppress("unused")
    constructor(@Suppress("UNUSED_PARAMETER") context: Context)

    override fun ping(): String = delegate.ping()
    override fun forceStop(packageName: String): Int = delegate.forceStop(packageName)
    override fun statPath(path: String): String = delegate.statPath(path)
    override fun listDir(path: String): String = delegate.listDir(path)
    override fun measurePathBytes(path: String): Long = delegate.measurePathBytes(path)
    override fun readTextFile(path: String): String = delegate.readTextFile(path)
    override fun writeTextFile(path: String, content: String): Boolean = delegate.writeTextFile(path, content)
    override fun mkdirs(path: String): Boolean = delegate.mkdirs(path)
    override fun deletePath(path: String): Boolean = delegate.deletePath(path)

    override fun packDirectory(
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.packDirectory(sourceDir, outArchivePath, excludeCache, passphrase, callback)

    override fun unpackDirectory(
        archivePath: String,
        targetDir: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.unpackDirectory(archivePath, targetDir, passphrase, callback)

    override fun backupAppDataTree(
        packageName: String,
        sourceDataDir: String,
        sourceDeDataDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.backupAppDataTree(
        packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache, passphrase, callback
    )

    override fun restoreAppDataTree(
        packageName: String,
        archivePath: String,
        targetDataDir: String,
        targetDeDataDir: String,
        targetUid: Int,
        targetGid: Int,
        cacheGid: Int,
        restoreSelinux: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.restoreAppDataTree(
        packageName, archivePath, targetDataDir, targetDeDataDir,
        targetUid, targetGid, cacheGid, restoreSelinux, passphrase, callback
    )

    override fun installApks(packageName: String, apkPaths: Array<out String>?, installerPackage: String): String =
        delegate.installApks(packageName, apkPaths, installerPackage)

    override fun grantPermissions(packageName: String, permissions: Array<out String>?): Int =
        delegate.grantPermissions(packageName, permissions)

    override fun setAppOp(packageName: String, op: String, mode: String): Int =
        delegate.setAppOp(packageName, op, mode)

    override fun execArgs(argv: Array<out String>?, timeoutSec: Int): String =
        delegate.execArgs(argv, timeoutSec)

    @Suppress("unused")
    fun destroy() {}
}
