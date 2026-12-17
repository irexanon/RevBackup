package com.revbackup.core.crypto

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
        "ssaid",
        "has_ssaid",
        "netpolicy",
        "battery_whitelisted",
        "notification_policy_xml",
        "has_notification_policy_xml",
        "notification_channels_summary",
        "notification_bubbles",
        "app_locales",
        "accessibility_services",
        "has_accessibility_service",
        "notification_listeners",
        "has_notification_listener",
        "install_source",
        "installer_package",
        "shared_libs",
        "note",
        "tags",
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
        "paths"
    )

    /**
     * Extracts sensitive fields from [manifest], writes them encrypted to `meta.rvb2` inside [backupDir],
     * and returns a scrubbed public `manifest.json` object with `metadata_sealed = true`.
     * When [passphrase] is blank, returns [manifest] unmodified.
     */
    fun sealManifest(
        backupDir: File,
        manifest: JSONObject,
        passphrase: String
    ): JSONObject {
        if (passphrase.isBlank()) return manifest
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
        File(backupDir, SEALED_META_FILE).writeBytes(encBytes)

        publicManifest.put("encrypted", true)
        publicManifest.put("metadata_sealed", true)
        publicManifest.put("sealed_meta_file", SEALED_META_FILE)
        return publicManifest
    }

    /**
     * Unseals `meta.rvb2` into a merged copy of [publicManifest].
     * Returns `(mergedManifest, unlocked)`:
     * - If backup has no sealed metadata, returns `(publicManifest, true)`.
     * - If passphrase is blank or wrong, returns `(publicManifest, false)` (or throws if [strict] = true).
     */
    fun unsealManifest(
        backupDir: File,
        publicManifest: JSONObject,
        passphrase: String,
        strict: Boolean = false
    ): Pair<JSONObject, Boolean> {
        val sealedName = publicManifest.optString("sealed_meta_file", SEALED_META_FILE)
        val sealedFile = File(backupDir, sealedName)
        if (!sealedFile.exists()) {
            return publicManifest to true
        }
        if (passphrase.isBlank()) {
            if (strict) throw SecurityException("ERR_CRYPTO: Backup metadata is sealed; passphrase required")
            return publicManifest to false
        }
        return try {
            val plain = RevVaultCrypto.decryptBytes(sealedFile.readBytes(), passphrase)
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
        File(backupDir, SEALED_META_FILE).exists()
}
