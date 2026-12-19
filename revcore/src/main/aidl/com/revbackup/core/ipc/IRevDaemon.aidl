package com.revbackup.core.ipc;

import android.os.ParcelFileDescriptor;
import com.revbackup.core.ipc.IRevProgressCallback;

interface IRevDaemon {
    String ping();

    int forceStop(String packageName);

    String queryPackageState(String packageName, int userId);

    String statPath(String path);

    String listDir(String path);

    long measurePathBytes(String path);

    String readTextFile(String path);

    boolean writeTextFile(String path, String content);

    boolean mkdirs(String path);

    boolean deletePath(String path);

    String packDirectory(
        String sourceDir,
        String outArchivePath,
        boolean excludeCache,
        String passphrase,
        IRevProgressCallback callback
    );

    String unpackDirectory(
        String archivePath,
        String targetDir,
        String passphrase,
        IRevProgressCallback callback
    );

    String backupAppDataTree(
        String packageName,
        String sourceDataDir,
        String sourceDeDataDir,
        String outArchivePath,
        boolean excludeCache,
        String passphrase,
        IRevProgressCallback callback
    );

    String restoreAppDataTree(
        String packageName,
        String archivePath,
        String targetDataDir,
        String targetDeDataDir,
        int targetUid,
        int targetGid,
        int cacheGid,
        boolean restoreSelinux,
        boolean cleanRestore,
        String passphrase,
        IRevProgressCallback callback
    );

    String installApks(String packageName, in String[] apkPaths, String installerPackage);

    String setInstallSource(String packageName, String installerPackage);

    int grantPermissions(String packageName, in String[] permissions);

    int setAppOp(String packageName, String op, String mode);

    String getAppOps(String packageName);

    String listUsers();

    String readPackageSsaid(String packageName, int userId);

    boolean writePackageSsaid(String packageName, int userId, String ssaidHex);

    String getNetpolicy(int uid);

    boolean setNetpolicy(int uid, boolean restrictBackground, boolean whitelist);

    boolean getBatteryWhitelist(String packageName);

    boolean setBatteryWhitelist(String packageName, boolean whitelisted);

    String getNotificationPolicy(String packageName);

    boolean setNotificationPolicy(String packageName, boolean allowed);

    String getSystemSetting(String namespace, String key);

    String listSystemSettings(String namespace);

    boolean putSystemSetting(String namespace, String key, String value);

    boolean deleteSystemSetting(String namespace, String key);
    String getDeviceConfig(String namespace, String key);
    boolean putDeviceConfig(String namespace, String key, String value);
    boolean deleteDeviceConfig(String namespace, String key);

    String backupSystemPhoneData(
        String category,
        String outArchivePath,
        String passphrase,
        IRevProgressCallback callback
    );

    String restoreSystemPhoneData(
        String category,
        String archivePath,
        String passphrase,
        IRevProgressCallback callback
    );

    String listSysMountEntries();

    String mountSystemApp(String packageName, String apkPath, in String[] splitPaths, boolean privApp);

    boolean unmountSystemApp(String packageName);

    String runSysMountMaintenance();

    String runRclone(String configPath, in String[] args, int timeoutSec);

    String packDirectoryFiltered(
        String sourceDir,
        String outArchivePath,
        boolean excludeCache,
        in String[] includeGlobs,
        in String[] excludeGlobs,
        String passphrase,
        IRevProgressCallback callback
    );
    String backupAppDataTreeFiltered(
        String packageName,
        String sourceDataDir,
        String sourceDeDataDir,
        String outArchivePath,
        boolean excludeCache,
        in String[] includeGlobs,
        in String[] excludeGlobs,
        String passphrase,
        IRevProgressCallback callback
    );
    String backupAdbSubtree(
        String adbSourcePath,
        String outArchivePath,
        String passphrase,
        IRevProgressCallback callback
    );
    String restoreAdbSubtree(
        String archivePath,
        String adbTargetPath,
        String passphrase,
        IRevProgressCallback callback
    );
    String readNotificationPolicyXml();
    boolean writeNotificationPolicyPackage(String packageName, String packageBlockXml);
    String createDaemonSnapshot(
        String sourceDir,
        String repoDir,
        boolean excludeCache,
        in String[] includeGlobs,
        in String[] excludeGlobs,
        String passphrase,
        boolean dryRun,
        IRevProgressCallback callback
    );
    String restoreDaemonSnapshot(
        String repoDir,
        String snapshotId,
        String targetDir,
        int targetUid,
        int targetGid,
        boolean restoreSelinux,
        boolean cleanRestore,
        String passphrase
    );
    String syncDaemonMirror(
        String sourceDir,
        String mirrorDir,
        boolean excludeCache,
        in String[] includeGlobs,
        in String[] excludeGlobs,
        boolean deleteExtraneous,
        boolean dryRun,
        int targetUid,
        int targetGid,
        boolean restoreSelinux
    );

