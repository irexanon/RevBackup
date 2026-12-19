package com.revbackup.core.daemon

import android.content.Context
import android.os.ParcelFileDescriptor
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

    override fun getDeviceConfig(namespace: String, key: String): String =
        delegate.getDeviceConfig(namespace, key)

    override fun putDeviceConfig(namespace: String, key: String, value: String): Boolean =
        delegate.putDeviceConfig(namespace, key, value)

    override fun deleteDeviceConfig(namespace: String, key: String): Boolean =
        delegate.deleteDeviceConfig(namespace, key)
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

    override fun packDirectoryFiltered(
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.packDirectoryFiltered(sourceDir, outArchivePath, excludeCache, includeGlobs, excludeGlobs, passphrase, callback)

    override fun backupAppDataTreeFiltered(
        packageName: String,
        sourceDataDir: String,
        sourceDeDataDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.backupAppDataTreeFiltered(
        packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache, includeGlobs, excludeGlobs, passphrase, callback
    )

    override fun backupAdbSubtree(
        adbSourcePath: String,
        outArchivePath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.backupAdbSubtree(adbSourcePath, outArchivePath, passphrase, callback)

    override fun restoreAdbSubtree(
        archivePath: String,
        adbTargetPath: String,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.restoreAdbSubtree(archivePath, adbTargetPath, passphrase, callback)

    override fun readNotificationPolicyXml(): String = delegate.readNotificationPolicyXml()

    override fun writeNotificationPolicyPackage(packageName: String, packageBlockXml: String): Boolean =
        delegate.writeNotificationPolicyPackage(packageName, packageBlockXml)

    override fun createDaemonSnapshot(
        sourceDir: String,
        repoDir: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        dryRun: Boolean,
        callback: IRevProgressCallback?
    ): String = delegate.createDaemonSnapshot(
        sourceDir, repoDir, excludeCache, includeGlobs, excludeGlobs, passphrase, dryRun, callback
    )

    override fun restoreDaemonSnapshot(
        repoDir: String,
        snapshotId: String,
        targetDir: String,
        targetUid: Int,
        targetGid: Int,
        restoreSelinux: Boolean,
        cleanRestore: Boolean,
        passphrase: String
    ): String = delegate.restoreDaemonSnapshot(
        repoDir, snapshotId, targetDir, targetUid, targetGid, restoreSelinux, cleanRestore, passphrase
    )

    override fun syncDaemonMirror(
        sourceDir: String,
        mirrorDir: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        deleteExtraneous: Boolean,
        dryRun: Boolean,
        targetUid: Int,
        targetGid: Int,
        restoreSelinux: Boolean
    ): String = delegate.syncDaemonMirror(
        sourceDir, mirrorDir, excludeCache, includeGlobs, excludeGlobs, deleteExtraneous, dryRun, targetUid, targetGid, restoreSelinux
    )

    override fun getAppLocales(packageName: String, userId: Int): String =
        delegate.getAppLocales(packageName, userId)

    override fun setAppLocales(packageName: String, userId: Int, localesCsv: String): Boolean =
        delegate.setAppLocales(packageName, userId, localesCsv)

    override fun getNotificationChannelState(packageName: String, userId: Int): String =
        delegate.getNotificationChannelState(packageName, userId)

    override fun setNotificationBubblePreference(packageName: String, userId: Int, bubblePref: Int): Boolean =
        delegate.setNotificationBubblePreference(packageName, userId, bubblePref)

    override fun grantPermission(packageName: String, permission: String): Int =
        delegate.grantPermission(packageName, permission)

    override fun revokePermission(packageName: String, permission: String): Int =
        delegate.revokePermission(packageName, permission)

    override fun openFileDescriptor(path: String, mode: String): ParcelFileDescriptor? =
        delegate.openFileDescriptor(path, mode)

    override fun packArchiveToFd(
        requestJson: String,
        outFd: ParcelFileDescriptor?,
        callback: IRevProgressCallback?
    ): String = delegate.packArchiveToFd(requestJson, outFd, callback)

    override fun unpackArchiveFromFd(
        inFd: ParcelFileDescriptor?,
        requestJson: String,
        callback: IRevProgressCallback?
    ): String = delegate.unpackArchiveFromFd(inFd, requestJson, callback)

    override fun listArchiveEntriesPage(
        archivePath: String,
        passphrase: String,
        offset: Int,
        limit: Int
    ): String = delegate.listArchiveEntriesPage(archivePath, passphrase, offset, limit)

    override fun ensureSmsPermissionAllowlisted(packageName: String, userId: Int): Boolean =
        delegate.ensureSmsPermissionAllowlisted(packageName, userId)

    override fun inspectInstallVerifierState(): String =
        delegate.inspectInstallVerifierState()

    override fun readNotificationPolicyPackage(packageName: String): String =
        delegate.readNotificationPolicyPackage(packageName)

    override fun backupArtProfiles(
        packageName: String,
        userId: Int,
        outArchivePath: String,
        passphrase: String
    ): String = delegate.backupArtProfiles(packageName, userId, outArchivePath, passphrase)

    override fun restoreArtProfiles(
        packageName: String,
        userId: Int,
        targetUid: Int,
        archivePath: String,
        passphrase: String
    ): String = delegate.restoreArtProfiles(packageName, userId, targetUid, archivePath, passphrase)

    override fun forceStopUser(packageName: String, userId: Int): Int =
        delegate.forceStopUser(packageName, userId)

    override fun installApksWithOptions(
        packageName: String,
        apkPaths: Array<out String>?,
        installerPackage: String,
        userId: Int,
        allowDowngrade: Boolean,
        grantRuntimePermissions: Boolean
    ): String = delegate.installApksWithOptions(
        packageName, apkPaths, installerPackage, userId, allowDowngrade, grantRuntimePermissions
    )

    override fun uninstallPackageKeepData(packageName: String, userId: Int): Int =
        delegate.uninstallPackageKeepData(packageName, userId)

    override fun grantPermissionForUser(packageName: String, permission: String, userId: Int): Int =
        delegate.grantPermissionForUser(packageName, permission, userId)

    override fun revokePermissionForUser(packageName: String, permission: String, userId: Int): Int =
        delegate.revokePermissionForUser(packageName, permission, userId)

    override fun setAppOpForUser(
        packageName: String,
        op: String,
        mode: String,
        userId: Int,
        uidMode: Boolean
    ): Int = delegate.setAppOpForUser(packageName, op, mode, userId, uidMode)

    override fun getAppOpsForUser(packageName: String, userId: Int): String =
        delegate.getAppOpsForUser(packageName, userId)

    override fun setUidNetpolicyMask(uid: Int, policyMask: Int): Boolean =
        delegate.setUidNetpolicyMask(uid, policyMask)

    override fun setPackageEnabledState(packageName: String, userId: Int, enabledState: Int): Boolean =
        delegate.setPackageEnabledState(packageName, userId, enabledState)

    override fun restoreVerifierGuardIfNeeded(): Boolean =
        delegate.restoreVerifierGuardIfNeeded()

    override fun packDirectoryWithCodec(
        sourceDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        codecSpec: String,
        callback: IRevProgressCallback?
    ): String = delegate.packDirectoryWithCodec(
        sourceDir, outArchivePath, excludeCache, includeGlobs, excludeGlobs, passphrase, codecSpec, callback
    )

    override fun backupAppDataTreeWithCodec(
        packageName: String,
        sourceDataDir: String,
        sourceDeDataDir: String,
        outArchivePath: String,
        excludeCache: Boolean,
        includeGlobs: Array<out String>?,
        excludeGlobs: Array<out String>?,
        passphrase: String,
        codecSpec: String,
        callback: IRevProgressCallback?
    ): String = delegate.backupAppDataTreeWithCodec(
        packageName, sourceDataDir, sourceDeDataDir, outArchivePath, excludeCache, includeGlobs, excludeGlobs, passphrase, codecSpec, callback
    )

    override fun restoreAppDataTreeWithChecksum(
        packageName: String,
        archivePath: String,
        expectedSha256: String,
        targetDataDir: String,
        targetDeDataDir: String,
        targetUid: Int,
        targetGid: Int,
        cacheGid: Int,
        restoreSelinux: Boolean,
        cleanRestore: Boolean,
        passphrase: String,
        callback: IRevProgressCallback?
    ): String = delegate.restoreAppDataTreeWithChecksum(
        packageName, archivePath, expectedSha256, targetDataDir, targetDeDataDir,
        targetUid, targetGid, cacheGid, restoreSelinux, cleanRestore, passphrase, callback
    )

    override fun restoreArtProfilesWithChecksum(
        packageName: String,
        userId: Int,
        targetUid: Int,
        archivePath: String,
        expectedSha256: String,
        passphrase: String
    ): String = delegate.restoreArtProfilesWithChecksum(
        packageName, userId, targetUid, archivePath, expectedSha256, passphrase
    )

    override fun beginBatchVerifierGuard(): Boolean = delegate.beginBatchVerifierGuard()

    override fun endBatchVerifierGuard(): Boolean = delegate.endBatchVerifierGuard()

    override fun applyPermissionsAndAppOpsBatch(
        packageName: String,
        userId: Int,
        grantPerms: Array<out String>?,
        revokePerms: Array<out String>?,
        pkgOps: Array<out String>?,
        uidOps: Array<out String>?
    ): String = delegate.applyPermissionsAndAppOpsBatch(
        packageName, userId, grantPerms, revokePerms, pkgOps, uidOps
    )

    override fun setDefaultSmsRoleHolder(packageName: String, userId: Int): Boolean =
        delegate.setDefaultSmsRoleHolder(packageName, userId)

    override fun readPrivilegedWifiNetworks(): String =
        delegate.readPrivilegedWifiNetworks()

    override fun exportSystemWallpapersToDir(userId: Int, destDir: String): String =
        delegate.exportSystemWallpapersToDir(userId, destDir)

    @Suppress("unused")
    fun destroy() {}
}
