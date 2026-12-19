package com.revbackup.core.crypto

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import javax.crypto.AEADBadTagException

/**
 * Transparent multi-password fallback keyring for decrypting older backups encrypted with
 * rotated passphrases before prompting the user.
 */
object RevPasswordKeyring {

    data class DecryptStreamResult(
        val stream: InputStream,
        val matchedPassphrase: String,
        val usedFallbackPassword: Boolean
    )

    data class UnsealResult(
        val manifest: JSONObject,
        val unsealed: Boolean,
        val matchedPassphrase: String,
        val usedFallbackPassword: Boolean
    )

    /**
     * Returns true if [err] or any nested cause in its chain is an [AEADBadTagException] or carries
     * an `ERR_WRONG_PASSWORD` marker (handles `ZipInputStream` / `ZstdInputStream` / `GZIPInputStream`
     * wrapping AEAD tag failures inside `IOException`).
     */
    fun isWrongPasswordError(err: Throwable?): Boolean {
        var cur = err
        var depth = 0
        while (cur != null && depth < 8) {
            val msg = cur.message.orEmpty()
            if (cur is AEADBadTagException ||
                msg.contains("ERR_WRONG_PASSWORD") ||
                msg.equals("Wrong password", ignoreCase = true) ||
                msg.contains("Wrong password", ignoreCase = true) ||
                msg.contains("AEGIS-256 chunk authentication failed", ignoreCase = true) ||
                msg.contains("AEGIS-256 authentication failed", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * Builds an ordered deduplicated candidate password list:
     * 1) Explicit passphrase (if non-blank)
     * 2) Active stored passphrase (app/global)
     * 3) Historical old passwords (newest first)
     */
    fun buildCandidates(
        explicitPassphrase: String = "",
        activePassphrase: String = "",
        oldPasswords: List<String> = emptyList()
    ): List<String> = buildList {
        fun addIfUnique(p: String) {
            if (p.isNotBlank() && !contains(p)) add(p)
        }
        addIfUnique(explicitPassphrase)
        addIfUnique(activePassphrase)
        oldPasswords.forEach { addIfUnique(it) }
    }

    /**
     * Resolves which passphrase decrypts [encryptedFile] by validating a streaming decrypt header/chunk.
     * Returns `Pair(matchedPassphrase, usedFallback)` or `null` if none matched.
     */
    fun resolveWorkingPassphrase(
        encryptedFile: File,
        candidates: List<String>
    ): Pair<String, Boolean>? {
        if (!encryptedFile.exists() || !RevVaultCrypto.isEncryptedContainer(encryptedFile)) {
            return (candidates.firstOrNull().orEmpty()) to false
        }
        val probe = ByteArray(1024)
        candidates.forEachIndexed { idx, pass ->
            if (pass.isBlank()) return@forEachIndexed
            val ok = runCatching {
                RevVaultCrypto.openDecryptingStream(encryptedFile, pass).use { input ->
                    // Reading even 1 byte forces AEAD decryption + tag check of chunk 0
                    input.read(probe)
                }
                true
            }.getOrDefault(false)
            if (ok) {
                return pass to (idx > 0)
            }
        }
        return null
    }

    /**
     * Opens a decrypting [InputStream] trying the active passphrase first, then falling back
     * seamlessly across [oldPasswords]. Skips a redundant chunk-0 probe read when only one
     * candidate passphrase exists.
     */
    fun openDecryptingStreamWithFallback(
        file: File,
        primaryPassphrase: String,
        oldPasswords: List<String> = emptyList()
    ): DecryptStreamResult {
        val candidates = buildCandidates(explicitPassphrase = primaryPassphrase, oldPasswords = oldPasswords)
        if (candidates.isEmpty()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }
        if (candidates.size == 1) {
            val single = candidates[0]
            return DecryptStreamResult(
                stream = RevVaultCrypto.openDecryptingStream(file, single),
                matchedPassphrase = single,
                usedFallbackPassword = false
            )
        }
        val resolved = resolveWorkingPassphrase(file, candidates)
        if (resolved != null) {
            val (matched, usedFallback) = resolved
            return DecryptStreamResult(
                stream = RevVaultCrypto.openDecryptingStream(file, matched),
                matchedPassphrase = matched,
                usedFallbackPassword = usedFallback
            )
        }
        throw AEADBadTagException("ERR_WRONG_PASSWORD: Wrong passphrase (tried ${candidates.size} key(s))")
    }

    /**
     * Single-pass decrypting stream over an existing [rawStream] (e.g. a `DigestInputStream` computing
     * inline SHA-256 from byte 0) while still supporting multi-password keyring fallback via [fileForProbe]
     * when [oldPasswords] is non-empty.
     */
    fun openDecryptingStreamOverRawWithFallback(
        fileForProbe: File,
        rawStream: InputStream,
        primaryPassphrase: String,
        oldPasswords: List<String> = emptyList()
    ): DecryptStreamResult {
        val candidates = buildCandidates(explicitPassphrase = primaryPassphrase, oldPasswords = oldPasswords)
        if (candidates.isEmpty()) {
            throw SecurityException("ERR_CRYPTO: Encrypted archive requires a passphrase")
        }
        if (candidates.size == 1) {
            val single = candidates[0]
            return DecryptStreamResult(
                stream = RevVaultCrypto.openDecryptingStream(rawStream, single),
                matchedPassphrase = single,
                usedFallbackPassword = false
            )
        }
        val resolved = resolveWorkingPassphrase(fileForProbe, candidates)
        if (resolved != null) {
            val (matched, usedFallback) = resolved
            return DecryptStreamResult(
                stream = RevVaultCrypto.openDecryptingStream(rawStream, matched),
                matchedPassphrase = matched,
                usedFallbackPassword = usedFallback
            )
        }
        throw AEADBadTagException("ERR_WRONG_PASSWORD: Wrong passphrase (tried ${candidates.size} key(s))")
    }

    /**
     * Decrypts [inputFile] into [outputFile] trying [primaryPassphrase] then [oldPasswords].
     * Returns Pair(matchedPassphrase, usedFallback).
     */
    fun decryptFileWithFallback(
        inputFile: File,
        outputFile: File,
        primaryPassphrase: String,
        oldPasswords: List<String> = emptyList()
    ): Pair<String, Boolean> {
        val candidates = buildCandidates(explicitPassphrase = primaryPassphrase, oldPasswords = oldPasswords)
        if (candidates.isEmpty()) {
            throw SecurityException("ERR_CRYPTO: Encrypted file requires a passphrase")
        }
        var lastError: Throwable? = null
        candidates.forEachIndexed { idx, pass ->
            val attempt = runCatching {
                RevVaultCrypto.decryptFile(inputFile, outputFile, pass)
            }
            if (attempt.isSuccess) {
                return pass to (idx > 0)
            }
            lastError = attempt.exceptionOrNull()
        }
        throw lastError ?: AEADBadTagException("ERR_WRONG_PASSWORD: Failed to decrypt with stored keys")
    }

    /**
     * Unseals a sealed backup manifest trying [primaryPassphrase] first, then [oldPasswords].
     */
    fun unsealManifestWithFallback(
        dir: File,
        rawManifest: JSONObject,
        primaryPassphrase: String,
        oldPasswords: List<String> = emptyList(),
        strict: Boolean = false
    ): UnsealResult {
        if (!RevSealedMetadata.hasSealedMetadata(dir) && !rawManifest.optBoolean("metadata_sealed", false)) {
            return UnsealResult(rawManifest, unsealed = true, matchedPassphrase = primaryPassphrase, usedFallbackPassword = false)
        }
        val candidates = buildCandidates(explicitPassphrase = primaryPassphrase, oldPasswords = oldPasswords)
        var lastError: Throwable? = null
        candidates.forEachIndexed { idx, pass ->
            val attempt = runCatching {
                RevSealedMetadata.unsealManifest(dir, rawManifest, pass, strict = true)
            }
            if (attempt.isSuccess) {
                val (json, ok) = attempt.getOrThrow()
                if (ok) {
                    return UnsealResult(
                        manifest = json,
                        unsealed = true,
                        matchedPassphrase = pass,
                        usedFallbackPassword = idx > 0
                    )
                }
            } else {
                lastError = attempt.exceptionOrNull()
            }
        }
        if (strict) {
            throw lastError ?: SecurityException("ERR_WRONG_PASSWORD: Could not unseal backup metadata")
        }
        return UnsealResult(rawManifest, unsealed = false, matchedPassphrase = "", usedFallbackPassword = false)
    }
}
