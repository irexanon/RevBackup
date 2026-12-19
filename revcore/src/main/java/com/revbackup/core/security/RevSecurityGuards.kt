package com.revbackup.core.security

import com.revbackup.core.privilege.PrivilegeMode
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Security guards for RevCore:
 * - Path traversal & symlink-escape rejection
 * - Strict daemon allowlisted read/write roots (no /data/adb, /data/system, /data/misc writes)
 * - Skip rules for RevBackup itself, root managers, and Shizuku when active
 * - Safe package/setting/glob validation
 */
object RevSecurityGuards {
    const val SELF_PACKAGE = "com.revbackup.app"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    val ROOT_MANAGER_PACKAGES: Set<String> = setOf(
        "com.topjohnwu.magisk",
        "io.github.vvb2060.magisk",
        "io.github.huskydg.magisk",
        "me.weishu.kernelsu",
        "com.rifsxd.ksunext",
        "me.bmax.apatch",
        "com.sukisu.ultra",
        "com.shirkneko.sukisu",
        "eu.chainfire.supersu",
        "com.kingroot.kinguser"
    )

    private val ROOT_ONLY_PATH_ROOTS: List<String> = listOf(
        "/data/user",
        "/data/user_de",
        "/data/data",
        "/data/adb",
        "/data/system",
        "/data/misc",
        "/data/misc_ce"
    )

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val FORBIDDEN_REL_SEGMENTS = setOf("", ".")
    private val SETTING_KEY_REGEX = Regex("^[A-Za-z0-9_.-]{1,128}$")
    private val ALLOWED_SETTING_NAMESPACES = setOf("global", "system", "secure")
    private const val HASH_BUFFER_SIZE = 256 * 1024

    val ALLOWED_READ_ROOTS: List<String> = listOf(
        "/data/user",
        "/data/user_de",
        "/data/data",
        "/data/app",
        "/data/media",
        "/data/adb",
        "/data/misc_ce",
        "/data/misc/apexdata/com.android.wifi",
        "/data/misc/wifi",
        "/data/misc/bluedroid",
        "/storage",
        "/sdcard",
        "/mnt/media_rw",
        "/mnt/expand"
    )

    /**
     * Strictly narrowed writable/deletable roots for generic daemon file operations.
     * /data/adb, /data/system, and /data/misc are intentionally EXCLUDED.
     */
    val ALLOWED_WRITE_ROOTS: List<String> = listOf(
        "/data/user",
        "/data/user_de",
        "/data/data",
        "/data/media",
        "/storage",
        "/sdcard",
        "/mnt/media_rw",
        "/mnt/expand"
    )

    private val DEVICE_CONFIG_NAMESPACE_REGEX = Regex("^[a-z0-9_]{2,64}$")
    private val DEVICE_CONFIG_KEY_REGEX = Regex("^[A-Za-z0-9_.-]{1,128}$")

    fun isValidDeviceConfigNamespace(ns: String): Boolean = DEVICE_CONFIG_NAMESPACE_REGEX.matches(ns)
    fun isValidDeviceConfigKey(key: String): Boolean = DEVICE_CONFIG_KEY_REGEX.matches(key)

    fun isValidPackageName(pkg: String): Boolean =
        pkg.length in 3..255 && PACKAGE_NAME_REGEX.matches(pkg)

    fun isValidSettingNamespace(ns: String): Boolean = ns in ALLOWED_SETTING_NAMESPACES

    fun isValidSettingKey(key: String): Boolean = SETTING_KEY_REGEX.matches(key)

    /**
     * Returns a non-null human reason if [packageName] must be skipped during backup or restore:
     * 1. RevBackup itself (backing up or restoring self corrupts active state/process)
     * 2. Active root managers (Magisk, KernelSU, KSU-Next, APatch, SukiSU)
     * 3. Shizuku manager when Shizuku is the active privilege mode
     */
    fun skipReasonForPackage(
        packageName: String,
        activeMode: PrivilegeMode,
        selfPackage: String = SELF_PACKAGE,
        shizukuBackendActive: Boolean = (activeMode == PrivilegeMode.SHIZUKU)
    ): String? {
        val pkg = packageName.trim()
        if (pkg == selfPackage || pkg == SELF_PACKAGE) {
            return "Skipped RevBackup ($pkg) to avoid self-corruption during backup/restore."
        }
        if (pkg in ROOT_MANAGER_PACKAGES) {
            return "Skipped root manager ($pkg) to protect root access."
        }
        if ((activeMode == PrivilegeMode.SHIZUKU || shizukuBackendActive) && pkg == SHIZUKU_PACKAGE) {
            return "Skipped Shizuku ($pkg) while Shizuku is the active privilege backend."
        }
        return null
    }

    fun shouldSkipPackage(
        packageName: String,
        activeMode: PrivilegeMode,
        selfPackage: String = SELF_PACKAGE,
        shizukuBackendActive: Boolean = (activeMode == PrivilegeMode.SHIZUKU)
    ): Boolean = skipReasonForPackage(packageName, activeMode, selfPackage, shizukuBackendActive) != null

