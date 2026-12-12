package com.revbackup.core.ipc;

import com.revbackup.core.ipc.IRevProgressCallback;

interface IRevDaemon {
    String ping();
    int forceStop(String packageName);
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
        String passphrase,
        IRevProgressCallback callback
    );
    String installApks(String packageName, in String[] apkPaths, String installerPackage);
    int grantPermissions(String packageName, in String[] permissions);
    int setAppOp(String packageName, String op, String mode);
    String execArgs(in String[] argv, int timeoutSec);
}
