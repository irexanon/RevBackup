package com.revbackup.core.security

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Input validation, path containment, and archive extraction safety guards for RevCore.
 */
object RevSecurityGuards {
    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val FORBIDDEN_REL_SEGMENTS = setOf("", ".", "..")
    private val ALLOWED_ROOT_PREFIXES = listOf(
        "/data/user/",
        "/data/user_de/",
        "/data/data/",
        "/data/adb/",
        "/data/misc/",
        "/data/system/",
        "/sdcard/",
        "/storage/"
    )

    fun isValidPackageName(packageName: String): Boolean =
        packageName.length in 3..255 && PACKAGE_NAME_REGEX.matches(packageName)

    fun requireValidPackageName(packageName: String): String {
        require(isValidPackageName(packageName)) {
            "ERR_INVALID_PACKAGE: Invalid package name '$packageName'"
        }
        return packageName
    }

    fun isPathUnderAllowedRoot(
        rawPath: String,
        allowedRoots: List<String> = ALLOWED_ROOT_PREFIXES
    ): Boolean {
        if (rawPath.isBlank() || rawPath.indexOf('\u0000') >= 0) return false
        val canonical = runCatching { File(rawPath).canonicalPath }.getOrNull() ?: return false
        return allowedRoots.any { root ->
            val normalizedRoot = if (root.endsWith('/')) root else "$root/"
            val rootExact = root.trimEnd('/')
            canonical == rootExact || canonical.startsWith(normalizedRoot)
        }
    }

    fun requirePathUnderTarget(targetDir: File, relativeEntry: String): File {
        val safe = sanitizeArchiveEntry(relativeEntry)
            ?: throw SecurityException("ERR_UNSAFE_ARCHIVE: Rejected archive entry '$relativeEntry'")
        val canonicalRoot = targetDir.canonicalPath + File.separator
        val outFile = File(targetDir, safe)
        val outCanonical = outFile.canonicalPath
        if (outCanonical != targetDir.canonicalPath && !outCanonical.startsWith(canonicalRoot)) {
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
        if (linkTarget.startsWith("/")) return false
        val parentDir = linkFile.parentFile ?: return false
        val canonicalRoot = runCatching { targetRoot.canonicalPath }.getOrNull() ?: return false
        val resolved = runCatching { File(parentDir, linkTarget).canonicalPath }.getOrNull() ?: return false
        return resolved == canonicalRoot || resolved.startsWith("$canonicalRoot${File.separator}")
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        BufferedInputStream(FileInputStream(file)).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
