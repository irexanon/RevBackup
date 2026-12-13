package com.revbackup.core.privilege

import android.os.Build
import java.io.File

/**
 * Resolves user-facing external storage paths (`/sdcard/...`, `/storage/emulated/<uid>/...`,
 * `/storage/<UUID>/...`) to kernel-direct backing directories (`/data/media/<uid>/...`,
 * `/mnt/expand/<UUID>/media/<uid>/...`) when running with root on Android 11+ (API 30+),
 * bypassing the slow userspace FUSE daemon.
 */
object RevPathResolver {

    fun resolvePrivilegedPath(
        rawPath: String,
        userId: Int = 0,
        isRooted: Boolean = true,
        sdkInt: Int = Build.VERSION.SDK_INT,
        existsCheck: (String) -> Boolean = { File(it).exists() }
    ): String {
        val trimmed = rawPath.trim()
        if (!isRooted || sdkInt < Build.VERSION_CODES.R || trimmed.isEmpty()) {
            return rawPath
        }
        val normalized = if (trimmed.length > 1) trimmed.trimEnd('/') else trimmed

        // 1. /sdcard or /sdcard/... -> /data/media/0 or /data/media/0/...
        if (normalized == "/sdcard" || normalized.startsWith("/sdcard/")) {
            val suffix = normalized.removePrefix("/sdcard")
            val mediaRoot = "/data/media/$userId"
            if (existsCheck(mediaRoot)) {
                return mediaRoot + suffix
            }
        }

        // 2. /storage/emulated/<uid>/... -> /data/media/<uid>/...
        if (normalized.startsWith("/storage/emulated/")) {
            val rest = normalized.removePrefix("/storage/emulated/")
            val slashIdx = rest.indexOf('/')
            val uidStr = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
            val parsedUid = uidStr.toIntOrNull()
            if (parsedUid != null && parsedUid >= 0) {
                val suffix = if (slashIdx >= 0) rest.substring(slashIdx) else ""
                val mediaRoot = "/data/media/$parsedUid"
                if (existsCheck(mediaRoot)) {
                    return mediaRoot + suffix
                }
            }
        }

        // 3. Adoptable / secondary volume /storage/<UUID>/... -> /mnt/expand/<UUID>/media/<uid>/...
        if (normalized.startsWith("/storage/")) {
            val rest = normalized.removePrefix("/storage/")
            val slashIdx = rest.indexOf('/')
            val volId = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
            if (volId.isNotBlank() && volId != "emulated" && volId != "self") {
                val suffix = if (slashIdx >= 0) rest.substring(slashIdx) else ""
                val expandRoot = "/mnt/expand/$volId/media/$userId"
                if (existsCheck(expandRoot)) {
                    return expandRoot + suffix
                }
            }
        }

        return rawPath
    }
}
