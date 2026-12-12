package com.revbackup.core.ipc;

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
}
