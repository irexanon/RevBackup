package com.revbackup.app.data.privilege

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Central input validation and path/archive safety guards for RevBackup.
 * Enforces strict package name validation, canonical path containment,
 * and SHA-256 integrity checks before any privileged operation or script execution.
 */
object SecurityValidators {

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val SAFE_REL_SEGMENT_FORBIDDEN = setOf("", ".", "..")

    private val ALLOWED_ROOT_PREFIXES = listOf(
        "/data/user/",
        "/data/user_de/",
        "/data/data/",
        "/data/adb/",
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

    /**
     * Checks that [rawPath] contains no null bytes, resolves cleanly without traversal,
     * and resides within one of the [allowedRoots] (defaulting to standard Android data/storage roots).
     */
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

    /**
     * Rejects absolute paths, Windows drive letters, null bytes, backslashes masquerading
     * as separators, and any `..` segment.
     */
    fun sanitizeArchiveEntry(raw: String): String? {
        if (raw.isBlank() || raw.indexOf('\u0000') >= 0) return null
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith("/")) return null
        if (normalized.length >= 2 && normalized[1] == ':' && normalized[0].isLetter()) return null
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) return null
        val cleaned = segments.filter { it !in SAFE_REL_SEGMENT_FORBIDDEN }
        if (cleaned.isEmpty()) return null
        return cleaned.joinToString("/")
    }

    /**
     * Checks that a symlink target does not escape [targetDir] when resolved relative to [linkFile].
     */
    fun isSafeSymlinkTarget(targetDir: File, linkFile: File, linkTarget: String): Boolean {
        if (linkTarget.isBlank() || linkTarget.indexOf('\u0000') >= 0) return false
        if (linkTarget.startsWith("/")) return false
        val canonicalRoot = targetDir.canonicalPath + File.separator
        val resolved = runCatching {
            File(linkFile.parentFile ?: targetDir, linkTarget).canonicalPath
        }.getOrNull() ?: return false
        return resolved == targetDir.canonicalPath || resolved.startsWith(canonicalRoot)
    }

    /**
     * POSIX-safe single-quote escaping for passing positional arguments to shell scripts.
     */
    fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(file), 64 * 1024).use { bis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val r = bis.read(buf)
                if (r <= 0) break
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean {
        if (expectedHex.isBlank() || !file.isFile) return false
        return computeSha256(file).equals(expectedHex.trim(), ignoreCase = true)
    }
}