    /**
     * Daemon-side guard ensuring RevBackup itself, active root managers, and Shizuku (when running
     * under Shizuku, whether ADB uid 2000 or root-started uid 0) can never be force-stopped,
     * overwritten, downgraded, or unmounted via IPC.
     */
    fun isProtectedDaemonTarget(
        packageName: String,
        modeLabel: String = "root",
        selfPackage: String = SELF_PACKAGE
    ): Boolean {
        val isShizuku = modeLabel.equals("shizuku", ignoreCase = true)
        val mode = if (isShizuku) PrivilegeMode.SHIZUKU else PrivilegeMode.ROOT
        return shouldSkipPackage(packageName, mode, selfPackage, shizukuBackendActive = isShizuku)
    }

    /**
     * True when [rawPath] resides under a filesystem subtree that Android SELinux restricts
     * strictly to uid 0 (inaccessible to ADB/Shizuku uid 2000).
     */
    fun isRootOnlyPath(rawPath: String): Boolean {
        if (rawPath.isBlank()) return false
        val trimmed = rawPath.trim()
        val rawMatch = ROOT_ONLY_PATH_ROOTS.any { root ->
            trimmed == root || trimmed.startsWith("$root/")
        }
        if (rawMatch) return true
        return isUnderAllowedRoots(trimmed, ROOT_ONLY_PATH_ROOTS)
    }

    fun isAllowedReadPath(rawPath: String): Boolean = isUnderAllowedRoots(rawPath, ALLOWED_READ_ROOTS)

    fun isAllowedWritePath(rawPath: String): Boolean = isUnderAllowedRoots(rawPath, ALLOWED_WRITE_ROOTS)

    fun isUnderAllowedRoots(rawPath: String, allowedRoots: List<String>): Boolean {
        if (rawPath.isBlank() || rawPath.indexOf('\u0000') >= 0) return false
        val rawFile = File(rawPath)
        if (!rawFile.isAbsolute) return false
        val canonical = runCatching { rawFile.canonicalPath }.getOrNull() ?: return false
        return allowedRoots.any { root ->
            val rootExact = root.trimEnd('/')
            val normalizedRoot = "$rootExact/"
            canonical == rootExact || canonical.startsWith(normalizedRoot)
        }
    }

    fun requirePathUnderTarget(targetDir: File, relativeEntry: String): File {
        val safe = sanitizeArchiveEntry(relativeEntry)
            ?: throw SecurityException("ERR_UNSAFE_ARCHIVE: Rejected archive entry '$relativeEntry'")
        val canonicalTarget = targetDir.canonicalPath
        val canonicalRoot = if (canonicalTarget.endsWith(File.separator)) canonicalTarget else canonicalTarget + File.separator
        val outFile = File(targetDir, safe)
        val outCanonical = outFile.canonicalPath
        if (outCanonical != canonicalTarget && !outCanonical.startsWith(canonicalRoot)) {
            throw SecurityException("ERR_UNSAFE_ARCHIVE: Path traversal detected for '$relativeEntry'")
        }
        return outFile
    }

    fun sanitizeArchiveEntry(raw: String): String? {
        if (raw.isBlank() || raw.indexOf('\u0000') >= 0) return null
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith("/")) return null
        if (normalized.length >= 2 && normalized[1] == ':' && normalized[0].isLetter()) return null
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) return null
        val cleaned = segments.filter { it !in FORBIDDEN_REL_SEGMENTS }
        if (cleaned.isEmpty()) return null
        return cleaned.joinToString("/")
    }

    fun isSafeSymlinkTarget(targetRoot: File, linkFile: File, linkTarget: String): Boolean {
        if (linkTarget.isBlank() || linkTarget.indexOf('\u0000') >= 0) return false
        val canonicalRoot = runCatching { targetRoot.canonicalPath }.getOrNull() ?: return false
        val resolved = if (linkTarget.startsWith("/")) {
            runCatching { File(linkTarget).canonicalPath }.getOrNull() ?: return false
        } else {
            val parentDir = linkFile.parentFile ?: return false
            runCatching { File(parentDir, linkTarget).canonicalPath }.getOrNull() ?: return false
        }
        return resolved == canonicalRoot || resolved.startsWith("$canonicalRoot${File.separator}")
    }

    /**
     * Glob matcher supporting `*`, `**`, and `?` for per-app include/exclude path rules.
     */
    fun matchesGlob(relativePath: String, pattern: String): Boolean {
        val normPath = relativePath.replace('\\', '/').trimStart('/')
        val normPat = pattern.trim().replace('\\', '/').trimStart('/')
        if (normPat.isEmpty()) return false
        val regex = buildString {
            append('^')
            var i = 0
            while (i < normPat.length) {
                when (val c = normPat[i]) {
                    '*' -> {
                        if (i + 1 < normPat.length && normPat[i + 1] == '*') {
                            append(".*")
                            i += 2
                            if (i < normPat.length && normPat[i] == '/') i++
                            continue
                        } else {
                            append("[^/]*")
                        }
                    }
                    '?' -> append("[^/]")
                    '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> {
                        append('\\').append(c)
                    }
                    else -> append(c)
                }
                i++
            }
            append('$')
        }
        return Regex(regex).matches(normPath)
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(HASH_BUFFER_SIZE)
        BufferedInputStream(FileInputStream(file), HASH_BUFFER_SIZE).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
