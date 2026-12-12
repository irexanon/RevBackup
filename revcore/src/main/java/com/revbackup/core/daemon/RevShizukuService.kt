package com.revbackup.core.daemon

import android.content.Context
import androidx.annotation.Keep
import com.revbackup.core.ipc.IRevDaemon
import com.revbackup.core.ipc.IRevProgressCallback

/**
 * Shizuku UserService hosting RevDaemonImpl inside uid 2000 (or uid 0 when Shizuku runs as root),
 * locked strictly to the calling RevBackup app UID.
 */
@Keep
class RevShizukuService : IRevDaemon.Stub {
    private val delegate: RevDaemonImpl

    @Suppress("unused")
    constructor() {
        delegate = RevDaemonImpl("shizuku")
    }

    @Suppress("unused")
    constructor(context: Context) {
        val appUid = runCatching { context.applicationInfo.uid }.getOrDefault(-1)
            .takeIf { it > 0 }
            ?: RevDaemonImpl.resolveRevBackupUidFromPackagesList()
        delegate = RevDaemonImpl("shizuku", appUid)
    }

    override fun ping(): String = delegate.ping()
    override fun forceStop(packageName: String): Int = delegate.forceStop(packageName)
    override fun queryPackageState(packageName: String, userId: Int): String = delegate.queryPackageState(packageName, userId)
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
        cleanRestore: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.restoreAppDataTree(
        packageName, archivePath, targetDataDir, targetDeDataDir,
        targetUid, targetGid, cacheGid, restoreSelinux, cleanRestore, passphrase, callback
    )

    override fun installApks(packageName: String, apkPaths: Array<out String>?, installerPackage: String): String =
        delegate.installApks(packageName, apkPaths, installerPackage)

    override fun setInstallSource(packageName: String, installerPackage: String): String =
        delegate.setInstallSource(packageName, installerPackage)

    override fun grantPermissions(packageName: String, permissions: Array<out String>?): Int =
        delegate.grantPermissions(packageName, permissions)

    override fun setAppOp(packageName: String, op: String, mode: String): Int =
        delegate.setAppOp(packageName, op, mode)

    override fun getAppOps(packageName: String): String = delegate.getAppOps(packageName)
    override fun listUsers(): String = delegate.listUsers()
    override fun readPackageSsaid(packageName: String, userId: Int): String = delegate.readPackageSsaid(packageName, userId)
    override fun writePackageSsaid(packageName: String, userId: Int, ssaidHex: String): Boolean =
        delegate.writePackageSsaid(packageName, userId, ssaidHex)
    override fun getNetpolicy(uid: Int): String = delegate.getNetpolicy(uid)
    override fun setNetpolicy(uid: Int, restrictBackground: Boolean, whitelist: Boolean): Boolean =
        delegate.setNetpolicy(uid, restrictBackground, whitelist)
    override fun getBatteryWhitelist(packageName: String): Boolean = delegate.getBatteryWhitelist(packageName)
    override fun setBatteryWhitelist(packageName: String, whitelisted: Boolean): Boolean =
        delegate.setBatteryWhitelist(packageName, whitelisted)
    override fun getNotificationPolicy(packageName: String): String = delegate.getNotificationPolicy(packageName)
    override fun setNotificationPolicy(packageName: String, allowed: Boolean): Boolean =
        delegate.setNotificationPolicy(packageName, allowed)
    override fun getSystemSetting(namespace: String, key: String): String = delegate.getSystemSetting(namespace, key)
    override fun listSystemSettings(namespace: String): String = delegate.listSystemSettings(namespace)
    override fun putSystemSetting(namespace: String, key: String, value: String): Boolean =
        delegate.putSystemSetting(namespace, key, value)
    override fun deleteSystemSetting(namespace: String, key: String): Boolean =
        delegate.deleteSystemSetting(namespace, key)
    override fun backupSystemPhoneData(
        category: String,
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.backupSystemPhoneData(category, outArchivePath, passphrase, callback)
    override fun restoreSystemPhoneData(
        category: String,
        archivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.restoreSystemPhoneData(category, archivePath, passphrase, callback)
    override fun listSysMountEntries(): String = delegate.listSysMountEntries()
    override fun mountSystemApp(packageName: String, apkPath: String, splitPaths: Array<out String>?, privApp: Boolean): String =
        delegate.mountSystemApp(packageName, apkPath, splitPaths, privApp)
    override fun unmountSystemApp(packageName: String): Boolean = delegate.unmountSystemApp(packageName)
    override fun runSysMountMaintenance(): String = delegate.runSysMountMaintenance()
    override fun runRclone(configPath: String, args: Array<out String>?, timeoutSec: Int): String =
        delegate.runRclone(configPath, args, timeoutSec)

    @Suppress("unused")
    fun destroy() {}
}
