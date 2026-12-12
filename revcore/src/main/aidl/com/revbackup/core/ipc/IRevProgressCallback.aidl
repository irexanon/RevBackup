package com.revbackup.core.ipc;

interface IRevProgressCallback {
    void onProgress(int percent, String phase, String currentItem, long bytesDone, long totalBytes);
}