    String getAppLocales(String packageName, int userId);
    boolean setAppLocales(String packageName, int userId, String localesCsv);
    String getNotificationChannelState(String packageName, int userId);
    boolean setNotificationBubblePreference(String packageName, int userId, int bubblePref);
    int grantPermission(String packageName, String permission);
    int revokePermission(String packageName, String permission);

    ParcelFileDescriptor openFileDescriptor(String path, String mode);
    String packArchiveToFd(String requestJson, in ParcelFileDescriptor outFd, IRevProgressCallback callback);
    String unpackArchiveFromFd(in ParcelFileDescriptor inFd, String requestJson, IRevProgressCallback callback);
    String listArchiveEntriesPage(String archivePath, String passphrase, int offset, int limit);
    boolean ensureSmsPermissionAllowlisted(String packageName, int userId);
    String inspectInstallVerifierState();
    String readNotificationPolicyPackage(String packageName);
    String backupArtProfiles(String packageName, int userId, String outArchivePath, String passphrase);
    String restoreArtProfiles(String packageName, int userId, int targetUid, String archivePath, String passphrase);

    int forceStopUser(String packageName, int userId);
    String installApksWithOptions(
        String packageName,
        in String[] apkPaths,
        String installerPackage,
        int userId,
        boolean allowDowngrade,
        boolean grantRuntimePermissions
    );
    int uninstallPackageKeepData(String packageName, int userId);
    int grantPermissionForUser(String packageName, String permission, int userId);
    int revokePermissionForUser(String packageName, String permission, int userId);
    int setAppOpForUser(String packageName, String op, String mode, int userId, boolean uidMode);
    String getAppOpsForUser(String packageName, int userId);
    boolean setUidNetpolicyMask(int uid, int policyMask);
    boolean setPackageEnabledState(String packageName, int userId, int enabledState);
    boolean restoreVerifierGuardIfNeeded();
    String packDirectoryWithCodec(
        String sourceDir,
        String outArchivePath,
        boolean excludeCache,
        in String[] includeGlobs,
        in String[] excludeGlobs,
        String passphrase,
        String codecSpec,
        IRevProgressCallback callback
    );
    String backupAppDataTreeWithCodec(
        String packageName,
        String sourceDataDir,
        String sourceDeDataDir,
        String outArchivePath,
        boolean excludeCache,
        in String[] includeGlobs,
        in String[] excludeGlobs,
        String passphrase,
        String codecSpec,
        IRevProgressCallback callback
    );
    String restoreAppDataTreeWithChecksum(
        String packageName,
        String archivePath,
        String expectedSha256,
        String targetDataDir,
        String targetDeDataDir,
        int targetUid,
        int targetGid,
        int cacheGid,
        boolean restoreSelinux,
        boolean cleanRestore,
        String passphrase,
        IRevProgressCallback callback
    );
    String restoreArtProfilesWithChecksum(
        String packageName,
        int userId,
        int targetUid,
        String archivePath,
        String expectedSha256,
        String passphrase
    );
    boolean beginBatchVerifierGuard();
    boolean endBatchVerifierGuard();
    String applyPermissionsAndAppOpsBatch(
        String packageName,
        int userId,
        in String[] grantPerms,
        in String[] revokePerms,
        in String[] pkgOps,
        in String[] uidOps
    );
    boolean setDefaultSmsRoleHolder(String packageName, int userId);
    String readPrivilegedWifiNetworks();
    String exportSystemWallpapersToDir(int userId, String destDir);
}
