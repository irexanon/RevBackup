package com.revbackup.core.crypto

import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.security.RevSecurityGuards
import org.json.JSONObject
import java.io.File

/**
 * Seals sensitive backup manifest metadata (permissions, AppOps, SSAID, notification policy XML,
 * accessibility/notification listeners, shared libs, file list, notes/tags) into an Argon2id +
 * AES-256-GCM encrypted sidecar (`meta.rvb2`) so encrypted backups reveal nothing on storage or cloud
 * without the passphrase, while keeping minimal non-sensitive listing fields in `manifest.json`.
 */
object RevSealedMetadata {
    const val SEALED_META_FILE = "meta.rvb2"

    val SENSITIVE_KEYS: Set<String> = setOf(
        "title",
        "label",
        "granted_permissions",
        "denied_permissions",
        "requested_permissions_count",
        "appops",
        "appops_count",
        "appops_uid",
        "ssaid",
        "has_ssaid",
        "netpolicy",
        "uid_netpolicy_mask",
        "battery_whitelist",
        "battery_whitelisted",
        "notification_allowed",
        "notification_policy_xml",
        "has_notification_policy_xml",
        "notification_channels_summary",
        "notification_bubbles",
        "app_locales",
        "app_enabled_state",
        "magisk_denylist",
        "accessibility_services",
        "has_accessibility_service",
        "notification_listeners",
        "has_notification_listener",
        "install_source",
        "installer_package",
        "shared_libs",
        "note",
        "tags",
        "items",
        "parts",
        "items_meta",
        "archive_file",
        "sha256",
        "file_list",
        "categories",
        "summary",
        "display_name",
        "source_path",
        "saf_tree_uri",
        "deleted_paths",
        "paths",
        "keystore_backend"
    )

    /**
     * Extracts sensitive fields from [manifest], writes them encrypted atomically to `meta.rvb2`
     * inside [backupDir], and returns a scrubbed public `manifest.json` object with `metadata_sealed = true`.
     * When [passphrase] is blank, returns [manifest] unmodified.
     */
    fun sealManifest(
        backupDir: File,
        manifest: JSONObject,
        passphrase: String
    ): JSONObject {
        if (passphrase.isBlank()) return manifest
        backupDir.mkdirs()
        val publicManifest = JSONObject(manifest.toString())
        val secretPayload = JSONObject()

        for (key in SENSITIVE_KEYS) {
            if (publicManifest.has(key)) {
                secretPayload.put(key, publicManifest.get(key))
                publicManifest.remove(key)
            }
        }

        val encBytes = RevVaultCrypto.encryptBytes(
            plaintext = secretPayload.toString().toByteArray(Charsets.UTF_8),
            passphrase = passphrase,
            role = RevVaultCrypto.ROLE_METADATA,
            useSessionSubkey = true
        )
        val targetFile = File(backupDir, SEALED_META_FILE)
        val tmpFile = File(backupDir, ".$SEALED_META_FILE.${System.nanoTime()}.tmp")
        try {
            tmpFile.writeBytes(encBytes)
            RevPosixFs.atomicReplaceFile(tmpFile, targetFile, fsyncFile = false)
        } finally {
            if (tmpFile.exists()) tmpFile.delete()
        }

        publicManifest.put("encrypted", true)
        publicManifest.put("metadata_sealed", true)
        publicManifest.put("sealed_meta_file", SEALED_META_FILE)
        return publicManifest
    }

    /**
     * Unseals `meta.rvb2` into a merged copy of [publicManifest].
     * Returns `(mergedManifest, unlocked)`:
     * - If backup has no sealed metadata and does not claim `metadata_sealed`, returns `(publicManifest, true)`.
     * - If `sealed_meta_file` attempts path traversal or is missing when `metadata_sealed == true`,
     *   returns `(publicManifest, false)` (or throws if [strict] = true).
     * - If passphrase is blank, wrong, or role mismatches `ROLE_METADATA`,
     *   returns `(publicManifest, false)` (or throws if [strict] = true).
     */
    fun unsealManifest(
        backupDir: File,
        publicManifest: JSONObject,
        passphrase: String,
        strict: Boolean = false
    ): Pair<JSONObject, Boolean> {
        val declaresSealed = publicManifest.optBoolean("metadata_sealed", false) ||
            publicManifest.has("sealed_meta_file")
        val rawSealedName = publicManifest.optString("sealed_meta_file", SEALED_META_FILE)
            .ifBlank { SEALED_META_FILE }

        // Reject directory separators or traversal in sealed_meta_file; sidecar must be a direct child file.
        if (rawSealedName.contains('/') || rawSealedName.contains('\\') || rawSealedName.contains("..")) {
            if (strict) {
                throw SecurityException("ERR_UNSAFE_ARCHIVE: Invalid sealed_meta_file '$rawSealedName'")
            }
            return publicManifest to false
        }
        val sealedFile = try {
            RevSecurityGuards.requirePathUnderTarget(backupDir, rawSealedName)
        } catch (se: SecurityException) {
            if (strict) throw se
            return publicManifest to false
        }

        if (!sealedFile.exists() || !sealedFile.isFile) {
            if (declaresSealed) {
                if (strict) {
                    throw SecurityException("ERR_CRYPTO: Sealed metadata file '$rawSealedName' is missing")
                }
                return publicManifest to false
            }
            return publicManifest to true
        }

        if (passphrase.isBlank()) {
            if (strict) throw SecurityException("ERR_CRYPTO: Backup metadata is sealed; passphrase required")
            return publicManifest to false
        }

        return try {
            val plain = RevVaultCrypto.decryptBytes(
                ciphertext = sealedFile.readBytes(),
                passphrase = passphrase,
                expectedRole = RevVaultCrypto.ROLE_METADATA
            )
            val secretJson = JSONObject(String(plain, Charsets.UTF_8))
            val merged = JSONObject(publicManifest.toString())
            val keys = secretJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                merged.put(k, secretJson.get(k))
            }
            merged to true
        } catch (t: Throwable) {
            if (strict) throw t
            publicManifest to false
        }
    }

    fun hasSealedMetadata(backupDir: File): Boolean =
        File(backupDir, SEALED_META_FILE).isFile
}
